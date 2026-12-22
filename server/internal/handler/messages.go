package handler

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"regexp"
	"strconv"
	"time"

	"github.com/jay41chen/danmaku/server/internal/httpx"
	"github.com/jay41chen/danmaku/server/internal/middleware"
	"github.com/jay41chen/danmaku/server/internal/model"
	prom "github.com/jay41chen/danmaku/server/internal/prometheus"
)

// Idempotency-Key header 的格式：標準 UUID 字串（8-4-4-4-12，大小寫皆可）
// 在 handler 先擋，不合格式的不會走到 DB 的 ::uuid 轉型
var idempotencyKeyPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// 廣播（Redis PUBLISH）的上限時間：Redis 正常 < 1ms，500ms 只是卡住時的保險
const publishTimeout = 500 * time.Millisecond

// 這個 handler 需要的 Redis 方法（為什麼定義在這裡見 ADR 0009）
type messagePublisher interface {
	Publish(ctx context.Context, roomID, msg string) error // 發到 roomChannel(roomID)
}

// 這個 handler 需要的 use case 方法（為什麼定義在這裡見 ADR 0009）
type messageUseCase interface {
	Post(ctx context.Context, roomPublicID string, userID int64, content, key string) (model.Message, error)
	History(ctx context.Context, roomPublicID string, viewerID int64, cursor model.HistoryCursor) ([]model.Message, error)
}

// 訊息 handler：只處理 HTTP，業務規則在 use case
type MessageHandler struct {
	messages messageUseCase
	logger   *slog.Logger
}

// constructor
func NewMessageHandler(messages messageUseCase) *MessageHandler {
	return &MessageHandler{
		messages: messages,
		logger:   slog.Default().With("component", "messages"),
	}
}

// POST /rooms/{public_id}/messages 的 request body
type createMessageRequest struct {
	Content string `json:"content"`
}

// 公開：讀歷史訊息不用登入，知道 public_id 的人都能讀
// 有帶 token（OptionalAuth 放進 context）時會認出是誰：被 ban 的作者看得到自己的訊息
func (h *MessageHandler) HandleGetRoomMessages(w http.ResponseWriter, r *http.Request) {
	h.getMessages(w, r, r.PathValue("public_id"))
}

// 游標格式錯（兩個都帶、或數字不合法）時回這個；Code 跟 rooms 的 page token 一樣是 invalid_cursor
var errMalformedHistoryCursor = &model.CodedError{Code: "invalid_cursor", Message: "after and before must be a positive message id, and only one of them"}

// 游標的訊息不在這間房時回這個（拿別間房或已刪除訊息的游標）
var errHistoryCursorNotInRoom = &model.CodedError{Code: "invalid_cursor", Message: "cursor message not found in this room"}

// 解析 ?after= / ?before=：各是一個 > 0 的 int64 訊息 id，兩個不能同時出現
// 用 Has 判斷有沒有帶：?after=（空字串）也算帶了，要回 400，不能當成沒帶
// ok = false 表示格式不合法（呼叫端回 400 invalid_cursor）
func parseHistoryCursor(r *http.Request) (cursor model.HistoryCursor, ok bool) {
	q := r.URL.Query()
	hasAfter, hasBefore := q.Has("after"), q.Has("before")
	if hasAfter && hasBefore {
		return cursor, false
	}
	parse := func(v string) (int64, bool) {
		id, err := strconv.ParseInt(v, 10, 64)
		// 只接受標準寫法（擋 +5、005）：同一個 cursor 只有一種 URL；先嚴格，之後要放寬不會弄壞 client（同兩個參數同時帶回 400 的原則）
		return id, err == nil && id > 0 && strconv.FormatInt(id, 10) == v
	}
	if hasAfter {
		id, ok := parse(q.Get("after"))
		return model.HistoryCursor{Direction: model.HistoryAfter, ID: id}, ok
	}
	if hasBefore {
		id, ok := parse(q.Get("before"))
		return model.HistoryCursor{Direction: model.HistoryBefore, ID: id}, ok
	}
	return cursor, true
}

