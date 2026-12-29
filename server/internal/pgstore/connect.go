package pgstore

import (
	"context"
	"errors"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
)

// 固定訊息：pgx 解析失敗的錯誤會帶出整串 URL（遮密碼只是 best-effort，見 RunMigration）
var errInvalidURL = errors.New("invalid database url or connection settings")

// Postgres 有回應時，只有這些 SQLSTATE 是重試也不會好的
const (
	sqlStateClassAuth             = "28" // class 28：帳號、密碼不對
	sqlStateUnknownDatabase       = "3D000"
	sqlStateInsufficientPrivilege = "42501"
)

// 開一條連線確認 Postgres 收得下，馬上關掉；啟動時在 migration 之前用來等 DB
func CheckConnection(ctx context.Context, urlString string) error {
	// 跟 RunMigration、NewDBStore 用同一個 parser，同一串 URL 的解讀才一致
	cfg, err := pgxpool.ParseConfig(urlString)
	if err != nil {
		return errInvalidURL
	}
	conn, err := pgx.ConnectConfig(ctx, cfg.ConnConfig)
	if err != nil {
		return err
	}
	return conn.Close(ctx)
}

// CheckConnection 的 error 是不是重試也不會好：URL 寫錯，或 Postgres 回應帳號密碼錯、database 不存在、沒有權限
// 其他回應（啟動中、連線數滿了…）和網路層的錯誤等一下就可能好
func IsPermanentConnectError(err error) bool {
	if errors.Is(err, errInvalidURL) {
		return true
	}
	var pgErr *pgconn.PgError
	if !errors.As(err, &pgErr) {
		return false
	}
	return strings.HasPrefix(pgErr.Code, sqlStateClassAuth) ||
		pgErr.Code == sqlStateUnknownDatabase ||
		pgErr.Code == sqlStateInsufficientPrivilege
}
