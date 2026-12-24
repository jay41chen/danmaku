package prometheus

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"go.opentelemetry.io/otel"
	colmetricpb "go.opentelemetry.io/proto/slim/otlp/collector/metrics/v1"
	"google.golang.org/protobuf/proto"

	"github.com/jay41chen/danmaku/server/internal/randx"
)

// otel 的 error handler 和 slog 的 default 都是全域的：這個檔案的 test 不能 t.Parallel

const fakeToken = "fake-t0ken-for-test"

type pushedRequest struct {
	path string
	auth string
	body []byte
}

// 假的 OTLP 接收端：收到的 request 丟進 channel
func newCollector(t *testing.T) (*httptest.Server, <-chan pushedRequest) {
	t.Helper()
	requests := make(chan pushedRequest, 100)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(r.Body)
		if err != nil {
			t.Errorf("read body: %v", err)
		}
		requests <- pushedRequest{path: r.URL.Path, auth: r.Header.Get("Authorization"), body: body}
	}))
	t.Cleanup(srv.Close)
	return srv, requests
}

func startTestPush(t *testing.T, endpoint string, interval time.Duration) func(context.Context) error {
	t.Helper()
	previous := otel.GetErrorHandler()
	t.Cleanup(func() { otel.SetErrorHandler(previous) })
	stop, err := startPush(endpoint, interval)
	if err != nil {
		t.Fatalf("startPush() error = %v", err)
	}
	// test 中途失敗時也要停掉；已經停過的話回的 error 不用管
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
		defer cancel()
		_ = stop(ctx)
	})
	return stop
}

func stopWithin(t *testing.T, stop func(context.Context) error, d time.Duration) error {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), d)
	defer cancel()
	return stop(ctx)
}

// stop 回來時 request 應該已經在 channel 裡，不用等
func receivedRequest(t *testing.T, requests <-chan pushedRequest) pushedRequest {
	t.Helper()
	select {
	case r := <-requests:
		return r
	default:
		t.Fatal("no push received")
		return pushedRequest{}
	}
}

// 回傳這次推送裡 worker_panics_total{worker} 的值和 resource 的 service.instance.id
func workerPanicsIn(t *testing.T, body []byte, worker string) (value float64, instanceID string) {
	t.Helper()
	var req colmetricpb.ExportMetricsServiceRequest
	if err := proto.Unmarshal(body, &req); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	found := false
	for _, rm := range req.GetResourceMetrics() {
		for _, attr := range rm.GetResource().GetAttributes() {
			if attr.GetKey() == "service.instance.id" {
				instanceID = attr.GetValue().GetStringValue()
			}
		}
		for _, sm := range rm.GetScopeMetrics() {
			for _, m := range sm.GetMetrics() {
				if m.GetName() != "worker_panics_total" {
					continue
				}
				for _, p := range m.GetSum().GetDataPoints() {
					for _, attr := range p.GetAttributes() {
						if attr.GetKey() == "worker" && attr.GetValue().GetStringValue() == worker {
							value, found = p.GetAsDouble(), true
						}
					}
				}
			}
		}
	}
	if !found {
		t.Fatalf("worker_panics_total{worker=%q} not in the push", worker)
	}
	return value, instanceID
}

// metric 是 process 全域的，-count=N 重跑時值會累加：斷言絕對值的 test 每次用自己的 label
func uniqueWorker(prefix string) string {
	return prefix + "_" + randx.URLText(8)
}

// 等下一次推送
func nextRequest(t *testing.T, requests <-chan pushedRequest) pushedRequest {
	t.Helper()
	select {
	case r := <-requests:
		return r
	case <-time.After(5 * time.Second):
		t.Fatal("no push received")
		return pushedRequest{}
	}
}

