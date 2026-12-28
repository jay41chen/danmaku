package handler

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/auth"
	"github.com/jay41chen/danmaku/server/internal/httpx"
	middleware "github.com/jay41chen/danmaku/server/internal/middleware"
	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
	"github.com/jay41chen/danmaku/server/internal/usecase"
)

func TestHandleRegister(t *testing.T) {
	const validBody = `{"username":"jay","password":"kq7vz2mx"}`

	// 失敗的 case：形狀都一樣，只差 method / body / fake 回什麼 / 預期 status
	// 驗證失敗的 case 讓 fake 回 ErrUsernameTaken：萬一驗證被拿掉、走到 CreateUser，會變成 409 而不是 400
	cases := []struct {
		name       string
		method     string
		body       string
		createErr  error
		wantStatus int
		wantCode   string
	}{
		{"broken json", http.MethodPost, `{"username":"jay",}`, model.ErrUsernameTaken, http.StatusBadRequest, "invalid_json"},
		{"invalid username", http.MethodPost, `{"username":"a","password":"kq7vz2mx"}`, model.ErrUsernameTaken, http.StatusBadRequest, "username_invalid"},
		{"too short password", http.MethodPost, `{"username":"jay","password":"jayjay"}`, model.ErrUsernameTaken, http.StatusBadRequest, "password_length"},
		{"common password", http.MethodPost, `{"username":"jay","password":"12345678"}`, model.ErrUsernameTaken, http.StatusBadRequest, "password_too_common"},
		// 以下 body 要完全合法，才走得到 CreateUser
		{"username taken", http.MethodPost, validBody, model.ErrUsernameTaken, http.StatusConflict, "username_taken"},
		{"db error", http.MethodPost, validBody, errors.New("db down"), http.StatusInternalServerError, "internal_error"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fake := &fakeDBStore{createErr: tc.createErr}
			h := newTestAuthHandler(fake, &fakeRateLimiter{}, testTokens)
			req := httptest.NewRequest(tc.method, "/register", strings.NewReader(tc.body))
			rec := httptest.NewRecorder()

			serveWithClientIP(h.HandleRegister, rec, req)

			if rec.Code != tc.wantStatus {
				t.Errorf("status = %d, want %d (body: %q)", rec.Code, tc.wantStatus, rec.Body.String())
			}
			if got := decodeErrorBody(t, rec).Code; got != tc.wantCode {
				t.Errorf("code = %q, want %q", got, tc.wantCode)
			}
		})
	}

	// 本地清單沒有、但出現在外洩資料的密碼：跟常見密碼回同一個 code
	t.Run("leaked password returns password_too_common", func(t *testing.T) {
		uc := usecase.NewAuthUseCase(&fakeDBStore{createID: 7}, &fakeRateLimiter{}, testTokens, &fakeLeakedPasswordChecker{leaked: true}, nil)
		h := NewAuthHandler(uc, "")
		req := httptest.NewRequest(http.MethodPost, "/register", strings.NewReader(validBody))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleRegister, rec, req)

		if rec.Code != http.StatusBadRequest {
			t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusBadRequest, rec.Body.String())
		}
		if got := decodeErrorBody(t, rec).Code; got != "password_too_common" {
			t.Errorf("code = %q, want %q", got, "password_too_common")
		}
	})

	// 成功的 case 要多驗 response body 和存進去的 hash，形狀不同，單獨寫
	t.Run("success returns 201 and stores hash", func(t *testing.T) {
		fake := &fakeDBStore{createID: 7}
		h := newTestAuthHandler(fake, &fakeRateLimiter{}, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/register", strings.NewReader(validBody))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleRegister, rec, req)

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusCreated, rec.Body.String())
		}
		var got userResponse
		if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		if want := (userResponse{ID: 7, Username: "jay"}); got != want {
			t.Errorf("response = %+v, want %+v", got, want)
		}

		// spy：handler 傳給 store 的參數
		if fake.gotUsername != "jay" {
			t.Errorf("CreateUser username = %q, want %q", fake.gotUsername, "jay")
		}
		// 存的不能是明文，而且要是「這個密碼」的 hash
		if fake.gotHash == "kq7vz2mx" {
			t.Fatalf("CreateUser got plaintext password, want bcrypt hash")
		}
		ok, err := auth.CheckPassword(fake.gotHash, "kq7vz2mx")
		if err != nil || !ok {
			t.Errorf("CheckPassword(gotHash, password) = %v, %v, want true, nil", ok, err)
		}
	})
}

