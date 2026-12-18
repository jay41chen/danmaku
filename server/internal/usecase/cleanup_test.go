package usecase

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"testing"
	"time"
)

type fakeDeleter struct {
	mu    sync.Mutex
	calls int
	n     int64
	err   error
}

func (f *fakeDeleter) delete(ctx context.Context) (int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls++
	return f.n, f.err
}

func (f *fakeDeleter) callCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.calls
}

type fakeRefreshTokenStore struct {
	mu    sync.Mutex
	calls []time.Duration
}

func (f *fakeRefreshTokenStore) DeleteExpiredRefreshTokens(ctx context.Context, retention time.Duration) (int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls = append(f.calls, retention)
	return 0, nil
}

// wrapper 把 retention 原封不動傳給 store
func TestRunRefreshTokenCleanupPassesRetention(t *testing.T) {
	st := &fakeRefreshTokenStore{}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		RunRefreshTokenCleanup(ctx, st, time.Hour, 7*24*time.Hour, slog.Default())
		close(done)
	}()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		st.mu.Lock()
		n := len(st.calls)
		st.mu.Unlock()
		if n >= 1 {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	cancel()
	<-done
	st.mu.Lock()
	defer st.mu.Unlock()
	if len(st.calls) < 1 || st.calls[0] != 7*24*time.Hour {
		t.Errorf("calls = %v, want first = 168h", st.calls)
	}
}

func TestRunPeriodicCleanup(t *testing.T) {
	for _, tc := range []struct {
		name string
		d    *fakeDeleter
	}{
		{"deleted some", &fakeDeleter{n: 3}},
		{"error keeps running", &fakeDeleter{err: errors.New("db down")}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(context.Background())
			done := make(chan struct{})
			go func() {
				RunPeriodicCleanup(ctx, 10*time.Millisecond, tc.d.delete, slog.Default())
				close(done)
			}()

			// 一啟動就先跑一次，之後每 interval 再跑
			deadline := time.Now().Add(2 * time.Second)
			for tc.d.callCount() < 3 && time.Now().Before(deadline) {
				time.Sleep(5 * time.Millisecond)
			}
			cancel()
			select {
			case <-done:
			case <-time.After(2 * time.Second):
				t.Fatal("did not return after ctx cancel")
			}

			if tc.d.callCount() < 3 {
				t.Errorf("calls = %d, want >= 3 (immediate + ticks)", tc.d.callCount())
			}
		})
	}
}

func TestRunPeriodicCleanupRunsImmediately(t *testing.T) {
	d := &fakeDeleter{}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		RunPeriodicCleanup(ctx, time.Hour, d.delete, slog.Default())
		close(done)
	}()
	deadline := time.Now().Add(2 * time.Second)
	for d.callCount() < 1 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	cancel()
	<-done
	if d.callCount() != 1 {
		t.Errorf("calls = %d, want exactly 1 (immediate run, interval is 1h)", d.callCount())
	}
}
