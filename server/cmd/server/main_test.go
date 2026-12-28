package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/jay41chen/danmaku/server/internal/config"
	"github.com/jay41chen/danmaku/server/internal/handler"
	"github.com/jay41chen/danmaku/server/internal/loadtiming"
	"github.com/jay41chen/danmaku/server/internal/logging"
	"github.com/jay41chen/danmaku/server/internal/pgstore"
	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
	"github.com/jay41chen/danmaku/server/internal/ratelimit"
	"github.com/jay41chen/danmaku/server/internal/redisstore"
)

// 路由表的 test：走真的 registerRoutes，只把 handler 的依賴換成假的
// 每個 case 只驗「route 怎麼接」（method、要不要登入），不驗 handler 內部邏輯（那是 handler 自己的 test）

// 只要有 CheckHealth 就符合 handler 的 healthChecker
type healthyDB struct{}

func (healthyDB) CheckHealth(ctx context.Context) error { return nil }

// 同 healthyDB：只要有 CheckHealth 就符合 healthChecker
type healthyRedis struct{}

func (healthyRedis) CheckHealth(ctx context.Context) error { return nil }

// 一律驗證失敗的 parser：只用來確認「沒帶 / 帶了壞 token」會被擋
type rejectAllParser struct{}

func (rejectAllParser) ParseAccessToken(token string) (int64, error) {
	return 0, errors.New("invalid token")
}

func newTestMux() *http.ServeMux {
	mux := http.NewServeMux()
	registerRoutes(mux, rejectAllParser{}, appHandlers{
		messages: handler.NewMessageHandler(nil),
		rooms:    handler.NewRoomHandler(nil),
		roles:    handler.NewRoleHandler(nil),
		health:   handler.NewHealthHandler(healthyDB{}, healthyRedis{}),
		auth:     handler.NewAuthHandler(nil, ""),
		ws:       handler.NewWebsocketHandler(nil, nil, nil, nil),
	})
	return mux
}

