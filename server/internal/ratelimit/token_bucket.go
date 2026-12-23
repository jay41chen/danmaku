package ratelimit

import (
	"time"
)

// 一個 IP 專屬的 token bucket
type tokenBucket struct {
	tokens    float64   // 目前有幾個 token，可以是小數
	updatedAt time.Time // tokens 上一次算到最新的時間點
}

// 建一個裝滿的 bucket：有 burst 個 token，時間從 now 起算
func newTokenBucket(burst int, now time.Time) *tokenBucket {
	return &tokenBucket{tokens: float64(burst), updatedAt: now}
}

// take：一個 request 來要一個 token
//
// 不能併發呼叫，呼叫端要自己持有 lock
//
// IPLimiter.Allow 拿到 lock 之後才讀時鐘，所以目前 now 不會比上次早；
// 萬一比較早，就當成沒有經過時間（不補、也不扣掉已有的 token）
//
// @param now 這個 request 的時間
// @param ratePerSecond 每秒補幾個 token
// @param burst bucket 最多裝幾個 token
// @return true = 放行；false = 擋下
func (b *tokenBucket) take(now time.Time, ratePerSecond float64, burst int) bool {
	var remainingToken = b.tokens
	var lastUpdatedAt = b.updatedAt
	// Seconds() 回傳帶小數的 float64：過 0.01 秒就補 0.2 個（每秒 20 個時）
	// 只算整秒的話零頭會被丟掉：每 0.9 秒來一次的人，每次放行都把 updatedAt 推到現在、卻補到 0 個，bucket 只減不補
	var timeDiffSeconds = now.Sub(lastUpdatedAt).Seconds()
	// now 比 updatedAt 早時歸零：負的時間差會把已有的 token 扣掉
	if timeDiffSeconds < 0 {
		timeDiffSeconds = 0
	}
	var refill = timeDiffSeconds*ratePerSecond + remainingToken
	if refill >= float64(burst) {
		remainingToken = float64(burst)
	} else {
		remainingToken = refill
	}
	// >= 1 而不是 > 0：token 可以是小數，但一個 request 要付一整個
	if remainingToken >= 1 {
		// updatedAt 只能往後：往回調的話，同一段時間下次會再補一次
		if now.After(b.updatedAt) {
			b.updatedAt = now
		}
		b.tokens = remainingToken - 1
		return true
	}
	// 被擋時 tokens 和 updatedAt 都不動：經過的時間繼續累積，下次一起算
	return false
}
