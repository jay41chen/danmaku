package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/url"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/testenv"
)

var errPermanent = errors.New("permanent")

func isTestPermanent(err error) bool { return errors.Is(err, errPermanent) }

var testWaitPolicy = waitPolicy{interval: 10 * time.Millisecond, limit: 200 * time.Millisecond, attemptTimeout: 50 * time.Millisecond}

func TestWaitForDependencySucceedsOnThirdAttempt(t *testing.T) {
	calls := 0
	err := waitForDependency("x", testWaitPolicy, func(context.Context) error {
		calls++
		if calls < 3 {
			return errors.New("refused")
		}
		return nil
	}, isTestPermanent)

	if err != nil || calls != 3 {
		t.Errorf("err = %v, calls = %d, want nil and 3", err, calls)
	}
}

func TestWaitForDependencyPermanentErrorReturnsAtOnce(t *testing.T) {
	calls := 0
	err := waitForDependency("x", testWaitPolicy, func(context.Context) error {
		calls++
		return errPermanent
	}, isTestPermanent)

	if !errors.Is(err, errPermanent) || calls != 1 {
		t.Errorf("err = %v, calls = %d, want permanent and 1", err, calls)
	}
}

func TestWaitForDependencyGivesUpAtLimit(t *testing.T) {
	refused := errors.New("refused")
	calls := 0
	start := time.Now()
	err := waitForDependency("x", testWaitPolicy, func(context.Context) error {
		calls++
		return refused
	}, isTestPermanent)

	if elapsed := time.Since(start); elapsed < testWaitPolicy.limit || elapsed > testWaitPolicy.limit+time.Second {
		t.Errorf("elapsed = %v, want about %v", elapsed, testWaitPolicy.limit)
	}
	if !errors.Is(err, refused) || calls < 3 {
		t.Errorf("err = %v, calls = %d, want the last error after several attempts", err, calls)
	}
}

// 一次嘗試卡住：它有自己的期限，而且不能超過總上限
func TestWaitForDependencyBoundsEachAttempt(t *testing.T) {
	policy := waitPolicy{interval: 10 * time.Millisecond, limit: 100 * time.Millisecond, attemptTimeout: time.Hour}
	start := time.Now()
	err := waitForDependency("x", policy, func(ctx context.Context) error {
		<-ctx.Done()
		return ctx.Err()
	}, isTestPermanent)

	if err == nil || time.Since(start) > time.Second {
		t.Errorf("err = %v after %v, want an error at about %v", err, time.Since(start), policy.limit)
	}
}

// Redis 晚一點才開始聽：等得到
func TestConnectRedisWaitsForLateServer(t *testing.T) {
	u, err := url.Parse(testenv.Require(t, "TEST_REDIS_URL"))
	if err != nil {
		t.Fatal("TEST_REDIS_URL is not a valid url") // 不印 err：裡面可能有密碼
	}
	target := u.Host
	// 先佔一個 port 再放掉，拿到「現在沒人聽」的位址
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	addr := ln.Addr().String()
	ln.Close()
	u.Host = addr

	listening := make(chan net.Listener, 1)
	go func() {
		defer close(listening)
		time.Sleep(300 * time.Millisecond)
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			t.Errorf("listen late: %v", err)
			return
		}
		listening <- ln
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
			go func() { io.Copy(server, client); server.Close() }()
			go func() { io.Copy(client, server); client.Close() }()
		}
	}()

	// 用 t.Context()：store 的背景 goroutine 跟著 test 結束
	store, err := connectRedis(t.Context(), u.String(), waitPolicy{interval: 50 * time.Millisecond, limit: 10 * time.Second, attemptTimeout: time.Second})
	if ln := <-listening; ln != nil {
		defer ln.Close()
	}
	if err != nil {
		t.Fatalf("connectRedis: %v", err)
	}
	if err := store.CheckHealth(t.Context()); err != nil {
		t.Errorf("CheckHealth: %v", err)
	}
}
