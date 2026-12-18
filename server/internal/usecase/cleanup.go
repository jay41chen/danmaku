package usecase

import (
	"context"
	"log/slog"
	"time"
)

// CleanupJob 是一個背景定期清理的工作
// Name：這個工作的名字，main.go 用來當 supervise 的名字和 log 的 component
// Interval：多久跑一次
// DeleteExpired：做一次清理，回傳刪了幾列
type CleanupJob struct {
	Name          string
	Interval      time.Duration
	DeleteExpired func(ctx context.Context) (int64, error)
}

// 每次 DELETE 的上限時間：只是卡住時的保險，正常只刪少量列
const cleanupTimeout = 30 * time.Second

// Run 跑這個工作，直到 ctx 結束才 return；logger 是這個工作專用的 logger（呼叫端已帶好 component）
// pointer receiver：避免每次呼叫複製 struct；Run 不會改欄位
func (j *CleanupJob) Run(ctx context.Context, logger *slog.Logger) {
	runPeriodicCleanup(
		ctx,
		j.Interval,
		j.DeleteExpired,
		logger,
	)
}

// 背景定期清理的共用迴圈：一啟動先跑一次，之後每 interval 跑一次，直到 ctx 結束才 return
// deleteExpired：做一次清理，回傳刪了幾列；每次呼叫各自有 30 秒 timeout
// 刪到東西才記 Info，失敗記 Error（只記 error，不含任何 secret），失敗不中止，下一輪再試
// 是哪一種清理由呼叫端 logger 的 component 屬性區分
// 每台 server 都會跑：同時 DELETE 同樣的列是安全的（互相等鎖或跳過），已接受
func runPeriodicCleanup(ctx context.Context, interval time.Duration, deleteExpired func(ctx context.Context) (int64, error), logger *slog.Logger) {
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
