package redisstore

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"strings"
	"testing"
	"testing/synctest"
	"time"
)

// 不需要 Redis：run 都是假的
// 用 testing/synctest：時間是假的，所有 goroutine 都卡住時時鐘才往前跳，所以可以直接比對「剛好 200ms」，也不會真的等
// synctest.Test 結束時還有 goroutine 永遠卡著，會 panic（訊息裡有 deadlock），stack 指向卡住的那一行

const callerTimeout = 200 * time.Millisecond

// 假的 Redis 指令結束時的狀況
type runReport struct {
	after  time.Duration // 從 test 開始算，什麼時候結束
	ctxErr error         // 結束當下，run 拿到的 context 的 Err()
}

// 假指令：花 took 才回 ("OK", nil)；context 先結束就提早回 ctx.Err()。結束時把狀況送進 reports
func slowRun(start time.Time, took time.Duration, reports chan<- runReport) func(context.Context) (string, error) {
	return func(ctx context.Context) (string, error) {
		var value string
		var err error
		select {
		case <-time.After(took):
			value = "OK"
		case <-ctx.Done():
			err = ctx.Err()
		}
		reports <- runReport{after: time.Since(start), ctxErr: ctx.Err()}
		return value, err
	}
}

// 等假指令結束；run 根本沒被呼叫時 fail，而不是卡死
func waitReport(t *testing.T, reports <-chan runReport) runReport {
	t.Helper()
	select {
	case r := <-reports:
		return r
	case <-time.After(time.Minute):
		t.Fatal("run never finished")
		return runReport{}
	}
}

func TestFinishInBackgroundReturnsValueBeforeDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()
		start := time.Now()
		reports := make(chan runReport, 1)

		// When
		got, err := finishInBackground(ctx, slowRun(start, 50*time.Millisecond, reports))

		// Then
		if got != "OK" || err != nil {
			t.Fatalf("got (%q, %v), want (%q, nil)", got, err, "OK")
		}
		if elapsed := time.Since(start); elapsed != 50*time.Millisecond {
			t.Errorf("caller returned after %v, want 50ms", elapsed)
		}
	})
}

func TestFinishInBackgroundReturnsRunError(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()
		errRun := errors.New("fake command failed")

		// When
		_, err := finishInBackground(ctx, func(context.Context) (string, error) {
			return "", errRun
		})

		// Then
		if !errors.Is(err, errRun) {
			t.Fatalf("err = %v, want %v", err, errRun)
		}
	})
}

// 呼叫端走了、指令也做完了之後，背景 goroutine 要結束
// 沒結束的話這個 test 不是印 FAIL，而是 synctest 的 deadlock panic
func TestFinishInBackgroundGoroutineExitsAfterCallerLeft(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()
		reports := make(chan runReport, 1)

		// When
		_, err := finishInBackground(ctx, slowRun(time.Now(), 300*time.Millisecond, reports))
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("err = %v, want %v", err, context.DeadlineExceeded)
		}
		waitReport(t, reports)

		// Then：讓背景跑到不能再跑；還卡著的 goroutine 會在 bubble 結束時被抓到
		time.Sleep(time.Minute)
		synctest.Wait()
	})
}

func TestFinishInBackgroundCallerLeavesAtDeadlineAndRunCompletes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()
		start := time.Now()
		reports := make(chan runReport, 1)

		// When
		got, err := finishInBackground(ctx, slowRun(start, 300*time.Millisecond, reports))

		// Then
		if got != "" || !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("got (%q, %v), want (%q, %v)", got, err, "", context.DeadlineExceeded)
		}
		if elapsed := time.Since(start); elapsed != callerTimeout {
			t.Errorf("caller returned after %v, want %v", elapsed, callerTimeout)
		}
		r := waitReport(t, reports)
		if r.after != 300*time.Millisecond || r.ctxErr != nil {
			t.Errorf("run ended after %v with ctx err %v, want 300ms with nil", r.after, r.ctxErr)
		}
	})
}

func TestFinishInBackgroundCallerCancelDoesNotCancelRun(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given：50ms 時呼叫端取消（不是期限到）
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		time.AfterFunc(50*time.Millisecond, cancel)
		start := time.Now()
		reports := make(chan runReport, 1)

		// When
		_, err := finishInBackground(ctx, slowRun(start, 300*time.Millisecond, reports))

		// Then
		if !errors.Is(err, context.Canceled) {
			t.Errorf("err = %v, want %v", err, context.Canceled)
		}
		if elapsed := time.Since(start); elapsed != 50*time.Millisecond {
			t.Errorf("caller returned after %v, want 50ms", elapsed)
		}
		r := waitReport(t, reports)
		if r.after != 300*time.Millisecond || r.ctxErr != nil {
			t.Errorf("run ended after %v with ctx err %v, want 300ms with nil", r.after, r.ctxErr)
		}
	})
}

