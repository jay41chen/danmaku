package usecase

import (
	"context"
	"fmt"
	"log/slog"
	"slices"
	"strconv"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/ratelimit"
	"github.com/jay41chen/danmaku/server/internal/textrule"
)

// GET 歷史訊息一次最多回幾則（不論有沒有 cursor）
// 重連後 client 靠這支補撈斷線期間的洞：100 則在熱門房間（約 50 則/秒）約涵蓋 2 秒
// 不用 200：回應會到約 23 KB，本機實測 2,000 GET/s 時 p99 從 5ms 變 227ms
// 匯出：這是 use case 擁有的規則，其他 package（例如 handler 測試）讀它，不自己再寫一份
const HistoryLimit = 100

// 限流規則（機制在 internal/ratelimit），key 是 user id
// 兩條一起用：burst 擋瞬間洗版，sustain 擋持續慢慢刷（每秒 3 則剛好卡在 burst 下面也會被 sustain 擋）
// 只能擋「單一帳號」：多開帳號的總量擋不住，要靠 W5 的全域限流
// 匯出：同 HistoryLimit，規則由 use case 擁有，其他 package 只讀
var (
	MessageBurstRule   = ratelimit.Rule{Name: "message:burst", Limit: 3, Window: time.Second}
	MessageSustainRule = ratelimit.Rule{Name: "message:sustain", Limit: 20, Window: 10 * time.Second}
)

// 這個 use case 需要的 DB 方法（consumer-side interface，同 ADR 0009）
type messageStore interface {
	CreateMessage(ctx context.Context, roomPublicID string, userID int64, content string) (msg model.Message, banned bool, err error)
	// 帶 Idempotency-Key 存：replayed = true 表示這個 key 之前存過，msg 是原本那則、沒有新增
	CreateMessageWithKey(ctx context.Context, roomPublicID string, userID int64, content, key string) (msg model.Message, banned bool, replayed bool, err error)
	// 用 (userID, key) 找之前存過的訊息；found = false 表示沒有
	FindMessageByKey(ctx context.Context, userID int64, key string) (msg model.Message, found bool, err error)
	QueryMessage(ctx context.Context, roomID, viewerID int64, limit int) ([]model.Message, bool, error)
	QueryMessagesBefore(ctx context.Context, roomID, viewerID, beforeID int64, limit int) ([]model.Message, bool, error)
	QueryMessagesAfter(ctx context.Context, roomID, viewerID, afterID int64, limit int) ([]model.Message, bool, error)
	MessageInRoom(ctx context.Context, roomID, messageID int64) (bool, error)
	GetRoomByPublicID(ctx context.Context, publicID string) (model.Room, error)
}

// 把新訊息廣播給房間裡的連線；訊息格式和發送失敗的處理都是實作方的事，所以沒有回傳 error
type messageNotifier interface {
	NotifyMessage(ctx context.Context, roomPublicID string, msg model.Message)
}

// 限流器：只需要 Allow
type messageLimiter interface {
	ratelimit.Limiter
}

// 彈幕訊息的業務操作：不知道 HTTP、SQL 和 WS 訊息格式
type MessageUseCase struct {
	store    messageStore
	notifier messageNotifier
	limiter  messageLimiter
	logger   *slog.Logger
}

// constructor
func NewMessageUseCase(store messageStore, notifier messageNotifier, limiter messageLimiter) *MessageUseCase {
	return &MessageUseCase{
		store:    store,
		notifier: notifier,
		limiter:  limiter,
		logger:   slog.Default().With("component", "messages"),
	}
}

