package usecase

import (
	"context"
	"log/slog"
	"sync"
	"testing"
	"time"
)

type fakeKeyStore struct {
	mu    sync.Mutex
	calls []time.Duration
}

func (f *fakeKeyStore) DeleteExpiredIdempotencyKeys(ctx context.Context, olderThan time.Duration) (int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls = append(f.calls, olderThan)
	return 0, nil
}

// wrapper 把 ttl 原封不動傳給 store
func TestRunIdempotencyKeyCleanupPassesTTL(t *testing.T) {
	st := &fakeKeyStore{}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		RunIdempotencyKeyCleanup(ctx, st, time.Hour, 24*time.Hour, slog.Default())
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
	if len(st.calls) < 1 || st.calls[0] != 24*time.Hour {
		t.Errorf("calls = %v, want first = 24h", st.calls)
	}
}
