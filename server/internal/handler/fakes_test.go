package handler

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/auth"
	"github.com/jay41chen/danmaku/server/internal/httpx"
	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/usecase"
)

// handler test 共用的假 DB：auth / room / message handler 的 store interface 都靠它實作
// 沒有 embed 任何 interface：少實作 handler 需要的方法會直接 compile 不過，不用等到 runtime nil panic
type fakeDBStore struct {
	msgs    []model.Message
	hasMore bool // 歷史查詢回傳的 hasMore
	err     error

	// CreateMessage 用
	createdMsg       model.Message
	createMsgErr     error
	createBanned     bool  // CreateMessage 回傳的「作者被 ban」
	gotMsgUserID     int64 // spy：CreateMessage 收到的 user id
	gotMsgContent    string
	gotMsgRoomPublic string // spy：CreateMessage 收到的 room public id
	gotQueryRoomID   int64  // spy：QueryMessage 收到的 room id
	gotQueryLimit    int    // spy：QueryMessage 收到的 limit
	gotQueryViewer   int64  // spy：QueryMessage 收到的 viewer id（0 = 訪客）
	queryMsgCalled   bool   // spy：QueryMessage 有沒有被呼叫（不能用 gotQueryRoomID == 0 判斷：零值 room 也會傳 0）
	createMsgCalled  bool

	// 歷史訊息的游標用
	cursorInRoom     bool   // MessageInRoom 回傳值
	cursorCheckErr   error  // MessageInRoom 回傳的 error
	cursorCheckCalls int    // spy：MessageInRoom 被呼叫幾次
	gotCursorMsgID   int64  // spy：MessageInRoom 收到的 message id
	gotQueryKind     string // spy：最後呼叫的查詢："newest" / "before" / "after"
	gotQueryCursorID int64  // spy：Before / After 收到的游標 id
	// 不是 nil 時，CreateMessage 在回傳成功前先呼叫（test 用來模擬「INSERT 成功後 client 斷線」）
	onCreateMessage func()

	// 帶 key 的路徑
	keyedCalled   bool
	gotKeyedKey   string
	keyedReplayed bool
	findFound     bool
	findMsg       model.Message
	findCalled    bool
	gotFindKey    string

	// CreateUser 用
	createID    int64
	createErr   error
	gotUsername string // spy：handler 傳進來的參數
	gotHash     string

	// GetUser 用
	user          model.User
	getErr        error
	getUserCalled bool // spy：GetUser 有沒有被呼叫

	// GetUserByID 用
	userByID    model.User
	getByIDErr  error
	gotByIDCall int64 // spy：GetUserByID 收到的 id

	// refresh token 用
	createTokenErr error
	gotTokenUserID int64 // spy：CreateRefreshToken 收到的 user id
	gotTokenHash   string
	rotateUserID   int64
	rotateErr      error
	gotOldHash     string // spy：RotateRefreshToken 收到的舊 hash
	revokeErr      error
	gotRevokeHash  string // spy：RevokeRefreshToken 收到的 hash

	// CreateRoom 用
	createdRoom     model.Room
	createRoomErr   error
	gotRoomOwnerID  int64 // spy：CreateRoom 收到的 owner id
	gotRoomName     string
	createRoomCalls int

	// GetRoomByPublicID 用
	room          model.Room
	getRoomErr    error
	gotRoomPublic string // spy：GetRoomByPublicID 收到的 public id

	// GetRoomLists 用
	listRooms      []model.Room
	listNextCursor *model.RoomCursor
	listRoomsErr   error
	listRoomsCalls int
	gotListUserID  *int64 // spy：GetRoomLists 收到的 userID（nil = 不限 owner）
	gotListAfter   *model.RoomCursor
	gotListLimit   int
}

func (f *fakeDBStore) QueryMessage(ctx context.Context, roomID, viewerID int64, limit int) ([]model.Message, bool, error) {
	f.queryMsgCalled = true
	f.gotQueryRoomID = roomID
	f.gotQueryLimit = limit
	f.gotQueryViewer = viewerID
	f.gotQueryKind = "newest"
	return f.msgs, f.hasMore, f.err
}

