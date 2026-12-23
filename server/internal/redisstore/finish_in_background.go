package redisstore

import (
	"context"
	"fmt"
	"log/slog"
	"runtime/debug"
)

// 背景執行的指令最多再活多久
// 不能超過 ReadTimeout：第一次嘗試等滿 ReadTimeout 沒收到回覆時，go-redis 會換一條連線把同一個指令再送一次
// （PUBLISH 送兩次、限流多算一次）。REDIS_URL 如果把 read_timeout 設得比這個值小，重送會再出現
const backgroundCommandTimeout = defaultReadTimeout

// 在背景跑 run，呼叫端最多等到自己的 ctx 結束就離開；離開後 run 繼續跑，最多 backgroundCommandTimeout。
//
// ctx：呼叫端願意等多久（期限或取消）；ctx 裡帶的 value，run 也看得到
// run：實際要做的事；要用傳給它的那個 context，不是呼叫端的 ctx
// 回傳：呼叫端離開前 run 做完了，就是 run 的回傳值和 error；否則是 T 的零值和 ctx.Err()
// 進來時 ctx 已經結束：不呼叫 run，直接回零值和 ctx.Err()
// run panic：記 ERROR log（帶 stacktrace）；呼叫端還在等的話拿到零值和一個 error
func finishInBackground[T any](ctx context.Context, run func(context.Context) (T, error)) (T, error) {
	type result struct {
		value T
		err   error
	}

	// 呼叫端已經不等了，指令還沒送出：不送，沒有人要這個結果
	if err := ctx.Err(); err != nil {
		var zero T
		return zero, err
	}

	// buffer 1：呼叫端可能已經走了、沒有人收；沒有 buffer 的話背景 goroutine 會永遠卡在送結果那一行
	done := make(chan result, 1)

	go func() {
		// 這裡是另一個 goroutine，HTTP 的 RecoverPanic 接不到；不 recover 的話整個 process 會掛掉
		defer func() {
			if rec := recover(); rec != nil {
				// 在這裡記 stacktrace：呼叫端可能已經走了，下面的 error 不一定有人收
				slog.Default().With("component", "redis").ErrorContext(ctx, "redis background command panic recovered",
					"panic", rec, "stacktrace", string(debug.Stack()))
				done <- result{err: fmt.Errorf("redis background command panicked: %v", rec)}
			}
		}()

		// WithoutCancel：呼叫端離開不能取消指令。指令送到一半被取消，go-redis 會丟掉那條連線（晚到的回覆會讓它錯位），
		// 下一個指令要重新連線和握手，Redis 慢的時候更容易超時
		// backgroundCommandTimeout：Redis 一直不回應時，堆著的指令最多是「每秒進來幾個 x 1 秒」
		runCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), backgroundCommandTimeout)
		defer cancel()

		value, err := run(runCtx)
		done <- result{value: value, err: err}
	}()

	select {
	case r := <-done:
		return r.value, r.err
	case <-ctx.Done():
		var zero T
		return zero, ctx.Err() // 沒有值；原因是 ctx 說的那個
	}
}
