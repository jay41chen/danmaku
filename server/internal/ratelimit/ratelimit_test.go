package ratelimit

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
)

type fakeLimiter struct {
	allowed    bool
	retryAfter time.Duration
	err        error
	gotKey     string
	gotLimit   int
	gotWindow  time.Duration
}

func (f *fakeLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	f.gotKey, f.gotLimit, f.gotWindow = key, limit, window
	return f.allowed, f.retryAfter, f.err
}

// Allow 一直擋到 ctx 結束才回傳（模擬 Redis 不回應），並記下收到的 ctx 期限
type blockingLimiter struct {
	deadline    time.Time
	hasDeadline bool
}

func (b *blockingLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	b.deadline, b.hasDeadline = ctx.Deadline()
	<-ctx.Done()
	return false, 0, ctx.Err()
}

func newBufLogger() (*slog.Logger, *bytes.Buffer) {
	var buf bytes.Buffer
	return slog.New(slog.NewTextHandler(&buf, nil)), &buf
}

var testRule = Rule{Name: "test:rule", Limit: 5, Window: time.Minute}

func TestRuleKey(t *testing.T) {
	if got := (Rule{Name: "login:username"}).Key("jay"); got != "rl:login:username:jay" {
		t.Errorf("Key = %q, want rl:login:username:jay", got)
	}
}

func TestCheckAllowed(t *testing.T) {
	l := &fakeLimiter{allowed: true}
	logger, buf := newBufLogger()

	ok, retry, err := Check(context.Background(), l, logger, testRule, "v")

	if !ok || retry != 0 || err != nil {
		t.Errorf("got %v / %v / %v, want true / 0 / nil", ok, retry, err)
	}
	if l.gotKey != "rl:test:rule:v" || l.gotLimit != 5 || l.gotWindow != time.Minute {
		t.Errorf("Allow got %q/%d/%v", l.gotKey, l.gotLimit, l.gotWindow)
	}
	if buf.Len() != 0 {
		t.Errorf("unexpected log %q", buf.String())
	}
}

func TestCheckFailsOpenOnError(t *testing.T) {
	rule := Rule{Name: "test:open", Limit: 5, Window: time.Minute}
	l := &fakeLimiter{err: errors.New("redis down")}
	logger, buf := newBufLogger()
	before := promtest.RateLimiterErrorCount(rule.Name)

	ok, retry, err := Check(context.Background(), l, logger, rule, "v")

	if !ok || retry != 0 || err != nil {
		t.Errorf("got %v / %v / %v, want true / 0 / nil", ok, retry, err)
	}
	if got := promtest.RateLimiterErrorCount(rule.Name); got != before+1 {
		t.Errorf("error metric = %v, want %v", got, before+1)
	}
	out := buf.String()
	for _, want := range []string{"rate limiter failed, fail open", "rule=test:open", "key=rl:test:open:v", "redis down"} {
		if !strings.Contains(out, want) {
			t.Errorf("log %q missing %q", out, want)
		}
	}
}

func TestCheckBlockedCountsMetricAndLogsAttrs(t *testing.T) {
	rule := Rule{Name: "test:blocked", Limit: 1, Window: time.Second}
	l := &fakeLimiter{allowed: false, retryAfter: 3 * time.Second}
	logger, buf := newBufLogger()
	before := promtest.RateLimitedCount(rule.Name)

	ok, retry, err := Check(context.Background(), l, logger, rule, "v", "remote_addr", "1.2.3.4")

	if ok || retry != 3*time.Second || err != nil {
		t.Errorf("got %v / %v / %v, want false / 3s / nil", ok, retry, err)
	}
	if got := promtest.RateLimitedCount(rule.Name); got != before+1 {
		t.Errorf("metric = %v, want %v", got, before+1)
	}
	out := buf.String()
	for _, want := range []string{"level=WARN", "rate limited", "rule=test:blocked", "key=rl:test:blocked:v", "remote_addr=1.2.3.4"} {
		if !strings.Contains(out, want) {
			t.Errorf("log %q missing %q", out, want)
		}
	}
}