// 讀歷史訊息；use case 回的 error 翻成 400 / 404 / 500
func (h *MessageHandler) getMessages(w http.ResponseWriter, r *http.Request, roomPublicID string) {
	// 沒經過 OptionalAuth 或沒帶 token → ok = false、viewerID 是 0（訪客）
	viewerID, _ := middleware.UserIDFromContext(r.Context())
	// 格式錯的游標在這裡就擋，不用查 DB；即使房間不存在也是 400（不記 log：不把原始輸入寫進 log）
	cursor, ok := parseHistoryCursor(r)
	if !ok {
		httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, errMalformedHistoryCursor)
		return
	}
	msgs, err := h.messages.History(r.Context(), roomPublicID, viewerID, cursor)
	if errors.Is(err, model.ErrCursorNotInRoom) {
		httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, errHistoryCursorNotInRoom)
		return
	}
	if errors.Is(err, model.ErrRoomNotFound) {
		// 已刪除的房間也回 404（跟 HandleGetRoom 一樣）
		httpx.WriteError(w, http.StatusNotFound, "room_not_found", "room not found")
		return
	}
	if err != nil {
		h.logger.ErrorContext(r.Context(), "get messages failed", "error", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return
	}

	// 只有 200 才加（4xx / 5xx 不加，不然錯誤回應會被 CDN 快取）
	// s-maxage 只對 CDN / 共用快取有作用，對瀏覽器沒有作用；TTL 1 秒是為了讓重連補撈拿得到剛發生的洞（同一秒內大量重連的人共用一份回應，不會一起打到 DB）
	// 上限：快照最多舊 1 秒，所以接上 CDN 後，每次補撈最多可能漏最後約 1 秒；到時再決定補撈要不要繞過快取
	// 現在 prod 前面沒有 CDN，這行沒有作用也沒有風險
	// 之後前面放 CDN 或 nginx 時：要避免快取到期瞬間全部回源，要開 stale-while-updating 類設定
	// （實測 nginx 只開 proxy_cache_lock 時，EXPIRED 的 1000 個併發全部回源；加上 proxy_cache_use_stale updating 後最多 1 個）
	//
	// 登入者和訪客看到的內容不同（被 ban 的人看得到自己的訊息），所以：
	// - 一律 Vary: Authorization，快取不能把有 / 沒有 token 的回應混著用
	// - 帶 Authorization 的 request 的回應若標 public / s-maxage，共用快取可以存起來（RFC 9111 §3.5），
	//   之後沒帶 token 的人也會拿到這份，被 ban 者「看得到自己訊息」的版本就洩漏給所有人；所以登入者的回應用 private, no-store
	// - 訪客的回應跟以前一樣 public, s-maxage=1
	w.Header().Set("Vary", "Authorization")
	if viewerID != 0 {
		w.Header().Set("Cache-Control", "private, no-store")
	} else {
		w.Header().Set("Cache-Control", "public, s-maxage=1")
	}
	httpx.WriteJSON(w, r, h.logger, http.StatusOK, msgs)
}

// 要登入（RequireAuth）；訊息存進 path 指定的房間
func (h *MessageHandler) HandleCreateRoomMessage(w http.ResponseWriter, r *http.Request) {
	h.createMessage(w, r, r.PathValue("public_id"))
}

// flow:
// 取 user id（RequireAuth 放的）
// 讀 Idempotency-Key header（沒帶 = ""；帶了但不是 UUID → 400 invalid_idempotency_key）
// 解析 body
// 交給 use case（檢查內容、限流、存 DB、廣播）
// 回 201
func (h *MessageHandler) createMessage(w http.ResponseWriter, r *http.Request, roomPublicID string) {
	userID, ok := requireUserID(w, r, h.logger)
	if !ok {
		return
	}

	key := r.Header.Get("Idempotency-Key")
	if key != "" && !idempotencyKeyPattern.MatchString(key) {
		httpx.WriteError(w, http.StatusBadRequest, "invalid_idempotency_key", "Idempotency-Key must be a UUID")
		return
	}

	var req createMessageRequest
	if err := httpx.DecodeJSONBody(w, r, &req); err != nil {
		httpx.WriteError(w, http.StatusBadRequest, "invalid_json", "invalid JSON body")
		return
	}

	msg, err := h.messages.Post(r.Context(), roomPublicID, userID, req.Content, key)
	if writeIfRateLimited(w, err) {
		return
	}
	var coded *model.CodedError
	switch {
	case errors.As(err, &coded):
		httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, coded)
		return
	case errors.Is(err, model.ErrRoomNotFound):
		// 房間不存在或已刪除（兩者都不讓外人分辨）
		httpx.WriteError(w, http.StatusNotFound, "room_not_found", "room not found")
		return
	case errors.Is(err, model.ErrMessageUserNotFound):
		// user 已刪除但 access token 還沒過期：回跟 RequireAuth 一模一樣的 401
		// client 會去 /refresh → refresh token 已經被 CASCADE 刪掉 → 401 → 跳登入
		httpx.WriteUnauthorized(w)
		return
	case err != nil:
		h.logger.ErrorContext(r.Context(), "create message failed", "error", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return
	}

	// body 是 msg 本身，不是 envelope：envelope 是 WS 的格式
	httpx.WriteJSON(w, r, h.logger, http.StatusCreated, msg)
}

// 把 envelope 編碼後發到房間的 Redis channel；失敗只記 log 並計數、不回傳 error（呼叫端的 DB 已經 commit，沒有補救的辦法）
// 抽成共用函式：訊息廣播和 user_hidden 廣播走同一條路，timeout / 失敗計數的規則只有一份
func publishEnvelope(ctx context.Context, logger *slog.Logger, pub messagePublisher, roomPublicID string, env wsEnvelope) {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), publishTimeout)
	defer cancel()
	data, err := json.Marshal(env)
	if err != nil {
		logger.ErrorContext(ctx, "marshal ws envelope failed", "error", err)
		return
	}
	if err := pub.Publish(ctx, roomPublicID, string(data)); err != nil {
		prom.PublishFailed()
		logger.ErrorContext(ctx, "publish to redis failed", "error", err)
	}
}