func TestHandleLogin(t *testing.T) {
	const password = "kq7vz2mx"
	// fake 裡要放真的 bcrypt hash，handler 才能用 CheckPassword 比對
	hash, err := auth.HashPassword(password)
	if err != nil {
		t.Fatalf("HashPassword() error = %v", err)
	}
	// DB 存的是 "Jay"，login 用 "jay"：成功時要回 DB 存的大小寫
	stored := model.User{ID: 7, Username: "Jay", PasswordHash: hash}
	body := func(username, password string) string {
		return `{"username":"` + username + `","password":"` + password + `"}`
	}

	cases := []struct {
		name       string
		method     string
		body       string
		user       model.User
		getErr     error
		wantStatus int
		wantCode   string
	}{
		{"broken json", http.MethodPost, `{"username":"jay",}`, stored, nil, http.StatusBadRequest, "invalid_json"},
		// 這兩個 case 要回一模一樣的 status 和訊息，不能讓人分辨帳號存不存在
		{"unknown user", http.MethodPost, body("nobody", password), model.User{}, model.ErrUserNotFound, http.StatusBadRequest, "invalid_credentials"},
		{"wrong password", http.MethodPost, body("jay", "wrong-password"), stored, nil, http.StatusBadRequest, "invalid_credentials"},
		{"db error", http.MethodPost, body("jay", password), model.User{}, errors.New("db down"), http.StatusInternalServerError, "internal_error"},
		// DB 裡的 hash 壞掉是系統錯誤，不是密碼錯
		{"corrupt hash", http.MethodPost, body("jay", password), model.User{ID: 7, Username: "Jay", PasswordHash: "not-a-hash"}, nil, http.StatusInternalServerError, "internal_error"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fake := &fakeDBStore{user: tc.user, getErr: tc.getErr}
			h := newTestAuthHandler(fake, &fakeRateLimiter{}, testTokens)
			req := httptest.NewRequest(tc.method, "/login", strings.NewReader(tc.body))
			rec := httptest.NewRecorder()

			serveWithClientIP(h.HandleLogin, rec, req)

			if rec.Code != tc.wantStatus {
				t.Errorf("status = %d, want %d (body: %q)", rec.Code, tc.wantStatus, rec.Body.String())
			}
			if got := decodeErrorBody(t, rec).Code; got != tc.wantCode {
				t.Errorf("code = %q, want %q", got, tc.wantCode)
			}
		})
	}

	t.Run("success returns 200 with access token and stored username", func(t *testing.T) {
		fake := &fakeDBStore{user: stored}
		h := newTestAuthHandler(fake, &fakeRateLimiter{}, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(body("jay", password)))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleLogin, rec, req)

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusOK, rec.Body.String())
		}
		var got loginResponse
		if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		if want := (userResponse{ID: 7, Username: "Jay"}); got.User != want {
			t.Errorf("user = %+v, want %+v", got.User, want)
		}
		if got.TokenType != "Bearer" || got.ExpiresIn != 3600 {
			t.Errorf("token_type = %q, expires_in = %d, want Bearer, 3600", got.TokenType, got.ExpiresIn)
		}
		// token 要能驗過，而且代表的是 DB 裡那個 user（不是 request 帶來的 username）
		if userID, err := testTokens.ParseAccessToken(got.AccessToken); err != nil || userID != 7 {
			t.Errorf("ParseAccessToken(access_token) = (%d, %v), want (7, nil)", userID, err)
		}
		// 回給 client 的是明文、存進 DB 的是它的 hash，而且是存給 DB 裡那個 user
		if got.RefreshToken == "" {
			t.Fatalf("refresh_token is empty")
		}
		if fake.gotTokenHash != auth.HashRefreshToken(got.RefreshToken) {
			t.Errorf("stored hash = %q, want HashRefreshToken(refresh_token)", fake.gotTokenHash)
		}
		if fake.gotTokenUserID != 7 {
			t.Errorf("CreateRefreshToken userID = %d, want 7", fake.gotTokenUserID)
		}
	})

	// 存 refresh token 失敗 = server 的錯：跟簽 access token 失敗一樣，不算登入成功
	t.Run("refresh token store failure returns 500 without reset or refund", func(t *testing.T) {
		limiter := &fakeRateLimiter{}
		h := newTestAuthHandler(&fakeDBStore{user: stored, createTokenErr: errors.New("db down")}, limiter, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(body("jay", password)))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleLogin, rec, req)

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		if len(limiter.resetKeys) != 0 || len(limiter.refundKeys) != 0 {
			t.Errorf("Reset keys = %q, Refund keys = %q, want both empty", limiter.resetKeys, limiter.refundKeys)
		}
	})
}

