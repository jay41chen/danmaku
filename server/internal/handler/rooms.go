package handler

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"strconv"

	"github.com/jay41chen/danmaku/server/internal/httpx"
	"github.com/jay41chen/danmaku/server/internal/model"
)

// limit 沒帶時的預設值；上限是 model.MaxRoomListLimit（超過會被降到上限）
const defaultRoomListLimit = 20

// 這個 handler 需要的 use case 方法（為什麼定義在這裡見 ADR 0009）
type roomUseCase interface {
	CreateRoom(ctx context.Context, ownerID int64, name string) (model.Room, error)
	GetRoom(ctx context.Context, publicID string) (model.Room, error)
	ListRooms(ctx context.Context, ownerID *int64, after *model.RoomCursor, limit int) ([]model.Room, *model.RoomCursor, error)
	ListPopularRooms(ctx context.Context, limit int) ([]model.PopularRoom, error)
}

// GET /rooms 的 sort 參數：沒帶或空 = 預設（新到舊、cursor 分頁）；viewers = 依目前人數
const sortViewers = "viewers"

var (
	errInvalidSort = &model.CodedError{Code: "invalid_sort", Message: "invalid sort"}
	// sort=viewers 是前 N 名、沒有分頁
	errPageTokenNotSupported = &model.CodedError{Code: "page_token_not_supported", Message: "page_token not supported with this sort"}
)

// sort=viewers 的列表項目；不動 roomListItem，預設列表的 JSON 才不會變
type popularRoomItem struct {
	RoomName    string `json:"room_name"`
	PublicID    string `json:"public_id"`
	ViewerCount int    `json:"viewer_count"`
}

// sort=viewers 沒有 next_page_token
type popularRoomListResponse struct {
	Rooms []popularRoomItem `json:"rooms"`
}

type RoomHandler struct {
	rooms  roomUseCase
	logger *slog.Logger
}

// constructor
func NewRoomHandler(rooms roomUseCase) *RoomHandler {
	return &RoomHandler{
		rooms:  rooms,
		logger: slog.Default().With("component", "rooms"),
	}
}

// POST /rooms 的 request body
type createRoomRequest struct {
	RoomName string `json:"room_name"`
}

// 列表裡每個房間只給這兩個欄位
// 不直接序列化 model.Room：store 的列表沒有 JOIN users，owner_username 是空的，
// 直接輸出會多出空的 owner_username 和 created_at
type roomListItem struct {
	RoomName string `json:"room_name"`
	PublicID string `json:"public_id"`
}

// next_page_token 沒有下一頁時整個欄位省略
type roomListResponse struct {
	Rooms         []roomListItem `json:"rooms"`
	NextPageToken string         `json:"next_page_token,omitempty"`
}

// flow:
// 取 user id（RequireAuth 放的）
// 解析 body
// 交給 use case（房名驗證 + 額度檢查都在裡面；房名不合規範 → 400 + 該 error 的 code）
// 回 201
func (h *RoomHandler) HandleCreateRoom(w http.ResponseWriter, r *http.Request) {
	userID, ok := requireUserID(w, r, h.logger)
	if !ok {
		return
	}

	var req createRoomRequest
	if err := httpx.DecodeJSONBody(w, r, &req); err != nil {
		httpx.WriteError(w, http.StatusBadRequest, "invalid_json", "invalid JSON body")
		return
	}

	room, err := h.rooms.CreateRoom(r.Context(), userID, req.RoomName)
	var coded *model.CodedError
	if errors.As(err, &coded) {
		// 房名驗證沒過：code 和 message 直接回給 client
		httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, coded)
		return
	}
	if errors.Is(err, model.ErrRoomLimitReached) {
		// 額度是「權限」問題，所以回 403：
		//   409 是「跟現有資料衝突」（例如帳號重複）；422 是「請求內容本身有問題」，這裡請求內容沒錯
		// 403 的原因由 body 的 code（room_limit_reached）告訴 client
		httpx.WriteError(w, http.StatusForbidden, "room_limit_reached", "room limit reached")
		return
	}
	if errors.Is(err, model.ErrRoomOwnerNotFound) {
		// user 已刪除但 access token 還沒過期：回跟 RequireAuth 一模一樣的 401
		httpx.WriteUnauthorized(w)
		return
	}
	if err != nil {
		h.logger.ErrorContext(r.Context(), "create room failed", "error", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return
	}

	httpx.WriteJSON(w, r, h.logger, http.StatusCreated, room)
}

// 公開：知道 public_id 的人都能查
func (h *RoomHandler) HandleGetRoom(w http.ResponseWriter, r *http.Request) {
	room, err := h.rooms.GetRoom(r.Context(), r.PathValue("public_id"))
	if errors.Is(err, model.ErrRoomNotFound) {
		// 已刪除的房間也回 404、不是 410：不讓外人知道「這個房間曾經存在過」
		httpx.WriteError(w, http.StatusNotFound, "room_not_found", "room not found")
		return
	}
	if err != nil {
		h.logger.ErrorContext(r.Context(), "get room failed", "error", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return
	}

	httpx.WriteJSON(w, r, h.logger, http.StatusOK, room)
}

// GET /rooms：公開，列出所有人的房間
// ?sort=viewers → 依目前人數的前 N 名（listPopularRooms）；其他值 400；沒帶 = 預設列表
// 驗證順序：sort → limit → page_token；任何一個不合格都不碰 use case
func (h *RoomHandler) HandleListRooms(w http.ResponseWriter, r *http.Request) {
	switch r.URL.Query().Get("sort") {
	case "":
		h.listRooms(w, r, nil)
	case sortViewers:
		h.listPopularRooms(w, r)
	default:
		httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, errInvalidSort)
	}
}

