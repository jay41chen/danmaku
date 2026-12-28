// Package ratelimit 是限流的「機制」：規則長什麼樣、怎麼組 key、問 limiter 並處理 fail open / fail closed / log / metric
// 具體的規則（上限多少）寫在用它的地方旁邊，例如 usecase/auth.go、usecase/message.go
package ratelimit

import (
	"context"
	"fmt"
	"log/slog"
	"net/netip"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
	prom "github.com/jay41chen/danmaku/server/internal/prometheus"
)

// 限流的時間預算：Redis 不回應時要在這段時間內放棄（依規則 fail open 或 fail closed），不能讓 request 卡住
// Allow 超時只是呼叫端不等了，指令本身可能在背景繼續做完（見 redisstore 的 finishInBackground）
// 本機 Redis 一次呼叫遠低於 1ms、M6 POST p99 約 6ms，200ms 很寬鬆
const checkTimeout = 200 * time.Millisecond

// 一條限流規則：同一個 value 在 window 內最多 limit 次
// Name 也是 Redis key 和 log 的一部分
type Rule struct {
	Name   string
	Limit  int
	Window time.Duration
	// limiter 出錯或超時、查不到結果時擋下（回 model.ErrRateLimiterUnavailable）；零值 false = fail open（放行）
	FailClosed bool
}

// 限流用的 Redis key：rl:<規則>:<值>，例如 rl:login:username:jay
// value 決定「按什麼分開數」：傳 IP 就是每個 IP 一個計數器（IPv6 要先縮成 /64，見 IPKey），傳 username 就是每個帳號一個
func (rule Rule) Key(value string) string {
	return "rl:" + rule.Name + ":" + value
}

// IPKey：按 IP 限制（限流、WS 連線數）要按什麼分開數：IPv4 是完整位址，IPv6 是 /64 前綴（例如 "2001:db8:aaaa:1::/64"）；解析不了的字串原樣回傳
func IPKey(ip string) string {
	addr, err := netip.ParseAddr(ip)
	if err != nil {
		return ip // 照樣計數，不因為格式怪就不限制
	}
	// 先 Unmap：否則所有 ::ffff:x.x.x.x 都會縮成 ::/64，這些 IPv4 使用者全部共用同一個額度
	addr = addr.Unmap()
	if addr.Is4() {
		return addr.String()
	}
	// 取 /64：一個 IPv6 住戶就擁有整個 /64，按完整位址數的話換個位址就繞過限制
	// 已知限制：拿到 /56 的人仍有 256 份額度
	return netip.PrefixFrom(addr.WithZone(""), 64).Masked().String()
}

// 限流器：interface 定義在使用方（ADR 0009），由 *redisstore.RedisStore 實作（Redis 計數，多台 server 共用）
// 固定時間窗口：同一個 key 在 window 內最多 limit 次
// Check 只需要 Allow，所以參數用這個最小 interface，呼叫端較寬的 interface（含 Reset / Refund）也能直接傳進來
type Limiter interface {
	// allowed=false 時，retryAfter 是這個窗口還剩多久
	Allow(ctx context.Context, key string, limit int, window time.Duration) (allowed bool, retryAfter time.Duration, err error)
}