// 發一則訊息：檢查內容 → （有 key 先查是不是重送）→ 限流 → 存 DB → 廣播
// key 是 Idempotency-Key（已由 handler 驗成 UUID 格式），"" = client 沒帶：
//   - 有 key 且之前存過 → 直接回原本那則：不限流、不存、不廣播（重送不該吃掉額度，也不該讓大家看到兩次）
//   - 有 key 但這次是第一次 → 用 CreateMessageWithKey 存；存的瞬間才發現重複（兩個重送同時到）→ replayed，一樣不廣播
//
// 內容不合法回 *model.CodedError；被限流回 *model.RateLimitedError；限流查不到結果且規則是 fail closed 回 model.ErrRateLimiterUnavailable；
// 查 key 失敗回帶 "find message by key" 步驟名稱的 error；其他 store 的 error 原樣回傳
// 用途：POST /rooms/{public_id}/messages
func (u *MessageUseCase) Post(ctx context.Context, roomPublicID string, userID int64, content, key string) (model.Message, error) {
	// client 也會檢查，但那只是 UX；server 才是防線（curl 可以繞過 client）
	// 只檢查、不改寫：存的是原始 content（不 trim、不正規化）
	if err := textrule.MessageContent(content); err != nil {
		return model.Message{}, err
	}

	// 重送的快速路徑：在限流之前查，已存過的直接回
	if key != "" {
		original, found, err := u.store.FindMessageByKey(ctx, userID, key)
		if err != nil {
			return model.Message{}, fmt.Errorf("find message by key: %w", err)
		}
		if found {
			original.IdempotencyKey = key
			return original, nil
		}
	}

	// 在 DB 之前擋，不讓洗版的人讓 server 做白工
	// 兩條規則都要問（不是第一條擋住就停）：被擋時 Retry-After 要給比較長的那個，
	// 只回短的 client 馬上重試又會被另一條擋
	value := strconv.FormatInt(userID, 10)
	burstOK, burstRetry, burstErr := ratelimit.Check(ctx, u.limiter, u.logger, MessageBurstRule, value)
	// err 只有兩種來源：FailClosed 的規則（現在訊息的規則都是 fail open，所以不會發生），或 client 取消；
	// 原樣往上回：ErrRateLimiterUnavailable → handler 503；client 取消 → 包著 context.Canceled，handler 走 499；兩種都不能被當成 429
	// burst 出錯就直接回，不問 sustain：err 代表沒有允許 / 擋下的答案，也就沒有 Retry-After 可比；
	// 還能省一次 Redis 呼叫，client 取消時也少一行重複的 INFO log
	if burstErr != nil {
		return model.Message{}, burstErr
	}
	sustainOK, sustainRetry, sustainErr := ratelimit.Check(ctx, u.limiter, u.logger, MessageSustainRule, value)
	if sustainErr != nil {
		return model.Message{}, sustainErr
	}
	if !burstOK || !sustainOK {
		return model.Message{}, &model.RateLimitedError{RetryAfter: max(burstRetry, sustainRetry)}
	}

	var (
		msg      model.Message
		banned   bool
		replayed bool
		err      error
	)
	if key == "" {
		msg, banned, err = u.store.CreateMessage(ctx, roomPublicID, userID, content)
	} else {
		msg, banned, replayed, err = u.store.CreateMessageWithKey(ctx, roomPublicID, userID, content, key)
	}
	if err != nil {
		return model.Message{}, err
	}
	// 存的瞬間才發現是重送：訊息早就廣播過了，這次不廣播
	if replayed {
		msg.IdempotencyKey = key
		return msg, nil
	}
	// 帶進廣播：發送的 client 靠它對上自己本機的 pending 那一列（沒帶 key 時是 ""，JSON 省略）
	msg.IdempotencyKey = key

	// DB 已經存好了：廣播失敗只記 log、仍回成功（回 5xx 的話 client 重送會變成重複的訊息）
	// 沒收到即時廣播的人下次載入歷史訊息時還是看得到
	// 被 ban（shadow ban）的作者：訊息已存，照常回成功，但不廣播，別人看不到；對他自己看不出任何差別
	if !banned {
		u.notifier.NotifyMessage(ctx, roomPublicID, msg)
	}
	return msg, nil
}

// 讀房間的歷史訊息（舊到新，最多 HistoryLimit 則）；公開，不用登入
// hasMore：查詢方向上還有沒有看得到的訊息（沒游標 / before = 更舊的，after = 更新的）
// viewerID 是看的人：0 = 訪客（user id 從 1 開始）；被 ban 的作者自己看得到自己的訊息，其他人看不到
// cursor：HistoryNewest（零值）= 最新的一段；HistoryAfter = 緊接在該則之後的一段；HistoryBefore = 緊接在該則之前的一段
// error 帶步驟名稱（get room / check cursor / query messages），房間不存在時 errors.Is(err, model.ErrRoomNotFound) 仍成立；
// cursor 的訊息不在這間房時 errors.Is(err, model.ErrCursorNotInRoom) 成立
// 用途：GET /rooms/{public_id}/messages
func (u *MessageUseCase) History(ctx context.Context, roomPublicID string, viewerID int64, cursor model.HistoryCursor) (msgs []model.Message, hasMore bool, err error) {
	// GET 分兩步：先用 public id 查房間拿內部 id，再查訊息（POST 則是 CreateMessage 內一次做完）
	// 因為這個 API 每次進房才打一次；兩步之間房間剛好被刪的 race，
	// 只會多回一次剛刪房間的歷史訊息，無害
	// 房間查詢在游標檢查之前：房間不存在要回 404，不能被游標的 400 蓋掉
	room, err := u.store.GetRoomByPublicID(ctx, roomPublicID)
	if err != nil {
		return nil, false, fmt.Errorf("get room: %w", err)
	}

	if cursor.HasCursor() {
		// 游標必須是這間房的訊息：擋掉拿別間房（或已不存在）的舊游標；
		// 沒有 race，因為 production 不會刪訊息（存在過就一直存在）
		ok, err := u.store.MessageInRoom(ctx, room.ID, cursor.ID)
		if err != nil {
			return nil, false, fmt.Errorf("check cursor: %w", err)
		}
		if !ok {
			return nil, false, fmt.Errorf("check cursor: %w", model.ErrCursorNotInRoom)
		}
	}

	switch cursor.Direction {
	case model.HistoryAfter:
		// ASC 查出來就是舊到新，不用反轉
		msgs, hasMore, err = u.store.QueryMessagesAfter(ctx, room.ID, viewerID, cursor.ID, HistoryLimit)
	case model.HistoryBefore:
		msgs, hasMore, err = u.store.QueryMessagesBefore(ctx, room.ID, viewerID, cursor.ID, HistoryLimit)
		// DESC 才拿得到緊鄰的那一段；DB 出來是新到舊
		slices.Reverse(msgs)
	default:
		msgs, hasMore, err = u.store.QueryMessage(ctx, room.ID, viewerID, HistoryLimit)
		// DB query出來的是新到舊
		slices.Reverse(msgs)
	}
	if err != nil {
		return nil, false, fmt.Errorf("query messages: %w", err)
	}
	return msgs, hasMore, nil
}
