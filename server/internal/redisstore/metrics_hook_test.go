package redisstore

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"syscall"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
	"github.com/jay41chen/danmaku/server/internal/testenv"
	"github.com/redis/go-redis/v9"
)

// 除了最後兩個，都不需要 Redis：直接呼叫 hook，next 用假的
// metric 是 process 全域的：比 before/after 差值，指令名稱每個 test 用自己的

// 假的 Redis 錯誤回覆（跟 go-redis 的 proto.RedisError 一樣實作 redis.Error）
type fakeRedisError string

func (e fakeRedisError) Error() string { return string(e) }
func (fakeRedisError) RedisError()     {}

type metricsCtxKey struct{}

type commandMetrics struct {
	count          uint64
	sum            float64
	timeout, other float64
	emptyKind      float64
}

func readCommandMetrics(cmd string) commandMetrics {
	return commandMetrics{
		count:     promtest.RedisCommandDurationCount(cmd),
		sum:       promtest.RedisCommandDurationSum(cmd),
		timeout:   promtest.RedisCommandErrorCount(cmd, redisErrorTimeout),
		other:     promtest.RedisCommandErrorCount(cmd, redisErrorOther),
		emptyKind: promtest.RedisCommandErrorCount(cmd, ""),
	}
}

// 檢查 cmd 從 before 到現在：幾筆時間、幾次 timeout、幾次 other
func assertCommandMetrics(t *testing.T, cmd string, before commandMetrics, count uint64, timeout, other float64) {
	t.Helper()
	after := readCommandMetrics(cmd)
	if got := after.count - before.count; got != count {
		t.Errorf("%s: duration observations = %d, want %d", cmd, got, count)
	}
	if got := after.timeout - before.timeout; got != timeout {
		t.Errorf("%s: timeout errors = %v, want %v", cmd, got, timeout)
	}
	if got := after.other - before.other; got != other {
		t.Errorf("%s: other errors = %v, want %v", cmd, got, other)
	}
	if got := after.emptyKind - before.emptyKind; got != 0 {
		t.Errorf(`%s: errors with kind "" = %v, want 0 (not counted means not recorded)`, cmd, got)
	}
}

func TestMetricsHookSuccess(t *testing.T) {
	// Given
	const name = "t-success"
	ctx := context.WithValue(t.Context(), metricsCtxKey{}, name)
	cmd := redis.NewStatusCmd(ctx, name)
	before := readCommandMetrics(name)
	calls := 0
	hook := metricsHook{}.ProcessHook(func(gotCtx context.Context, gotCmd redis.Cmder) error {
		calls++
		if gotCtx != ctx || gotCmd != redis.Cmder(cmd) {
			t.Errorf("next got different ctx or cmd")
		}
		return nil
	})

	// When
	err := hook(ctx, cmd)

	// Then
	if err != nil {
		t.Errorf("err = %v, want nil", err)
	}
	if calls != 1 {
		t.Errorf("next called %d times, want 1", calls)
	}
	assertCommandMetrics(t, name, before, 1, 0, 0)
}

func TestMetricsHookMeasuresDuration(t *testing.T) {
	const name = "t-slow"
	before := readCommandMetrics(name)
	hook := metricsHook{}.ProcessHook(func(context.Context, redis.Cmder) error {
		time.Sleep(20 * time.Millisecond)
		return nil
	})

	hook(t.Context(), redis.NewCmd(t.Context(), name))

	if got := readCommandMetrics(name).sum - before.sum; got < 0.02 {
		t.Errorf("duration sum grew by %v seconds, want >= 0.02", got)
	}
}

func TestMetricsHookFailure(t *testing.T) {
	cases := []struct {
		name           string
		cmd            string
		err            error
		timeout, other float64
	}{
		{"timeout", "t-fail-timeout", context.DeadlineExceeded, 1, 0},
		{"other", "t-fail-other", errors.New("boom"), 0, 1},
		{"not counted", "t-fail-nil-reply", redis.Nil, 0, 0},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			before := readCommandMetrics(tc.cmd)
			hook := metricsHook{}.ProcessHook(func(context.Context, redis.Cmder) error { return tc.err })

			err := hook(t.Context(), redis.NewCmd(t.Context(), tc.cmd))

			if err != tc.err {
				t.Errorf("err = %v, want the one next returned (%v)", err, tc.err)
			}
			assertCommandMetrics(t, tc.cmd, before, 1, tc.timeout, tc.other)
		})
	}
}

