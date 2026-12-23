package redisstore

import (
	"io"
	"net"
	"net/url"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/testenv"
	"github.com/redis/go-redis/v9"
)

const (
	slowCallerTimeout = 100 * time.Millisecond
	slowReplyDelay    = 400 * time.Millisecond

	// 比 ReadTimeout 慢的回覆：go-redis 等不到第一次嘗試的回覆
	overReadTimeoutReplyDelay = defaultReadTimeout + 300*time.Millisecond
	// 等這麼久，如果有第二次送出一定已經送到 Redis（第一次逾時 1s + 重試退避最多 512ms）
	resendWindow = 2*defaultReadTimeout + 500*time.Millisecond
	warmConns    = 5
)

// 擋在 test 和 Redis 中間的 TCP proxy：可以讓 Redis 的回覆晚一點到，並數總共接了幾條連線
type slowProxy struct {
	accepted atomic.Int32
	delay    atomic.Int64 // 每段回覆轉給 client 前等多久（time.Duration）
}

func (p *slowProxy) setDelay(d time.Duration) { p.delay.Store(int64(d)) }

// 開一個連到 TEST_REDIS_URL（經過 slowProxy）的 RedisStore；沒設就 skip
func newSlowRedisStore(t *testing.T) (*RedisStore, *slowProxy) {
	t.Helper()
	u, err := url.Parse(testenv.Require(t, "TEST_REDIS_URL"))
	if err != nil {
		t.Fatal("TEST_REDIS_URL is not a valid url") // 不印 err：裡面可能有密碼
	}
	target := u.Host

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	proxy := &slowProxy{}
	var mu sync.Mutex
	var conns []net.Conn
	t.Cleanup(func() {
		ln.Close()
		mu.Lock()
		defer mu.Unlock()
		for _, c := range conns {
			c.Close()
		}
	})
	go func() {
		for {
			client, err := ln.Accept()
			if err != nil {
				return
			}
			server, err := net.Dial("tcp", target)
			if err != nil {
				client.Close()
				continue
			}
			proxy.accepted.Add(1)
			mu.Lock()
			conns = append(conns, client, server)
			mu.Unlock()
			go func() {
				io.Copy(server, client)
				server.Close()
			}()
			go func() {
				defer client.Close()
				buf := make([]byte, 4096)
				for {
					n, err := server.Read(buf)
					if n > 0 {
						time.Sleep(time.Duration(proxy.delay.Load()))
						if _, werr := client.Write(buf[:n]); werr != nil {
							return
						}
					}
					if err != nil {
						return
					}
				}
			}()
		}
	}()

	u.Host = ln.Addr().String()
	s, err := NewRedisStore(t.Context(), u.String())
	if err != nil {
		t.Fatalf("NewRedisStore through proxy: %v", err)
	}
	t.Cleanup(func() {
		s.pubsub.Load().Close()
		s.client.Close()
	})
	return s, proxy
}

// 同時送幾個指令，讓連線池裡有多條 idle 連線：重送要有另一條現成的連線才送得出去
// （新連線的握手也會被延遲卡住超過逾時，指令根本到不了 Redis，test 會什麼都沒證明就通過）
func warmPool(t *testing.T, s *RedisStore, proxy *slowProxy) {
	t.Helper()
	// 回覆稍微延遲，指令才會重疊、各用一條連線
	proxy.setDelay(50 * time.Millisecond)
	defer proxy.setDelay(0)
	var wg sync.WaitGroup
	for range warmConns {
		wg.Go(func() {
			if err := s.client.Ping(t.Context()).Err(); err != nil {
				t.Errorf("warm-up PING: %v", err)
			}
		})
	}
	wg.Wait()
	waitPoolIdle(t, s)
	if idle := s.client.PoolStats().IdleConns; idle < warmConns {
		t.Fatalf("idle connections = %d, want >= %d", idle, warmConns)
	}
}

// 直接連 Redis（不經過 proxy），用來看 Redis 實際收到什麼
func newDirectClient(t *testing.T) *redis.Client {
	t.Helper()
	opt, err := redis.ParseURL(testenv.Require(t, "TEST_REDIS_URL"))
	if err != nil {
		t.Fatal("TEST_REDIS_URL is not a valid url") // 不印 err：裡面可能有密碼
	}
	c := redis.NewClient(opt)
	t.Cleanup(func() { c.Close() })
	return c
}

// 等到連線池裡沒有正在用的連線（背景的指令做完了）
func waitPoolIdle(t *testing.T, s *RedisStore) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		stats := s.client.PoolStats()
		if stats.IdleConns == stats.TotalConns {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("pool still busy: total %d, idle %d", stats.TotalConns, stats.IdleConns)
		}
		time.Sleep(5 * time.Millisecond)
	}
}
