package usecase

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha1"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/auth"
	"github.com/jay41chen/danmaku/server/internal/model"
)

// 認證 use case 的假 store
type fakeAuthStore struct {
	user      model.User
	getErr    error
	rotateErr error // RotateRefreshToken 回傳的錯
	// 設了的話，CreateRefreshToken 會呼叫它（測試用：模擬 token 簽完後 client 斷線）
	onCreateRefreshToken func()
	createdUsernames     []string // CreateUser 收到的 username
}

func (f *fakeAuthStore) CreateUser(ctx context.Context, username, passwordHash string) (int64, error) {
	f.createdUsernames = append(f.createdUsernames, username)
	return 7, nil
}

func (f *fakeAuthStore) GetUser(ctx context.Context, username string) (model.User, error) {
	return f.user, f.getErr
}

func (f *fakeAuthStore) CreateRefreshToken(ctx context.Context, userID int64, tokenHash string, ttl time.Duration) error {
	if f.onCreateRefreshToken != nil {
		f.onCreateRefreshToken()
	}
	return nil
}

func (f *fakeAuthStore) GetUserByID(ctx context.Context, id int64) (model.User, error) {
	return f.user, f.getErr
}

func (f *fakeAuthStore) RotateRefreshToken(ctx context.Context, oldHash, newHash string, ttl, grace time.Duration) (int64, error) {
	return 7, f.rotateErr
}

func (f *fakeAuthStore) RevokeRefreshToken(ctx context.Context, tokenHash string) error {
	return nil
}

// 假的外洩查詢：unit test 不打真的 HIBP
type fakeLeakedPasswordChecker struct {
	leaked bool
	err    error
	// 設了的話，IsLeaked 會呼叫它（測試用：模擬查詢途中 client 斷線）
	onCall    func()
	passwords []string // 收到的 password
}

func (f *fakeLeakedPasswordChecker) IsLeaked(ctx context.Context, password string) (bool, error) {
	f.passwords = append(f.passwords, password)
	if f.onCall != nil {
		f.onCall()
	}
	return f.leaked, f.err
}

// 假 limiter：blockKey / blocks 裡的 key 收到就擋，errs 裡的 key 回 error；Allow / Reset / Refund 的 key 會記下來
type fakeAuthLimiter struct {
	blockKey   string
	retryAfter time.Duration
	blocks     map[string]time.Duration // key → 該 key 被擋時的等待時間
	errs       map[string]error         // key → Allow 回這個 error

	allowKeys                           []string
	resetKeys                           []string
	refundKey                           string
	resetCtxErr, refundCtxErr           error
	resetHasDeadline, refundHasDeadline bool
}

func (f *fakeAuthLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	f.allowKeys = append(f.allowKeys, key)
	if err := f.errs[key]; err != nil {
		return false, 0, err
	}
	if key == f.blockKey {
		return false, f.retryAfter, nil
	}
	if d, ok := f.blocks[key]; ok {
		return false, d, nil
	}
	return true, 0, nil
}

func (f *fakeAuthLimiter) Reset(ctx context.Context, keys []string) error {
	// 多次 Reset 時：任何一次 ctx 已取消、或沒有期限，都要留下紀錄
	_, hasDeadline := ctx.Deadline()
	f.resetHasDeadline = hasDeadline && (len(f.resetKeys) == 0 || f.resetHasDeadline)
	f.resetCtxErr = cmp.Or(f.resetCtxErr, ctx.Err())
	f.resetKeys = append(f.resetKeys, keys...)
	return nil
}

func (f *fakeAuthLimiter) Refund(ctx context.Context, key string) error {
	f.refundKey, f.refundCtxErr = key, ctx.Err()
	_, f.refundHasDeadline = ctx.Deadline()
	return nil
}

func newTestAuthTokens(t *testing.T) *auth.TokenIssuer {
	t.Helper()
	issuer, err := auth.NewTokenIssuer(strings.Repeat("k", 32), time.Hour)
	if err != nil {
		t.Fatal(err)
	}
	return issuer
}