func TestHandleLoginRateLimit(t *testing.T) {
	const password = "kq7vz2mx"
	hash, err := auth.HashPassword(password)
	if err != nil {
		t.Fatalf("HashPassword() error = %v", err)
	}
	stored := model.User{ID: 7, Username: "Jay", PasswordHash: hash}
	// httptest.NewRequest 預設的 RemoteAddr 是 192.0.2.1:1234
	const (
		ipKey       = "rl:login:ip:192.0.2.1"
		usernameKey = "rl:login:username:jay"
		captchaKey  = "rl:login:captcha:jay"
	)
	// 用大寫登入：帳號的 key 要轉小寫，換大小寫才不能多猜
	body := `{"username":"JAY","password":"` + password + `"}`

	cases := []struct {
		name           string
		method         string
		body           string
		limiter        *fakeRateLimiter
		wantStatus     int
		wantRetryAfter string   // 空字串 = 不檢查
		wantAllowKeys  []string // 依序問過 limiter 的 key
		wantResetKeys  []string
		wantRefundKeys []string
	}{
		// IP 被擋：還沒 decode body 就回 429，不會再問帳號
		{"ip blocked", http.MethodPost, body, &fakeRateLimiter{blockKey: ipKey, retryAfter: 30 * time.Second}, http.StatusTooManyRequests, "30", []string{ipKey}, nil, nil},
		{"username blocked", http.MethodPost, body, &fakeRateLimiter{blockKey: usernameKey, retryAfter: 30 * time.Second}, http.StatusTooManyRequests, "30", []string{ipKey, usernameKey}, nil, nil},
		// 秒數無條件進位：30.4 秒回 31（回 30 的話 client 會早到、又被擋一次）
		{"retry after rounds up", http.MethodPost, body, &fakeRateLimiter{blockKey: ipKey, retryAfter: 30400 * time.Millisecond}, http.StatusTooManyRequests, "31", []string{ipKey}, nil, nil},
		// 剩 0 秒也至少回 1，不能叫 client 現在就再試
		{"retry after at least 1", http.MethodPost, body, &fakeRateLimiter{blockKey: ipKey, retryAfter: 0}, http.StatusTooManyRequests, "1", []string{ipKey}, nil, nil},
		// fail closed：limiter 壞掉時回 503，只問過 IP key（fakeRateLimiter 每個 key 都錯，IP 那關就停了），不 reset / refund
		{"limiter error fails closed", http.MethodPost, body, &fakeRateLimiter{err: errors.New("redis down")}, http.StatusServiceUnavailable, "", []string{ipKey}, nil, nil},
		// 只有帳號那關的 limiter 壞掉：IP 過了、帳號 Allow 回 err → 一樣 fail closed（LoginUsernameRule.FailClosed）
		{"username limiter error fails closed", http.MethodPost, body, &fakeRateLimiter{errKey: usernameKey, err: errors.New("redis down")}, http.StatusServiceUnavailable, "", []string{ipKey, usernameKey}, nil, nil},
		// 成功：帳號和 captcha 券 reset、IP 只退還一次（reset IP 的話，攻擊者用自己的帳號登入一次就能把 IP 計數歸零）
		{"success resets username and refunds ip", http.MethodPost, body, &fakeRateLimiter{}, http.StatusOK, "", []string{ipKey, usernameKey}, []string{usernameKey, captchaKey}, []string{ipKey}},
		// 失敗的不退：IP 規則等於只數失敗
		{"wrong password no reset or refund", http.MethodPost, `{"username":"JAY","password":"wrong-password"}`, &fakeRateLimiter{}, http.StatusBadRequest, "", []string{ipKey, usernameKey}, nil, nil},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			h := newTestAuthHandler(&fakeDBStore{user: stored}, tc.limiter, testTokens)
			req := httptest.NewRequest(tc.method, "/login", strings.NewReader(tc.body))
			rec := httptest.NewRecorder()

			serveWithClientIP(h.HandleLogin, rec, req)

			if rec.Code != tc.wantStatus {
				t.Errorf("status = %d, want %d (body: %q)", rec.Code, tc.wantStatus, rec.Body.String())
			}
			// 用 Result().Header：它是 WriteHeader 當下送出去的 header；rec.Header() 之後再 Set 也看得到，會漏掉「太晚設」的 bug
			if got := rec.Result().Header.Get("Retry-After"); tc.wantRetryAfter != "" && got != tc.wantRetryAfter {
				t.Errorf("Retry-After = %q, want %q", got, tc.wantRetryAfter)
			}
			if tc.wantStatus == http.StatusServiceUnavailable {
				if got := decodeErrorBody(t, rec).Code; got != "auth_unavailable" {
					t.Errorf("code = %q, want %q", got, "auth_unavailable")
				}
				if got := rec.Result().Header.Get("Retry-After"); got != "" {
					t.Errorf("Retry-After = %q, want empty", got)
				}
			}
			if !slices.Equal(tc.limiter.allowKeys, tc.wantAllowKeys) {
				t.Errorf("Allow keys = %q, want %q", tc.limiter.allowKeys, tc.wantAllowKeys)
			}
			if !slices.Equal(tc.limiter.resetKeys, tc.wantResetKeys) {
				t.Errorf("Reset keys = %q, want %q", tc.limiter.resetKeys, tc.wantResetKeys)
			}
			if !slices.Equal(tc.limiter.refundKeys, tc.wantRefundKeys) {
				t.Errorf("Refund keys = %q, want %q", tc.limiter.refundKeys, tc.wantRefundKeys)
			}
		})
	}

	// username 格式不合法：IP 限流照算（算一次失敗，不 Refund），但回 400 後不碰 username 限流（不能變成 Redis key）、不查 DB
	for name, username := range map[string]string{
		"overlong username":     strings.Repeat("a", 1000),
		"bad chars in username": "bad name!",
	} {
		t.Run(name, func(t *testing.T) {
			limiter := &fakeRateLimiter{}
			db := &fakeDBStore{user: stored}
			h := newTestAuthHandler(db, limiter, testTokens)
			req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(`{"username":"`+username+`","password":"`+password+`"}`))
			rec := httptest.NewRecorder()

			serveWithClientIP(h.HandleLogin, rec, req)

			if rec.Code != http.StatusBadRequest {
				t.Errorf("status = %d, want %d", rec.Code, http.StatusBadRequest)
			}
			if got := decodeErrorBody(t, rec).Code; got != "invalid_credentials" {
				t.Errorf("code = %q, want %q", got, "invalid_credentials")
			}
			if !slices.Equal(limiter.allowKeys, []string{ipKey}) {
				t.Errorf("Allow keys = %q, want only %q", limiter.allowKeys, []string{ipKey})
			}
			if len(limiter.resetKeys) != 0 || len(limiter.refundKeys) != 0 {
				t.Errorf("Reset keys = %q, Refund keys = %q, want both empty", limiter.resetKeys, limiter.refundKeys)
			}
			if db.getUserCalled {
				t.Error("GetUser was called, want not called")
			}
		})
	}

	// IP 已被擋時，即使 username 超長也是 429（IP 限流在 decode / 格式檢查之前）
	t.Run("ip blocked beats invalid username", func(t *testing.T) {
		limiter := &fakeRateLimiter{blockKey: ipKey, retryAfter: 30 * time.Second}
		db := &fakeDBStore{user: stored}
		h := newTestAuthHandler(db, limiter, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(`{"username":"`+strings.Repeat("a", 1000)+`","password":"`+password+`"}`))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleLogin, rec, req)

		if rec.Code != http.StatusTooManyRequests {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusTooManyRequests)
		}
		if !slices.Equal(limiter.allowKeys, []string{ipKey}) {
			t.Errorf("Allow keys = %q, want only %q", limiter.allowKeys, []string{ipKey})
		}
		if db.getUserCalled {
			t.Error("GetUser was called, want not called")
		}
	})

	// 簽 token 失敗 = server 的錯：回 500，而且不算登入成功（不 Reset 帳號、不退還 IP）
	t.Run("token issue failure returns 500 without reset or refund", func(t *testing.T) {
		limiter := &fakeRateLimiter{}
		h := newTestAuthHandler(&fakeDBStore{user: stored}, limiter, failingTokenIssuer{})
		req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(body))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleLogin, rec, req)

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		if len(limiter.resetKeys) != 0 || len(limiter.refundKeys) != 0 {
			t.Errorf("Reset keys = %q, Refund keys = %q, want both empty", limiter.resetKeys, limiter.refundKeys)
		}
	})

	// 有設定要信任的 header 時，IP 的 key 要用 header 的值（確認 middleware.ClientIP 算的值有接到限流 key）
	t.Run("ip from trusted header", func(t *testing.T) {
		limiter := &fakeRateLimiter{}
		h := newTestAuthHandler(&fakeDBStore{user: stored}, limiter, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(body))
		req.Header.Set("X-Real-IP", "1.2.3.4")
		rec := httptest.NewRecorder()

		serveWithTrustedHeader("X-Real-IP", h.HandleLogin, rec, req)

		if len(limiter.allowKeys) == 0 || limiter.allowKeys[0] != "rl:login:ip:1.2.3.4" {
			t.Errorf("Allow keys = %q, want first %q", limiter.allowKeys, "rl:login:ip:1.2.3.4")
		}
	})
}

