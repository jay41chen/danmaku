package middleware

import (
	"bytes"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestLogging(t *testing.T) {
	var buf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&buf, nil))

	mock := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusMethodNotAllowed)
	})

	handler := Logging(logger)(mock)

	req := httptest.NewRequest(http.MethodPost, "/messages", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	result := buf.String()
	if !strings.Contains(result, `"status":405`) {
		t.Errorf("log missing status 405, got: %s", result)
	}
	if !strings.Contains(result, `"level":"WARN"`) {
		t.Errorf("log missing level WARN, got: %s", result)
	}
	if !strings.Contains(result, `"component":"http"`) {
		t.Errorf("log missing component, got: %s", result)
	}
}

func TestIgnoreMetrics(t *testing.T) {
	var buf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&buf, nil))

	called := false
	mock := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
	})

	handler := Logging(logger)(mock)
	req := httptest.NewRequest(http.MethodGet, "/metrics", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if !called {
		t.Errorf("next handler was not called for /metrics")
	}
	if buf.Len() != 0 {
		t.Errorf("expected no log for /metrics, got: %s", buf.String())
	}
}

func TestLogLevel(t *testing.T) {
	codes := map[int]slog.Level{
		200: slog.LevelInfo,
		101: slog.LevelInfo,
		404: slog.LevelWarn,
		499: slog.LevelWarn,
		500: slog.LevelError,
		503: slog.LevelError,
	}
	for code, expected := range codes {
		if logLevel := determineLogLevel(code); logLevel != expected {
			t.Errorf("determineLogLevel(%d) = %v, expected %v", code, logLevel, expected)
		}
	}
}

// access log 的 client_ip 是 ClientIP middleware 算好的完整 IP
func TestLoggingClientIP(t *testing.T) {
	cases := []struct {
		name       string
		header     string // 要信任的 header；空字串 = 不信任
		headerIP   string
		remoteAddr string
		want       string
	}{
		{"trusted header", "X-Real-IP", "203.0.113.7", "10.0.0.1:5555", "203.0.113.7"},
		{"no trusted header uses RemoteAddr host", "", "203.0.113.7", "10.0.0.1:5555", "10.0.0.1"},
		{"IPv6 is logged in full, not /64", "X-Real-IP", "2001:db8:aaaa:1:2:3:4:5", "10.0.0.1:5555", "2001:db8:aaaa:1:2:3:4:5"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var buf bytes.Buffer
			logger := slog.New(slog.NewJSONHandler(&buf, nil))
			handler := Chain(http.NotFoundHandler(), ClientIP(tc.header), Logging(logger))

			req := httptest.NewRequest(http.MethodGet, "/x", nil)
			req.RemoteAddr = tc.remoteAddr
			req.Header.Set("X-Real-IP", tc.headerIP)
			handler.ServeHTTP(httptest.NewRecorder(), req)

			if want := `"client_ip":"` + tc.want + `"`; !strings.Contains(buf.String(), want) {
				t.Errorf("log missing %s, got: %s", want, buf.String())
			}
		})
	}
}

func TestLoggingWithoutClientIPMiddlewareOmitsAttr(t *testing.T) {
	var buf bytes.Buffer
	handler := Logging(slog.New(slog.NewJSONHandler(&buf, nil)))(http.NotFoundHandler())

	handler.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/x", nil))

	if !strings.Contains(buf.String(), "http request") || strings.Contains(buf.String(), "client_ip") {
		t.Errorf("want an access log without client_ip, got: %s", buf.String())
	}
}
