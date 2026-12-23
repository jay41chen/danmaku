package ratelimit

import (
	"context"
	"math"
	"sync"
	"time"
)

// IPLimiter：每個 key（client IP）一個 token bucket，全部放在這個 process 的記憶體
type IPLimiter struct {
	mu            sync.Mutex // 保護 buckets 和裡面每個 bucket 的欄位
	buckets       map[string]*tokenBucket
	ratePerSecond float64
	burst         int
	now           func() time.Time // test 換成假時鐘
}

// @param ratePerSecond 每個 key 每秒補幾個 token，要大於 0
// @param burst 每個 key 最多累積幾個 token，至少 1
func NewIPLimiter(ratePerSecond float64, burst int) *IPLimiter {
	return &IPLimiter{
		buckets:       make(map[string]*tokenBucket),
		ratePerSecond: ratePerSecond,
		burst:         burst,
		now:           time.Now,
	}
}

// Allow：key 要一個 token，可以併發呼叫
//
// @return allowed true = 放行
// @return retryAfter 被擋時還要等多久才有 1 個 token；放行時是 0
func (l *IPLimiter) Allow(key string) (allowed bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()

	// 拿到 lock 才讀時鐘：先讀再搶 lock 的話，後拿到 lock 的 request 可能帶著比較早的時間，take 看到時間倒退
	now := l.now()
	b, ok := l.buckets[key]
	if !ok {
		b = newTokenBucket(l.burst, now)
		l.buckets[key] = b
	}
	if b.take(now, l.ratePerSecond, l.burst) {
		return true, 0
	}
	return false, l.untilOneToken(b, now)
}

// 被擋的 take 沒有改 tokens / updatedAt，所以從這兩個值推：補到 1 個的時間點是 updatedAt + (1 - tokens) / rate
func (l *IPLimiter) untilOneToken(b *tokenBucket, now time.Time) time.Duration {
	wait := time.Duration(math.Ceil((1 - b.tokens) / l.ratePerSecond * float64(time.Second)))
	// 浮點捨入可能讓等完剛好差一點點不到 1：用跟 take 一樣的算法驗一次，不夠就多 1ns
	if b.tokens+wait.Seconds()*l.ratePerSecond < 1 {
		wait++
	}
	return b.updatedAt.Add(wait).Sub(now)
}

// SweepEvery 每隔 interval 清一次已經補滿的 bucket，直到 ctx 結束才 return
func (l *IPLimiter) SweepEvery(ctx context.Context, interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			l.sweep()
		}
	}
}

// 刪掉現在已經補滿的 bucket：滿的跟新建的沒有差別，刪了行為不變，map 也不會隨著看過的 IP 一直長大
func (l *IPLimiter) sweep() {
	l.mu.Lock()
	defer l.mu.Unlock()

	now := l.now()
	for key, b := range l.buckets {
		if b.tokens+now.Sub(b.updatedAt).Seconds()*l.ratePerSecond >= float64(l.burst) {
			delete(l.buckets, key)
		}
	}
}