func TestHandleRegisterRateLimit(t *testing.T) {
	const (
		validBody = `{"username":"jay","password":"kq7vz2mx"}`
		ipKey     = "rl:register:ip:192.0.2.1"
	)

	t.Run("ip blocked", func(t *testing.T) {
		fake := &fakeDBStore{createID: 7}
		limiter := &fakeRateLimiter{blockKey: ipKey, retryAfter: time.Hour}
		h := newTestAuthHandler(fake, limiter, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/register", strings.NewReader(validBody))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleRegister, rec, req)

		if rec.Code != http.StatusTooManyRequests {
			t.Errorf("status = %d, want %d (body: %q)", rec.Code, http.StatusTooManyRequests, rec.Body.String())
		}
		if got := rec.Result().Header.Get("Retry-After"); got != "3600" {
			t.Errorf("Retry-After = %q, want %q", got, "3600")
		}
		// 被擋就不能走到建帳號
		if fake.gotUsername != "" {
			t.Errorf("CreateUser called with %q, want not called", fake.gotUsername)
		}
	})

	t.Run("limiter error fails closed", func(t *testing.T) {
		fake := &fakeDBStore{createID: 7}
		limiter := &fakeRateLimiter{err: errors.New("redis down")}
		h := newTestAuthHandler(fake, limiter, testTokens)
		req := httptest.NewRequest(http.MethodPost, "/register", strings.NewReader(validBody))
		rec := httptest.NewRecorder()

		serveWithClientIP(h.HandleRegister, rec, req)

		if rec.Code != http.StatusServiceUnavailable {
			t.Errorf("status = %d, want %d (body: %q)", rec.Code, http.StatusServiceUnavailable, rec.Body.String())
		}
		if got := decodeErrorBody(t, rec).Code; got != "auth_unavailable" {
			t.Errorf("code = %q, want %q", got, "auth_unavailable")
		}
		if got := rec.Result().Header.Get("Retry-After"); got != "" {
			t.Errorf("Retry-After = %q, want empty", got)
		}
		if !slices.Equal(limiter.allowKeys, []string{ipKey}) {
			t.Errorf("Allow keys = %q, want %q", limiter.allowKeys, []string{ipKey})
		}
		// 不能走到建帳號
		if fake.gotUsername != "" {
			t.Errorf("CreateUser called with %q, want not called", fake.gotUsername)
		}
	})
}

// 順序是 API 行為：被擋的 IP 連 body 都不 decode（回 429 而不是 400）；
// 格式錯的請求也算這個 IP 一次失敗（只問 IP key、不問 username）
func TestAuthRateLimitBeforeDecode(t *testing.T) {
	cases := []struct {
		name   string
		path   string
		ipKey  string // httptest.NewRequest 預設 RemoteAddr 是 192.0.2.1:1234
		handle func(h *AuthHandler) http.HandlerFunc
	}{
		{"login", "/login", "rl:login:ip:192.0.2.1", func(h *AuthHandler) http.HandlerFunc { return h.HandleLogin }},
		{"register", "/register", "rl:register:ip:192.0.2.1", func(h *AuthHandler) http.HandlerFunc { return h.HandleRegister }},
		{"refresh", "/refresh", "rl:refresh:ip:192.0.2.1", func(h *AuthHandler) http.HandlerFunc { return h.HandleRefresh }},
	}
	bodies := []struct{ label, body string }{{"truncated", `{`}, {"not json", `not json`}}
	for _, tc := range cases {
		for _, bb := range bodies {
			badBody := bb.body
			t.Run(tc.name+" ip blocked with malformed body "+bb.label, func(t *testing.T) {
				limiter := &fakeRateLimiter{blockKey: tc.ipKey, retryAfter: 30 * time.Second}
				h := newTestAuthHandler(&fakeDBStore{}, limiter, testTokens)
				req := httptest.NewRequest(http.MethodPost, tc.path, strings.NewReader(badBody))
				rec := httptest.NewRecorder()

				serveWithClientIP(tc.handle(h), rec, req)

				if rec.Code != http.StatusTooManyRequests {
					t.Errorf("status = %d, want %d (body: %q)", rec.Code, http.StatusTooManyRequests, rec.Body.String())
				}
				if got := decodeErrorBody(t, rec).Code; got != "rate_limited" {
					t.Errorf("code = %q, want %q", got, "rate_limited")
				}
				if got := rec.Result().Header.Get("Retry-After"); got != "30" {
					t.Errorf("Retry-After = %q, want %q", got, "30")
				}
			})

			t.Run(tc.name+" malformed body counts against ip "+bb.label, func(t *testing.T) {
				limiter := &fakeRateLimiter{}
				h := newTestAuthHandler(&fakeDBStore{}, limiter, testTokens)
				req := httptest.NewRequest(http.MethodPost, tc.path, strings.NewReader(badBody))
				rec := httptest.NewRecorder()

				serveWithClientIP(tc.handle(h), rec, req)

				if rec.Code != http.StatusBadRequest {
					t.Errorf("status = %d, want %d (body: %q)", rec.Code, http.StatusBadRequest, rec.Body.String())
				}
				if got := decodeErrorBody(t, rec).Code; got != "invalid_json" {
					t.Errorf("code = %q, want %q", got, "invalid_json")
				}
				if !slices.Equal(limiter.allowKeys, []string{tc.ipKey}) {
					t.Errorf("Allow keys = %q, want only %q", limiter.allowKeys, []string{tc.ipKey})
				}
			})
		}
	}
}

// 用 RequireAuth 包起來送 Bearer token，user id 才會進到 ctx（context key 沒有也不該 export setter）
func serveMe(t *testing.T, h *AuthHandler, userID int64) *httptest.ResponseRecorder {
	t.Helper()
	token, _, err := testTokens.IssueAccessToken(userID)
	if err != nil {
		t.Fatalf("IssueAccessToken: %v", err)
	}
	wrapped := middleware.RequireAuth(testTokens)(http.HandlerFunc(h.HandleMe))
	req := httptest.NewRequest(http.MethodGet, "/me", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	rec := httptest.NewRecorder()
	wrapped.ServeHTTP(rec, req)
	return rec
}

func TestHandleMe(t *testing.T) {
	const userID = 7

	t.Run("returns current user", func(t *testing.T) {
		fake := &fakeDBStore{userByID: model.User{ID: userID, Username: "jay", PasswordHash: "secret-hash"}}
		h := newTestAuthHandler(fake, &fakeRateLimiter{}, testTokens)

		rec := serveMe(t, h, userID)

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusOK)
		}
		if got := rec.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q, want no-store", got)
		}
		if got := rec.Header().Get("Content-Type"); got != "application/json" {
			t.Errorf("Content-Type = %q, want application/json", got)
		}
		if got := strings.TrimSpace(rec.Body.String()); got != `{"id":7,"username":"jay"}` {
			t.Errorf("body = %q, want %q", got, `{"id":7,"username":"jay"}`)
		}
		if fake.gotByIDCall != userID {
			t.Errorf("GetUserByID id = %d, want %d", fake.gotByIDCall, userID)
		}
	})

	t.Run("deleted user returns same 401 as RequireAuth", func(t *testing.T) {
		h := newTestAuthHandler(&fakeDBStore{getByIDErr: model.ErrUserNotFound}, &fakeRateLimiter{}, testTokens)

		rec := serveMe(t, h, userID)

		want := httptest.NewRecorder()
		httpx.WriteUnauthorized(want)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
		if rec.Body.String() != want.Body.String() {
			t.Errorf("body = %q, want %q", rec.Body.String(), want.Body.String())
		}
		if got := rec.Header().Get("WWW-Authenticate"); got != "Bearer" {
			t.Errorf("WWW-Authenticate = %q, want Bearer", got)
		}
		if got := rec.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q, want no-store", got)
		}
	})

	t.Run("db error returns 500", func(t *testing.T) {
		h := newTestAuthHandler(&fakeDBStore{getByIDErr: errors.New("db down")}, &fakeRateLimiter{}, testTokens)

		rec := serveMe(t, h, userID)

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
	})

	// handler 沒經過 RequireAuth（route 註冊錯）：fail closed 回 500，不查 DB
	t.Run("missing user id in context returns 500", func(t *testing.T) {
		fake := &fakeDBStore{}
		h := newTestAuthHandler(fake, &fakeRateLimiter{}, testTokens)
		req := httptest.NewRequest(http.MethodGet, "/me", nil)
		rec := httptest.NewRecorder()

		h.HandleMe(rec, req)

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		if fake.gotByIDCall != 0 {
			t.Error("queried DB without a user id")
		}
		// 錯誤回應也不能被快取：Cache-Control 要在 requireUserID 之前設
		if got := rec.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q, want no-store", got)
		}
	})
}

