package middleware

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

type countingLimiter struct{ calls int }

func (l *countingLimiter) Allow(string) (bool, time.Duration) {
	l.calls++
	return true, 0
}

// 沒掛 ClientIP middleware 是 server 設定錯誤：回 500，不能拿空字串當 key
func TestRateLimitPerIPWithoutClientIPIsServerError(t *testing.T) {
	limiter := &countingLimiter{}
	reached := false
	h := RateLimitPerIP(limiter)(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { reached = true }))

	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/ping", nil))

	if rec.Code != http.StatusInternalServerError {
		t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
	}
	if limiter.calls != 0 || reached {
		t.Errorf("limiter calls = %d, reached next = %v; want 0, false", limiter.calls, reached)
	}
}
