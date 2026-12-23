package handler

import (
	"log/slog"
	"net/http"
	"sync/atomic"

	"github.com/jay41chen/danmaku/server/internal/httpx"
	middleware "github.com/jay41chen/danmaku/server/internal/middleware"
	prom "github.com/jay41chen/danmaku/server/internal/prometheus"
)

// 需要 client IP 的 handler（auth、WS）共用
type clientIPResolver struct {
	warned atomic.Bool // client IP header 用不了的 warn log 是否已經印過（每個 handler 只印一次）
}

// 取得 client IP；回傳 false = 已經回了 500，handler 直接 return
// 有設定 header 卻用不了時留下痕跡：
// 每次都 +1 metric（label 只有 reason，不會爆）；warn log 只印一次，
// 因為設定錯誤時攻擊者可以一直送壞的 header 來洗 log
// log 裡的 header 值要截到 64 bytes：server 沒設 MaxHeaderBytes（Go 預設 1 MB），原樣印會被拿來灌 log
func (c *clientIPResolver) resolve(w http.ResponseWriter, r *http.Request, logger *slog.Logger) (string, bool) {
	resolved, ok := middleware.ClientIPFromContext(r.Context())
	if !ok {
		// server 設定錯誤；不能拿空字串繼續，否則所有人共用同一個限流 bucket / 連線名額
		logger.ErrorContext(r.Context(), "no client ip in context, middleware.ClientIP must be in the chain")
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return "", false
	}
	if resolved.Fallback != "" {
		prom.ClientIPFallback(resolved.Fallback)
		if c.warned.CompareAndSwap(false, true) {
			value := r.Header.Get(resolved.HeaderKey)
			if len(value) > 64 {
				value = value[:64]
			}
			logger.WarnContext(r.Context(), "client ip header unusable, falling back to RemoteAddr",
				"header", resolved.HeaderKey, "reason", resolved.Fallback, "value", value)
		}
	}
	return resolved.IP, true
}
