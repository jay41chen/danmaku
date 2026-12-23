package middleware

import (
	"context"
	"net/http"

	"github.com/jay41chen/danmaku/server/internal/httpx"
)

type clientIPKey struct{}

// ResolvedClientIP 是這個 request 解析出的 client IP，以及解析時的狀況
type ResolvedClientIP struct {
	IP        string
	Fallback  string // 退回 RemoteAddr 的原因（httpx.ClientIPFallback*）；空字串 = 沒有退回
	HeaderKey string // 設定要信任的 header 名稱；空字串 = 沒設定
}

// client IP 每個 request 只算一次放進 context，access log、限流和 WS 連線上限讀同一個值
func ClientIP(trustedHeaderKey string) Middleware {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// 這裡不記 client_ip_fallback_total、不印 warn（交給需要 client IP 的 auth、WS handler）：這個 middleware 看得到所有 request，
			// 平台的 health check 多半不帶這個 header，會把「header 設定錯了」的訊號洗成雜訊
			ip, fallback := httpx.ClientIP(r, trustedHeaderKey)
			resolved := ResolvedClientIP{IP: ip, Fallback: fallback, HeaderKey: trustedHeaderKey}
			next.ServeHTTP(w, r.WithContext(withClientIP(r.Context(), resolved)))
		})
	}
}

func withClientIP(ctx context.Context, resolved ResolvedClientIP) context.Context {
	return context.WithValue(ctx, clientIPKey{}, resolved)
}

// ok = false 代表 ClientIP middleware 沒跑過
func ClientIPFromContext(ctx context.Context) (ResolvedClientIP, bool) {
	resolved, ok := ctx.Value(clientIPKey{}).(ResolvedClientIP)
	return resolved, ok
}