func TestRoutes(t *testing.T) {
	mux := newTestMux()

	// method 不對由 mux 回 405（handler 沒有自己檢查了）
	t.Run("wrong method returns 405", func(t *testing.T) {
		cases := []struct{ method, path string }{
			{http.MethodGet, "/login"},
			{http.MethodGet, "/register"},
			{http.MethodGet, "/refresh"},
			{http.MethodGet, "/logout"},
			{http.MethodPost, "/healthcheck"},
			{http.MethodPost, "/ws"},
			{http.MethodPut, "/rooms/abc/messages"},
		}
		for _, tc := range cases {
			req := httptest.NewRequest(tc.method, tc.path, nil)
			rec := httptest.NewRecorder()

			mux.ServeHTTP(rec, req)

			if rec.Code != http.StatusMethodNotAllowed {
				t.Errorf("%s %s status = %d, want %d", tc.method, tc.path, rec.Code, http.StatusMethodNotAllowed)
			}
		}
	})

	t.Run("healthcheck is public and reaches handler", func(t *testing.T) {
		for _, method := range []string{http.MethodGet, http.MethodHead} {
			req := httptest.NewRequest(method, "/healthcheck", nil)
			rec := httptest.NewRecorder()

			mux.ServeHTTP(rec, req)

			if rec.Code != http.StatusOK {
				t.Errorf("%s /healthcheck status = %d, want %d", method, rec.Code, http.StatusOK)
			}
		}
	})

	t.Run("ping is public and reaches handler", func(t *testing.T) {
		for _, method := range []string{http.MethodGet, http.MethodHead} {
			req := httptest.NewRequest(method, "/ping", nil)
			rec := httptest.NewRecorder()

			mux.ServeHTTP(rec, req)

			if rec.Code != http.StatusNoContent {
				t.Errorf("%s /ping status = %d, want %d", method, rec.Code, http.StatusNoContent)
			}
		}
	})

	// /metrics 只在內部 port；公開 port 上跟任何不存在的路徑一樣
	t.Run("metrics is not on the public mux", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/metrics", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusNotFound {
			t.Errorf("GET /metrics status = %d, want %d", rec.Code, http.StatusNotFound)
		}
	})

	// /messages 已下架：公開的 tombstone，任何 method、沒帶 token 都是 410（不是 401）
	t.Run("/messages is gone for any method without token", func(t *testing.T) {
		for _, method := range []string{http.MethodGet, http.MethodPost, http.MethodPut, http.MethodDelete} {
			req := httptest.NewRequest(method, "/messages", nil)
			rec := httptest.NewRecorder()

			mux.ServeHTTP(rec, req)

			if rec.Code != http.StatusGone {
				t.Errorf("%s /messages status = %d, want %d", method, rec.Code, http.StatusGone)
			}
			var resp struct {
				Error struct{ Code, Message string } `json:"error"`
			}
			if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil || resp.Error.Code != "gone" {
				t.Errorf("%s /messages body = %q, want error code gone", method, rec.Body.String())
			}
			if !strings.Contains(rec.Body.String(), "/rooms/{public_id}/messages") {
				t.Errorf("%s /messages body = %q, want it to point to /rooms/{public_id}/messages", method, rec.Body.String())
			}
		}
	})
	// pattern 不帶結尾斜線 = 只比對完全相同的路徑
	t.Run("GET /messages/ returns 404", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/messages/", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusNotFound {
			t.Errorf("GET /messages/ status = %d, want %d", rec.Code, http.StatusNotFound)
		}
	})
	// 下面這些 401 case 自己 recover：RequireAuth 還沒實作時會 panic，
	// 不 recover 的話 panic 會中斷整個 test binary
	t.Run("POST /rooms/{id}/messages without token returns 401", func(t *testing.T) {
		defer func() {
			if r := recover(); r != nil {
				t.Fatalf("RequireAuth panicked (not implemented yet?): %v", r)
			}
		}()
		req := httptest.NewRequest(http.MethodPost, "/rooms/abc/messages", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Errorf("POST /rooms/abc/messages status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})
	// POST /rooms 同樣要登入：handler 自己的 test 只能測「拿到 user id 之後怎麼處理」，
	// 擋不住有人把 r.post 改成 r.publicPost，只有這層 mux 的 test 能鎖住這個接法
	t.Run("POST /rooms without token returns 401", func(t *testing.T) {
		defer func() {
			if r := recover(); r != nil {
				t.Fatalf("RequireAuth panicked (not implemented yet?): %v", r)
			}
		}()
		req := httptest.NewRequest(http.MethodPost, "/rooms", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Errorf("POST /rooms status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})
	// 帶了 token 就要驗：messages GET 包了 OptionalAuth，壞 token 回 401；
	// 若被改成 publicGet 會直接進 handler（不是 401）
	t.Run("GET /rooms/{id}/messages with invalid token returns 401", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/rooms/abc/messages", nil)
		req.Header.Set("Authorization", "Bearer x")
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Errorf("GET /rooms/abc/messages with bad token status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})
	t.Run("GET /me/rooms without token returns 401", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/me/rooms", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Errorf("GET /me/rooms status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})
	// 這個 mux 的 RoomHandler 沒有 DB：帶壞的 limit 讓 handler 在碰 DB 前就回 400，
	// 400 代表請求通過了 auth、進到 handler（公開）
	t.Run("GET /rooms without token is public", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/rooms?limit=abc", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusBadRequest {
			t.Errorf("GET /rooms?limit=abc status = %d, want %d", rec.Code, http.StatusBadRequest)
		}
	})
	// 房間角色的四條 route 都要登入（守 r.put / r.delete / r.get 的接法）
	t.Run("room role routes without token return 401", func(t *testing.T) {
		cases := []struct{ method, path string }{
			{http.MethodPut, "/rooms/abcDEF12345/roles/5"},
			{http.MethodDelete, "/rooms/abcDEF12345/roles/5"},
			{http.MethodGet, "/rooms/abcDEF12345/roles"},
			{http.MethodGet, "/rooms/abcDEF12345/me"},
		}
		for _, tc := range cases {
			rec := httptest.NewRecorder()
			mux.ServeHTTP(rec, httptest.NewRequest(tc.method, tc.path, nil))
			if rec.Code != http.StatusUnauthorized {
				t.Errorf("%s %s status = %d, want %d", tc.method, tc.path, rec.Code, http.StatusUnauthorized)
			}
		}
	})
	t.Run("GET /me without token returns 401", func(t *testing.T) {
		defer func() {
			if r := recover(); r != nil {
				t.Fatalf("RequireAuth panicked (not implemented yet?): %v", r)
			}
		}()
		req := httptest.NewRequest(http.MethodGet, "/me", nil)
		rec := httptest.NewRecorder()

		mux.ServeHTTP(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Errorf("GET /me status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})
}

// 內部 port 只開 /metrics，API 的 route 一條都不能出現在這裡
func TestMetricsMux(t *testing.T) {
	mux := newMetricsMux()

	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/metrics", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /metrics status = %d, want %d", rec.Code, http.StatusOK)
	}
	for _, name := range []string{"go_goroutines", "websocket_connections_active"} {
		if !strings.Contains(rec.Body.String(), name) {
			t.Errorf("GET /metrics body is missing %q", name)
		}
	}

	for _, path := range []string{"/healthcheck", "/rooms", "/"} {
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))
		if rec.Code != http.StatusNotFound {
			t.Errorf("GET %s status = %d, want %d", path, rec.Code, http.StatusNotFound)
		}
	}
}

// 給不測限流的 test 用：預設上限，這些 test 送的 request 遠少於 burst
func newTestIPLimiter() *ratelimit.IPLimiter {
	return ratelimit.NewIPLimiter(config.DefaultAPIRatePerIP, config.DefaultAPIBurstPerIP)
}

// 守「接線」：走 serviceHandler 的真 chain，確認 HttpMetrics 的 path / method label 真的用了轉換後的值
// internal/middleware 的 table test 只測得到 getRoutePath / getMethod 本身，抓不到
// 有人在 HttpMetrics 和 mux 之間插了會複製 request 的 middleware（會讓全部變 unmatched）
// metric 是全域的、跨 test 累加，所以只比 before/after 的差值
func TestServiceHandlerMetricsUseRoutePattern(t *testing.T) {
	h := serviceHandler(newTestMux(), nil, "", newTestIPLimiter())

	tests := []struct {
		name       string
		path       string
		wantStatus int
		wantLabel  string
	}{
		{"matched route uses pattern", "/healthcheck", http.StatusOK, "/healthcheck"},
		{"unknown route is unmatched", "/no-such-route-xyz", http.StatusNotFound, "unmatched"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			countBefore := promtest.HTTPRequestCount(http.MethodGet, tt.wantLabel, tt.wantStatus)
			histBefore := promtest.HTTPRequestDurationCount(http.MethodGet, tt.wantLabel)

			req := httptest.NewRequest(http.MethodGet, tt.path, nil)
			rec := httptest.NewRecorder()
			h.ServeHTTP(rec, req)

			if rec.Code != tt.wantStatus {
				t.Fatalf("GET %s status = %d, want %d", tt.path, rec.Code, tt.wantStatus)
			}
			if got := promtest.HTTPRequestCount(http.MethodGet, tt.wantLabel, tt.wantStatus) - countBefore; got != 1 {
				t.Errorf("request count delta for {GET, %s, %d} = %v, want 1", tt.wantLabel, tt.wantStatus, got)
			}
			if got := promtest.HTTPRequestDurationCount(http.MethodGet, tt.wantLabel) - histBefore; got != 1 {
				t.Errorf("duration sample count delta for {GET, %s} = %d, want 1", tt.wantLabel, got)
			}
		})
	}

	// 這個 case 的 URL path（/rooms/abc/messages）≠ pattern path（/rooms/{public_id}/messages）
	// 能分辨 label 用的是 pattern 還是 r.URL.Path（healthcheck 的 URL path 跟 pattern 一樣，分不出來）
	// 沒帶 Authorization，RequireAuth 在進 handler 前就擋掉，不會碰到 nil 的依賴
	t.Run("URL path differs from pattern uses pattern", func(t *testing.T) {
		const label = "/rooms/{public_id}/messages"
		countBefore := promtest.HTTPRequestCount(http.MethodPost, label, http.StatusUnauthorized)
		histBefore := promtest.HTTPRequestDurationCount(http.MethodPost, label)

		req := httptest.NewRequest(http.MethodPost, "/rooms/abc/messages", nil)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("POST /rooms/abc/messages status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
		if got := promtest.HTTPRequestCount(http.MethodPost, label, http.StatusUnauthorized) - countBefore; got != 1 {
			t.Errorf("request count delta for {POST, %s, 401} = %v, want 1", label, got)
		}
		if got := promtest.HTTPRequestDurationCount(http.MethodPost, label) - histBefore; got != 1 {
			t.Errorf("duration sample count delta for {POST, %s} = %d, want 1", label, got)
		}
	})

	// 非標準 method 歸成 "other"，不能讓 client 決定 label 的值；mux 對 /healthcheck 回 405，所以 path 是 unmatched
	t.Run("non-standard method is labeled other", func(t *testing.T) {
		countBefore := promtest.HTTPRequestCount("other", "unmatched", http.StatusMethodNotAllowed)
		histBefore := promtest.HTTPRequestDurationCount("other", "unmatched")

		req := httptest.NewRequest("FOOBAR123", "/healthcheck", nil)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)

		if rec.Code != http.StatusMethodNotAllowed {
			t.Fatalf("FOOBAR123 /healthcheck status = %d, want %d", rec.Code, http.StatusMethodNotAllowed)
		}
		if got := promtest.HTTPRequestCount("other", "unmatched", http.StatusMethodNotAllowed) - countBefore; got != 1 {
			t.Errorf("request count delta for {other, unmatched, 405} = %v, want 1", got)
		}
		if got := promtest.HTTPRequestDurationCount("other", "unmatched") - histBefore; got != 1 {
			t.Errorf("duration sample count delta for {other, unmatched} = %d, want 1", got)
		}
	})
}

// 守「接線」：真 chain 的 access log 同時帶 request_id 和 client_ip
// （ClientIP 不能害 route pattern 變 unmatched，由上面的 TestServiceHandlerMetricsUseRoutePattern 守）
func TestServiceHandlerAccessLogHasRequestIDAndClientIP(t *testing.T) {
	var buf bytes.Buffer
	prev := slog.Default()
	// request_id 是 ContextHandler 從 context 補上的，跟 prod 一樣要包這層
	slog.SetDefault(slog.New(logging.NewContextHandler(slog.NewJSONHandler(&buf, nil))))
	t.Cleanup(func() { slog.SetDefault(prev) })

	// serviceHandler 建立時就抓 slog.Default()，要在 SetDefault 之後呼叫
	h := serviceHandler(newTestMux(), nil, "X-Real-IP", newTestIPLimiter())
	req := httptest.NewRequest(http.MethodGet, "/healthcheck", nil)
	req.Header.Set("X-Real-IP", "203.0.113.7")
	req.Header.Set("X-Request-ID", "req-abc")
	h.ServeHTTP(httptest.NewRecorder(), req)

	var line map[string]any
	if err := json.Unmarshal(buf.Bytes(), &line); err != nil {
		t.Fatalf("want exactly one JSON log line, got %q: %v", buf.String(), err)
	}
	if line["msg"] != "http request" || line["request_id"] != "req-abc" || line["client_ip"] != "203.0.113.7" {
		t.Errorf("access log = %q, want http request with request_id=req-abc client_ip=203.0.113.7", buf.String())
	}
}

type fakeLimiter struct {
	delay  time.Duration
	err    error
	resets int
}

func (f *fakeLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	time.Sleep(f.delay)
	return true, 0, f.err
}
func (f *fakeLimiter) Reset(ctx context.Context, keys []string) error { f.resets++; return nil }
func (f *fakeLimiter) Refund(ctx context.Context, key string) error   { return nil }

type fakePublisher struct {
	delay time.Duration
	err   error
	got   []string
}

func (f *fakePublisher) Publish(ctx context.Context, roomID, msg string) error {
	time.Sleep(f.delay)
	f.got = append(f.got, roomID+":"+msg)
	return f.err
}

// 壓測計時 wrapper：每次呼叫記一筆耗時（錯誤另外計數），並且原樣轉給底下的實作
func TestTimedLimiterAndPublisherObserve(t *testing.T) {
	lh, ph := loadtiming.NewHistogram(), loadtiming.NewHistogram()
	fl := &fakeLimiter{delay: 3 * time.Millisecond}
	var lim messageLimiterAPI = timedLimiter{messageLimiterAPI: fl, hist: lh}
	for range 2 {
		if ok, _, err := lim.Allow(context.Background(), "k", 1, time.Second); !ok || err != nil {
			t.Fatalf("Allow = %v, %v; want passthrough true, nil", ok, err)
		}
	}
	lim.Reset(context.Background(), []string{"k"}) // 沒覆寫的方法照轉給底下
	fl.err = errors.New("redis down")
	if _, _, err := lim.Allow(context.Background(), "k", 1, time.Second); err == nil {
		t.Error("Allow error was swallowed")
	}
	snap := lh.Drain()
	if snap.Count != 3 || snap.Errors != 1 || fl.resets != 1 || snap.SumMs < 8 {
		t.Errorf("limiter hist count/errors = %d/%d resets = %d sum = %.1fms, want 3/1, 1, >= 9ms of sleeps", snap.Count, snap.Errors, fl.resets, snap.SumMs)
	}

	fp := &fakePublisher{delay: 2 * time.Millisecond}
	var pub messagePublisherAPI = timedPublisher{messagePublisherAPI: fp, hist: ph}
	if err := pub.Publish(context.Background(), "room", "m"); err != nil || len(fp.got) != 1 || fp.got[0] != "room:m" {
		t.Fatalf("Publish passthrough: err = %v got = %v", err, fp.got)
	}
	fp.err = errors.New("boom")
	if err := pub.Publish(context.Background(), "room", "m"); err == nil {
		t.Error("Publish error was swallowed")
	}
	snap = ph.Drain()
	if snap.Count != 2 || snap.Errors != 1 || snap.SumMs < 3.5 {
		t.Errorf("publish hist count/errors = %d/%d sum = %.1fms, want 2/1, >= 4ms", snap.Count, snap.Errors, snap.SumMs)
	}
}

// 沒開 LOADTEST_TIMING_LOG：原封不動回傳 db / redis，沒有任何 wrapper（也不會啟動背景 goroutine，nil 的 db 不會被碰到）
func TestMessageDepsForTimingOffIsUnwrapped(t *testing.T) {
	var db *pgstore.DBStore
	var rs *redisstore.RedisStore
	d := messageDepsFor(db, rs, false)
	if _, ok := d.store.(*pgstore.DBStore); !ok {
		t.Errorf("store = %T, want the bare *pgstore.DBStore", d.store)
	}
	if _, ok := d.publisher.(*redisstore.RedisStore); !ok {
		t.Errorf("publisher = %T, want the bare *redisstore.RedisStore", d.publisher)
	}
	if _, ok := d.limiter.(*redisstore.RedisStore); !ok {
		t.Errorf("limiter = %T, want the bare *redisstore.RedisStore", d.limiter)
	}
}

// 守「接線」：per-IP 限流在真 chain 裡的位置。每個 subtest 用自己的 limiter；rate 很小，test 期間補不到一個
func TestServiceHandlerRateLimitsPerIP(t *testing.T) {
	const origin = "https://a.com"
	newHandler := func(burst int) http.Handler {
		return serviceHandler(newTestMux(), []string{origin}, "X-Real-IP", ratelimit.NewIPLimiter(0.001, burst))
	}
	send := func(h http.Handler, method, path, ip string, headers ...string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, nil)
		req.Header.Set("X-Real-IP", ip)
		req.Header.Set("Origin", origin)
		for i := 0; i+1 < len(headers); i += 2 {
			req.Header.Set(headers[i], headers[i+1])
		}
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}
	const ip = "203.0.113.7"

	t.Run("over the limit gets 429 with Retry-After, code and CORS header", func(t *testing.T) {
		h := newHandler(1)
		if rec := send(h, http.MethodGet, "/ping", ip); rec.Code != http.StatusNoContent {
			t.Fatalf("first status = %d, want %d", rec.Code, http.StatusNoContent)
		}
		countBefore := promtest.HTTPRequestCount(http.MethodGet, "unmatched", http.StatusTooManyRequests)

		rec := send(h, http.MethodGet, "/ping", ip)

		if rec.Code != http.StatusTooManyRequests {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusTooManyRequests)
		}
		if got := rec.Header().Get("Retry-After"); got != "1000" {
			t.Errorf("Retry-After = %q, want 1000", got)
		}
		if got := rec.Header().Get("Access-Control-Allow-Origin"); got != origin {
			t.Errorf("Access-Control-Allow-Origin = %q, want %q", got, origin)
		}
		if got := rec.Header().Get("Access-Control-Expose-Headers"); got != "Retry-After, Has-More" {
			t.Errorf("Access-Control-Expose-Headers = %q, want Retry-After, Has-More", got)
		}
		var resp struct {
			Error struct{ Code string } `json:"error"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil || resp.Error.Code != "rate_limited" {
			t.Errorf("body = %q, want error code rate_limited", rec.Body.String())
		}
		if got := promtest.HTTPRequestCount(http.MethodGet, "unmatched", http.StatusTooManyRequests) - countBefore; got != 1 {
			t.Errorf("request count delta for {GET, unmatched, 429} = %v, want 1", got)
		}
	})

	t.Run("healthcheck is never limited", func(t *testing.T) {
		h := newHandler(1)
		send(h, http.MethodGet, "/ping", ip) // 把 bucket 用光
		for _, method := range []string{http.MethodGet, http.MethodHead, http.MethodGet} {
			if rec := send(h, method, "/healthcheck", ip); rec.Code != http.StatusOK {
				t.Errorf("%s /healthcheck status = %d, want %d", method, rec.Code, http.StatusOK)
			}
		}
	})

	t.Run("IPv6 addresses share a bucket per /64", func(t *testing.T) {
		h := newHandler(1)
		send(h, http.MethodGet, "/ping", "2001:db8:aaaa:1::1")
		if rec := send(h, http.MethodGet, "/ping", "2001:db8:aaaa:1:ffff::2"); rec.Code != http.StatusTooManyRequests {
			t.Errorf("same /64 status = %d, want %d", rec.Code, http.StatusTooManyRequests)
		}
		if rec := send(h, http.MethodGet, "/ping", "2001:db8:aaaa:2::1"); rec.Code != http.StatusNoContent {
			t.Errorf("other /64 status = %d, want %d", rec.Code, http.StatusNoContent)
		}
	})

	t.Run("preflight costs nothing", func(t *testing.T) {
		h := newHandler(1)
		for range 3 {
			rec := send(h, http.MethodOptions, "/ping", ip, "Access-Control-Request-Method", http.MethodGet)
			if rec.Code != http.StatusNoContent || rec.Header().Get("Access-Control-Allow-Methods") == "" {
				t.Fatalf("preflight status = %d, headers = %v", rec.Code, rec.Header())
			}
		}
		if rec := send(h, http.MethodGet, "/ping", ip); rec.Code != http.StatusNoContent {
			t.Errorf("GET after preflights status = %d, want %d", rec.Code, http.StatusNoContent)
		}
	})

	// 沒帶 upgrade header：進到 handler 的話會是 upgrade 失敗的 4xx，不是 429
	t.Run("/ws is limited before upgrade", func(t *testing.T) {
		h := newHandler(1)
		send(h, http.MethodGet, "/ping", ip)
		rec := send(h, http.MethodGet, "/ws", ip,
			"Connection", "Upgrade", "Upgrade", "websocket", "Sec-WebSocket-Version", "13", "Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
		if rec.Code != http.StatusTooManyRequests {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusTooManyRequests)
		}
	})
}

// 用 synctest：時間是假的，可以直接比對剩下「剛好 3 秒」，也不會真的等 7 秒
func TestCloseConnsThenPushMetrics(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		var steps []string
		// 像 Hub.CloseAll 遇到不回 close frame 的 client：等到 ctx 到期才返回
		onClose := func(ctx context.Context) {
			<-ctx.Done()
			steps = append(steps, "close")
		}
		var remaining time.Duration
		var pushCtxErr error
		stopPush := func(ctx context.Context) error {
			steps = append(steps, "push")
			deadline, _ := ctx.Deadline()
			remaining, pushCtxErr = time.Until(deadline), ctx.Err()
			return nil
		}

		closeConnsThenPushMetrics(shutdownCtx, onClose, stopPush)

		if got := strings.Join(steps, ","); got != "close,push" {
			t.Errorf("steps = %q, want close,push", got)
		}
		if pushCtxErr != nil || remaining != metricsPushStopTimeout {
			t.Errorf("push ctx: err = %v, remaining = %v, want nil and %v", pushCtxErr, remaining, metricsPushStopTimeout)
		}
	})
}

// 沒設 secret key 要拿到真的 nil interface，use case 才知道功能沒開
func TestCaptchaVerifierFor(t *testing.T) {
	if got := captchaVerifierFor(""); got != nil {
		t.Errorf("captchaVerifierFor(\"\") = %#v, want nil", got)
	}
	if got := captchaVerifierFor("secret-key"); got == nil {
		t.Error("captchaVerifierFor(\"secret-key\") = nil, want a client")
	}
}
