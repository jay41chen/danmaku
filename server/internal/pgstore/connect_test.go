package pgstore

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgconn"

	"github.com/jay41chen/danmaku/server/internal/testenv"
)

// CheckConnection 的 error 會被 main 印進 log：順便確認不帶密碼
func checkConnectionError(t *testing.T, rawURL string, timeout time.Duration) error {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), timeout)
	defer cancel()
	err := CheckConnection(ctx, rawURL)
	if err == nil {
		t.Fatal("CheckConnection error = nil, want error")
	}
	if strings.Contains(err.Error(), "s3kr1t") {
		t.Errorf("error leaks password: %v", err)
	}
	return err
}

func TestCheckConnectionRefusedIsTransient(t *testing.T) {
	err := checkConnectionError(t, "postgres://u:s3kr1t@127.0.0.1:1/db", 2*time.Second)
	if IsPermanentConnectError(err) {
		t.Errorf("refused connection classified as permanent: %v", err)
	}
}

func TestCheckConnectionInvalidURLIsPermanent(t *testing.T) {
	for _, raw := range []string{
		"postgres://u:s3kr1t@127.0.0.1:port/db",
		"postgres://u:s3kr1t@127.0.0.1:1/db?sslmode=bogus",
	} {
		if err := checkConnectionError(t, raw, 2*time.Second); !IsPermanentConnectError(err) {
			t.Errorf("invalid url classified as transient: %v", err)
		}
	}
}

// 連得上但對方不回話（跟封包被丟一樣）：要在 ctx 期限內放棄
func TestCheckConnectionSilentServerHonoursDeadline(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	t.Cleanup(func() { ln.Close() })

	start := time.Now()
	err = checkConnectionError(t, "postgres://u:s3kr1t@"+ln.Addr().String()+"/db?sslmode=disable", 200*time.Millisecond)
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Errorf("elapsed = %v, want about 200ms", elapsed)
	}
	if IsPermanentConnectError(err) {
		t.Errorf("timeout classified as permanent: %v", err)
	}
}

func TestIsPermanentConnectErrorServerReplies(t *testing.T) {
	cases := []struct {
		code string
		want bool
	}{
		{"28P01", true},  // 密碼錯
		{"3D000", true},  // database 不存在
		{"57P03", false}, // 啟動中
		{"28000", true},  // 不允許這個帳號連線（class 28）
		{"42501", true},  // 沒有權限
		{"53300", false}, // 連線數滿了
	}
	for _, tc := range cases {
		err := fmt.Errorf("connect: %w", &pgconn.PgError{Code: tc.code})
		if got := IsPermanentConnectError(err); got != tc.want {
			t.Errorf("SQLSTATE %s permanent = %v, want %v", tc.code, got, tc.want)
		}
	}
}

// 真的 Postgres：可以連上；database 不存在是永久錯誤
func TestCheckConnectionAgainstPostgres(t *testing.T) {
	raw := testenv.Require(t, "TEST_DATABASE_URL")
	if err := CheckConnection(t.Context(), raw); err != nil {
		t.Fatalf("CheckConnection: %v", err)
	}

	u, err := url.Parse(raw)
	if err != nil || u.Scheme == "" {
		t.Skip("TEST_DATABASE_URL is not a url") // 不印 err：裡面可能有密碼
	}
	u.Path = "/danmaku_no_such_database"
	err = CheckConnection(t.Context(), u.String())
	var pgErr *pgconn.PgError
	if !errors.As(err, &pgErr) || !IsPermanentConnectError(err) {
		t.Errorf("unknown database: want a permanent server error, got %v", err)
	}
}
