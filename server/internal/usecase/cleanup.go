package usecase

import (
	"context"
	"log/slog"
	"time"
)

// 每次 DELETE 的上限時間：只是卡住時的保險，正常只刪少量列
const cleanupTimeout = 30 * time.Second

// 背景定期清理的共用迴圈：一啟動先跑一次，之後每 interval 跑一次，直到 ctx 結束才 return
// deleteExpired：做一次清理，回傳刪了幾列；每次呼叫各自有 30 秒 timeout
// 刪到東西才記 Info，失敗記 Error（只記 error，不含任何 secret），失敗不中止，下一輪再試
// 是哪一種清理由呼叫端 logger 的 component 屬性區分
// 每台 server 都會跑：同時 DELETE 同樣的列是安全的（互相等鎖或跳過），已接受
func RunPeriodicCleanup(ctx context.Context, interval time.Duration, deleteExpired func(ctx context.Context) (int64, error), logger *slog.Logger) {
	cleanup := func() {
		cctx, cancel := context.WithTimeout(ctx, cleanupTimeout)
		defer cancel()
		n, err := deleteExpired(cctx)
		if err != nil {
			logger.ErrorContext(ctx, "cleanup failed", "error", err)
			return
		}
		if n > 0 {
			logger.InfoContext(ctx, "deleted expired rows", "count", n)
		}
	}

	logger.InfoContext(ctx, "cleanup started", "interval", interval)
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

// 清理 worker 需要的 DB 方法（consumer-side interface，同 ADR 0009）
type refreshTokenCleanupStore interface {
	DeleteExpiredRefreshTokens(ctx context.Context, retention time.Duration) (int64, error)
}

// 背景清理過期的 refresh token：expires_at 比 retention 以前還舊的才刪（為什麼只看 expires_at 見 DeleteExpiredRefreshTokens）
// interval：多久跑一次
func RunRefreshTokenCleanup(ctx context.Context, store refreshTokenCleanupStore, interval, retention time.Duration, logger *slog.Logger) {
	logger.InfoContext(ctx, "refresh token cleanup retention", "retention", retention)
	RunPeriodicCleanup(ctx, interval, func(ctx context.Context) (int64, error) {
		return store.DeleteExpiredRefreshTokens(ctx, retention)
	}, logger)
}
