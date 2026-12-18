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
				runPeriodicCleanup(ctx, 10*time.Millisecond, tc.d.delete, slog.Default())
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
		runPeriodicCleanup(ctx, time.Hour, d.delete, slog.Default())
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

func TestCleanupJobRun(t *testing.T) {
	d := &fakeDeleter{}
	job := CleanupJob{Name: "test_cleanup", Interval: time.Hour, DeleteExpired: d.delete}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		job.Run(ctx, slog.Default())
		close(done)
	}()
	deadline := time.Now().Add(2 * time.Second)
	for d.callCount() < 1 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if d.callCount() != 1 {
		t.Fatalf("calls before cancel = %d, want exactly 1 (immediate run, interval is 1h)", d.callCount())
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("Run did not return within 1s after ctx cancel")
	}
	if d.callCount() != 1 {
		t.Errorf("calls after cancel = %d, want still 1", d.callCount())
	}
}