// Redis 不回應時，Check 要在 checkTimeout 內放棄並 fail open，不能卡住 request
func TestCheckFailsOpenOnTimeout(t *testing.T) {
	l := &blockingLimiter{}
	logger, buf := newBufLogger()

	start := time.Now()
	ok, retry, err := Check(context.Background(), l, logger, testRule, "v")
	elapsed := time.Since(start)

	if !ok || retry != 0 || err != nil {
		t.Errorf("got %v / %v / %v, want true / 0 / nil", ok, retry, err)
	}
	if elapsed < checkTimeout-20*time.Millisecond || elapsed > time.Second {
		t.Errorf("Check took %v, want about %v (< 1s)", elapsed, checkTimeout)
	}
	if !l.hasDeadline {
		t.Fatal("ctx passed to Allow has no deadline")
	}
	if remain := l.deadline.Sub(start); remain > checkTimeout+50*time.Millisecond {
		t.Errorf("deadline = %v after start, want <= ~%v", remain, checkTimeout)
	}
	out := buf.String()
	for _, want := range []string{"rate limiter failed, fail open", "rule=test:rule", "context deadline exceeded"} {
		if !strings.Contains(out, want) {
			t.Errorf("log %q missing %q", out, want)
		}
	}
}

// FailClosed 規則：limiter 出錯時擋下並回 ErrRateLimiterUnavailable
func TestCheckFailsClosedOnError(t *testing.T) {
	rule := Rule{Name: "test:closed", Limit: 5, Window: time.Minute, FailClosed: true}
	l := &fakeLimiter{err: errors.New("redis down")}
	logger, buf := newBufLogger()
	before := promtest.RateLimiterErrorCount(rule.Name)

	ok, retry, err := Check(context.Background(), l, logger, rule, "v")

	if ok || retry != 0 || !errors.Is(err, model.ErrRateLimiterUnavailable) {
		t.Errorf("got %v / %v / %v, want false / 0 / ErrRateLimiterUnavailable", ok, retry, err)
	}
	if got := promtest.RateLimiterErrorCount(rule.Name); got != before+1 {
		t.Errorf("error metric = %v, want %v", got, before+1)
	}
	out := buf.String()
	for _, want := range []string{"rate limiter failed, fail closed", "rule=test:closed", "key=rl:test:closed:v", "redis down"} {
		if !strings.Contains(out, want) {
			t.Errorf("log %q missing %q", out, want)
		}
	}
}

// FailClosed 規則 + Redis 不回應：一樣在 checkTimeout 內放棄，並回 ErrRateLimiterUnavailable
func TestCheckFailsClosedOnTimeout(t *testing.T) {
	rule := Rule{Name: "test:closed:timeout", Limit: 5, Window: time.Minute, FailClosed: true}
	l := &blockingLimiter{}
	logger, buf := newBufLogger()
	before := promtest.RateLimiterErrorCount(rule.Name)

	start := time.Now()
	ok, retry, err := Check(context.Background(), l, logger, rule, "v")
	elapsed := time.Since(start)

	if ok || retry != 0 || !errors.Is(err, model.ErrRateLimiterUnavailable) {
		t.Errorf("got %v / %v / %v, want false / 0 / ErrRateLimiterUnavailable", ok, retry, err)
	}
	if elapsed < checkTimeout-20*time.Millisecond || elapsed > time.Second {
		t.Errorf("Check took %v, want about %v (< 1s)", elapsed, checkTimeout)
	}
	if got := promtest.RateLimiterErrorCount(rule.Name); got != before+1 {
		t.Errorf("error metric = %v, want %v", got, before+1)
	}
	if out := buf.String(); !strings.Contains(out, "rate limiter failed, fail closed") {
		t.Errorf("log %q missing fail closed message", out)
	}
}

// Reset / Refund 共用的假 limiter：記下 key 和 ctx 狀態，可設定回傳的錯，或一直擋到 ctx 結束（3 秒保險，沒期限就會失敗而不是卡住）
type fakeCleanup struct {
	err         error
	block       bool
	gotKey      string
	hasDeadline bool
}

func (f *fakeCleanup) do(ctx context.Context, key string) error {
	f.gotKey = key
	_, f.hasDeadline = ctx.Deadline()
	if f.block {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(3 * time.Second):
			return errors.New("ctx never canceled")
		}
	}
	return f.err
}

// Reset 另外記下呼叫次數和整批 keys
type fakeResetter struct {
	fakeCleanup
	calls   int
	gotKeys []string
}

func (f *fakeResetter) Reset(ctx context.Context, keys []string) error {
	f.calls++
	f.gotKeys = keys
	return f.do(ctx, strings.Join(keys, ","))
}

var testResetRules = []Rule{testRule, {Name: "test:other", Limit: 1, Window: time.Minute}}

