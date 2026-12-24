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
	"testing"
	"time"

	"go.opentelemetry.io/otel"
	colmetricpb "go.opentelemetry.io/proto/slim/otlp/collector/metrics/v1"
	"google.golang.org/protobuf/proto"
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

func TestPush(t *testing.T) {
	t.Run("stop pushes the latest values with the env headers", func(t *testing.T) {
		t.Setenv("OTEL_EXPORTER_OTLP_HEADERS", "Authorization=Basic%20"+fakeToken)
		srv, requests := newCollector(t)
		InitWorkerPanicCount("push_test_latest")
		// 間隔設很長：收到的推送只可能來自 stop
		stop := startTestPush(t, srv.URL+"/otlp", time.Hour)
		WorkerPanic("push_test_latest")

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
		if value, _ := workerPanicsIn(t, got.body, "push_test_latest"); value != 1 {
			t.Errorf("worker_panics_total = %v, want 1", value)
		}
	})

	t.Run("each start has its own instance id", func(t *testing.T) {
		srv, requests := newCollector(t)
		InitWorkerPanicCount("push_test_instance")
		var ids [2]string
		for i := range ids {
			stop := startTestPush(t, srv.URL, time.Hour)
			if err := stopWithin(t, stop, 5*time.Second); err != nil {
				t.Fatalf("stop() error = %v", err)
			}
			_, ids[i] = workerPanicsIn(t, receivedRequest(t, requests).body, "push_test_instance")
		}

		if ids[0] == "" || ids[0] == ids[1] {
			t.Errorf("service.instance.id = %q then %q, want two different non-empty ids", ids[0], ids[1])
		}
	})

	t.Run("stop returns by the deadline when the endpoint hangs", func(t *testing.T) {
		arrived := make(chan struct{}, 100)
		release := make(chan struct{})
		srv := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
			arrived <- struct{}{}
			<-release
		}))
		// Cleanup 後進先出：先放掉卡住的 handler，Close 才回得來
		t.Cleanup(srv.Close)
		t.Cleanup(func() { close(release) })
		stop := startTestPush(t, srv.URL, 10*time.Millisecond)
		// 等到有一次定時推送卡在路上，再呼叫 stop
		select {
		case <-arrived:
		case <-time.After(5 * time.Second):
			t.Fatal("no periodic push")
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
	})

	t.Run("rejected push is logged without the token", func(t *testing.T) {
		t.Setenv("OTEL_EXPORTER_OTLP_HEADERS", "Authorization=Basic%20"+fakeToken)
		logs := &lockedBuffer{}
		previous := slog.Default()
		slog.SetDefault(slog.New(slog.NewJSONHandler(logs, nil)))
		t.Cleanup(func() { slog.SetDefault(previous) })
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusUnauthorized)
		}))
		t.Cleanup(srv.Close)
		stop := startTestPush(t, srv.URL, 10*time.Millisecond)

		deadline := time.Now().Add(5 * time.Second)
		for !strings.Contains(logs.String(), "metrics push failed") {
			if time.Now().After(deadline) {
				t.Fatalf("no push failure logged, log = %q", logs.String())
			}
			time.Sleep(10 * time.Millisecond)
		}
		err := stopWithin(t, stop, time.Second)

		if strings.Contains(logs.String(), fakeToken) {
			t.Errorf("log contains the token: %s", logs.String())
		}
		if err != nil && strings.Contains(err.Error(), fakeToken) {
			t.Errorf("stop() error contains the token: %v", err)
		}
	})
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
