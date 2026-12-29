package redisstore

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/url"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"

	"github.com/jay41chen/danmaku/server/internal/testenv"
)

func connectError(t *testing.T, rawURL string, timeout time.Duration) error {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), timeout)
	defer cancel()
	_, err := NewRedisStore(t.Context(), rawURL, WithPingContext(ctx))
	if err == nil {
		t.Fatal("NewRedisStore error = nil, want error")
	}
	return err
}

// 每個指令都回 reply 的假 Redis（reply = "" 就完全不回）；連線被 client 關掉時送一個訊號到 closed
func fakeRedisServer(t *testing.T, reply string) (rawURL string, closed <-chan struct{}) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	t.Cleanup(func() { ln.Close() })
	c := make(chan struct{}, 100)
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			t.Cleanup(func() { conn.Close() })
			go func() {
				buf := make([]byte, 4096)
				for {
					n, err := conn.Read(buf)
					if err != nil {
						if errors.Is(err, io.EOF) {
							c <- struct{}{}
						}
						return
					}
					// go-redis 會把幾個指令一起送（pipeline），每個指令（RESP array，'*' 開頭）回一次
					commands := bytes.Count(buf[:n], []byte("*"))
					conn.Write(bytes.Repeat([]byte(reply), commands))
				}
			}()
		}
	}()
	return "redis://" + ln.Addr().String(), c
}

func TestConnectRefusedIsTransient(t *testing.T) {
	if err := connectError(t, "redis://127.0.0.1:1", 2*time.Second); IsPermanentConnectError(err) {
		t.Errorf("refused connection classified as permanent: %v", err)
	}
}

func TestConnectInvalidURLIsPermanent(t *testing.T) {
	if err := connectError(t, "127.0.0.1:1", 2*time.Second); !IsPermanentConnectError(err) {
		t.Errorf("invalid url classified as transient: %v", err)
	}
}

func TestConnectSilentServerHonoursPingDeadline(t *testing.T) {
	raw, _ := fakeRedisServer(t, "")
	start := time.Now()
	err := connectError(t, raw, 200*time.Millisecond)
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Errorf("elapsed = %v, want about 200ms", elapsed)
	}
	if IsPermanentConnectError(err) {
		t.Errorf("timeout classified as permanent: %v", err)
	}
}

// 伺服器回拒絕 = 永久錯誤（LOADING、連線數滿了、MASTERDOWN 例外）；ping 失敗時要把 client 關掉，這個函式會被重試
func TestConnectServerRepliesAndClientIsClosed(t *testing.T) {
	cases := []struct {
		name  string
		reply string
		want  bool
	}{
		{"wrong password", "-WRONGPASS invalid username-password pair\r\n", true},
		{"loading", "-LOADING Redis is loading the dataset in memory\r\n", false},
		{"max clients", "-ERR max number of clients reached\r\n", false},
		{"master down", "-MASTERDOWN Link with MASTER is down and replica-serve-stale-data is set to 'no'.\r\n", false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			raw, closed := fakeRedisServer(t, tc.reply)
			err := connectError(t, raw, 2*time.Second)
			var redisErr redis.Error
			if !errors.As(err, &redisErr) {
				t.Fatalf("err = %v, want a redis server error", err)
			}
			if got := IsPermanentConnectError(err); got != tc.want {
				t.Errorf("permanent = %v, want %v (%v)", got, tc.want, err)
			}
			select {
			case <-closed:
			case <-time.After(2 * time.Second):
				t.Error("connection was not closed after the failed ping")
			}
		})
	}
}

// 真的 Redis：DB 編號超出範圍是永久錯誤
func TestConnectBadDBNumberIsPermanent(t *testing.T) {
	u, err := url.Parse(testenv.Require(t, "TEST_REDIS_URL"))
	if err != nil {
		t.Fatal("TEST_REDIS_URL is not a valid url") // 不印 err：裡面可能有密碼
	}
	u.Path = "/999999"
	if err := connectError(t, u.String(), 2*time.Second); !IsPermanentConnectError(err) {
		t.Errorf("bad db number classified as transient: %v", err)
	}
}
