package redisstore

import (
	"context"
	"errors"
	"net"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/redis/go-redis/v9"

	prom "github.com/jay41chen/danmaku/server/internal/prometheus"
)

// redis_command_errors_total 的 kind label
const (
	redisErrorTimeout = "timeout"
	redisErrorOther   = "other"
)

// pipeline 整批的 cmd label
const redisPipelineCmd = "pipeline"

// metricsHook 量每個 Redis 指令花多久、有沒有失敗
// PubSub 的 SUBSCRIBE / UNSUBSCRIBE / receive 不經過 hook，量不到
type metricsHook struct{}

var _ redis.Hook = metricsHook{}

// 撥號不另外量：撥號失敗會出現在觸發它的那個指令的錯誤裡
func (metricsHook) DialHook(next redis.DialHook) redis.DialHook {
	return next
}

// ProcessHook 包住單一指令的執行，記錄它花的時間和失敗。
//
// next 是真正執行指令的函式（含重試）；回傳值是包裝後的版本，error 跟 next 回傳的相同。
func (metricsHook) ProcessHook(next redis.ProcessHook) redis.ProcessHook {
	return func(ctx context.Context, cmd redis.Cmder) error {
		start := time.Now()
		// 重試發生在 next 裡面：一筆時間 = 指令總共花多久（含重試）
		// Allow 和 Publish 走 finishInBackground：呼叫端可能更早就走了，這裡記的是指令實際的時間，不是呼叫端等的時間
		err := next(ctx, cmd)
		recordRedisCommand(ctx, cmd.Name(), start, err)
		return err
	}
}

// ProcessPipelineHook 包住一批 pipeline 指令的執行，整批記一筆時間和至多一次失敗。
//
// next 是真正執行整批的函式（含重試）；回傳值是包裝後的版本，error 跟 next 回傳的相同。
func (metricsHook) ProcessPipelineHook(next redis.ProcessPipelineHook) redis.ProcessPipelineHook {
	return func(ctx context.Context, cmds []redis.Cmder) error {
		start := time.Now()
		err := next(ctx, cmds)
		// next 整批只返回一次，量不到個別指令的時間，所以用固定名稱；
		// 把指令名串起來的話，每種批次長度都會多一條 time series
		recordRedisCommand(ctx, redisPipelineCmd, start, err)
		return err
	}
}

// recordRedisCommand 記一筆 name 從 start 到現在花的時間；err 算錯誤的話再記一次錯誤。
func recordRedisCommand(ctx context.Context, name string, start time.Time, err error) {
	end := time.Now()
	prom.RedisCommand(name, end.Sub(start))

	kind := redisErrorKind(ctx, err)
	if kind != "" {
		prom.RedisCommandError(name, kind)
	}
}

// redisErrorKind 回傳這個 error 在 metric 上算哪一類：redisErrorTimeout、redisErrorOther，或 ""（不算錯誤）。
//
// ctx 是執行指令用的 context；err 是 next 回傳的 error，可能是 nil。
func redisErrorKind(ctx context.Context, err error) string {
	if err == nil {
		return ""
	}
	// client 自己放棄不是 Redis 的錯（跟限流器同一個規則）
	if model.CanceledByClient(ctx, err) {
		return ""
	}
	// Script.Run 收到 NOSCRIPT 會自己退回用 EVAL
	if redis.HasErrorPrefix(err, "NOSCRIPT") {
		return ""
	}
	// redis.Nil 是正常的「沒有這個 key」回答
	if errors.Is(err, redis.Nil) {
		return ""
	}
	if isTimeout(err) {
		return redisErrorTimeout
	}
	return redisErrorOther
}

// err 是不是逾時：ctx 期限到了，或 socket 讀寫 / 撥號逾時
func isTimeout(err error) bool {
	if errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	var netErr net.Error
	return errors.As(err, &netErr) && netErr.Timeout()
}
