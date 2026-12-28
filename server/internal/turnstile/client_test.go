package turnstile

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

const (
	testSecret = "test-secret-key"
	testToken  = "test-captcha-token"

	successBody = `{"success":true,"hostname":"example.com","action":"login","error-codes":[]}`

	shortTimeout = 100 * time.Millisecond
	// 有照 c.timeout 放棄的話，一定遠早於這個時間回來
	maxElapsed = 700 * time.Millisecond
	// 假 server 最多卡這麼久，沒設期限的實作才不會讓測試永遠不結束
	stallLimit = 2 * time.Second
)

// newTestClient 起一個假的 siteverify，回傳連到它的 Client。
func newTestClient(t *testing.T, handler http.HandlerFunc) *Client {
	t.Helper()
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	return NewClient(srv.Client(), srv.URL, testSecret)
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

// assertNoSecrets 確認 error 不含 secret key 和 token。
func assertNoSecrets(t *testing.T, err error) {
	t.Helper()
	if err == nil {
		return
	}
	for _, secret := range []string{testSecret, testToken} {
		if strings.Contains(err.Error(), secret) {
			t.Errorf("error: got %q, want it not to contain %q", err, secret)
		}
	}
}

func TestNewClient(t *testing.T) {
	// Given / When
	c := NewClient(http.DefaultClient, DefaultVerifyURL, testSecret)

	// Then
	if c.timeout != 3*time.Second {
		t.Errorf("NewClient().timeout = %v, want 3s", c.timeout)
	}
}

func TestVerify(t *testing.T) {
	cases := []struct {
		name    string
		status  int
		body    string
		want    bool
		wantErr string // 空字串 = 不該有 error
	}{
		{"success", http.StatusOK, successBody, true, ""},
		{"reused or expired", http.StatusOK, `{"success":false,"error-codes":["timeout-or-duplicate"]}`, false, ""},
		{"made up token", http.StatusOK, `{"success":false,"error-codes":["invalid-input-response"]}`, false, ""},
		{"both token codes", http.StatusOK, `{"success":false,"error-codes":["invalid-input-response","timeout-or-duplicate"]}`, false, ""},
		{"token rejected with 400", http.StatusBadRequest, `{"success":false,"error-codes":["invalid-input-response"]}`, false, ""},
		{"wrong secret", http.StatusOK, `{"success":false,"error-codes":["invalid-input-secret"]}`, false, "invalid-input-secret"},
		{"wrong secret mixed with token code", http.StatusOK, `{"success":false,"error-codes":["invalid-input-response","invalid-input-secret"]}`, false, "invalid-input-secret"},
		{"cloudflare internal error", http.StatusInternalServerError, `{"success":false,"error-codes":["internal-error"]}`, false, "internal-error"},
		{"failure without codes", http.StatusOK, `{"success":false,"error-codes":[]}`, false, "status 200"},
		{"html error page", http.StatusServiceUnavailable, "<html>unavailable</html>", false, "status 503"},
		{"empty body", http.StatusBadGateway, "", false, "status 502"},
		{"body over read limit", http.StatusOK, strings.Repeat(" ", maxResponseBytes) + successBody, false, "status 200"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
				io.WriteString(w, tc.body)
			})

			// When
			got, err := c.Verify(context.Background(), testToken)

			// Then
			if got != tc.want {
				t.Errorf("Verify() = %v, want %v", got, tc.want)
			}
			if tc.wantErr == "" && err != nil {
				t.Errorf("Verify() error = %v, want nil", err)
			}
			if tc.wantErr != "" && (err == nil || !strings.Contains(err.Error(), tc.wantErr)) {
				t.Errorf("Verify() error = %v, want it to contain %q", err, tc.wantErr)
			}
			assertNoSecrets(t, err)
		})
	}
}

func TestVerifyTokenLength(t *testing.T) {
	cases := []struct {
		name         string
		token        string
		want         bool
		wantRequests int
	}{
		{"empty", "", false, 0},
		{"at limit", strings.Repeat("a", 2048), true, 1},
		{"over limit", strings.Repeat("a", 2049), false, 0},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			requests := 0
			c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
				requests++
				io.WriteString(w, successBody)
			})

			// When
			got, err := c.Verify(context.Background(), tc.token)

			// Then
			if got != tc.want || err != nil || requests != tc.wantRequests {
				t.Errorf("Verify() = (%v, %v) with %d requests, want (%v, nil) with %d", got, err, requests, tc.want, tc.wantRequests)
			}
		})
	}
}