func TestPush(t *testing.T) {
	t.Run("first push does not wait for the interval", func(t *testing.T) {
		srv, requests := newCollector(t)
		worker := uniqueWorker("push_test_first")
		InitWorkerPanicCount(worker)
		startTestPush(t, srv.URL, time.Hour)

		value, _ := workerPanicsIn(t, nextRequest(t, requests).body, worker)

		if value != 0 {
			t.Errorf("worker_panics_total = %v, want 0", value)
		}
	})

	t.Run("keeps pushing every interval", func(t *testing.T) {
		srv, requests := newCollector(t)
		startTestPush(t, srv.URL, 10*time.Millisecond)

		// 啟動那次只有一個，收到三個代表定時推送有在跑
		for range 3 {
			nextRequest(t, requests)
		}
	})

	t.Run("stop pushes the latest values with the env headers", func(t *testing.T) {
		t.Setenv("OTEL_EXPORTER_OTLP_HEADERS", "Authorization=Basic%20"+fakeToken)
		srv, requests := newCollector(t)
		worker := uniqueWorker("push_test_latest")
		InitWorkerPanicCount(worker)
		// 間隔設很長：啟動那次之後收到的推送只可能來自 stop
		stop := startTestPush(t, srv.URL+"/otlp", time.Hour)
		// 先收掉啟動那次，免得把它當成最後一次
		nextRequest(t, requests)
		WorkerPanic(worker)

		if err := stopWithin(t, stop, 5*time.Second); err != nil {
			t.Fatalf("stop() error = %v", err)
		}

		got := receivedRequest(t, requests)
		if got.path != "/otlp/v1/metrics" {
			t.Errorf("path = %q, want /otlp/v1/metrics", got.path)
		}
		if want := "Basic " + fakeToken; got.auth != want {
			t.Errorf("Authorization = %q, want %q", got.auth, want)
		}
		if value, _ := workerPanicsIn(t, got.body, worker); value != 1 {
			t.Errorf("worker_panics_total = %v, want 1", value)
		}
	})

	t.Run("each start has its own instance id", func(t *testing.T) {
		InitWorkerPanicCount("push_test_instance")
		var ids [2]string
		for i := range ids {
			// 每次啟動用自己的接收端：一次啟動不只推一次，共用的話會讀到上一個的
			srv, requests := newCollector(t)
			stop := startTestPush(t, srv.URL, time.Hour)
			if err := stopWithin(t, stop, 5*time.Second); err != nil {
				t.Fatalf("stop() error = %v", err)
			}
			_, ids[i] = workerPanicsIn(t, nextRequest(t, requests).body, "push_test_instance")
		}

		if ids[0] == "" || ids[0] == ids[1] {
			t.Errorf("service.instance.id = %q then %q, want two different non-empty ids", ids[0], ids[1])
		}
	})

	for _, tc := range []struct {
		name     string
		interval time.Duration
		hangFrom int32 // 第幾個 request 開始卡住
	}{
		{"stop returns by the deadline when the first push hangs", time.Hour, 1},
		{"stop returns by the deadline when the endpoint hangs", 10 * time.Millisecond, 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			logs := captureLogs(t)
			arrived := make(chan struct{}, 100)
			release := make(chan struct{})
			var received atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
				if received.Add(1) < tc.hangFrom {
					return
				}
				arrived <- struct{}{}
				<-release
			}))
			// Cleanup 後進先出：先放掉卡住的 handler，Close 才回得來
			t.Cleanup(srv.Close)
			t.Cleanup(func() { close(release) })
			stop := startTestPush(t, srv.URL, tc.interval)
			// 等到有一次推送卡在路上，再呼叫 stop
			select {
			case <-arrived:
			case <-time.After(5 * time.Second):
				t.Fatal("no push")
			}

			start := time.Now()
			err := stopWithin(t, stop, 200*time.Millisecond)

			// 函式庫自己的 export timeout 是 10 秒，2 秒內回來代表是照 ctx 走
			if took := time.Since(start); took > 2*time.Second {
				t.Errorf("stop() took %v, want about 200ms", took)
			}
			if err == nil {
				t.Error("stop() error = nil, want deadline error")
			}
			// 啟動那次被 stop 取消後會記一行 log：看到它代表那條 goroutine 有結束
			if tc.interval == time.Hour {
				waitForPushFailureLog(t, logs)
			}
		})
	}

	t.Run("failed first push is logged once", func(t *testing.T) {
		logs := captureLogs(t)
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusUnauthorized)
		}))
		t.Cleanup(srv.Close)
		startTestPush(t, srv.URL, time.Hour)

		waitForPushFailureLog(t, logs)
		// 重複的那行會緊接著出現，多等一下再數
		time.Sleep(100 * time.Millisecond)

		if got := strings.Count(logs.String(), "metrics push failed"); got != 1 {
			t.Errorf("push failure logged %d times, want 1: %s", got, logs.String())
		}
	})

	t.Run("rejected push is logged without the token", func(t *testing.T) {
		t.Setenv("OTEL_EXPORTER_OTLP_HEADERS", "Authorization=Basic%20"+fakeToken)
		logs := captureLogs(t)
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusUnauthorized)
		}))
		t.Cleanup(srv.Close)
		stop := startTestPush(t, srv.URL, 10*time.Millisecond)

		waitForPushFailureLog(t, logs)
		err := stopWithin(t, stop, time.Second)

		if strings.Contains(logs.String(), fakeToken) {
			t.Errorf("log contains the token: %s", logs.String())
		}
		if err != nil && strings.Contains(err.Error(), fakeToken) {
			t.Errorf("stop() error contains the token: %v", err)
		}
	})
}

// 把 slog 的 default 換成寫進 buffer，test 結束換回來
func captureLogs(t *testing.T) *lockedBuffer {
	t.Helper()
	logs := &lockedBuffer{}
	previous := slog.Default()
	slog.SetDefault(slog.New(slog.NewJSONHandler(logs, nil)))
	t.Cleanup(func() { slog.SetDefault(previous) })
	return logs
}

func waitForPushFailureLog(t *testing.T, logs *lockedBuffer) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !strings.Contains(logs.String(), "metrics push failed") {
		if time.Now().After(deadline) {
			t.Fatalf("no push failure logged, log = %q", logs.String())
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// slog 由推送的 goroutine 寫、test 讀，要上鎖
type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}
