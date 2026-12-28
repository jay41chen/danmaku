package redisstore

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/testenv"
)

// 需要真的 Redis：沒設 TEST_REDIS_URL 就 skip（見 newTestRateLimiter）
func TestAllow(t *testing.T) {
	t.Run("allows up to limit then rejects with remaining window", func(t *testing.T) {
		s, key := newTestRateLimiter(t)
		limit, window := 3, time.Minute

		for i := 1; i <= limit; i++ {
			allowed, _, err := s.Allow(t.Context(), key, limit, window)
			if err != nil || !allowed {
				t.Fatalf("Allow #%d = (%v, %v), want (true, nil)", i, allowed, err)
			}
		}

		allowed, retryAfter, err := s.Allow(t.Context(), key, limit, window)

		if err != nil || allowed {
			t.Fatalf("Allow #%d = (%v, %v), want (false, nil)", limit+1, allowed, err)
		}
		if retryAfter <= 0 || retryAfter > window {
			t.Errorf("retryAfter = %v, want in (0, %v]", retryAfter, window)
		}
	})

	// zombie key：INCR 了但沒設過期時間，會被永久封鎖
	t.Run("first request sets expiry", func(t *testing.T) {
		s, key := newTestRateLimiter(t)

		if _, _, err := s.Allow(t.Context(), key, 3, time.Minute); err != nil {
			t.Fatalf("Allow error = %v", err)
		}

		ttl, err := s.client.PTTL(t.Context(), key).Result()
		if err != nil {
			t.Fatalf("PTTL error = %v", err)
		}
		// -1 = 沒有過期時間（zombie），-2 = key 不存在
		if ttl <= 0 {
			t.Errorf("PTTL = %v, want > 0", ttl)
		}
	})

	// 第二次之後的 INCR 不能延長窗口，否則一直打就永遠解不開
	t.Run("later requests do not extend window", func(t *testing.T) {
		s, key := newTestRateLimiter(t)
		window := 300 * time.Millisecond

		s.Allow(t.Context(), key, 1, window)
		time.Sleep(200 * time.Millisecond)
		_, retryAfter, err := s.Allow(t.Context(), key, 1, window)

		if err != nil {
			t.Fatalf("Allow error = %v", err)
		}
		// 窗口從第一次開始算，過了 200ms 只剩約 100ms；重設的話會接近 300ms
		if retryAfter > 150*time.Millisecond {
			t.Errorf("retryAfter = %v, want <= 150ms (window must not restart)", retryAfter)
		}
	})

	t.Run("allows again after window expires", func(t *testing.T) {
		s, key := newTestRateLimiter(t)
		window := 100 * time.Millisecond

		s.Allow(t.Context(), key, 1, window)
		if allowed, _, _ := s.Allow(t.Context(), key, 1, window); allowed {
			t.Fatalf("second Allow within window = true, want false")
		}
		time.Sleep(150 * time.Millisecond)

		allowed, _, err := s.Allow(t.Context(), key, 1, window)

		if err != nil || !allowed {
			t.Errorf("Allow after window = (%v, %v), want (true, nil)", allowed, err)
		}
	})
}

// Redis 回得比呼叫端的期限慢：呼叫端準時離開，指令在背景做完，同一條連線接著用
func TestAllowSlowRedisKeepsConnection(t *testing.T) {
	// Given：第一次 Allow 把連線建好、script 載進 Redis
	s, proxy := newSlowRedisStore(t)
	key := "rl:test:" + t.Name()
	s.client.Del(t.Context(), key)
	t.Cleanup(func() { s.client.Del(context.Background(), key) })
	if _, _, err := s.Allow(t.Context(), key, 10, time.Minute); err != nil {
		t.Fatalf("warm-up Allow: %v", err)
	}
	connsBefore := proxy.accepted.Load()
	proxy.setDelay(slowReplyDelay)

	// When
	ctx, cancel := context.WithTimeout(t.Context(), slowCallerTimeout)
	defer cancel()
	start := time.Now()
	_, _, err := s.Allow(ctx, key, 10, time.Minute)
	elapsed := time.Since(start)

	// Then
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("slow Allow err = %v, want %v", err, context.DeadlineExceeded)
	}
	if elapsed >= slowReplyDelay {
		t.Errorf("slow Allow took %v, want about %v (before the %v reply)", elapsed, slowCallerTimeout, slowReplyDelay)
	}
	waitPoolIdle(t, s)
	proxy.setDelay(0)
	if _, _, err := s.Allow(t.Context(), key, 10, time.Minute); err != nil {
		t.Fatalf("Allow after slow reply: %v", err)
	}
	if got := proxy.accepted.Load(); got != connsBefore {
		t.Errorf("connections accepted = %d, want %d (the slow command's connection is reused)", got, connsBefore)
	}
	// 三次都有算到
	if count, err := s.client.Get(t.Context(), key).Int(); err != nil || count != 3 {
		t.Errorf("count = (%d, %v), want (3, nil)", count, err)
	}
}