// 有設定 client IP header 卻用不了：每次請求 metric +1，warn log 整個 process 只印一次；沒設定 header 則兩者都沒有
func TestAuthHandlerClientIPFallback(t *testing.T) {
	const body = `{"username":"jay","password":"kq7vz2mx"}`

	send := func(h *AuthHandler, trustedHeaderKey, headerKey, headerValue string) {
		req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(body))
		if headerKey != "" {
			req.Header.Set(headerKey, headerValue)
		}
		serveWithTrustedHeader(trustedHeaderKey, h.HandleLogin, httptest.NewRecorder(), req)
	}
	warnCount := func(buf *bytes.Buffer) int {
		return strings.Count(buf.String(), "client ip header unusable")
	}

	t.Run("misconfigured header warns once and counts every request", func(t *testing.T) {
		var buf bytes.Buffer
		h := newTestAuthHandler(&fakeDBStore{}, &fakeRateLimiter{}, testTokens)
		h.logger = slog.New(slog.NewJSONHandler(&buf, nil))
		before := promtest.ClientIPFallbackCount(httpx.ClientIPFallbackUnparsable)

		send(h, "X-Real-IP", "X-Real-IP", "1.2.3.4, 10.0.0.5")
		send(h, "X-Real-IP", "X-Real-IP", "1.2.3.4, 10.0.0.5")

		if got := warnCount(&buf); got != 1 {
			t.Errorf("warn count = %d, want 1 (log: %s)", got, buf.String())
		}
		if got := promtest.ClientIPFallbackCount(httpx.ClientIPFallbackUnparsable); got != before+2 {
			t.Errorf("client_ip_fallback_total{unparsable} = %v, want %v", got, before+2)
		}
	})

	t.Run("header not configured has no warn and no count", func(t *testing.T) {
		var buf bytes.Buffer
		h := newTestAuthHandler(&fakeDBStore{}, &fakeRateLimiter{}, testTokens)
		h.logger = slog.New(slog.NewJSONHandler(&buf, nil))
		beforeMissing := promtest.ClientIPFallbackCount(httpx.ClientIPFallbackMissing)
		beforeUnparsable := promtest.ClientIPFallbackCount(httpx.ClientIPFallbackUnparsable)

		send(h, "", "X-Real-IP", "garbage")
		send(h, "", "", "")

		if got := warnCount(&buf); got != 0 {
			t.Errorf("warn count = %d, want 0", got)
		}
		if got := promtest.ClientIPFallbackCount(httpx.ClientIPFallbackMissing); got != beforeMissing {
			t.Errorf("missing count = %v, want %v", got, beforeMissing)
		}
		if got := promtest.ClientIPFallbackCount(httpx.ClientIPFallbackUnparsable); got != beforeUnparsable {
			t.Errorf("unparsable count = %v, want %v", got, beforeUnparsable)
		}
	})
}