func (f *fakeDBStore) QueryMessagesBefore(ctx context.Context, roomID, viewerID, beforeID int64, limit int) ([]model.Message, bool, error) {
	f.queryMsgCalled = true
	f.gotQueryRoomID, f.gotQueryViewer, f.gotQueryLimit = roomID, viewerID, limit
	f.gotQueryKind, f.gotQueryCursorID = "before", beforeID
	return f.msgs, f.hasMore, f.err
}

func (f *fakeDBStore) QueryMessagesAfter(ctx context.Context, roomID, viewerID, afterID int64, limit int) ([]model.Message, bool, error) {
	f.queryMsgCalled = true
	f.gotQueryRoomID, f.gotQueryViewer, f.gotQueryLimit = roomID, viewerID, limit
	f.gotQueryKind, f.gotQueryCursorID = "after", afterID
	return f.msgs, f.hasMore, f.err
}

func (f *fakeDBStore) MessageInRoom(ctx context.Context, roomID, messageID int64) (bool, error) {
	f.cursorCheckCalls++
	f.gotCursorMsgID = messageID
	return f.cursorInRoom, f.cursorCheckErr
}

func (f *fakeDBStore) CreateMessage(ctx context.Context, roomPublicID string, userID int64, content string) (model.Message, bool, error) {
	f.createMsgCalled = true
	f.gotMsgRoomPublic, f.gotMsgUserID, f.gotMsgContent = roomPublicID, userID, content
	if f.onCreateMessage != nil {
		f.onCreateMessage()
	}
	return f.createdMsg, f.createBanned, f.createMsgErr
}

func (f *fakeDBStore) CreateMessageWithKey(ctx context.Context, roomPublicID string, userID int64, content, key string) (model.Message, bool, bool, error) {
	f.keyedCalled = true
	f.gotKeyedKey = key
	f.gotMsgRoomPublic, f.gotMsgUserID, f.gotMsgContent = roomPublicID, userID, content
	return f.createdMsg, f.createBanned, f.keyedReplayed, f.createMsgErr
}

func (f *fakeDBStore) FindMessageByKey(ctx context.Context, userID int64, key string) (model.Message, bool, error) {
	f.findCalled = true
	f.gotFindKey = key
	return f.findMsg, f.findFound, nil
}

func (f *fakeDBStore) CreateUser(ctx context.Context, username, passwordHash string) (int64, error) {
	f.gotUsername, f.gotHash = username, passwordHash
	return f.createID, f.createErr
}

func (f *fakeDBStore) GetUser(ctx context.Context, username string) (model.User, error) {
	f.getUserCalled = true
	return f.user, f.getErr
}

func (f *fakeDBStore) GetUserByID(ctx context.Context, id int64) (model.User, error) {
	f.gotByIDCall = id
	return f.userByID, f.getByIDErr
}

func (f *fakeDBStore) CreateRefreshToken(ctx context.Context, userID int64, tokenHash string, ttl time.Duration) error {
	f.gotTokenUserID, f.gotTokenHash = userID, tokenHash
	return f.createTokenErr
}

func (f *fakeDBStore) RotateRefreshToken(ctx context.Context, oldHash, newHash string, ttl, grace time.Duration) (int64, error) {
	f.gotOldHash = oldHash
	return f.rotateUserID, f.rotateErr
}

func (f *fakeDBStore) RevokeRefreshToken(ctx context.Context, tokenHash string) error {
	f.gotRevokeHash = tokenHash
	return f.revokeErr
}

func (f *fakeDBStore) CreateRoom(ctx context.Context, ownerID int64, name string, maxRooms int) (model.Room, error) {
	f.createRoomCalls++
	f.gotRoomOwnerID, f.gotRoomName = ownerID, name
	return f.createdRoom, f.createRoomErr
}

func (f *fakeDBStore) GetRoomByPublicID(ctx context.Context, publicID string) (model.Room, error) {
	f.gotRoomPublic = publicID
	return f.room, f.getRoomErr
}

func (f *fakeDBStore) GetRoomLists(ctx context.Context, userID *int64, after *model.RoomCursor, limit int) ([]model.Room, *model.RoomCursor, error) {
	f.listRoomsCalls++
	f.gotListUserID, f.gotListAfter, f.gotListLimit = userID, after, limit
	return f.listRooms, f.listNextCursor, f.listRoomsErr
}