func TestMetricsHookPipeline(t *testing.T) {
	cases := []struct {
		name    string
		err     error
		timeout float64
	}{
		{"success", nil, 0},
		{"error counted once", context.DeadlineExceeded, 1},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			const first, second = "t-pipe-a", "t-pipe-b"
			ctx := context.WithValue(t.Context(), metricsCtxKey{}, tc.name)
			cmds := []redis.Cmder{redis.NewCmd(ctx, first), redis.NewStatusCmd(ctx, second)}
			beforePipeline := readCommandMetrics(redisPipelineCmd)
			beforeFirst, beforeSecond := readCommandMetrics(first), readCommandMetrics(second)
			calls := 0
			hook := metricsHook{}.ProcessPipelineHook(func(gotCtx context.Context, got []redis.Cmder) error {
				calls++
				if gotCtx != ctx || len(got) != len(cmds) || got[0] != cmds[0] || got[1] != cmds[1] {
					t.Errorf("next got different ctx or cmds")
				}
				return tc.err
			})

			// When
			err := hook(ctx, cmds)

			// Then
			if err != tc.err {
				t.Errorf("err = %v, want the one next returned (%v)", err, tc.err)
			}
			if calls != 1 {
				t.Errorf("next called %d times, want 1", calls)
			}
			assertCommandMetrics(t, redisPipelineCmd, beforePipeline, 1, tc.timeout, 0)
			assertCommandMetrics(t, first, beforeFirst, 0, 0, 0)
			assertCommandMetrics(t, second, beforeSecond, 0, 0, 0)
		})
	}
}

func TestRedisErrorKind(t *testing.T) {
	canceled, cancel := context.WithCancel(context.Background())
	cancel()
	alive := context.Background()

	cases := []struct {
		name string
		ctx  context.Context
		err  error
		want string
	}{
		{"nil", alive, nil, ""},
		{"deadline", alive, context.DeadlineExceeded, redisErrorTimeout},
		{"wrapped deadline", alive, fmt.Errorf("dial: %w", context.DeadlineExceeded), redisErrorTimeout},
		{"net timeout", alive, &net.OpError{Op: "read", Net: "tcp", Err: os.ErrDeadlineExceeded}, redisErrorTimeout},
		{"connection refused", alive, &net.OpError{Op: "dial", Net: "tcp", Err: os.NewSyscallError("connect", syscall.ECONNREFUSED)}, redisErrorOther},
		{"redis error reply", alive, fakeRedisError("WRONGTYPE Operation against a key holding the wrong kind of value"), redisErrorOther},
		{"client canceled", canceled, context.Canceled, ""},
		{"canceled but ctx alive", alive, context.Canceled, redisErrorOther},
		{"NOSCRIPT", alive, fakeRedisError("NOSCRIPT No matching script. Please use EVAL."), ""},
		{"key absent", alive, redis.Nil, ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := redisErrorKind(tc.ctx, tc.err); got != tc.want {
				t.Errorf("redisErrorKind(%v) = %q, want %q", tc.err, got, tc.want)
			}
		})
	}
}

// 需要真的 Redis：沒設 TEST_REDIS_URL 就 skip
// NewRedisStore 啟動時的 Ping 要被量到：拿掉 AddHook 這裡會紅
func TestNewRedisStoreMeasuresCommands(t *testing.T) {
	url := testenv.Require(t, "TEST_REDIS_URL")
	before := promtest.RedisCommandDurationCount("ping")

	if _, err := NewRedisStore(t.Context(), url); err != nil {
		t.Fatalf("NewRedisStore: %v", err)
	}

	if got := promtest.RedisCommandDurationCount("ping") - before; got < 1 {
		t.Errorf("ping duration observations = %d, want >= 1", got)
	}
}

// 需要真的 Redis：握手不能送 server 不支援的指令，否則每次啟動都記一筆假錯誤
func TestNewRedisStoreHandshakeHasNoClientError(t *testing.T) {
	url := testenv.Require(t, "TEST_REDIS_URL")
	before := readCommandMetrics("client")

	if _, err := NewRedisStore(t.Context(), url); err != nil {
		t.Fatalf("NewRedisStore: %v", err)
	}

	after := readCommandMetrics("client")
	if after.other != before.other || after.timeout != before.timeout {
		t.Errorf("client errors: other +%v, timeout +%v, want 0", after.other-before.other, after.timeout-before.timeout)
	}
}
