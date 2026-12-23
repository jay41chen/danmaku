package ratelimit

import (
	"context"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// 時間由 test 控制的 limiter
func newFakeClockLimiter(rate float64, burst int) (*IPLimiter, *time.Time) {
	now := time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)
	l := NewIPLimiter(rate, burst)
	l.now = func() time.Time { return now }
	return l, &now
}

// 對 key 呼叫 Allow tries 次，回傳放行幾次
func countAllows(l *IPLimiter, key string, tries int) int {
	passed := 0
	for range tries {
		if ok, _ := l.Allow(key); ok {
			passed++
		}
	}
	return passed
}

func TestIPLimiterKeysAreIndependent(t *testing.T) {
	l, _ := newFakeClockLimiter(20, 3)

	if got := countAllows(l, "a", 10); got != 3 {
		t.Errorf("a passed = %d, want 3", got)
	}
	if got := countAllows(l, "b", 10); got != 3 {
		t.Errorf("b passed = %d, want 3", got)
	}
}

func TestIPLimiterRefills(t *testing.T) {
	l, now := newFakeClockLimiter(20, 100)
	countAllows(l, "a", 100)

	*now = now.Add(time.Second)

	if got := countAllows(l, "a", 200); got != 20 {
		t.Errorf("passed after 1s = %d, want 20", got)
	}
}

func TestIPLimiterRetryAfter(t *testing.T) {
	l, now := newFakeClockLimiter(20, 1)
	if ok, retryAfter := l.Allow("a"); !ok || retryAfter != 0 {
		t.Fatalf("first Allow = %v, %v; want true, 0", ok, retryAfter)
	}

	ok, retryAfter := l.Allow("a")
	if ok || retryAfter != 50*time.Millisecond {
		t.Fatalf("empty bucket Allow = %v, %v; want false, 50ms", ok, retryAfter)
	}
	// 過了一部分時間：只剩下還差的那段
	*now = now.Add(20 * time.Millisecond)
	if ok, retryAfter = l.Allow("a"); ok || retryAfter != 30*time.Millisecond {
		t.Fatalf("after 20ms Allow = %v, %v; want false, 30ms", ok, retryAfter)
	}

	*now = now.Add(retryAfter)
	if ok, _ := l.Allow("a"); !ok {
		t.Error("Allow after waiting retryAfter = false, want true")
	}
}

// 除不盡、有浮點捨入的 rate 和時間：照 retryAfter 等完一定要放行
func TestIPLimiterWaitingRetryAfterAlwaysSucceeds(t *testing.T) {
	for _, rate := range []float64{0.001, 1, 3, 7, 20, 999, 1_000_000} {
		for _, step := range []time.Duration{0, 1, 7 * time.Microsecond, 3 * time.Millisecond, 13 * time.Millisecond, 333 * time.Millisecond} {
			l, now := newFakeClockLimiter(rate, 1)
			l.Allow("a")
			*now = now.Add(step)
			ok, retryAfter := l.Allow("a")
			if ok {
				continue // 這麼久已經補滿了
			}
			if retryAfter <= 0 {
				t.Errorf("rate %v step %v: retryAfter = %v, want > 0", rate, step, retryAfter)
			}
			*now = now.Add(retryAfter)
			if ok, _ := l.Allow("a"); !ok {
				t.Errorf("rate %v step %v: refused after waiting %v", rate, step, retryAfter)
			}
		}
	}
}

func TestIPLimiterSweepRemovesOnlyFullBuckets(t *testing.T) {
	l, now := newFakeClockLimiter(20, 100)
	countAllows(l, "drained", 100) // 5 秒後才滿
	countAllows(l, "light", 1)     // 50ms 後就滿

	*now = now.Add(time.Second)
	l.sweep()

	if _, ok := l.buckets["light"]; ok {
		t.Error("full bucket was not swept")
	}
	if _, ok := l.buckets["drained"]; !ok {
		t.Fatal("partly filled bucket was swept")
	}
	// 被清掉的 key 跟沒清一樣：滿的 100 個；沒清的照舊只有 1 秒補的 20 個
	if got := countAllows(l, "light", 200); got != 100 {
		t.Errorf("swept key passed = %d, want 100", got)
	}
	if got := countAllows(l, "drained", 200); got != 20 {
		t.Errorf("kept key passed = %d, want 20", got)
	}
}

func TestIPLimiterConcurrentAllowAdmitsExactlyBurst(t *testing.T) {
	l, _ := newFakeClockLimiter(20, 100)
	var passed atomic.Int64
	var wg sync.WaitGroup
	for range 500 {
		wg.Go(func() {
			if ok, _ := l.Allow("a"); ok {
				passed.Add(1)
			}
		})
	}
	wg.Wait()

	if got := passed.Load(); got != 100 {
		t.Errorf("passed = %d, want 100", got)
	}
}

func TestIPLimiterReadsClockWhileLocked(t *testing.T) {
	l := NewIPLimiter(20, 1)
	reads := 0
	l.now = func() time.Time {
		reads++
		// TryLock 成功 = 讀時鐘的時候沒有人持有 lock
		if l.mu.TryLock() {
			l.mu.Unlock()
			t.Error("clock read without holding the lock")
		}
		return time.Now()
	}

	l.Allow("a") // 放行
	l.Allow("a") // 被擋
	l.sweep()

	if reads != 3 {
		t.Errorf("clock reads = %d, want 3", reads)
	}
}

func TestIPLimiterSweepEvery(t *testing.T) {
	l := NewIPLimiter(1_000_000, 1)
	l.Allow("a")
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		l.SweepEvery(ctx, time.Millisecond)
	}()

	size := func() int {
		l.mu.Lock()
		defer l.mu.Unlock()
		return len(l.buckets)
	}
	for deadline := time.Now().Add(2 * time.Second); size() != 0; time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("bucket was never swept")
		}
	}

	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("SweepEvery did not return after cancel")
	}
}
