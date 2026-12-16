package usecase

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"testing"
	"time"
)

type fakeKeyStore struct {
	mu    sync.Mutex
	calls []time.Duration
	n     int64
	err   error
}

func (f *fakeKeyStore) DeleteExpiredIdempotencyKeys(ctx context.Context, olderThan time.Duration) (int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls = append(f.calls, olderThan)
	return f.n, f.err
}

func (f *fakeKeyStore) callCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.calls)
}

func TestRunIdempotencyKeyCleanup(t *testing.T) {
	for _, tc := range []struct {
		name string
		st   *fakeKeyStore
	}{
		{"deleted some", &fakeKeyStore{n: 3}},
		{"store error keeps running", &fakeKeyStore{err: errors.New("db down")}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(context.Background())
			done := make(chan struct{})
			go func() {
				RunIdempotencyKeyCleanup(ctx, tc.st, 10*time.Millisecond, 24*time.Hour, slog.Default())
				close(done)
			}()

			// 一啟動就先跑一次，之後每 interval 再跑
			deadline := time.Now().Add(2 * time.Second)
			for tc.st.callCount() < 3 && time.Now().Before(deadline) {
				time.Sleep(5 * time.Millisecond)
			}
			cancel()
			select {
			case <-done:
			case <-time.After(2 * time.Second):
				t.Fatal("did not return after ctx cancel")
			}

			if tc.st.callCount() < 3 {
				t.Errorf("calls = %d, want >= 3 (immediate + ticks)", tc.st.callCount())
			}
			if tc.st.calls[0] != 24*time.Hour {
				t.Errorf("ttl passed = %v, want 24h", tc.st.calls[0])
			}
		})
	}
}

func TestRunIdempotencyKeyCleanupRunsImmediately(t *testing.T) {
	st := &fakeKeyStore{}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		RunIdempotencyKeyCleanup(ctx, st, time.Hour, time.Hour, slog.Default())
		close(done)
	}()
	deadline := time.Now().Add(2 * time.Second)
	for st.callCount() < 1 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	cancel()
	<-done
	if st.callCount() != 1 {
		t.Errorf("calls = %d, want exactly 1 (immediate run, interval is 1h)", st.callCount())
	}
}