// client 斷線：limiter 回 Canceled（request ctx 已取消）→ 499，不能被當成 limiter 壞掉的 503
func TestHandleLoginClientCanceledReturns499(t *testing.T) {
	limiter := &fakeRateLimiter{err: fmt.Errorf("rate limit check: %w", context.Canceled)}
	h := newTestAuthHandler(&fakeDBStore{}, limiter, testTokens)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	req := httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(`{"username":"jay","password":"kq7vz2mx"}`)).WithContext(ctx)
	rec := httptest.NewRecorder()

	serveWithClientIP(h.HandleLogin, rec, req)

	if rec.Code != httpx.StatusClientClosedRequest {
		t.Errorf("status = %d, want %d (body: %q)", rec.Code, httpx.StatusClientClosedRequest, rec.Body.String())
	}
}

// auth handler 要從 context 拿 client IP，直接呼叫 handler 的 test 用這兩個補上 middleware
func serveWithClientIP(handle http.HandlerFunc, w http.ResponseWriter, r *http.Request) {
	serveWithTrustedHeader("", handle, w, r)
}

// 同上，但指定要信任的 client IP header
func serveWithTrustedHeader(trustedHeaderKey string, handle http.HandlerFunc, w http.ResponseWriter, r *http.Request) {
	middleware.ClientIP(trustedHeaderKey)(handle).ServeHTTP(w, r)
}