func TestAuthLoginChecksPasswordForTiming(t *testing.T) {
	const password = "kq7vz2mx"
	hash, err := auth.HashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	stored := model.User{ID: 7, Username: "Jay", PasswordHash: hash}

	// 未知帳號也必須真的跑一次 bcrypt（用 dummyHash），否則回應時間會洩漏帳號存不存在
	// 用 spy 取代 checkPassword 確認呼叫次數與收到的 hash；回應則照舊
	t.Run("checkPassword is called once for unknown user with dummyHash", func(t *testing.T) {
		uc := NewAuthUseCase(&fakeAuthStore{getErr: model.ErrUserNotFound}, &fakeAuthLimiter{}, newTestAuthTokens(t), nil, nil)
		var gotHashes []string
		uc.checkPassword = func(hash, pw string) (bool, error) {
			gotHashes = append(gotHashes, hash)
			return false, nil
		}

		_, _, err := uc.Login(context.Background(), "1.2.3.4", "nobody", password, "")

		if !errors.Is(err, model.ErrInvalidCredentials) {
			t.Errorf("err = %v, want ErrInvalidCredentials", err)
		}
		if len(gotHashes) != 1 || gotHashes[0] != dummyHash {
			t.Errorf("checkPassword hashes = %q, want exactly [dummyHash]", gotHashes)
		}
	})

	t.Run("checkPassword is called once for wrong password with user's hash", func(t *testing.T) {
		uc := NewAuthUseCase(&fakeAuthStore{user: stored}, &fakeAuthLimiter{}, newTestAuthTokens(t), nil, nil)
		var gotHashes []string
		uc.checkPassword = func(hash, pw string) (bool, error) {
			gotHashes = append(gotHashes, hash)
			return false, nil
		}

		_, _, err := uc.Login(context.Background(), "1.2.3.4", "jay", "wrong-password", "")

		if !errors.Is(err, model.ErrInvalidCredentials) {
			t.Errorf("err = %v, want ErrInvalidCredentials", err)
		}
		if len(gotHashes) != 1 || gotHashes[0] != stored.PasswordHash {
			t.Errorf("checkPassword hashes = %q, want exactly [user's PasswordHash]", gotHashes)
		}
	})
}

// 登入成功後 client 在收到回應前斷線（ctx 被取消）：Reset / Refund 仍要執行（密碼是對的），
// 收到的 ctx 不能是已取消的，但要有期限（ratelimit 的 200ms 預算）
func TestAuthLoginSuccessResetsAndRefundsEvenIfRequestCanceled(t *testing.T) {
	const password = "kq7vz2mx"
	hash, err := auth.HashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	store := &fakeAuthStore{user: model.User{ID: 7, Username: "Jay", PasswordHash: hash}, onCreateRefreshToken: cancel}
	limiter := &fakeAuthLimiter{}
	uc := NewAuthUseCase(store, limiter, newTestAuthTokens(t), nil, nil)

	if _, _, err := uc.Login(ctx, "1.2.3.4", "Jay", password, ""); err != nil {
		t.Fatalf("Login error = %v", err)
	}

	if ctx.Err() == nil {
		t.Fatal("test setup: request ctx should have been canceled")
	}
	if !slices.Contains(limiter.resetKeys, LoginUsernameRule.Key("jay")) {
		t.Errorf("Reset keys = %q, want it to contain %q", limiter.resetKeys, LoginUsernameRule.Key("jay"))
	}
	if limiter.refundKey != LoginIPRule.Key("1.2.3.4") {
		t.Errorf("Refund key = %q, want %q", limiter.refundKey, LoginIPRule.Key("1.2.3.4"))
	}
	if limiter.resetCtxErr != nil || limiter.refundCtxErr != nil {
		t.Errorf("ctx canceled at call time: reset=%v refund=%v", limiter.resetCtxErr, limiter.refundCtxErr)
	}
	if !limiter.resetHasDeadline || !limiter.refundHasDeadline {
		t.Errorf("missing deadline: reset=%v refund=%v", limiter.resetHasDeadline, limiter.refundHasDeadline)
	}
}

