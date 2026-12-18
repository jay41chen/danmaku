package usecase

import (
	"context"
	"log/slog"
	"time"
)

// 清理 worker 需要的 DB 方法（consumer-side interface，同 ADR 0009）
type idempotencyKeyStore interface {
	DeleteExpiredIdempotencyKeys(ctx context.Context, olderThan time.Duration) (int64, error)
}

// 背景清理過期的 Idempotency-Key：薄包裝，迴圈本身見 RunPeriodicCleanup
// ttl：key 活多久，created_at 比 ttl 舊的才刪；interval：多久跑一次
func RunIdempotencyKeyCleanup(ctx context.Context, store idempotencyKeyStore, interval, ttl time.Duration, logger *slog.Logger) {
	logger.InfoContext(ctx, "idempotency key cleanup ttl", "ttl", ttl)
	RunPeriodicCleanup(ctx, interval, func(ctx context.Context) (int64, error) {
		return store.DeleteExpiredIdempotencyKeys(ctx, ttl)
	}, logger)
}