func (f *fakeDBStore) GetRoomsByPublicIDs(ctx context.Context, publicIDs []string) ([]model.Room, error) {
	return nil, errors.New("not used in handler tests")
}

// handler test 用的假 limiter：照 test 設好的劇本回答，不真的計數
type fakeRateLimiter struct {
	blockKey   string                   // 收到這個 key 就回 allowed=false
	retryAfter time.Duration            // 被擋時回傳的等待時間
	blocks     map[string]time.Duration // 多個 key 同時被擋時用：key → 該 key 的等待時間
	err        error                    // 不是 nil 就直接回傳這個錯（模擬 Redis 掛了）
	errKey     string                   // 不是空字串時只有這個 key 回 err；空字串 = 每個 key 都回 err（原本的行為）

	allowKeys   []string // spy：Allow 收到過的 key
	allowLimits []int    // spy：Allow 收到過的 limit（跟 allowKeys 同順序）
	resetKeys   []string // spy：Reset 收到過的 key
	refundKeys  []string // spy：Refund 收到過的 key
}

func (f *fakeRateLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	f.allowKeys = append(f.allowKeys, key) // spy：記下被問過的 key
	f.allowLimits = append(f.allowLimits, limit)
	if f.err != nil && (f.errKey == "" || key == f.errKey) {
		return false, 0, f.err // 模擬 Redis 掛了；有 err 時呼叫端不看前兩個值
	}
	if key == f.blockKey {
		return false, f.retryAfter, nil
	}
	if d, ok := f.blocks[key]; ok {
		return false, d, nil
	}
	return true, 0, nil
}

func (f *fakeRateLimiter) Reset(ctx context.Context, keys []string) error {
	f.resetKeys = append(f.resetKeys, keys...) // spy：只記錄，不真的清什麼
	return nil
}

func (f *fakeRateLimiter) Refund(ctx context.Context, key string) error {
	f.refundKeys = append(f.refundKeys, key) // spy：只記錄，不真的退
	return nil
}

// handler test 共用的 token issuer：簽 / 驗都是純計算、沒有 I/O，直接用真的，不用 fake
var testTokens = func() *auth.TokenIssuer {
	issuer, err := auth.NewTokenIssuer(strings.Repeat("k", 32), time.Hour)
	if err != nil {
		panic(err)
	}
	return issuer
}()

// auth handler test 的組裝：use case 和 handler 共用同一組 fake，
// 這樣 test 看到的 spy（allowKeys / resetKeys / gotTokenHash …）不分是哪一層呼叫的
func newTestAuthHandler(db *fakeDBStore, limiter *fakeRateLimiter, tokens interface {
	IssueAccessToken(userID int64) (token string, expiresIn time.Duration, err error)
}) *AuthHandler {
	return NewAuthHandler(usecase.NewAuthUseCase(db, limiter, tokens, &fakeLeakedPasswordChecker{}, nil), "")
}

// 假的外洩查詢：unit test 不打真的 HIBP；零值代表「沒外洩」
type fakeLeakedPasswordChecker struct {
	leaked bool
}

func (f *fakeLeakedPasswordChecker) IsLeaked(ctx context.Context, password string) (bool, error) {
	return f.leaked, nil
}

// 一定簽失敗的 issuer：真的 HS256 不會失敗，只能用 fake 走到這條路
type failingTokenIssuer struct{}

func (failingTokenIssuer) IssueAccessToken(userID int64) (string, time.Duration, error) {
	return "", 0, errors.New("sign failed")
}

// handler test 用的假 Redis：記下 Publish / JoinRoom / LeaveRoom 的呼叫，Subscribe 只存 handler 然後立刻返回
// WS 的 handler 在 server 端 goroutine 呼叫 JoinRoom / LeaveRoom，所以這些 spy 都用 mutex 保護
// 同步執行的 test 可以直接讀 published / publishedRooms
var (
	_ messagePublisher = (*fakeRedis)(nil)
	_ wsPubSub         = (*fakeRedis)(nil)
	_ healthChecker    = (*fakeRedis)(nil)
)