// 守住帳號限流被擋時 log 要帶 client_ip，才查得到攻擊來源 IP；也要回 RetryAfter 給 handler 翻成 429
func TestAuthLoginUsernameBlockedLogsClientIP(t *testing.T) {
	limiter := &fakeAuthLimiter{blockKey: LoginUsernameRule.Key("jay"), retryAfter: 30 * time.Second}
	uc := NewAuthUseCase(&fakeAuthStore{}, limiter, newTestAuthTokens(t), nil, nil)
	var buf bytes.Buffer
	uc.logger = slog.New(slog.NewTextHandler(&buf, nil))

	_, _, err := uc.Login(context.Background(), "1.2.3.4", "Jay", "kq7vz2mx", "")

	var limited *model.RateLimitedError
	if !errors.As(err, &limited) {
		t.Fatalf("err = %v, want *model.RateLimitedError", err)
	}
	if limited.RetryAfter != 30*time.Second {
		t.Errorf("RetryAfter = %v, want 30s", limited.RetryAfter)
	}
	if !strings.Contains(buf.String(), "client_ip=1.2.3.4") {
		t.Errorf("log %q does not contain client_ip=1.2.3.4", buf.String())
	}
}

// 守住 refresh 被 IP 限流擋住時 log 要帶 client_ip；也要回 RetryAfter 給 handler 翻成 429
func TestAuthCheckRefreshIPBlockedLogsClientIP(t *testing.T) {
	limiter := &fakeAuthLimiter{blockKey: RefreshIPRule.Key("1.2.3.4"), retryAfter: 30 * time.Second}
	uc := NewAuthUseCase(&fakeAuthStore{}, limiter, newTestAuthTokens(t), nil, nil)
	var buf bytes.Buffer
	uc.logger = slog.New(slog.NewTextHandler(&buf, nil))

	err := uc.CheckRefreshIP(context.Background(), "1.2.3.4")

	var limited *model.RateLimitedError
	if !errors.As(err, &limited) {
		t.Fatalf("err = %v, want *model.RateLimitedError", err)
	}
	if limited.RetryAfter != 30*time.Second {
		t.Errorf("RetryAfter = %v, want 30s", limited.RetryAfter)
	}
	if !strings.Contains(buf.String(), "client_ip=1.2.3.4") {
		t.Errorf("log %q does not contain client_ip=1.2.3.4", buf.String())
	}
}

// Refresh 把 rotate 的錯帶步驟名稱包起來，但 handler 靠 errors.As 決定 401 和 log，包了之後仍要認得出來
func TestAuthRefreshWrapsButPreservesRotateError(t *testing.T) {
	uc := NewAuthUseCase(&fakeAuthStore{rotateErr: &model.RefreshTokenRevokedError{UserID: 7}}, &fakeAuthLimiter{}, newTestAuthTokens(t), nil, nil)

	_, err := uc.Refresh(context.Background(), "some-token")

	var revoked *model.RefreshTokenRevokedError
	if !errors.As(err, &revoked) || revoked.UserID != 7 {
		t.Fatalf("err = %v, want it to wrap *model.RefreshTokenRevokedError{UserID: 7}", err)
	}
	if !strings.Contains(err.Error(), "rotate refresh token") {
		t.Errorf("err = %q, want it to name the failed step", err.Error())
	}
}

