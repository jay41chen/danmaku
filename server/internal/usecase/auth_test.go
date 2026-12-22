package usecase

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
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
}

func (f *fakeAuthStore) CreateUser(ctx context.Context, username, passwordHash string) (int64, error) {
	return 0, nil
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

// 假 limiter：blockKey 收到就擋；Allow / Reset / Refund 的 key 會記下來
type fakeAuthLimiter struct {
	blockKey   string
	retryAfter time.Duration

	allowKeys                           []string
	resetKey, refundKey                 string
	resetCtxErr, refundCtxErr           error
	resetHasDeadline, refundHasDeadline bool
}

func (f *fakeAuthLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	f.allowKeys = append(f.allowKeys, key)
	if key == f.blockKey {
		return false, f.retryAfter, nil
	}
	return true, 0, nil
}

func (f *fakeAuthLimiter) Reset(ctx context.Context, key string) error {
	f.resetKey, f.resetCtxErr = key, ctx.Err()
	_, f.resetHasDeadline = ctx.Deadline()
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
		uc := NewAuthUseCase(&fakeAuthStore{getErr: model.ErrUserNotFound}, &fakeAuthLimiter{}, newTestAuthTokens(t))
		var gotHashes []string
		uc.checkPassword = func(hash, pw string) (bool, error) {
			gotHashes = append(gotHashes, hash)
			return false, nil
		}

		_, _, err := uc.Login(context.Background(), "1.2.3.4", "nobody", password)

		if !errors.Is(err, model.ErrInvalidCredentials) {
			t.Errorf("err = %v, want ErrInvalidCredentials", err)
		}
		if len(gotHashes) != 1 || gotHashes[0] != dummyHash {
			t.Errorf("checkPassword hashes = %q, want exactly [dummyHash]", gotHashes)
		}
	})

	t.Run("checkPassword is called once for wrong password with user's hash", func(t *testing.T) {
		uc := NewAuthUseCase(&fakeAuthStore{user: stored}, &fakeAuthLimiter{}, newTestAuthTokens(t))
		var gotHashes []string
		uc.checkPassword = func(hash, pw string) (bool, error) {
			gotHashes = append(gotHashes, hash)
			return false, nil
		}

		_, _, err := uc.Login(context.Background(), "1.2.3.4", "jay", "wrong-password")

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
	uc := NewAuthUseCase(store, limiter, newTestAuthTokens(t))

	if _, _, err := uc.Login(ctx, "1.2.3.4", "Jay", password); err != nil {
		t.Fatalf("Login error = %v", err)
	}

	if ctx.Err() == nil {
		t.Fatal("test setup: request ctx should have been canceled")
	}
	if limiter.resetKey != LoginUsernameRule.Key("jay") {
		t.Errorf("Reset key = %q, want %q", limiter.resetKey, LoginUsernameRule.Key("jay"))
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
	uc := NewAuthUseCase(&fakeAuthStore{}, limiter, newTestAuthTokens(t))
	var buf bytes.Buffer
	uc.logger = slog.New(slog.NewTextHandler(&buf, nil))

	_, _, err := uc.Login(context.Background(), "1.2.3.4", "Jay", "kq7vz2mx")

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
	uc := NewAuthUseCase(&fakeAuthStore{}, limiter, newTestAuthTokens(t))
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
	uc := NewAuthUseCase(&fakeAuthStore{rotateErr: &model.RefreshTokenRevokedError{UserID: 7}}, &fakeAuthLimiter{}, newTestAuthTokens(t))

	_, err := uc.Refresh(context.Background(), "some-token")

	var revoked *model.RefreshTokenRevokedError
	if !errors.As(err, &revoked) || revoked.UserID != 7 {
		t.Fatalf("err = %v, want it to wrap *model.RefreshTokenRevokedError{UserID: 7}", err)
	}
	if !strings.Contains(err.Error(), "rotate refresh token") {
		t.Errorf("err = %q, want it to name the failed step", err.Error())
	}
}

func TestIPRateLimitKey(t *testing.T) {
	tests := []struct {
		name string
		ip   string
		want string
	}{
		{"IPv4 unchanged", "1.1.1.1", "1.1.1.1"},
		{"IPv6 masked to /64", "2001:db8:aaaa:1::1", "2001:db8:aaaa:1::/64"},
		{"same /64 shares key", "2001:db8:aaaa:1::2", "2001:db8:aaaa:1::/64"},
		{"different /64 differs", "2001:db8:aaaa:2::1", "2001:db8:aaaa:2::/64"},
		{"uppercase and uncompressed", "2001:DB8:AAAA:1:0:0:0:1", "2001:db8:aaaa:1::/64"},
		{"IPv4-mapped IPv6", "::ffff:1.1.1.1", "1.1.1.1"},
		{"zone stripped", "fe80::1%en0", "fe80::/64"},
		{"unparsable unchanged", "not-an-ip", "not-an-ip"},
		{"empty unchanged", "", ""},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := ipRateLimitKey(tt.ip); got != tt.want {
				t.Errorf("ipRateLimitKey(%q) = %q, want %q", tt.ip, got, tt.want)
			}
		})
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
	uc := NewAuthUseCase(store, limiter, newTestAuthTokens(t))

	if err := uc.CheckLoginIP(context.Background(), ip); err != nil {
		t.Fatalf("CheckLoginIP error = %v", err)
	}
	if _, _, err := uc.Login(context.Background(), ip, "Jay", password); err != nil {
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
	uc := NewAuthUseCase(&fakeAuthStore{}, limiter, newTestAuthTokens(t))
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
