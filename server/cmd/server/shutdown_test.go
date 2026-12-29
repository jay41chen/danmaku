package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/gorilla/websocket"
)

type stepRecord struct {
	name      string
	ctxErr    error
	remaining time.Duration
}

// 每一步都記下拿到的 ctx；block = true 的步驟像卡住的依賴，等到 ctx 到期才返回
func recordingSteps(records *[]stepRecord, block map[string]bool) shutdownSteps {
	step := func(name string) func(context.Context) error {
		return func(ctx context.Context) error {
			deadline, _ := ctx.Deadline()
			*records = append(*records, stepRecord{name, ctx.Err(), time.Until(deadline)})
			if block[name] {
				<-ctx.Done()
				return ctx.Err()
			}
			return nil
		}
	}
	closeConns := step("close")
	return shutdownSteps{
		drainRequests: step("drain"),
		cutRequests: func() error {
			*records = append(*records, stepRecord{name: "cut"})
			return nil
		},
		closeConns:        func(ctx context.Context) { closeConns(ctx) },
		stopPresence:      step("presence"),
		stopMetricsPush:   step("push"),
		stopMetricsServer: step("metrics_server"),
	}
}

func stepNames(records []stepRecord) string {
	names := make([]string, len(records))
	for i, r := range records {
		names[i] = r.name
	}
	return strings.Join(names, ",")
}

// 用 synctest：時間是假的，可以直接比對剩下的時間，也不會真的等
func TestRunShutdownOrderAndBudgets(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		var records []stepRecord

		// close 像遇到不回 close frame 的 client、presence / push 像卡住的 Redis / 接收端
		err := runShutdown(ctx, recordingSteps(&records, map[string]bool{"close": true, "presence": true, "push": true}))

		if err != nil {
			t.Errorf("err = %v, want nil", err)
		}
		if got := stepNames(records); got != "drain,close,presence,push,metrics_server" {
			t.Fatalf("steps = %q", got)
		}
		early := 10*time.Second - presenceStopTimeout - metricsPushStopTimeout
		for i, want := range []time.Duration{early, early, presenceStopTimeout, metricsPushStopTimeout} {
			if records[i].ctxErr != nil || records[i].remaining != want {
				t.Errorf("%s ctx: err = %v, remaining = %v, want nil and %v", records[i].name, records[i].ctxErr, records[i].remaining, want)
			}
		}
	})
}

// request 排不完：切掉它們，後面的步驟照做、預留的時間還在，最後回傳 error
func TestRunShutdownContinuesAfterDrainFailure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		var records []stepRecord

		err := runShutdown(ctx, recordingSteps(&records, map[string]bool{"drain": true}))

		if !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("err = %v, want deadline exceeded", err)
		}
		if got := stepNames(records); got != "drain,cut,close,presence,push,metrics_server" {
			t.Fatalf("steps = %q", got)
		}
		for _, r := range records[3:] {
			if r.ctxErr != nil || r.remaining <= 0 {
				t.Errorf("%s ctx: err = %v, remaining = %v, want unexpired", r.name, r.ctxErr, r.remaining)
			}
		}
	})
}

// stop 要等 worker 收完尾；等不到就在 ctx 到期時放棄
func TestStartPresenceStopWaitsForWorker(t *testing.T) {
	release := make(chan struct{})
	finished := false
	stop := startPresence(func(ctx context.Context) {
		<-ctx.Done()
		<-release
		finished = true
	})

	shortCtx, cancel := context.WithTimeout(t.Context(), 50*time.Millisecond)
	defer cancel()
	if err := stop(shortCtx); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("stop = %v, want deadline exceeded while the worker is busy", err)
	}

	close(release)
	longCtx, cancelLong := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancelLong()
	if err := stop(longCtx); err != nil || !finished {
		t.Errorf("stop = %v, finished = %v, want nil and true", err, finished)
	}
}

// 跟 main 用同一個建構子起 server；readTimeout 換成短的，test 不用等 5 秒
func startPublicServer(t *testing.T, h http.Handler, readTimeout time.Duration) string {
	t.Helper()
	server := newPublicServer("127.0.0.1:0", h)
	server.ReadTimeout = readTimeout
	ln, err := net.Listen("tcp", server.Addr)
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	go server.Serve(ln)
	t.Cleanup(func() { server.Close() })
	return ln.Addr().String()
}

func TestNewPublicServerTimeouts(t *testing.T) {
	server := newPublicServer(":0", http.NotFoundHandler())
	if server.ReadTimeout != publicReadTimeout || server.IdleTimeout != publicIdleTimeout {
		t.Errorf("ReadTimeout = %v, IdleTimeout = %v", server.ReadTimeout, server.IdleTimeout)
	}
}

// body 只送一半：讀取要在 ReadTimeout 後失敗，不能一直佔著（關機時會卡住整個排空）
func TestPublicServerCutsHalfSentBody(t *testing.T) {
	readErr := make(chan error, 1)
	addr := startPublicServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, err := io.ReadAll(r.Body)
		readErr <- err
	}), 100*time.Millisecond)
	conn, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()
	if _, err := io.WriteString(conn, "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nhalf"); err != nil {
		t.Fatalf("write: %v", err)
	}

	select {
	case err := <-readErr:
		if err == nil {
			t.Error("body read error = nil, want timeout")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("handler is still waiting for the body")
	}
}

// ReadTimeout 只管讀 request：upgrade 之後的 WebSocket 不受影響（走 prod 的 middleware chain）
func TestPublicServerKeepsWebsocketPastReadTimeout(t *testing.T) {
	const readTimeout = 200 * time.Millisecond
	addr := startPublicServer(t, serviceHandler(newTestMux(), nil, "", newTestIPLimiter()), readTimeout)
	conn, resp, err := websocket.DefaultDialer.Dial("ws://"+addr+"/ws", nil)
	if err != nil {
		status := 0
		if resp != nil {
			status = resp.StatusCode
		}
		t.Fatalf("dial: %v (status %d)", err, status)
	}
	defer conn.Close()

	time.Sleep(3 * readTimeout)

	if err := conn.WriteMessage(websocket.TextMessage, []byte(`{"type":"ping"}`)); err != nil {
		t.Fatalf("write: %v", err)
	}
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, data, err := conn.ReadMessage(); err != nil || !strings.Contains(string(data), `"pong"`) {
		t.Fatalf("read = %q, %v, want pong", data, err)
	}
}