// IPv6 的扣額度和退額度要用同一個 /64 key，否則成功登入退不回來
func TestAuthLoginIPv6ChargesAndRefundsSamePrefixKey(t *testing.T) {
	const password = "kq7vz2mx"
	const ip = "2001:db8:aaaa:1::1"
	const wantKey = "rl:login:ip:2001:db8:aaaa:1::/64"
	hash, err := auth.HashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	store := &fakeAuthStore{user: model.User{ID: 7, Username: "Jay", PasswordHash: hash}}
	limiter := &fakeAuthLimiter{}
	uc := NewAuthUseCase(store, limiter, newTestAuthTokens(t), nil, nil)

	if err := uc.CheckLoginIP(context.Background(), ip); err != nil {
		t.Fatalf("CheckLoginIP error = %v", err)
	}
	if _, _, err := uc.Login(context.Background(), ip, "Jay", password, ""); err != nil {
		t.Fatalf("Login error = %v", err)
	}

	if len(limiter.allowKeys) == 0 || limiter.allowKeys[0] != wantKey {
		t.Errorf("Allow keys = %q, want first to be %q", limiter.allowKeys, wantKey)
	}
	if limiter.refundKey != wantKey {
		t.Errorf("Refund key = %q, want %q", limiter.refundKey, wantKey)
	}
}

// 限流按 /64 數，但 log 的 client_ip 要留完整位址
func TestAuthCheckIPv6BlockedLogsFullClientIP(t *testing.T) {
	limiter := &fakeAuthLimiter{blockKey: "rl:refresh:ip:2001:db8:aaaa:1::/64", retryAfter: 30 * time.Second}
	uc := NewAuthUseCase(&fakeAuthStore{}, limiter, newTestAuthTokens(t), nil, nil)
	var buf bytes.Buffer
	uc.logger = slog.New(slog.NewTextHandler(&buf, nil))

	err := uc.CheckRefreshIP(context.Background(), "2001:db8:aaaa:1::1")

	var limited *model.RateLimitedError
	if !errors.As(err, &limited) {
		t.Fatalf("err = %v, want *model.RateLimitedError", err)
	}
	if !strings.Contains(buf.String(), "client_ip=2001:db8:aaaa:1::1") {
		t.Errorf("log %q does not contain the full client_ip", buf.String())
	}
}

// 本地清單擋不到的密碼，大小寫混合：用來確認查詢收到的是原樣
const registerPassword = "Kq7vZ2mx-Pw"

// 組一個只測 Register 用的 use case，log 寫進回傳的 buffer
func newRegisterUseCase(t *testing.T, leakChecker *fakeLeakedPasswordChecker) (*AuthUseCase, *fakeAuthStore, *bytes.Buffer) {
	t.Helper()
	store := &fakeAuthStore{}
	uc := NewAuthUseCase(store, &fakeAuthLimiter{}, newTestAuthTokens(t), leakChecker, nil)
	buf := &bytes.Buffer{}
	uc.logger = slog.New(slog.NewTextHandler(buf, nil))
	return uc, store, buf
}

func TestAuthRegisterLeakedPasswordIsRejected(t *testing.T) {
	uc, store, _ := newRegisterUseCase(t, &fakeLeakedPasswordChecker{leaked: true})

	_, err := uc.Register(context.Background(), "jay", registerPassword)

	var coded *model.CodedError
	if !errors.As(err, &coded) || coded.Code != "password_too_common" {
		t.Errorf("err = %v, want password_too_common", err)
	}
	if len(store.createdUsernames) != 0 {
		t.Errorf("CreateUser calls = %q, want none", store.createdUsernames)
	}
}

func TestAuthRegisterNotLeakedCreatesUser(t *testing.T) {
	leakChecker := &fakeLeakedPasswordChecker{}
	uc, store, buf := newRegisterUseCase(t, leakChecker)

	id, err := uc.Register(context.Background(), "jay", registerPassword)

	if err != nil || id != 7 {
		t.Fatalf("Register = %d, %v, want 7, nil", id, err)
	}
	if len(store.createdUsernames) != 1 {
		t.Errorf("CreateUser calls = %q, want one", store.createdUsernames)
	}
	if len(leakChecker.passwords) != 1 || leakChecker.passwords[0] != registerPassword {
		t.Errorf("IsLeaked passwords = %q, want [%q]", leakChecker.passwords, registerPassword)
	}
	if strings.Contains(buf.String(), "level=WARN") {
		t.Errorf("unexpected WARN: %s", buf.String())
	}
}

