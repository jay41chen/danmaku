package hibp

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

const (
	// sample-pass-14 的 SHA-1 以 0 開頭
	testPassword = "sample-pass-14"
	testPrefix   = "0ACFC"
	testSuffix   = "FAC747BDE0CEDACFB94A1FEB309F2BEB9A6"

	otherLine = "0018A45C4D1DEF81644B54AB7F969B88D65:1\r\n"

	shortTimeout = 100 * time.Millisecond
	// 有照 c.timeout 放棄的話，一定遠早於這個時間回來
	maxElapsed = 700 * time.Millisecond
	// 假 server 最多卡這麼久，沒設期限的實作才不會讓測試永遠不結束
	stallLimit = 2 * time.Second
)

// newTestClient 起一個假的 HIBP，回傳連到它的 Client。
func newTestClient(t *testing.T, handler http.HandlerFunc) *Client {
	t.Helper()
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	return NewClient(srv.Client(), srv.URL)
}

// newStallingClient 同 newTestClient，但期限很短；handler 呼叫 stall() 就卡住不回應。
func newStallingClient(t *testing.T, handler func(w http.ResponseWriter, r *http.Request, stall func())) *Client {
	t.Helper()
	release := make(chan struct{})
	c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		handler(w, r, func() {
			select {
			case <-release:
			case <-r.Context().Done():
			case <-time.After(stallLimit):
			}
		})
	})
	// Cleanup 後註冊的先執行：先放開卡住的 handler，再關 server
	t.Cleanup(func() { close(release) })
	c.timeout = shortTimeout
	return c
}

func TestNewClient(t *testing.T) {
	// Given / When
	c := NewClient(http.DefaultClient, DefaultBaseURL)

	// Then
	if c.timeout != lookupTimeout {
		t.Errorf("NewClient().timeout = %v, want %v", c.timeout, lookupTimeout)
	}
}

func TestIsLeaked(t *testing.T) {
	cases := []struct {
		name string
		body string
		want bool
	}{
		{"found", otherLine + testSuffix + ":10\r\n", true},
		{"not found", otherLine, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
				io.WriteString(w, tc.body)
			})

			// When
			got, err := c.IsLeaked(context.Background(), testPassword)

			// Then
			if got != tc.want || err != nil {
				t.Errorf("IsLeaked() with body %q: got (%v, %v), want (%v, nil)", tc.body, got, err, tc.want)
			}
		})
	}
}

func TestIsLeakedSendsOnlyPrefix(t *testing.T) {
	// Given：假 server 記下收到的 request
	type received struct {
		method, uri, everything string
	}
	requests := make(chan received, 1)
	c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		var all strings.Builder
		all.WriteString(r.Host + " " + r.RequestURI + "\n")
		r.Header.Write(&all)
		all.Write(body)
		select {
		case requests <- received{r.Method, r.RequestURI, all.String()}:
		default:
		}
		io.WriteString(w, otherLine)
	})

	// When
	_, err := c.IsLeaked(context.Background(), testPassword)

	// Then
	if err != nil {
		t.Fatalf("IsLeaked(): got error %v, want nil", err)
	}
	var got received
	select {
	case got = <-requests:
	default:
		t.Fatalf("got no request, want GET /range/%s", testPrefix)
	}
	if got.method != http.MethodGet || got.uri != "/range/"+testPrefix {
		t.Errorf("request: got %s %s, want GET /range/%s", got.method, got.uri, testPrefix)
	}
	for _, secret := range []string{testPrefix + testSuffix, testSuffix, testPassword} {
		if strings.Contains(strings.ToUpper(got.everything), strings.ToUpper(secret)) {
			t.Errorf("request: got %q, want it not to contain %q", got.everything, secret)
		}
	}
}

// proxy 之類的回 200 錯誤頁：不能當成「沒外洩」
func TestIsLeakedHTMLBody(t *testing.T) {
	// Given
	c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, "<html><body style=\"color: red\">blocked</body></html>")
	})

	// When
	got, err := c.IsLeaked(context.Background(), testPassword)

	// Then
	if got || err == nil {
		t.Errorf("IsLeaked() with HTML body: got (%v, %v), want (false, error)", got, err)
	}
}

