package middleware

import (
	"log/slog"
	"net/http"
	"time"

	"github.com/jay41chen/danmaku/server/internal/httpx"
	prom "github.com/jay41chen/danmaku/server/internal/prometheus"
	"github.com/jay41chen/danmaku/server/internal/ratelimit"
)

// rate_limited_total 的 rule label
const ipRateLimitRule = "http:ip"

// 不限流的路徑：平台的 health check 拿到 429 的話，可能當成 server 壞了而重啟它
const rateLimitExemptPath = "/healthcheck"

// 定義在使用方（ADR 0009），由 *ratelimit.IPLimiter 實作
type keyRateLimiter interface {
	Allow(key string) (allowed bool, retryAfter time.Duration)
}

// RateLimitPerIP 限制每個 client IP 的 request 速率，超過回 429 + Retry-After
// 要放在 ClientIP middleware 裡面；不能複製 request（見 main.go serviceHandler）
func RateLimitPerIP(limiter keyRateLimiter) Middleware {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == rateLimitExemptPath {
				next.ServeHTTP(w, r)
				return
			}
			resolved, ok := ClientIPFromContext(r.Context())
			if !ok {
				// server 設定錯誤；不能拿空字串繼續，否則所有人共用同一個 bucket
				slog.ErrorContext(r.Context(), "no client ip in context, middleware.ClientIP must be in the chain")
				httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
				return
			}
			// 不記 client_ip_fallback_total（理由見 ClientIP middleware）
			allowed, retryAfter := limiter.Allow(ratelimit.IPKey(resolved.IP))
			if !allowed {
				// 不另外記 log：access log 已經有 429、client_ip、path；每擋一次記一行的話，攻擊者可以拿來灌 log
				prom.RateLimited(ipRateLimitRule)
				httpx.WriteTooManyRequests(w, retryAfter)
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}