// 查詢沒完成、但使用者還在等：放行，記一筆 WARN
func TestAuthRegisterLookupFailureCreatesUserAndWarns(t *testing.T) {
	cases := []struct {
		name string
		err  error
	}{
		{"hibp unavailable", errors.New("call hibp: status 503")},
		// hibp client 自己的期限到了：error 是 DeadlineExceeded，但呼叫端的 ctx 還活著
		{"lookup timeout", fmt.Errorf("call hibp: %w", context.DeadlineExceeded)},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			uc, store, buf := newRegisterUseCase(t, &fakeLeakedPasswordChecker{err: tc.err})

			id, err := uc.Register(context.Background(), "jay", registerPassword)

			if err != nil || id != 7 {
				t.Errorf("Register = %d, %v, want 7, nil", id, err)
			}
			if len(store.createdUsernames) != 1 {
				t.Errorf("CreateUser calls = %q, want one", store.createdUsernames)
			}
			logged := buf.String()
			if got := strings.Count(logged, "level=WARN"); got != 1 {
				t.Errorf("WARN count = %d, want 1 (log: %s)", got, logged)
			}
			if !strings.Contains(logged, tc.err.Error()) {
				t.Errorf("log does not contain the lookup error %q: %s", tc.err, logged)
			}
			// log 的時間戳最多連續 4 個數字，不會碰巧湊出 5 碼 prefix
			sum := fmt.Sprintf("%x", sha1.Sum([]byte(registerPassword)))
			lower := strings.ToLower(logged)
			if strings.Contains(lower, strings.ToLower(registerPassword)) || strings.Contains(lower, sum) || strings.Contains(lower, sum[:5]) || strings.Contains(lower, sum[5:]) {
				t.Errorf("log contains the password or its hash: %s", logged)
			}
		})
	}
}

// client 在查詢途中斷線：不建帳號、不記 WARN，error 認得出 context.Canceled（handler 走 499）
func TestAuthRegisterCallerCanceledStops(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	uc, store, buf := newRegisterUseCase(t, &fakeLeakedPasswordChecker{err: fmt.Errorf("call hibp: %w", context.Canceled), onCall: cancel})

	_, err := uc.Register(ctx, "jay", registerPassword)

	if !errors.Is(err, context.Canceled) {
		t.Errorf("err = %v, want context.Canceled", err)
	}
	if len(store.createdUsernames) != 0 {
		t.Errorf("CreateUser calls = %q, want none", store.createdUsernames)
	}
	if strings.Contains(buf.String(), "level=WARN") {
		t.Errorf("unexpected WARN: %s", buf.String())
	}
}

// 本地檢查就擋掉的輸入，不該送去查
func TestAuthRegisterLocalValidationSkipsLookup(t *testing.T) {
	cases := []struct {
		name, username, password string
	}{
		{"invalid username", "a", registerPassword},
		{"too short password", "jay", "jayjay"},
		{"common password", "jay", "12345678"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			leakChecker := &fakeLeakedPasswordChecker{}
			uc, _, _ := newRegisterUseCase(t, leakChecker)

			if _, err := uc.Register(context.Background(), tc.username, tc.password); err == nil {
				t.Error("err = nil, want validation error")
			}
			if len(leakChecker.passwords) != 0 {
				t.Errorf("IsLeaked calls = %d, want 0", len(leakChecker.passwords))
			}
		})
	}
}

// 假的 captcha 驗證：unit test 不打真的 Turnstile
type fakeCaptchaVerifier struct {
	ok  bool
	err error
	// 設了的話，Verify 會呼叫它（測試用：模擬驗證途中 client 斷線）
	onCall func()
	tokens []string // 收到的 token
}