// 沒掛 ClientIP middleware 是設定錯誤：回 500，不能拿空 IP 去問限流（所有人會共用一個 bucket）
func TestAuthHandlerWithoutClientIPMiddleware(t *testing.T) {
	cases := []struct {
		name   string
		path   string
		body   string
		handle func(h *AuthHandler) http.HandlerFunc
	}{
		{"login", "/login", `{"username":"jay","password":"kq7vz2mx"}`, func(h *AuthHandler) http.HandlerFunc { return h.HandleLogin }},
		{"register", "/register", `{"username":"jay","password":"kq7vz2mx"}`, func(h *AuthHandler) http.HandlerFunc { return h.HandleRegister }},
		{"refresh", "/refresh", `{"refresh_token":"x"}`, func(h *AuthHandler) http.HandlerFunc { return h.HandleRefresh }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			limiter := &fakeRateLimiter{}
			h := newTestAuthHandler(&fakeDBStore{}, limiter, testTokens)
			req := httptest.NewRequest(http.MethodPost, tc.path, strings.NewReader(tc.body))
			rec := httptest.NewRecorder()

			tc.handle(h)(rec, req)

			if rec.Code != http.StatusInternalServerError {
				t.Errorf("status = %d, want %d (body: %q)", rec.Code, http.StatusInternalServerError, rec.Body.String())
			}
			if got := decodeErrorBody(t, rec).Code; got != "internal_error" {
				t.Errorf("code = %q, want %q", got, "internal_error")
			}
			if len(limiter.allowKeys) != 0 {
				t.Errorf("Allow keys = %q, want none", limiter.allowKeys)
			}
		})
	}
}

