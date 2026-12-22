package model

import (
	"time"
)

// UserID / Username 用指標：nil 序列化成 JSON null
// null = 舊資料（沒有發送者）或發送者已被刪除；client 看到 null 就顯示 placeholder
// （「已刪除的用戶」）。不由 server 填一個字串進去：client 才能做 i18n，
// 也避免有人註冊一個跟 placeholder 同名的帳號來冒名
type Message struct {
	ID        int64     `json:"id"`
	UserID    *int64    `json:"user_id"`
	Username  *string   `json:"username"`
	Content   string    `json:"content"`
	CreatedAt time.Time `json:"created_at"`
	// 只在 POST 回應和 WS 廣播帶（發送時有帶 Idempotency-Key 才有）：client 用它對上自己本機的 pending 那一列
	// 不是 DB 欄位，歷史訊息不會有
	IdempotencyKey string `json:"idempotency_key,omitempty"`
}

type HistoryDirection int

const (
	HistoryNewest HistoryDirection = iota // 沒帶 cursor：最新的一段（零值）
	HistoryAfter                          // id 之後
	HistoryBefore                         // id 之前
)

// 歷史訊息的 cursor：方向＋訊息 id；用方向表示，型別上就不可能同時有 after 和 before；零值是「沒帶 cursor」
// 跟 model.RoomCursor、model.RoleCursor 一樣放在 model，handler 不依賴 usecase（ADR 0009）
type HistoryCursor struct {
	Direction HistoryDirection
	ID        int64 // Direction 是 HistoryNewest 時不用
}

// 有沒有帶 cursor（after / before）；HistoryNewest 沒有 id 要檢查
func (c HistoryCursor) HasCursor() bool { return c.Direction != HistoryNewest }
