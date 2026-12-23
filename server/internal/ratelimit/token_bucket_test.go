package ratelimit

import (
	"testing"
	"time"
)

// 在同一個時間點呼叫 take tries 次，回傳放行了幾次
func countTakes(b *tokenBucket, now time.Time, tries int, rate float64, burst int) int {
	passed := 0
	for range tries {
		if b.take(now, rate, burst) {
			passed++
		}
	}
	return passed
}

func TestTokenBucketTake(t *testing.T) {
	const (
		rate  = 20.0
		burst = 100
		tries = 200 // 比 burst 多，才看得出有沒有放太多
	)
	base := time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)
	emptyBucket := func() *tokenBucket { return &tokenBucket{tokens: 0, updatedAt: base} }

	// 新的 bucket 是滿的：同一瞬間可以過 100 個，第 101 個擋下
	t.Run("new bucket allows a full burst", func(t *testing.T) {
		b := newTokenBucket(burst, base)

		if got := countTakes(b, base, burst, rate, burst); got != burst {
			t.Errorf("passed = %d, want %d", got, burst)
		}
		if b.take(base, rate, burst) {
			t.Error("call 101 = true, want false")
		}
	})

	// 空的 bucket 過 50ms 剛好補 1 個：過一個，下一個擋下
	t.Run("50ms refills one token", func(t *testing.T) {
		b := emptyBucket()
		now := base.Add(50 * time.Millisecond)

		if !b.take(now, rate, burst) {
			t.Error("first call = false, want true")
		}
		if b.take(now, rate, burst) {
			t.Error("second call = true, want false")
		}
	})

	// 空的 bucket 過 10ms 只補 0.2 個：不到一整個，擋下
	t.Run("10ms refills only a fraction, refused", func(t *testing.T) {
		if emptyBucket().take(base.Add(10*time.Millisecond), rate, burst) {
			t.Error("take = true with 0.2 token, want false")
		}
	})

	// 空的 bucket 過 1 秒補 20 個
	t.Run("1s refills twenty tokens", func(t *testing.T) {
		if got := countTakes(emptyBucket(), base.Add(time.Second), tries, rate, burst); got != 20 {
			t.Errorf("passed = %d, want 20", got)
		}
	})

	// 閒置一小時也最多只有 100 個
	t.Run("long idle does not exceed burst", func(t *testing.T) {
		if got := countTakes(emptyBucket(), base.Add(time.Hour), tries, rate, burst); got != burst {
			t.Errorf("passed = %d, want %d", got, burst)
		}
	})

	// 空的 bucket 每 10ms 問一次、問 1 秒：100 次裡總共過 20 次
	// 容許 19：浮點數有捨入誤差，最後一個可能剛好差一點點不到 1 個 token
	t.Run("frequent calls still get the full rate", func(t *testing.T) {
		b := emptyBucket()

		passed := 0
		for i := 1; i <= 100; i++ {
			if b.take(base.Add(time.Duration(i)*10*time.Millisecond), rate, burst) {
				passed++
			}
		}

		if passed < 19 || passed > 20 {
			t.Errorf("passed = %d, want 19 or 20", passed)
		}
	})

	// 被擋的 request 不花任何東西：同一瞬間被擋 1000 次，1 秒後照樣有 20 個
	t.Run("refused request costs nothing", func(t *testing.T) {
		b := emptyBucket()

		if got := countTakes(b, base, 1000, rate, burst); got != 0 {
			t.Errorf("passed on empty bucket = %d, want 0", got)
		}
		if got := countTakes(b, base.Add(time.Second), tries, rate, burst); got != 20 {
			t.Errorf("passed 1s later = %d, want 20", got)
		}
	})

	// now 比上次早：不補也不扣。剩 5 個，早 10 秒那次只花 1 個，回到 base 剛好剩 4 個
	t.Run("earlier now neither gains nor loses tokens", func(t *testing.T) {
		b := &tokenBucket{tokens: 5, updatedAt: base}

		if !b.take(base.Add(-10*time.Second), rate, burst) {
			t.Error("take with earlier now = false, want true")
		}
		if got := countTakes(b, base, tries, rate, burst); got != 4 {
			t.Errorf("passed back at base = %d, want 4", got)
		}
	})
}