func (f *fakeCaptchaVerifier) Verify(ctx context.Context, token string) (bool, error) {
	f.tokens = append(f.tokens, token)
	if f.onCall != nil {
		f.onCall()
	}
	return f.ok, f.err
}

const (
	captchaPassword = "kq7vz2mx"
	captchaToken    = "captcha-token-Zq81"
	// 帳號額度和券的剩餘時間刻意不同：回傳的一律要是帳號的
	usernameRetryAfter = 30 * time.Second
	ticketRetryAfter   = 10 * time.Minute
)

// 帳號額度已用完的 limiter
func usedUpLimiter() *fakeAuthLimiter {
	return &fakeAuthLimiter{blocks: map[string]time.Duration{LoginUsernameRule.Key("jay"): usernameRetryAfter}}
}

// 組一個測 captcha 用的 use case（帳號 Jay），log 寫進回傳的 buffer
// verifier 傳 nil = 功能沒開
func newCaptchaUseCase(t *testing.T, limiter *fakeAuthLimiter, verifier *fakeCaptchaVerifier) (*AuthUseCase, *bytes.Buffer) {
	t.Helper()
	hash, err := auth.HashPassword(captchaPassword)
	if err != nil {
		t.Fatal(err)
	}
	store := &fakeAuthStore{user: model.User{ID: 7, Username: "Jay", PasswordHash: hash}}
	// nil 的 *fakeCaptchaVerifier 塞進 interface 不會是 nil，要分開傳
	var captcha captchaVerifier
	if verifier != nil {
		captcha = verifier
	}
	uc := NewAuthUseCase(store, limiter, newTestAuthTokens(t), nil, captcha)
	buf := &bytes.Buffer{}
	uc.logger = slog.New(slog.NewTextHandler(buf, nil))
	return uc, buf
}

// 算 WARN 筆數，不含限流器自己的 "rate limited"
func captchaWarnCount(logged string) int {
	return strings.Count(logged, "level=WARN") - strings.Count(logged, `level=WARN msg="rate limited"`)
}

// 把 Login 的結果歸成一個字串，方便比對
func loginOutcome(err error) string {
	var captchaRequired *model.CaptchaRequiredError
	var limited *model.RateLimitedError
	switch {
	case err == nil:
		return "ok"
	case errors.As(err, &captchaRequired):
		return "captcha_required " + captchaRequired.RetryWithoutCaptchaAfter.String()
	case errors.As(err, &limited):
		return "rate_limited " + limited.RetryAfter.String()
	case errors.Is(err, model.ErrRateLimiterUnavailable):
		return "limiter_unavailable"
	case errors.Is(err, model.ErrInvalidCredentials):
		return "invalid_credentials"
	case errors.Is(err, context.Canceled):
		return "canceled"
	default:
		return "error: " + err.Error()
	}
}

