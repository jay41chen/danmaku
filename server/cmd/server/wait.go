package main

import (
	"context"
	"fmt"
	"log/slog"
	"time"

	"github.com/jay41chen/danmaku/server/internal/redisstore"
)

// 啟動時等依賴（Postgres、Redis）的節奏；欄位化是為了讓 test 用短時間
type waitPolicy struct {
	interval       time.Duration // 失敗後等多久再試
	limit          time.Duration // 總共最多等多久
	attemptTimeout time.Duration // 單次嘗試的上限：封包被丟時不能一次就卡很久
}

// 依賴通常幾秒內就起得來（container 同時啟動、資料庫重啟中），30 秒還不行多半要人處理
var startupWait = waitPolicy{interval: time.Second, limit: 30 * time.Second, attemptTimeout: 5 * time.Second}

// 一直試 attempt 直到成功、遇到重試也不會好的錯誤、或超過總上限；回傳最後一次的錯誤
// attempt 拿到的 ctx 帶單次期限（不超過總上限）
func waitForDependency(name string, policy waitPolicy, attempt func(context.Context) error, isPermanent func(error) bool) error {
	ctx, cancel := context.WithTimeout(context.Background(), policy.limit)
	defer cancel()
	for n := 1; ; n++ {
		attemptCtx, cancelAttempt := context.WithTimeout(ctx, policy.attemptTimeout)
		err := attempt(attemptCtx)
		cancelAttempt()
		if err == nil {
			return nil
		}
		slog.Warn("dependency not ready", "dependency", name, "attempt", n, "error", err)
		if isPermanent(err) {
			return err
		}
		select {
		case <-ctx.Done():
		case <-time.After(policy.interval):
		}
		// 兩個 case 可能同時就緒，所以另外檢查
		if ctx.Err() != nil {
			return fmt.Errorf("%s not ready after %v: %w", name, policy.limit, err)
		}
	}
}

// 等到 Redis 回得了 PING 才回傳 store；ctx 是 store 背景 goroutine 的生命週期
func connectRedis(ctx context.Context, redisURL string, policy waitPolicy) (*redisstore.RedisStore, error) {
	var store *redisstore.RedisStore
	err := waitForDependency("redis", policy, func(attemptCtx context.Context) (err error) {
		store, err = redisstore.NewRedisStore(ctx, redisURL, redisstore.WithPingContext(attemptCtx))
		return err
	}, redisstore.IsPermanentConnectError)
	return store, err
}