type fakeRefunder struct{ fakeCleanup }

func (f *fakeRefunder) Refund(ctx context.Context, key string) error { return f.do(ctx, key) }

func TestResetSendsAllKeysInOneCall(t *testing.T) {
	l := &fakeResetter{}
	logger, buf := newBufLogger()

	Reset(context.Background(), l, logger, testResetRules, "v")

	want := []string{"rl:test:rule:v", "rl:test:other:v"}
	if l.calls != 1 || !slices.Equal(l.gotKeys, want) {
		t.Errorf("calls = %d, keys = %q, want 1, %q", l.calls, l.gotKeys, want)
	}
	if buf.Len() != 0 {
		t.Errorf("unexpected log %q", buf.String())
	}
}

func TestRefundCallsRuleKey(t *testing.T) {
	l := &fakeRefunder{}
	logger, buf := newBufLogger()

	Refund(context.Background(), l, logger, testRule, "v")

	if l.gotKey != "rl:test:rule:v" {
		t.Errorf("key = %q, want rl:test:rule:v", l.gotKey)
	}
	if buf.Len() != 0 {
		t.Errorf("unexpected log %q", buf.String())
	}
}

func TestResetLogsWarnOnError(t *testing.T) {
	l := &fakeResetter{fakeCleanup: fakeCleanup{err: errors.New("redis down")}}
	logger, buf := newBufLogger()

	Reset(context.Background(), l, logger, testResetRules, "v")

	out := buf.String()
	if got := strings.Count(out, "level=WARN"); got != 1 {
		t.Errorf("WARN count = %d, want 1 (log %q)", got, out)
	}
	for _, want := range []string{"rate limit reset failed", `rules="[test:rule test:other]"`, "redis down"} {
		if !strings.Contains(out, want) {
			t.Errorf("log %q missing %q", out, want)
		}
	}
}

func TestRefundLogsWarnOnError(t *testing.T) {
	l := &fakeRefunder{fakeCleanup{err: errors.New("redis down")}}
	logger, buf := newBufLogger()

	Refund(context.Background(), l, logger, testRule, "v")

	out := buf.String()
	for _, want := range []string{"level=WARN", "rate limit refund failed", "rule=test:rule", "redis down"} {
		if !strings.Contains(out, want) {
			t.Errorf("log %q missing %q", out, want)
		}
	}
}

// Redis 不回應時，Reset / Refund 要在 checkTimeout 內放棄並記 warn，不能卡住
func TestResetAndRefundTimeoutWithinBudget(t *testing.T) {
	resetter := &fakeResetter{fakeCleanup: fakeCleanup{block: true}}
	refunder := &fakeRefunder{fakeCleanup{block: true}}
	cases := []struct {
		name string
		f    *fakeCleanup
		run  func(logger *slog.Logger)
		msg  string
		attr string
	}{
		{"reset", &resetter.fakeCleanup, func(logger *slog.Logger) {
			Reset(context.Background(), resetter, logger, testResetRules, "v")
		}, "rate limit reset failed", `rules="[test:rule test:other]"`},
		{"refund", &refunder.fakeCleanup, func(logger *slog.Logger) {
			Refund(context.Background(), refunder, logger, testRule, "v")
		}, "rate limit refund failed", "rule=test:rule"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			logger, buf := newBufLogger()

			start := time.Now()
			tc.run(logger)
			elapsed := time.Since(start)

			if !tc.f.hasDeadline {
				t.Fatal("ctx has no deadline")
			}
			if elapsed < checkTimeout-20*time.Millisecond || elapsed > time.Second {
				t.Errorf("took %v, want about %v (< 1s)", elapsed, checkTimeout)
			}
			if tc.name == "reset" && resetter.calls != 1 {
				t.Errorf("Reset calls = %d, want 1", resetter.calls)
			}
			out := buf.String()
			for _, want := range []string{tc.msg, tc.attr, "context deadline exceeded"} {
				if !strings.Contains(out, want) {
					t.Errorf("log %q missing %q", out, want)
				}
			}
		})
	}
}