// 帳號額度用完時的每一種情況
func TestAuthLoginUsernameQuotaUsedUp(t *testing.T) {
	var (
		wantRateLimited     = "rate_limited " + usernameRetryAfter.String()
		wantCaptchaRequired = "captcha_required " + usernameRetryAfter.String()
		usernameKey         = LoginUsernameRule.Key("jay")
		ticketKey           = LoginCaptchaRule.Key("jay")
		onlyUsername        = []string{usernameKey}
		usernameAndTicket   = []string{usernameKey, ticketKey}
	)

	cases := []struct {
		name         string
		verifier     *fakeCaptchaVerifier // nil = 功能沒開
		token        string
		cancelOnCall bool  // 驗證途中 client 斷線
		ticketUsedUp bool  // 券用完
		ticketErr    error // 券的 limiter 出錯
		want         string
		wantAllow    []string
		wantWarns    int
	}{
		{name: "feature off", token: captchaToken, want: wantRateLimited, wantAllow: onlyUsername},
		{name: "no token", verifier: &fakeCaptchaVerifier{}, want: wantCaptchaRequired, wantAllow: onlyUsername},
		{name: "rejected token", verifier: &fakeCaptchaVerifier{ok: false}, token: captchaToken, want: wantCaptchaRequired, wantAllow: onlyUsername},
		{name: "turnstile error", verifier: &fakeCaptchaVerifier{err: errors.New("call turnstile: status 503")}, token: captchaToken, want: wantRateLimited, wantAllow: onlyUsername, wantWarns: 1},
		// turnstile client 自己的期限到了：呼叫端的 ctx 還活著
		{name: "turnstile timeout", verifier: &fakeCaptchaVerifier{err: fmt.Errorf("call turnstile: %w", context.DeadlineExceeded)}, token: captchaToken, want: wantRateLimited, wantAllow: onlyUsername, wantWarns: 1},
		{name: "client canceled", verifier: &fakeCaptchaVerifier{err: fmt.Errorf("call turnstile: %w", context.Canceled)}, token: captchaToken, cancelOnCall: true, want: "canceled", wantAllow: onlyUsername},
		{name: "ticket used up", verifier: &fakeCaptchaVerifier{ok: true}, token: captchaToken, ticketUsedUp: true, want: wantRateLimited, wantAllow: usernameAndTicket},
		{name: "ticket limiter down", verifier: &fakeCaptchaVerifier{ok: true}, token: captchaToken, ticketErr: errors.New("redis down"), want: "limiter_unavailable", wantAllow: usernameAndTicket},
		{name: "ticket available", verifier: &fakeCaptchaVerifier{ok: true}, token: captchaToken, want: "ok", wantAllow: usernameAndTicket},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			limiter := usedUpLimiter()
			if tc.ticketUsedUp {
				limiter.blocks[ticketKey] = ticketRetryAfter
			}
			limiter.errs = map[string]error{ticketKey: tc.ticketErr}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			if tc.cancelOnCall {
				tc.verifier.onCall = cancel
			}
			uc, buf := newCaptchaUseCase(t, limiter, tc.verifier)

			_, _, err := uc.Login(ctx, "1.2.3.4", "Jay", captchaPassword, tc.token)

			if got := loginOutcome(err); got != tc.want {
				t.Errorf("Login outcome = %q, want %q", got, tc.want)
			}
			if !slices.Equal(limiter.allowKeys, tc.wantAllow) {
				t.Errorf("Allow keys = %q, want %q", limiter.allowKeys, tc.wantAllow)
			}
			if got := captchaWarnCount(buf.String()); got != tc.wantWarns {
				t.Errorf("WARN count = %d, want %d (log: %s)", got, tc.wantWarns, buf)
			}
		})
	}
}

func TestAuthLoginIgnoresTokenWhileQuotaRemains(t *testing.T) {
	limiter := &fakeAuthLimiter{}
	verifier := &fakeCaptchaVerifier{ok: false, err: errors.New("must not be called")}
	uc, _ := newCaptchaUseCase(t, limiter, verifier)

	_, _, err := uc.Login(context.Background(), "1.2.3.4", "Jay", captchaPassword, captchaToken)

	if err != nil {
		t.Errorf("Login error = %v, want nil", err)
	}
	if len(verifier.tokens) != 0 {
		t.Errorf("Verify calls = %q, want none", verifier.tokens)
	}
	if want := []string{LoginUsernameRule.Key("jay")}; !slices.Equal(limiter.allowKeys, want) {
		t.Errorf("Allow keys = %q, want %q", limiter.allowKeys, want)
	}
}