type fakeRedis struct {
	publishErr error
	published  []string // spy：Publish 收到過的訊息
	// spy：Publish 收到過的 room id（跟 published 同 index）
	publishedRooms []string
	// spy：Publish 呼叫當下 ctx 的狀態（跟 published 同 index）
	// 不存 ctx 本身：broadcast 一回來就 defer cancel()，事後再看 Err() 一定是 canceled
	publishCtxs []publishCtxSnapshot

	mu       sync.Mutex
	handler  func(roomID, msg string) // Subscribe 收到的 handler，test 用 deliver 推訊息進去
	onResync func(roomID string)      // Subscribe 收到的 onResync，test 用 deliverResync 觸發
	joinErr  error                    // 不是 nil 時 JoinRoom 回傳這個錯
	joined   []string                 // spy：JoinRoom 收到過的 room id
	left     []string                 // spy：LeaveRoom 收到過的 room id

	// 不是 nil 時 JoinRoom 會先對 joinEntered 送一個訊號，再卡到 joinBlock 被 close 才回傳
	// 用來在 test 裡把 JoinRoom 停在「Redis I/O 進行中」，製造 race 情境；兩個都是 nil 時不影響既有 test
	joinEntered chan struct{}
	joinBlock   chan struct{}
}

type publishCtxSnapshot struct {
	ctx         context.Context // 只拿來讀 Value；Err / Deadline 看下面的快照
	err         error
	deadline    time.Time
	hasDeadline bool
}

func (f *fakeRedis) Publish(ctx context.Context, roomID, msg string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.published = append(f.published, msg)
	f.publishedRooms = append(f.publishedRooms, roomID)
	deadline, hasDeadline := ctx.Deadline()
	f.publishCtxs = append(f.publishCtxs, publishCtxSnapshot{ctx: ctx, err: ctx.Err(), deadline: deadline, hasDeadline: hasDeadline})
	return f.publishErr
}

func (f *fakeRedis) Subscribe(ctx context.Context, handler func(roomID, msg string), onResync func(roomID string)) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.handler = handler
	f.onResync = onResync
	return nil
}

func (f *fakeRedis) JoinRoom(ctx context.Context, roomID string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.joined = append(f.joined, roomID)
	err := f.joinErr
	entered, block := f.joinEntered, f.joinBlock
	f.mu.Unlock()
	if entered != nil {
		entered <- struct{}{}
	}
	if block != nil {
		<-block
	}
	f.mu.Lock() // 讓上面的 defer Unlock 成對
	return err
}

func (f *fakeRedis) LeaveRoom(ctx context.Context, roomID string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.left = append(f.left, roomID)
}

func (f *fakeRedis) CheckHealth(ctx context.Context) error { return nil }

// 模擬 Redis 推來一則訊息：呼叫 Subscribe 存下的 handler（要先呼叫 StartBroadcast）
func (f *fakeRedis) deliver(roomID, msg string) {
	f.mu.Lock()
	h := f.handler
	f.mu.Unlock()
	h(roomID, msg)
}

// 模擬 PubSub 重建後某間房重新訂閱好了：呼叫 Subscribe 存下的 onResync（要先呼叫 StartBroadcast）
func (f *fakeRedis) deliverResync(roomID string) {
	f.mu.Lock()
	r := f.onResync
	f.mu.Unlock()
	r(roomID)
}

func (f *fakeRedis) joinedRooms() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.Clone(f.joined)
}

func (f *fakeRedis) leftRooms() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.Clone(f.left)
}

// 解析錯誤回應 {"error":{"code":..,"message":..}}：用 DisallowUnknownFields 嚴格解，欄位多一個少一個都會失敗
// 同時確認 Content-Type 是 JSON，handler test 比對錯誤用 status + code，不比文字
func decodeErrorBody(t *testing.T, rec *httptest.ResponseRecorder) httpx.ErrorDetail {
	t.Helper()
	if ct := rec.Header().Get("Content-Type"); ct != "application/json" {
		t.Errorf("Content-Type = %q, want application/json (body: %q)", ct, rec.Body.String())
	}
	var resp struct {
		Error httpx.ErrorDetail `json:"error"`
	}
	decoder := json.NewDecoder(bytes.NewReader(rec.Body.Bytes()))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&resp); err != nil {
		t.Fatalf("error body is not {\"error\":{code,message}}: %v (body: %q)", err, rec.Body.String())
	}
	if resp.Error.Code == "" || resp.Error.Message == "" {
		t.Fatalf("error body has empty code or message: %q", rec.Body.String())
	}
	return resp.Error
}