func TestFinishInBackgroundRunGivesUpAtBackgroundTimeout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given：指令一直沒回應（10s 只是讓沒有上限的實作也能結束、印出 FAIL）
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()
		start := time.Now()
		reports := make(chan runReport, 1)

		// When
		_, err := finishInBackground(ctx, slowRun(start, 10*time.Second, reports))

		// Then
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("err = %v, want %v", err, context.DeadlineExceeded)
		}
		if elapsed := time.Since(start); elapsed != callerTimeout {
			t.Errorf("caller returned after %v, want %v", elapsed, callerTimeout)
		}
		r := waitReport(t, reports)
		if r.after != backgroundCommandTimeout || !errors.Is(r.ctxErr, context.DeadlineExceeded) {
			t.Errorf("run ended after %v with ctx err %v, want %v with %v",
				r.after, r.ctxErr, backgroundCommandTimeout, context.DeadlineExceeded)
		}
	})
}

func TestFinishInBackgroundRunSeesCallerValues(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Given
		type ctxKey struct{}
		ctx := context.WithValue(context.Background(), ctxKey{}, "trace-1")

		// When
		got, err := finishInBackground(ctx, func(runCtx context.Context) (string, error) {
			value, _ := runCtx.Value(ctxKey{}).(string)
			return value, nil
		})

		// Then
		if got != "trace-1" || err != nil {
			t.Fatalf("got (%q, %v), want (%q, nil)", got, err, "trace-1")
		}
	})
}

func TestFinishInBackgroundEndedContextDoesNotCallRun(t *testing.T) {
	canceled, cancel := context.WithCancel(context.Background())
	cancel()
	expired, cancelExpired := context.WithDeadline(context.Background(), time.Now().Add(-time.Second))
	defer cancelExpired()

	cases := []struct {
		name string
		ctx  context.Context
		want error
	}{
		{"canceled", canceled, context.Canceled},
		{"deadline passed", expired, context.DeadlineExceeded},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				// Given
				called := false

				// When
				got, err := finishInBackground(tc.ctx, func(context.Context) (string, error) {
					called = true
					return "OK", nil
				})
				// 有開 goroutine 的話，等它跑完再看 called
				synctest.Wait()

				// Then
				if got != "" || !errors.Is(err, tc.want) {
					t.Errorf("got (%q, %v), want (%q, %v)", got, err, "", tc.want)
				}
				if called {
					t.Error("run was called, want not called")
				}
			})
		})
	}
}

// 把預設 logger 換成寫進 buffer 的，test 結束時換回來
func captureDefaultLog(t *testing.T) *bytes.Buffer {
	t.Helper()
	var buf bytes.Buffer
	old := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&buf, nil)))
	t.Cleanup(func() { slog.SetDefault(old) })
	return &buf
}

func assertPanicLogged(t *testing.T, log string) {
	t.Helper()
	for _, want := range []string{"level=ERROR", "fake panic", "stacktrace="} {
		if !strings.Contains(log, want) {
			t.Errorf("log does not contain %q: %s", want, log)
		}
	}
}

// 沒有 recover 的話這些 test 不是印 FAIL，而是整個 test binary 掛掉
func TestFinishInBackgroundRunPanicBecomesError(t *testing.T) {
	log := captureDefaultLog(t)
	synctest.Test(t, func(t *testing.T) {
		// Given
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()

		// When
		got, err := finishInBackground(ctx, func(context.Context) (string, error) {
			panic("fake panic")
		})

		// Then
		if got != "" || err == nil || !strings.Contains(err.Error(), "fake panic") {
			t.Errorf("got (%q, %v), want (%q, panic error)", got, err, "")
		}
	})
	assertPanicLogged(t, log.String())
}

func TestFinishInBackgroundRunPanicAfterCallerLeft(t *testing.T) {
	log := captureDefaultLog(t)
	synctest.Test(t, func(t *testing.T) {
		// Given
		ctx, cancel := context.WithTimeout(context.Background(), callerTimeout)
		defer cancel()

		// When
		_, err := finishInBackground(ctx, func(context.Context) (string, error) {
			time.Sleep(300 * time.Millisecond)
			panic("fake panic")
		})
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("err = %v, want %v", err, context.DeadlineExceeded)
		}

		// Then：讓背景跑到 panic；卡住的 goroutine 會在 bubble 結束時被抓到
		time.Sleep(time.Minute)
		synctest.Wait()
	})
	assertPanicLogged(t, log.String())
}