func TestVerifySendsOnlySecretAndResponse(t *testing.T) {
	// Given
	type received struct {
		method, uri, contentType, body string
	}
	requests := make(chan received, 1)
	c := newTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		select {
		case requests <- received{r.Method, r.RequestURI, r.Header.Get("Content-Type"), string(body)}:
		default:
		}
		io.WriteString(w, successBody)
	})

	// When
	_, err := c.Verify(context.Background(), testToken)

	// Then
	if err != nil {
		t.Fatalf("Verify() error = %v, want nil", err)
	}
	got := <-requests
	if got.method != http.MethodPost || got.uri != "/" || got.contentType != "application/x-www-form-urlencoded" {
		t.Errorf("request = %s %s (%s), want POST / (application/x-www-form-urlencoded)", got.method, got.uri, got.contentType)
	}
	form, err := url.ParseQuery(got.body)
	if err != nil {
		t.Fatalf("parse body: %v", err)
	}
	want := url.Values{"secret": {testSecret}, "response": {testToken}}
	if form.Encode() != want.Encode() {
		t.Errorf("form = %q, want %q", form.Encode(), want.Encode())
	}
}

func TestVerifyTimeout(t *testing.T) {
	cases := []struct {
		name string
		// sent 是卡住之前就送出去的內容；空字串代表連 header 都沒送
		sent string
	}{
		{"headers never arrive", ""},
		{"body stalls", `{"success":`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			c := newStallingClient(t, func(w http.ResponseWriter, r *http.Request, stall func()) {
				// 先讀完 body，server 才偵測得到 client 斷線
				io.Copy(io.Discard, r.Body)
				if tc.sent != "" {
					io.WriteString(w, tc.sent)
					w.(http.Flusher).Flush()
				}
				stall()
			})

			// When
			start := time.Now()
			got, err := c.Verify(context.Background(), testToken)
			elapsed := time.Since(start)

			// Then
			if got || !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("Verify() = (%v, %v), want (false, error wrapping %v)", got, err, context.DeadlineExceeded)
			}
			if elapsed > maxElapsed {
				t.Errorf("Verify() returned after %v, want under %v", elapsed, maxElapsed)
			}
			assertNoSecrets(t, err)
		})
	}
}

func TestVerifyCallerCancels(t *testing.T) {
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
	got, err := c.Verify(ctx, testToken)

	// Then
	if got || !errors.Is(err, context.Canceled) {
		t.Fatalf("Verify() = (%v, %v), want (false, error wrapping %v)", got, err, context.Canceled)
	}
	assertNoSecrets(t, err)
}

func TestVerifyConnectionError(t *testing.T) {
	// Given：server 已經關掉
	srv := httptest.NewServer(http.NotFoundHandler())
	c := NewClient(srv.Client(), srv.URL, testSecret)
	srv.Close()

	// When
	got, err := c.Verify(context.Background(), testToken)

	// Then
	if got || err == nil {
		t.Fatalf("Verify() = (%v, %v), want (false, error)", got, err)
	}
	assertNoSecrets(t, err)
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

func TestVerifyClosesBody(t *testing.T) {
	for name, content := range map[string]string{"success": successBody, "undecodable": "<html>"} {
		t.Run(name, func(t *testing.T) {
			// Given
			body := &closeRecorder{Reader: strings.NewReader(content)}
			httpClient := &http.Client{Transport: roundTripFunc(func(r *http.Request) (*http.Response, error) {
				return &http.Response{StatusCode: http.StatusOK, Header: http.Header{}, Body: body, Request: r}, nil
			})}
			c := NewClient(httpClient, "http://turnstile.test", testSecret)

			// When
			c.Verify(context.Background(), testToken)

			// Then
			if !body.closed {
				t.Error("body closed = false, want true")
			}
		})
	}
}