// sort=viewers：limit 規則同預設列表；不支援 page_token（帶了就 400）
func (h *RoomHandler) listPopularRooms(w http.ResponseWriter, r *http.Request) {
	limit, ok := parseListLimit(w, r)
	if !ok {
		return
	}
	if r.URL.Query().Get("page_token") != "" {
		httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, errPageTokenNotSupported)
		return
	}

	rooms, err := h.rooms.ListPopularRooms(r.Context(), limit)
	if errors.Is(err, model.ErrViewerRankingUnavailable) {
		h.logger.ErrorContext(r.Context(), "viewer ranking unavailable", "error", err)
		httpx.WriteError(w, http.StatusServiceUnavailable, "viewer_ranking_unavailable", "viewer ranking unavailable")
		return
	}
	if err != nil {
		h.logger.ErrorContext(r.Context(), "list popular rooms failed", "error", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return
	}

	// make 而不是 var：沒有資料時 JSON 要是 []、不是 null
	resp := popularRoomListResponse{Rooms: make([]popularRoomItem, 0, len(rooms))}
	for _, pr := range rooms {
		resp.Rooms = append(resp.Rooms, popularRoomItem{RoomName: pr.Room.Name, PublicID: pr.Room.PublicID, ViewerCount: pr.ViewerCount})
	}
	httpx.WriteJSON(w, r, h.logger, http.StatusOK, resp)
}

// GET /me/rooms：要登入，只列出自己的房間
func (h *RoomHandler) HandleListMyRooms(w http.ResponseWriter, r *http.Request) {
	// 跟 HandleMe 一樣：回應看是誰在問，所以 CDN / 瀏覽器都不能存
	// 放在最前面：錯誤回應也不該被快取
	w.Header().Set("Cache-Control", "no-store")

	userID, ok := requireUserID(w, r, h.logger)
	if !ok {
		return
	}
	h.listRooms(w, r, &userID)
}

// 兩個列表 endpoint 共用；userID 為 nil = 不限 owner
// 驗證順序：先 limit、再 page_token；任何一個不合格都不碰 DB
func (h *RoomHandler) listRooms(w http.ResponseWriter, r *http.Request, userID *int64) {
	query := r.URL.Query()

	limit, ok := parseListLimit(w, r)
	if !ok {
		return
	}

	// 沒帶或空字串 = 第一頁
	var after *model.RoomCursor
	if raw := query.Get("page_token"); raw != "" {
		cursor, err := decodePageToken(raw)
		if err != nil {
			// 不說是哪一項壞掉
			httpx.WriteCodedError(w, r, h.logger, http.StatusBadRequest, errInvalidPageToken)
			return
		}
		after = &cursor
	}

	rooms, next, err := h.rooms.ListRooms(r.Context(), userID, after, limit)
	if err != nil {
		h.logger.ErrorContext(r.Context(), "list rooms failed", "error", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
		return
	}

	// make 而不是 var：沒有資料時 JSON 要是 []、不是 null
	resp := roomListResponse{Rooms: make([]roomListItem, 0, len(rooms))}
	for _, room := range rooms {
		resp.Rooms = append(resp.Rooms, roomListItem{RoomName: room.Name, PublicID: room.PublicID})
	}
	if next != nil {
		token, err := encodePageToken(*next)
		if err != nil {
			h.logger.ErrorContext(r.Context(), "encode page token failed", "error", err)
			httpx.WriteError(w, http.StatusInternalServerError, "internal_error", "internal server error")
			return
		}
		resp.NextPageToken = token
	}

	httpx.WriteJSON(w, r, h.logger, http.StatusOK, resp)
}

// 列表 endpoint 共用：解析 query 的 limit（房間列表、角色名單都用）
// 沒帶用預設值；不是整數或 < 1 → 400 invalid_limit（?limit= 空字串也算）；
// 超過上限自動降到上限（AIP-158，上限是 server 細節，client 不用知道）
// 回傳 false = 已經回了 400，呼叫端直接 return
func parseListLimit(w http.ResponseWriter, r *http.Request) (int, bool) {
	limit := defaultRoomListLimit
	if r.URL.Query().Has("limit") {
		n, err := strconv.Atoi(r.URL.Query().Get("limit"))
		if err != nil || n < 1 {
			httpx.WriteError(w, http.StatusBadRequest, "invalid_limit", "invalid limit")
			return 0, false
		}
		if n > model.MaxRoomListLimit {
			n = model.MaxRoomListLimit
		}
		limit = n
	}
	return limit, true
}
