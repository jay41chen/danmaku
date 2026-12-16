package usecase

import (
	"context"
	"log/slog"
	"time"
)

// 每次 DELETE 的上限時間：只是卡住時的保險，正常只刪少量列
const idempotencyCleanupTimeout = 30 * time.Second

// 清理 worker 需要的 DB 方法（consumer-side interface，同 ADR 0009）
type idempotencyKeyStore interface {
	DeleteExpiredIdempotencyKeys(ctx context.Context, olderThan time.Duration) (int64, error)
}

// 背景清理過期的 Idempotency-Key：一啟動先跑一次，之後每 interval 跑一次，直到 ctx 結束才 return
// ttl：key 活多久，created_at 比 ttl 舊的才刪；interval：多久跑一次
// 每次 DELETE 各自有 30 秒 timeout；刪到東西才記 Info，失敗記 Error（只記 error，不含任何 secret），失敗不中止，下一輪再試
// 每台 server 都會跑：同時 DELETE 同樣的列是安全的（互相等鎖或跳過），已接受
func RunIdempotencyKeyCleanup(ctx context.Context, store idempotencyKeyStore, interval, ttl time.Duration, logger *slog.Logger) {
	cleanup := func() {
		cctx, cancel := context.WithTimeout(ctx, idempotencyCleanupTimeout)
		defer cancel()
		n, err := store.DeleteExpiredIdempotencyKeys(cctx, ttl)
		if err != nil {
			logger.ErrorContext(ctx, "delete expired idempotency keys failed", "error", err)
			return
		}
		if n > 0 {
			logger.InfoContext(ctx, "deleted expired idempotency keys", "count", n)
		}
	}

	logger.InfoContext(ctx, "idempotency cleanup started", "interval", interval, "ttl", ttl)
	cleanup()
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			cleanup()
		}
	}
}