// Redis 回得比 ReadTimeout 慢：script 只能跑一次，計數不能多算
func TestAllowReplySlowerThanReadTimeoutCountsOnce(t *testing.T) {
	t.Parallel()
	// Given：script 先載進 Redis（不佔計數）；連線池裡有多條 idle 連線
	s, proxy := newSlowRedisStore(t)
	direct := newDirectClient(t)
	key := "rl:test:" + t.Name()
	direct.Del(t.Context(), key)
	t.Cleanup(func() { direct.Del(context.Background(), key) })
	if err := allowScript.Load(t.Context(), direct).Err(); err != nil {
		t.Fatalf("SCRIPT LOAD: %v", err)
	}
	warmPool(t, s, proxy)
	proxy.setDelay(overReadTimeoutReplyDelay)

	// When
	ctx, cancel := context.WithTimeout(t.Context(), slowCallerTimeout)
	defer cancel()
	if _, _, err := s.Allow(ctx, key, 10, time.Minute); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("slow Allow err = %v, want %v", err, context.DeadlineExceeded)
	}

	// Then
	time.Sleep(resendWindow)
	if count, err := direct.Get(t.Context(), key).Int(); err != nil || count != 1 {
		t.Errorf("count = (%d, %v), want (1, nil)", count, err)
	}
}

func TestReset(t *testing.T) {
	t.Run("deletes all given keys and leaves others", func(t *testing.T) {
		s, key := newTestRateLimiter(t)
		second, other := key+":second", key+":other"
		for _, k := range []string{key, second, other} {
			t.Cleanup(func() { s.client.Del(context.Background(), k) })
			if _, _, err := s.Allow(t.Context(), k, 1, time.Minute); err != nil {
				t.Fatalf("Allow(%s) error = %v", k, err)
			}
		}

		if err := s.Reset(t.Context(), []string{key, second}); err != nil {
			t.Fatalf("Reset error = %v", err)
		}

		if n, err := s.client.Exists(t.Context(), key, second).Result(); err != nil || n != 0 {
			t.Errorf("Exists(reset keys) = (%d, %v), want (0, nil)", n, err)
		}
		if n, err := s.client.Exists(t.Context(), other).Result(); err != nil || n != 1 {
			t.Errorf("Exists(other) = (%d, %v), want (1, nil)", n, err)
		}
	})

	t.Run("missing key is not an error", func(t *testing.T) {
		s, key := newTestRateLimiter(t)
		s.Allow(t.Context(), key, 1, time.Minute)

		if err := s.Reset(t.Context(), []string{key, key + ":missing"}); err != nil {
			t.Errorf("Reset(with missing) error = %v, want nil", err)
		}
		if n, err := s.client.Exists(t.Context(), key).Result(); err != nil || n != 0 {
			t.Errorf("Exists(existing) = (%d, %v), want (0, nil)", n, err)
		}
	})
}

// 每個 test 用自己的 key（rl:test:<test 名稱>），不 FLUSHDB：本機 Redis 可能有其他資料
func newTestRateLimiter(t *testing.T) (*RedisStore, string) {
	t.Helper()
	url := testenv.Require(t, "TEST_REDIS_URL")

	s, err := NewRedisStore(t.Context(), url)
	if err != nil {
		t.Fatalf("NewRedisStore: %v", err)
	}
	t.Cleanup(func() { s.client.Close() })

	key := "rl:test:" + t.Name()
	// 上次跑到一半中斷可能留下舊的 key，先清掉；結束時也清
	// Cleanup 時 t.Context() 已經被取消，所以用 Background
	s.client.Del(t.Context(), key)
	t.Cleanup(func() { s.client.Del(context.Background(), key) })
	return s, key
}

func TestRefund(t *testing.T) {
	t.Run("gives back one request", func(t *testing.T) {
		s, key := newTestRateLimiter(t)
		s.Allow(t.Context(), key, 1, time.Minute)

		if err := s.Refund(t.Context(), key); err != nil {
			t.Fatalf("Refund error = %v", err)
		}

		// 上限 1、已經用掉 1 次：沒退還的話這次會被擋
		allowed, _, err := s.Allow(t.Context(), key, 1, time.Minute)
		if err != nil || !allowed {
			t.Errorf("Allow after Refund = (%v, %v), want (true, nil)", allowed, err)
		}
	})

	// window 在 Allow 和 Refund 之間過期：直接 DECR 會建出 -1 而且沒有 TTL 的 key
	t.Run("expired key is not recreated", func(t *testing.T) {
		s, key := newTestRateLimiter(t)

		if err := s.Refund(t.Context(), key); err != nil {
			t.Fatalf("Refund error = %v", err)
		}

		n, err := s.client.Exists(t.Context(), key).Result()
		if err != nil {
			t.Fatalf("EXISTS error = %v", err)
		}
		if n != 0 {
			val, _ := s.client.Get(t.Context(), key).Result()
			t.Errorf("key exists after Refund on missing key (value %q), want not exist", val)
		}
	})
}