// client 取消（request ctx 已取消、limiter 回 Canceled）：不是 limiter 的錯，不記 metric / ERROR，fail open / closed 都回 err
func TestCheckCanceledByClient(t *testing.T) {
	for _, failClosed := range []bool{true, false} {
		name := "fail open"
		if failClosed {
			name = "fail closed"
		}
		t.Run(name, func(t *testing.T) {
			rule := Rule{Name: "test:canceled:" + name, Limit: 5, Window: time.Minute, FailClosed: failClosed}
			l := &fakeLimiter{err: fmt.Errorf("redis: %w", context.Canceled)}
			logger, buf := newBufLogger()
			ctx, cancel := context.WithCancel(context.Background())
			cancel()
			before := promtest.RateLimiterErrorCount(rule.Name)

			ok, retry, err := Check(ctx, l, logger, rule, "v")

			if ok || retry != 0 || !errors.Is(err, context.Canceled) {
				t.Errorf("got %v / %v / %v, want false / 0 / error wrapping context.Canceled", ok, retry, err)
			}
			if errors.Is(err, model.ErrRateLimiterUnavailable) {
				t.Errorf("err = %v, must not be ErrRateLimiterUnavailable", err)
			}
			if got := promtest.RateLimiterErrorCount(rule.Name); got != before {
				t.Errorf("error metric = %v, want unchanged %v", got, before)
			}
			if strings.Contains(buf.String(), "level=ERROR") {
				t.Errorf("unexpected ERROR log %q", buf.String())
			}
		})
	}
}

// 非 client 取消的 limiter 錯誤：維持原本行為（fail open 放行 / fail closed 擋下），記 metric 與 ERROR log
// 兩個情況：(a) request ctx 還活著但錯誤包著 Canceled（不是 client 取消的），(b) request ctx 已取消但錯誤不是 Canceled
func TestCheckNotClientCancelKeepsOriginalBehavior(t *testing.T) {
	canceledCtx := func() context.Context {
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		return ctx
	}
	cases := []struct {
		name string
		ctx  context.Context
		err  error
	}{
		{"live ctx, Canceled error", context.Background(), fmt.Errorf("redis: %w", context.Canceled)},
		{"canceled ctx, other error", canceledCtx(), errors.New("redis down")},
	}
	for _, tc := range cases {
		for _, failClosed := range []bool{false, true} {
			mode := "fail open"
			if failClosed {
				mode = "fail closed"
			}
			t.Run(tc.name+"/"+mode, func(t *testing.T) {
				rule := Rule{Name: "test:notcancel:" + tc.name + ":" + mode, Limit: 5, Window: time.Minute, FailClosed: failClosed}
				logger, buf := newBufLogger()
				before := promtest.RateLimiterErrorCount(rule.Name)

				ok, retry, err := Check(tc.ctx, &fakeLimiter{err: tc.err}, logger, rule, "v")

				if failClosed {
					if ok || retry != 0 || !errors.Is(err, model.ErrRateLimiterUnavailable) {
						t.Errorf("got %v / %v / %v, want false / 0 / ErrRateLimiterUnavailable", ok, retry, err)
					}
				} else if !ok || retry != 0 || err != nil {
					t.Errorf("got %v / %v / %v, want true / 0 / nil", ok, retry, err)
				}
				if got := promtest.RateLimiterErrorCount(rule.Name); got != before+1 {
					t.Errorf("error metric = %v, want %v", got, before+1)
				}
				if !strings.Contains(buf.String(), "level=ERROR") {
					t.Errorf("log %q missing ERROR", buf.String())
				}
			})
		}
	}
}

func TestIPKey(t *testing.T) {
	tests := []struct {
		name string
		ip   string
		want string
	}{
		{"IPv4 unchanged", "1.1.1.1", "1.1.1.1"},
		{"IPv6 masked to /64", "2001:db8:aaaa:1::1", "2001:db8:aaaa:1::/64"},
		{"same /64 shares key", "2001:db8:aaaa:1::2", "2001:db8:aaaa:1::/64"},
		{"different /64 differs", "2001:db8:aaaa:2::1", "2001:db8:aaaa:2::/64"},
		{"uppercase and uncompressed", "2001:DB8:AAAA:1:0:0:0:1", "2001:db8:aaaa:1::/64"},
		{"IPv4-mapped IPv6", "::ffff:1.1.1.1", "1.1.1.1"},
		{"zone stripped", "fe80::1%en0", "fe80::/64"},
		{"unparsable unchanged", "not-an-ip", "not-an-ip"},
		{"empty unchanged", "", ""},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := IPKey(tt.ip); got != tt.want {
				t.Errorf("IPKey(%q) = %q, want %q", tt.ip, got, tt.want)
			}
		})
	}
}