// 只回固定結果的假 use case：只測 handler 怎麼翻譯，跟 requireCaptcha 的邏輯無關
type stubLoginUseCase struct {
	authUseCase // 沒覆寫的 method 不該被呼叫
	err         error
	gotToken    string
}

func (s *stubLoginUseCase) CheckLoginIP(ctx context.Context, ip string) error { return nil }

func (s *stubLoginUseCase) Login(ctx context.Context, ip, username, password, captchaToken string) (model.User, model.TokenPair, error) {
	s.gotToken = captchaToken
	return model.User{}, model.TokenPair{}, s.err
}

func TestHandleLoginCaptcha(t *testing.T) {
	const body = `{"username":"jay","password":"kq7vz2mx","captcha_token":"tok-123"}`
	cases := []struct {
		name     string
		err      error
		wantBody string
	}{
		{
			"captcha required", &model.CaptchaRequiredError{RetryWithoutCaptchaAfter: 30400 * time.Millisecond},
			`{"error":{"code":"captcha_required","message":"captcha required","captcha_site_key":"site-key"}}` + "\n",
		},
		// 一般的限流回應不能多出欄位
		{
			"rate limited body unchanged", &model.RateLimitedError{RetryAfter: 30400 * time.Millisecond},
			`{"error":{"code":"rate_limited","message":"too many requests"}}` + "\n",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			stub := &stubLoginUseCase{err: tc.err}
			h := NewAuthHandler(stub, "site-key")
			rec := httptest.NewRecorder()

			serveWithClientIP(h.HandleLogin, rec, httptest.NewRequest(http.MethodPost, "/login", strings.NewReader(body)))

			if rec.Code != http.StatusTooManyRequests {
				t.Errorf("status = %d, want 429", rec.Code)
			}
			if got := rec.Result().Header.Get("Retry-After"); got != "31" {
				t.Errorf("Retry-After = %q, want 31", got)
			}
			if got := rec.Body.String(); got != tc.wantBody {
				t.Errorf("body = %q, want %q", got, tc.wantBody)
			}
			if stub.gotToken != "tok-123" {
				t.Errorf("Login captchaToken = %q, want tok-123", stub.gotToken)
			}
		})
	}
}