// token 原樣驗一次；券的 key 用小寫帳號
func TestAuthLoginVerifiesTokenOnceAndUsesLowercasedTicketKey(t *testing.T) {
	const token = "Mixed-Case.Token_123"
	limiter := usedUpLimiter()
	verifier := &fakeCaptchaVerifier{ok: true}
	uc, _ := newCaptchaUseCase(t, limiter, verifier)

	_, _, err := uc.Login(context.Background(), "1.2.3.4", "JAY", captchaPassword, token)

	if err != nil {
		t.Fatalf("Login error = %v, want nil", err)
	}
	if want := []string{token}; !slices.Equal(verifier.tokens, want) {
		t.Errorf("Verify tokens = %q, want %q", verifier.tokens, want)
	}
	if !slices.Contains(limiter.allowKeys, "rl:login:captcha:jay") {
		t.Errorf("Allow keys = %q, want it to contain rl:login:captcha:jay", limiter.allowKeys)
	}
}

func TestAuthLoginSuccessResetsUsernameAndTicket(t *testing.T) {
	limiter := usedUpLimiter()
	uc, _ := newCaptchaUseCase(t, limiter, &fakeCaptchaVerifier{ok: true})

	_, _, err := uc.Login(context.Background(), "1.2.3.4", "Jay", captchaPassword, captchaToken)

	if err != nil {
		t.Fatalf("Login error = %v, want nil", err)
	}
	for _, key := range []string{LoginUsernameRule.Key("jay"), LoginCaptchaRule.Key("jay")} {
		if !slices.Contains(limiter.resetKeys, key) {
			t.Errorf("Reset keys = %q, want it to contain %q", limiter.resetKeys, key)
		}
	}
}

func TestAuthLoginWrongPasswordWithValidToken(t *testing.T) {
	limiter := usedUpLimiter()
	uc, _ := newCaptchaUseCase(t, limiter, &fakeCaptchaVerifier{ok: true})

	_, _, err := uc.Login(context.Background(), "1.2.3.4", "Jay", "wrong-password", captchaToken)

	if !errors.Is(err, model.ErrInvalidCredentials) {
		t.Errorf("err = %v, want ErrInvalidCredentials", err)
	}
	if len(limiter.resetKeys) != 0 {
		t.Errorf("Reset keys = %q, want none", limiter.resetKeys)
	}
}

// 帳號不存在和存在（密碼錯）的結果要一樣，不能拿來列舉帳號
func TestAuthLoginCaptchaDoesNotRevealUnknownUsername(t *testing.T) {
	cases := []struct {
		name     string
		verifyOK bool
		token    string
		want     string
	}{
		{"no token", false, "", "captcha_required " + usernameRetryAfter.String()},
		{"rejected token", false, captchaToken, "captcha_required " + usernameRetryAfter.String()},
		{"valid token", true, captchaToken, "invalid_credentials"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			for _, getErr := range []error{nil, model.ErrUserNotFound} {
				uc, _ := newCaptchaUseCase(t, usedUpLimiter(), &fakeCaptchaVerifier{ok: tc.verifyOK})
				uc.store.(*fakeAuthStore).getErr = getErr

				_, _, err := uc.Login(context.Background(), "1.2.3.4", "jay", "wrong-password", tc.token)

				if got := loginOutcome(err); got != tc.want {
					t.Errorf("GetUser error %v: outcome = %q, want %q", getErr, got, tc.want)
				}
			}
		})
	}
}

func TestAuthLoginCaptchaWarnHasNoTokenOrPassword(t *testing.T) {
	uc, buf := newCaptchaUseCase(t, usedUpLimiter(), &fakeCaptchaVerifier{err: errors.New("call turnstile: status 503")})

	_, _, _ = uc.Login(context.Background(), "1.2.3.4", "Jay", captchaPassword, captchaToken)

	logged := buf.String()
	if got := captchaWarnCount(logged); got != 1 {
		t.Fatalf("WARN count = %d, want 1 (log: %s)", got, logged)
	}
	if !strings.Contains(logged, "status 503") {
		t.Errorf("log does not contain the turnstile error: %s", logged)
	}
	if strings.Contains(logged, captchaToken) || strings.Contains(logged, captchaPassword) {
		t.Errorf("log contains the token or password: %s", logged)
	}
}