// 問 limiter 這條規則放不放行；被擋時回傳還要等多久（Retry-After 用）
// 這裡負責 fail open / fail closed、記 log、累計 metric；回不回 429 由呼叫端決定
// limiter 出錯或超時：rule.FailClosed 時回 (false, 0, model.ErrRateLimiterUnavailable)，否則 fail open 回 (true, 0, nil)
// 例外：client 自己取消 request（ctx 已取消、錯誤是 context.Canceled）時，不管規則是哪種都回 (false, 0, err)，
// err 包著 context.Canceled，呼叫端會把它當 client 取消處理（499）；這不算 limiter 壞掉，不記 metric、不記 ERROR
// 所以 err 非 nil 的情況有兩種：fail closed 的規則（ErrRateLimiterUnavailable），或 client 取消
// 沒出錯時 err 一定是 nil
// （login 的 IP 規則擋住就直接回；帳號規則擋住時由 requireCaptcha 決定；POST /rooms/{public_id}/messages 兩條都要問，取比較長的等待時間）
// logAttrs 附加在「被擋」的 warn log 上（例如 HTTP 層傳 "client_ip", ip）
func Check(ctx context.Context, limiter Limiter, logger *slog.Logger, rule Rule, value string, logAttrs ...any) (allowed bool, retryAfter time.Duration, err error) {
	key := rule.Key(value)
	allowCtx, cancel := context.WithTimeout(ctx, checkTimeout)
	defer cancel()
	allowed, retryAfter, err = limiter.Allow(allowCtx, key, rule.Limit, rule.Window)
	// 直接遇到limiter error
	if err != nil {
		// client 取消（用 request 的 ctx 判斷，不是 allowCtx）：不是 limiter 的錯
		if model.CanceledByClient(ctx, err) {
			logger.InfoContext(ctx, "rate limit check canceled by client",
				"rule", rule.Name, "key", key, "error", err)
			return false, 0, fmt.Errorf("rate limit check: %w", err)
		}
		prom.RateLimiterError(rule.Name)
		if rule.FailClosed {
			// fail closed：limiter（Redis）壞掉時擋下，不讓攻擊者趁限流失效無限猜密碼
			logger.ErrorContext(ctx, "rate limiter failed, fail closed",
				"rule", rule.Name, "key", key, "error", err)
			return false, 0, model.ErrRateLimiterUnavailable
		}
		// fail open：limiter（Redis）壞掉時放行，不讓所有人都發不了訊息
		logger.ErrorContext(ctx, "rate limiter failed, fail open",
			"rule", rule.Name, "key", key, "error", err)
		return true, 0, nil
	}
	if !allowed {
		// 撞到rate limit
		prom.RateLimited(rule.Name)
		attrs := append([]any{"rule", rule.Name, "key", key}, logAttrs...)
		logger.WarnContext(ctx, "rate limited", attrs...)
	}
	return allowed, retryAfter, nil
}

// Reset / Refund 需要的最小 interface，同 Limiter，定義在使用方；由 *redisstore.RedisStore 實作
type Resetter interface {
	// 一次清掉 keys 的計數（登入成功時用，避免使用者自己打錯幾次後被鎖）
	Reset(ctx context.Context, keys []string) error
}

type Refunder interface {
	// 退還這一次 Allow 用掉的額度（-1）；key 已經過期就什麼都不做
	Refund(ctx context.Context, key string) error
}

// 把 rules 這幾條規則下 value 的計數一次歸零（例如登入成功後清掉帳號的失敗次數）
// best effort：限流的附屬功能，失敗或超時只記一筆 warn log，不回 error、不影響呼叫端的結果
// 只呼叫 limiter 一次，全部規則共用一份 checkTimeout（200ms）：Redis 不回應時最多卡這麼久
func Reset(ctx context.Context, limiter Resetter, logger *slog.Logger, rules []Rule, value string) {
	keys := make([]string, len(rules))
	names := make([]string, len(rules))
	for i, rule := range rules {
		keys[i] = rule.Key(value)
		names[i] = rule.Name
	}
	resetCtx, cancel := context.WithTimeout(ctx, checkTimeout)
	defer cancel()
	if err := limiter.Reset(resetCtx, keys); err != nil {
		logger.WarnContext(ctx, "rate limit reset failed",
			"rules", names, "error", err)
	}
}

// 退還這條規則下 value 的一次額度（計數 -1，例如登入成功就不算在 IP 的失敗次數裡）
// best effort：失敗或超時只記 warn log，不回 error；跟 Check 共用 checkTimeout（200ms）
func Refund(ctx context.Context, limiter Refunder, logger *slog.Logger, rule Rule, value string) {
	refundCtx, cancel := context.WithTimeout(ctx, checkTimeout)
	defer cancel()
	if err := limiter.Refund(refundCtx, rule.Key(value)); err != nil {
		logger.WarnContext(ctx, "rate limit refund failed",
			"rule", rule.Name, "error", err)
	}
}