func TestIsLeakedBadStatus(t *testing.T) {
	cases := []struct {
		name     string
		status   int
		body     string
		wantCode string
	}{
		{"503", http.StatusServiceUnavailable, "service unavailable", "503"},
		{"429", http.StatusTooManyRequests, "rate limited", "429"},
		{"400", http.StatusBadRequest, "bad request", "400"},
		// 不是 200 的內容一律不能信
		{"503 with wanted suffix in body", http.StatusServiceUnavailable, testSuffix + ":10\r\n", "503"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
				io.WriteString(w, tc.body)
			})

			// When
			got, err := c.IsLeaked(context.Background(), testPassword)

			// Then
			if got || err == nil || !strings.Contains(err.Error(), tc.wantCode) {
				t.Errorf("IsLeaked() with status %d: got (%v, %v), want (false, error mentioning %s)", tc.status, got, err, tc.wantCode)
			}
		})
	}
}

func TestIsLeakedTimeout(t *testing.T) {
	cases := []struct {
		name string
		// sent 是卡住之前就送出去的內容；空字串代表連 header 都沒送
		sent string
	}{
		{"headers never arrive", ""},
		{"body stalls after some lines", otherLine + otherLine},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			c := newStallingClient(t, func(w http.ResponseWriter, r *http.Request, stall func()) {
				if tc.sent != "" {
					io.WriteString(w, tc.sent)
					w.(http.Flusher).Flush()
				}
				stall()
			})

			// When
			start := time.Now()
			got, err := c.IsLeaked(context.Background(), testPassword)
			elapsed := time.Since(start)

			// Then
			if got || !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("IsLeaked(): got (%v, %v), want (false, error wrapping %v)", got, err, context.DeadlineExceeded)
			}
			if elapsed > maxElapsed {
				t.Errorf("IsLeaked() with timeout %v: got return after %v, want under %v", c.timeout, elapsed, maxElapsed)
			}
			if strings.Contains(err.Error(), testPrefix) {
				t.Errorf("error: got %q, want it not to contain the prefix %s", err, testPrefix)
			}
		})
	}
}

func TestIsLeakedCallerCancels(t *testing.T) {
	// Given：request 送到之後，呼叫端取消
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	c := newStallingClient(t, func(w http.ResponseWriter, r *http.Request, stall func()) {
		cancel()
		stall()
	})
	// 期限拉長，確定結束的原因是取消而不是逾時
	c.timeout = stallLimit

	// When
	got, err := c.IsLeaked(ctx, testPassword)

	// Then
	if got || !errors.Is(err, context.Canceled) {
		t.Fatalf("IsLeaked() with cancelled ctx: got (%v, %v), want (false, error wrapping %v)", got, err, context.Canceled)
	}
	if strings.Contains(err.Error(), testPrefix) {
		t.Errorf("error: got %q, want it not to contain the prefix %s", err, testPrefix)
	}
}

func TestIsLeakedConnectionError(t *testing.T) {
	// Given：server 已經關掉
	srv := httptest.NewServer(http.NotFoundHandler())
	c := NewClient(srv.Client(), srv.URL)
	srv.Close()

	// When
	got, err := c.IsLeaked(context.Background(), testPassword)

	// Then
	if got || err == nil {
		t.Fatalf("IsLeaked() with closed server: got (%v, %v), want (false, error)", got, err)
	}
	if strings.Contains(err.Error(), testPrefix) {
		t.Errorf("error: got %q, want it not to contain the prefix %s", err, testPrefix)
	}
}

// closeRecorder 記錄 body 有沒有被關掉。
type closeRecorder struct {
	io.Reader
	closed bool
}

func (b *closeRecorder) Close() error {
	b.closed = true
	return nil
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestIsLeakedClosesBody(t *testing.T) {
	cases := []struct {
		name   string
		status int
		body   string
	}{
		{"200 found before the end", http.StatusOK, testSuffix + ":10\r\n" + otherLine},
		{"503", http.StatusServiceUnavailable, "service unavailable"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			body := &closeRecorder{Reader: strings.NewReader(tc.body)}
			httpClient := &http.Client{Transport: roundTripFunc(func(r *http.Request) (*http.Response, error) {
				return &http.Response{StatusCode: tc.status, Header: http.Header{}, Body: body, Request: r}, nil
			})}
			c := NewClient(httpClient, "http://hibp.test")

			// When
			c.IsLeaked(context.Background(), testPassword)

			// Then
			if !body.closed {
				t.Errorf("status %d: got body closed = false, want true", tc.status)
			}
		})
	}
}
