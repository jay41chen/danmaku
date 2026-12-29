package handler

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/jay41chen/danmaku/server/internal/httpx"
	"github.com/jay41chen/danmaku/server/internal/middleware"

	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
	"github.com/jay41chen/danmaku/server/internal/usecase"
	"github.com/jay41chen/danmaku/server/internal/ws"
)

// HandleWebsocket 要從 context 拿 client IP：test 一律經過這裡補上 middleware（不信任任何 header，用 RemoteAddr）
func serveWS(h *WebsocketHandler) http.Handler {
	return middleware.ClientIP("")(http.HandlerFunc(h.HandleWebsocket))
}

// WS 寫入一律被拒絕：回 error envelope 給這條連線，連線保持開著，不 Publish
func TestWebsocketWriteRejected(t *testing.T) {
	redis := &fakeRedis{}
	h := NewWebsocketHandler(redis, nil, nil, nil)
	srv := httptest.NewServer(serveWS(h))
	defer srv.Close()

	conn, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(srv.URL, "http"), nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()

	// 連續送兩次：第二次還收得到回應，證明第一次之後連線沒被關掉
	for i := range 2 {
		if err := conn.WriteMessage(websocket.TextMessage, []byte("hello")); err != nil {
			t.Fatalf("write #%d: %v", i, err)
		}
		conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		var env struct {
			Type    string            `json:"type"`
			Payload httpx.ErrorDetail `json:"payload"`
		}
		if err := conn.ReadJSON(&env); err != nil {
			t.Fatalf("read #%d: %v", i, err)
		}
		if env.Type != wsTypeError || env.Payload.Code != wsCodeWriteForbidden || env.Payload.Message != wsMsgWriteForbidden {
			t.Errorf("reply #%d = %+v, want error envelope %q", i, env, wsCodeWriteForbidden)
		}
	}

	if len(redis.published) != 0 {
		t.Errorf("published %d messages, want 0", len(redis.published))
	}
}

// ---- WS auth ----

// 假的 claims parser：token 格式 "user<id>" 或 "user<id>@<duration>"（例如 "user7@100ms"）
// 沒寫 duration 就是 1 小時後過期；其他字串一律當作無效 token
type fakeClaimsParser struct{}

func (fakeClaimsParser) ParseAccessTokenClaims(token string) (int64, time.Time, error) {
	rest, ok := strings.CutPrefix(token, "user")
	if !ok {
		return 0, time.Time{}, errors.New("invalid token")
	}
	ttl := time.Hour
	if idPart, durPart, found := strings.Cut(rest, "@"); found {
		d, err := time.ParseDuration(durPart)
		if err != nil {
			return 0, time.Time{}, err
		}
		rest, ttl = idPart, d
	}
	id, err := strconv.ParseInt(rest, 10, 64)
	if err != nil {
		return 0, time.Time{}, err
	}
	return id, time.Now().Add(ttl), nil
}

// 假 DB：實作 usecase 的 authStore（GetUserByID 是真的，其餘是 stub）和 roomStore（GetRoomByPublicID 是真的，其餘是 stub）
// users 裡沒有的 id 回 ErrUserNotFound
type wsFakeDB struct {
	users   map[int64]string
	err     error
	rooms   map[string]bool // 存在的房間 public id
	roomErr error
}

func (f *wsFakeDB) GetUserByID(ctx context.Context, id int64) (model.User, error) {
	if f.err != nil {
		return model.User{}, f.err
	}
	name, ok := f.users[id]
	if !ok {
		return model.User{}, model.ErrUserNotFound
	}
	return model.User{ID: id, Username: name}, nil
}

// 房間：rooms 裡有的 public id 回 room，沒有的回 ErrRoomNotFound；roomErr 不是 nil 就直接回這個錯
func (f *wsFakeDB) GetRoomByPublicID(ctx context.Context, publicID string) (model.Room, error) {
	if f.roomErr != nil {
		return model.Room{}, f.roomErr
	}
	if !f.rooms[publicID] {
		return model.Room{}, model.ErrRoomNotFound
	}
	return model.Room{PublicID: publicID}, nil
}

// 以下兩個只是為了滿足 usecase.roomStore，ws 測試不會呼叫
func (f *wsFakeDB) CreateRoom(ctx context.Context, ownerID int64, name string, maxRooms int) (model.Room, error) {
	return model.Room{}, errors.New("not used in ws tests")
}

func (f *wsFakeDB) GetRoomLists(ctx context.Context, userID *int64, after *model.RoomCursor, limit int) ([]model.Room, *model.RoomCursor, error) {
	return nil, nil, errors.New("not used in ws tests")
}

func (f *wsFakeDB) GetRoomsByPublicIDs(ctx context.Context, publicIDs []string) ([]model.Room, error) {
	return nil, errors.New("not used in ws tests")
}

// 以下只是為了滿足 usecase.authStore，ws 測試不會呼叫
func (f *wsFakeDB) CreateUser(ctx context.Context, username, passwordHash string) (int64, error) {
	return 0, errors.New("not used in ws tests")
}

func (f *wsFakeDB) GetUser(ctx context.Context, username string) (model.User, error) {
	return model.User{}, errors.New("not used in ws tests")
}

func (f *wsFakeDB) CreateRefreshToken(ctx context.Context, userID int64, tokenHash string, ttl time.Duration) error {
	return errors.New("not used in ws tests")
}

func (f *wsFakeDB) RotateRefreshToken(ctx context.Context, oldHash, newHash string, ttl, grace time.Duration) (int64, error) {
	return 0, errors.New("not used in ws tests")
}

func (f *wsFakeDB) RevokeRefreshToken(ctx context.Context, tokenHash string) error {
	return errors.New("not used in ws tests")
}

type wsFrame struct {
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"payload"`
}

func newAuthTestServer(t *testing.T) (*WebsocketHandler, string) {
	t.Helper()
	h, url, _ := newAuthTestServerWithDB(t)
	return h, url
}

// 同 newAuthTestServer，但把 fake DB 也回傳，讓 test 在連線前改它的行為（例如注入 err）
func newAuthTestServerWithDB(t *testing.T) (*WebsocketHandler, string, *wsFakeDB) {
	t.Helper()
	db := &wsFakeDB{users: map[int64]string{7: "jay", 8: "amy"}}
	h := NewWebsocketHandler(&fakeRedis{}, usecase.NewRoomUseCase(db, nil), usecase.NewAuthUseCase(db, nil, nil, nil, nil), fakeClaimsParser{})
	srv := httptest.NewServer(serveWS(h))
	t.Cleanup(srv.Close)
	return h, "ws" + strings.TrimPrefix(srv.URL, "http"), db
}

func dialWS(t *testing.T, url string) *websocket.Conn {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial(url, nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	t.Cleanup(func() { conn.Close() })
	return conn
}

func sendAuth(t *testing.T, conn *websocket.Conn, token string) {
	t.Helper()
	frame := fmt.Sprintf(`{"type":"auth","payload":{"token":%q}}`, token)
	if err := conn.WriteMessage(websocket.TextMessage, []byte(frame)); err != nil {
		t.Fatalf("write auth: %v", err)
	}
}

func readFrame(t *testing.T, conn *websocket.Conn, wait time.Duration) wsFrame {
	t.Helper()
	conn.SetReadDeadline(time.Now().Add(wait))
	var f wsFrame
	if err := conn.ReadJSON(&f); err != nil {
		t.Fatalf("read frame: %v", err)
	}
	return f
}

func expectAuthOK(t *testing.T, conn *websocket.Conn, wantID int64, wantName string) wsAuthOKPayload {
	t.Helper()
	f := readFrame(t, conn, 2*time.Second)
	if f.Type != wsTypeAuthOK {
		t.Fatalf("frame type = %q (%s), want %q", f.Type, f.Payload, wsTypeAuthOK)
	}
	var p wsAuthOKPayload
	if err := json.Unmarshal(f.Payload, &p); err != nil {
		t.Fatalf("decode auth_ok: %v", err)
	}
	if p.User.ID != wantID || p.User.Username != wantName {
		t.Errorf("auth_ok user = %+v, want id %d name %q", p.User, wantID, wantName)
	}
	// 短效期的 case（100ms）expires_in 取整數秒會是 0，所以這裡只擋負數；>0 由 success test 另外驗
	if p.ExpiresIn < 0 {
		t.Errorf("expires_in = %d, want >= 0", p.ExpiresIn)
	}
	return p
}

func expectErrorCode(t *testing.T, conn *websocket.Conn, wait time.Duration, wantCode string) {
	t.Helper()
	f := readFrame(t, conn, wait)
	var e httpx.ErrorDetail
	if f.Type != wsTypeError || json.Unmarshal(f.Payload, &e) != nil || e.Code != wantCode {
		t.Fatalf("frame = %s %s, want error %q", f.Type, f.Payload, wantCode)
	}
}

// 等 gauge 變成預期值：連線的建立 / 移除在 server 端的 goroutine 做，test 這邊要輪詢
func waitGauge(t *testing.T, read func() float64, want float64) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for {
		got := read()
		if got == want {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("gauge = %v, want %v", got, want)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// 需要 TODO(user) 完成才會過（refcount：member gauge）
func TestWebsocketAuthSuccess(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)

	sendAuth(t, conn, "user7")

	p := expectAuthOK(t, conn, 7, "jay")
	if p.ExpiresIn <= 0 {
		t.Errorf("expires_in = %d, want > 0", p.ExpiresIn)
	}
	waitGauge(t, promtest.MemberViewers, 1)
}

func TestWebsocketAuthBadToken(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)

	// 連續兩次：第二次還收得到回應，證明 auth 失敗沒有關連線
	for range 2 {
		sendAuth(t, conn, "bad")
		expectErrorCode(t, conn, 2*time.Second, wsCodeAuthFailed)
	}
}

func TestWebsocketAuthMalformedPayload(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)

	for _, frame := range []string{
		`{"type":"auth"}`,
		`{"type":"auth","payload":{}}`,
		`{"type":"auth","payload":"x"}`,
	} {
		if err := conn.WriteMessage(websocket.TextMessage, []byte(frame)); err != nil {
			t.Fatalf("write: %v", err)
		}
		expectErrorCode(t, conn, 2*time.Second, wsCodeAuthFailed)
	}
}

func TestWebsocketAuthMemberThenBadTokenBecomesAnonymous(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)
	sendAuth(t, conn, "user7")
	expectAuthOK(t, conn, 7, "jay")
	waitGauge(t, promtest.MemberViewers, 1)

	sendAuth(t, conn, "bad")

	expectErrorCode(t, conn, 2*time.Second, wsCodeAuthFailed)
	// 變回匿名 = 不再算 member（改用 gauge 觀察，不看 Hub 內部狀態）
	waitGauge(t, promtest.MemberViewers, 0)
}

func TestWebsocketAuthSwitchUser(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)
	sendAuth(t, conn, "user7")
	expectAuthOK(t, conn, 7, "jay")

	sendAuth(t, conn, "user8")

	expectAuthOK(t, conn, 8, "amy")
}

func TestWebsocketAuthUserNotFound(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)

	sendAuth(t, conn, "user99") // token 有效，但 DB 裡沒有這個 user

	expectErrorCode(t, conn, 2*time.Second, wsCodeAuthFailed)
}

func TestWebsocketAuthDBError(t *testing.T) {
	_, url, db := newAuthTestServerWithDB(t)
	db.err = errors.New("db down")
	conn := dialWS(t, url)

	sendAuth(t, conn, "user7")

	expectErrorCode(t, conn, 2*time.Second, wsCodeAuthFailed)
}

func TestWebsocketNonAuthFramesForbidden(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)

	for _, frame := range []string{`not json`, `{"type":"message","payload":"hi"}`} {
		if err := conn.WriteMessage(websocket.TextMessage, []byte(frame)); err != nil {
			t.Fatalf("write: %v", err)
		}
		expectErrorCode(t, conn, 2*time.Second, wsCodeWriteForbidden)
	}
}

func TestWebsocketKeepaliveConstants(t *testing.T) {
	// 下限避免太頻繁，上限要留餘裕小於 nginx proxy_read_timeout 60s；client connection.ts 的 HEARTBEAT 常數要跟著改
	if wsPingPeriod < 25*time.Second || wsPingPeriod > 55*time.Second {
		t.Errorf("wsPingPeriod = %v, want within [25s, 55s]", wsPingPeriod)
	}
	if wsPongWait < 2*wsPingPeriod {
		t.Errorf("wsPongWait = %v, want >= 2 * wsPingPeriod (%v)", wsPongWait, wsPingPeriod)
	}
}

func TestWebsocketAppPing(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)

	if err := conn.WriteMessage(websocket.TextMessage, []byte(`{"type":"ping"}`)); err != nil {
		t.Fatalf("write: %v", err)
	}
	f := readFrame(t, conn, 2*time.Second)
	if f.Type != wsTypePong {
		t.Fatalf("frame type = %q (%s), want %q", f.Type, f.Payload, wsTypePong)
	}
}

// 需要 TODO(user) 完成才會過（timer）
func TestWebsocketAuthExpired(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)
	sendAuth(t, conn, "user7@100ms")
	expectAuthOK(t, conn, 7, "jay")

	expectErrorCode(t, conn, 300*time.Millisecond, wsCodeAuthExpired)
}

// 需要 TODO(user) 完成才會過（timer：續期要重設，舊的 timer 不能再觸發）
func TestWebsocketAuthRenewalBeforeExpiry(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn := dialWS(t, url)
	sendAuth(t, conn, "user7@150ms")
	expectAuthOK(t, conn, 7, "jay")

	sendAuth(t, conn, "user7@10s")
	expectAuthOK(t, conn, 7, "jay")

	// 原本的 150ms 過了也不該收到 ws_auth_expired
	conn.SetReadDeadline(time.Now().Add(400 * time.Millisecond))
	var f wsFrame
	if err := conn.ReadJSON(&f); err == nil {
		t.Fatalf("unexpected frame after renewal: %s %s", f.Type, f.Payload)
	}
}

// 兩個 expiry timer 競態 test（降級 / 續期）已移到 internal/ws/hub_test.go：它們要在持鎖期間改 Hub 內部狀態

// 需要 TODO(user) 完成才會過（refcount）
func TestWebsocketMemberRefcount(t *testing.T) {
	_, url := newAuthTestServer(t)
	conn1 := dialWS(t, url)
	conn2 := dialWS(t, url)
	sendAuth(t, conn1, "user7")
	expectAuthOK(t, conn1, 7, "jay")
	sendAuth(t, conn2, "user7")
	expectAuthOK(t, conn2, 7, "jay")
	waitGauge(t, promtest.MemberViewers, 1) // 同一個 user 兩條連線只算 1 個 member

	conn1.Close()
	time.Sleep(100 * time.Millisecond)
	waitGauge(t, promtest.MemberViewers, 1) // 還有一條連線

	conn2.Close()
	waitGauge(t, promtest.MemberViewers, 0)
}

// ---- 讀取迴圈 panic ----

// 讓 auth frame 在 server 端 panic：GetUserByID 直接 panic，其他方法沿用 wsFakeDB
type panicOnAuthDB struct{ *wsFakeDB }

func (panicOnAuthDB) GetUserByID(ctx context.Context, id int64) (model.User, error) {
	panic("injected by test: GetUserByID")
}

// 處理訊息時 panic（跑在 handler 的 goroutine 上，由 RecoverPanic 接住）：清理還是要跑，否則連線變成 Hub 裡的幽靈
// （一直算在房間人數裡、佔 maxClients 名額、Redis 不 UNSUB）
func TestWebsocketReadLoopPanicStillCleansUp(t *testing.T) {
	redis := &fakeRedis{}
	db := &wsFakeDB{users: map[int64]string{7: "jay"}, rooms: map[string]bool{"abcDEF12345": true}}
	h := NewWebsocketHandler(redis, usecase.NewRoomUseCase(db, nil), usecase.NewAuthUseCase(panicOnAuthDB{db}, nil, nil, nil, nil), fakeClaimsParser{})
	// 跟 prod 一樣包 RecoverPanic（沒包的話 net/http 自己也會 recover，但那不是 prod 的路徑）
	srv := httptest.NewServer(middleware.RecoverPanic(serveWS(h)))
	t.Cleanup(srv.Close)
	conn := dialWS(t, "ws"+strings.TrimPrefix(srv.URL, "http"))
	joinRoom(t, conn, "abcDEF12345")
	inRoom := func() float64 { return float64(len(h.hub.PresenceSnapshot())) }
	waitGauge(t, inRoom, 1)

	sendAuth(t, conn, "user7") // server 端 GetUserByID panic

	waitGauge(t, inRoom, 0) // hub.Unregister 有跑
	if got := redis.leftRooms(); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Errorf("LeaveRoom calls = %v, want [abcDEF12345]", got)
	}
}

// ---- keepalive（ping / pong / read deadline）----

// 跟 newAuthTestServer 一樣，但可以注入 ping 間隔和 pong 等待時間
// 必須在 httptest.NewServer 之前設定：server 啟動後再改欄位，會跟 handler goroutine 讀欄位產生 data race（-race 會抓到）
func newKeepaliveTestServer(t *testing.T, pingPeriod, pongWait time.Duration) (*WebsocketHandler, string) {
	t.Helper()
	db := &wsFakeDB{users: map[int64]string{7: "jay", 8: "amy"}}
	h := NewWebsocketHandler(&fakeRedis{}, usecase.NewRoomUseCase(db, nil), usecase.NewAuthUseCase(db, nil, nil, nil, nil), fakeClaimsParser{})
	h.pingPeriod = pingPeriod
	h.pongWait = pongWait
	srv := httptest.NewServer(serveWS(h))
	t.Cleanup(srv.Close)
	return h, "ws" + strings.TrimPrefix(srv.URL, "http")
}

// 等「連線總數 gauge」穩定後回傳目前值，當作 test 的基準
// gauge 是全域的，前一個 test 的連線可能還在 server 端 goroutine 清理中，所以要等連續兩次讀到一樣的值
func baselineConnections(t *testing.T) float64 {
	t.Helper()
	prev := promtest.WSConnectionsActive()
	for range 100 {
		time.Sleep(30 * time.Millisecond)
		cur := promtest.WSConnectionsActive()
		if cur == prev {
			return cur
		}
		prev = cur
	}
	t.Fatal("connections gauge never settled")
	return 0
}

// 背景一直讀：gorilla 的 ping / pong handler 只有在 ReadMessage 時才會被呼叫
// conn 被 t.Cleanup 關掉後 ReadMessage 會回錯誤，goroutine 就結束
func drainInBackground(conn *websocket.Conn) {
	go func() {
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}()
}

func TestWebsocketServerSendsPing(t *testing.T) {
	_, url := newKeepaliveTestServer(t, 50*time.Millisecond, time.Second)
	conn := dialWS(t, url)

	var pings atomic.Int32
	// 自訂 ping handler 會取代 gorilla 預設的自動回 pong，所以要自己回
	conn.SetPingHandler(func(appData string) error {
		pings.Add(1)
		return conn.WriteControl(websocket.PongMessage, []byte(appData), time.Now().Add(time.Second))
	})
	drainInBackground(conn)

	deadline := time.Now().Add(500 * time.Millisecond)
	for pings.Load() < 2 {
		if time.Now().After(deadline) {
			t.Fatalf("pings = %d, want >= 2 within 500ms", pings.Load())
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestWebsocketDeadClientRemoved(t *testing.T) {
	// ping 設 1h：不會有 protocol ping，只有初始 read deadline 能踢掉它
	_, url := newKeepaliveTestServer(t, time.Hour, 150*time.Millisecond)
	base := baselineConnections(t)
	dialWS(t, url) // 連上之後什麼都不做（不讀、不寫）

	waitGauge(t, promtest.WSConnectionsActive, base+1)
	waitGauge(t, promtest.WSConnectionsActive, base)
}

func TestWebsocketPongExtendsDeadline(t *testing.T) {
	_, url := newKeepaliveTestServer(t, 50*time.Millisecond, 150*time.Millisecond)
	base := baselineConnections(t)
	conn := dialWS(t, url)
	drainInBackground(conn) // 預設 ping handler 會自動回 pong

	waitGauge(t, promtest.WSConnectionsActive, base+1)
	time.Sleep(500 * time.Millisecond) // > 3 倍 pongWait：沒有 pong 延長 deadline 早就被踢了
	if got := promtest.WSConnectionsActive(); got != base+1 {
		t.Fatalf("connections = %v, want %v (pong should extend the read deadline)", got, base+1)
	}
}

func TestWebsocketMessageExtendsDeadline(t *testing.T) {
	// ping 設 1h → 沒有 protocol pong，能活著只可能是「收到訊息就延長 deadline」
	_, url := newKeepaliveTestServer(t, time.Hour, 150*time.Millisecond)
	base := baselineConnections(t)
	conn := dialWS(t, url)
	drainInBackground(conn) // 讀掉 server 回的 pong envelope

	waitGauge(t, promtest.WSConnectionsActive, base+1)
	// 50ms 一則、共 rateLimit 則：總時間超過 pongWait，又不超過每條連線的限流
	for range rateLimit {
		if err := conn.WriteMessage(websocket.TextMessage, []byte(`{"type":"ping"}`)); err != nil {
			t.Fatalf("write: %v", err)
		}
		time.Sleep(50 * time.Millisecond)
	}
	if got := promtest.WSConnectionsActive(); got != base+1 {
		t.Fatalf("connections = %v, want %v (incoming messages should extend the read deadline)", got, base+1)
	}
}

// ---- WS join / leave ----

func newRoomTestServer(t *testing.T, redis *fakeRedis, db *wsFakeDB) (*WebsocketHandler, string) {
	t.Helper()
	h := NewWebsocketHandler(redis, usecase.NewRoomUseCase(db, nil), usecase.NewAuthUseCase(db, nil, nil, nil, nil), fakeClaimsParser{})
	srv := httptest.NewServer(serveWS(h))
	t.Cleanup(srv.Close)
	return h, "ws" + strings.TrimPrefix(srv.URL, "http")
}

func sendFrame(t *testing.T, conn *websocket.Conn, frame string) {
	t.Helper()
	if err := conn.WriteMessage(websocket.TextMessage, []byte(frame)); err != nil {
		t.Fatalf("write frame: %v", err)
	}
}

func sendJoin(t *testing.T, conn *websocket.Conn, room string) {
	t.Helper()
	sendFrame(t, conn, fmt.Sprintf(`{"type":"join","payload":{"room":%q}}`, room))
}

func expectRoomFrame(t *testing.T, conn *websocket.Conn, wantType, wantRoom string) {
	t.Helper()
	f := readFrame(t, conn, 2*time.Second)
	var p wsRoomPayload
	if f.Type != wantType || json.Unmarshal(f.Payload, &p) != nil || p.Room != wantRoom {
		t.Fatalf("frame = %s %s, want %s room %q", f.Type, f.Payload, wantType, wantRoom)
	}
}

func joinRoom(t *testing.T, conn *websocket.Conn, room string) {
	t.Helper()
	sendJoin(t, conn, room)
	expectRoomFrame(t, conn, wsTypeJoinOK, room)
}

func TestWebsocketJoinSuccess(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)

	joinRoom(t, conn, "abcDEF12345")

	if got := redis.joinedRooms(); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Errorf("JoinRoom calls = %v, want [abcDEF12345]", got)
	}
}

func TestWebsocketJoinTwice(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true, "defGHI67890": true}})
	conn := dialWS(t, url)
	joinRoom(t, conn, "abcDEF12345")

	sendJoin(t, conn, "defGHI67890")

	expectErrorCode(t, conn, 2*time.Second, wsCodeAlreadyInRoom)
	if got := redis.joinedRooms(); len(got) != 1 {
		t.Errorf("JoinRoom calls = %v, want only the first", got)
	}
}

func TestWebsocketJoinUnknownRoom(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{})
	conn := dialWS(t, url)

	sendJoin(t, conn, "zzzZZZ99999")

	expectErrorCode(t, conn, 2*time.Second, wsCodeRoomNotFound)
	if got := redis.joinedRooms(); len(got) != 0 {
		t.Errorf("JoinRoom calls = %v, want none", got)
	}
}

func TestWebsocketJoinDBError(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{roomErr: errors.New("db down")})
	conn := dialWS(t, url)

	sendJoin(t, conn, "abcDEF12345")

	expectErrorCode(t, conn, 2*time.Second, wsCodeJoinUnavailable)
	if got := redis.joinedRooms(); len(got) != 0 {
		t.Errorf("JoinRoom calls = %v, want none", got)
	}
}

func TestWebsocketJoinRedisError(t *testing.T) {
	redis := &fakeRedis{joinErr: errors.New("redis down")}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)

	sendJoin(t, conn, "abcDEF12345")

	expectErrorCode(t, conn, 2*time.Second, wsCodeJoinUnavailable)
	// join 失敗後還不在房間裡：leave 應該回 ws_not_in_room
	sendFrame(t, conn, `{"type":"leave"}`)
	expectErrorCode(t, conn, 2*time.Second, wsCodeNotInRoom)
}

func TestWebsocketJoinMalformedPayload(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)

	for _, frame := range []string{
		`{"type":"join","payload":"abcDEF12345"}`,
		`{"type":"join","payload":{"room":""}}`,
		`{"type":"join"}`,
	} {
		sendFrame(t, conn, frame)
		expectErrorCode(t, conn, 2*time.Second, wsCodeRoomNotFound)
	}
	if got := redis.joinedRooms(); len(got) != 0 {
		t.Errorf("JoinRoom calls = %v, want none", got)
	}
}

func TestWebsocketLeaveWithoutJoin(t *testing.T) {
	_, url := newRoomTestServer(t, &fakeRedis{}, &wsFakeDB{})
	conn := dialWS(t, url)

	sendFrame(t, conn, `{"type":"leave"}`)

	expectErrorCode(t, conn, 2*time.Second, wsCodeNotInRoom)
}

func TestWebsocketJoinThenLeave(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)
	joinRoom(t, conn, "abcDEF12345")

	sendFrame(t, conn, `{"type":"leave"}`)

	expectRoomFrame(t, conn, wsTypeLeaveOK, "abcDEF12345")
	deadline := time.Now().Add(2 * time.Second)
	for len(redis.leftRooms()) == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if got := redis.leftRooms(); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Errorf("LeaveRoom calls = %v, want [abcDEF12345]", got)
	}
	// 離開後可以再 join
	joinRoom(t, conn, "abcDEF12345")
}

func TestWebsocketDisconnectLeavesRoom(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)
	joinRoom(t, conn, "abcDEF12345")

	conn.Close()

	deadline := time.Now().Add(2 * time.Second)
	for len(redis.leftRooms()) == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if got := redis.leftRooms(); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Errorf("LeaveRoom calls = %v, want [abcDEF12345]", got)
	}
}

// 使用者按下 join 之後馬上關分頁：讀取迴圈還卡在 handleJoin 的 JoinRoom（Redis I/O）裡，
// JoinRoom 一回來 hub.Join 成功（連線還註冊著），接著 ReadLoop 讀到錯誤，hub.Unregister 回傳 "abcDEF12345"，
// 清理 LeaveRoom 恰好一次 —— Join / Leave 才會成對（不能漏，也不能重複）
func TestWebsocketDisconnectDuringJoinLeavesRoomOnce(t *testing.T) {
	redis := &fakeRedis{joinEntered: make(chan struct{}, 1), joinBlock: make(chan struct{})}
	// 用 Once 包住 close：test 中途失敗時 cleanup 也會放行卡住的 JoinRoom，正常流程再 close 一次不會 panic
	var releaseOnce sync.Once
	releaseJoin := func() { releaseOnce.Do(func() { close(redis.joinBlock) }) }
	t.Cleanup(releaseJoin)
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)

	sendJoin(t, conn, "abcDEF12345")
	select {
	case <-redis.joinEntered:
	case <-time.After(2 * time.Second):
		t.Fatal("JoinRoom was not entered")
	}

	// JoinRoom 還卡著：client 先斷線，再放行 JoinRoom
	conn.Close()
	releaseJoin()

	if got := waitForLeftRooms(t, redis, 2*time.Second); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Fatalf("LeaveRoom calls = %v, want [abcDEF12345]", got)
	}
	// 再等一下，確認不會有第二次 LeaveRoom（恰好一次）
	time.Sleep(200 * time.Millisecond)
	if got := redis.leftRooms(); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Errorf("LeaveRoom calls = %v, want exactly [abcDEF12345]", got)
	}
}

// 廣播只送給在該房間的連線
func TestWebsocketBroadcastFilteredByRoom(t *testing.T) {
	redis := &fakeRedis{}
	h, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"aaaAAA11111": true, "bbbBBB22222": true}})
	// fakeRedis.Subscribe 只存 handler 就返回，所以可以直接同步呼叫
	h.StartBroadcast()
	conn1 := dialWS(t, url)
	conn2 := dialWS(t, url)
	joinRoom(t, conn1, "aaaAAA11111")
	joinRoom(t, conn2, "bbbBBB22222")

	redis.deliver("aaaAAA11111", `{"type":"message","payload":"hi"}`)

	conn1.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, data, err := conn1.ReadMessage()
	if err != nil || string(data) != `{"type":"message","payload":"hi"}` {
		t.Fatalf("conn1 read = %q, %v, want the broadcast", data, err)
	}
	conn2.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	if _, data, err := conn2.ReadMessage(); err == nil {
		t.Fatalf("conn2 received %q, want nothing", data)
	}
}

// onResync 只廣播給該房間的連線，frame 是 resync envelope，並且累計 metric
func TestWebsocketResyncBroadcastToRoom(t *testing.T) {
	redis := &fakeRedis{}
	h, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"aaaAAA11111": true, "bbbBBB22222": true}})
	h.StartBroadcast()
	conn1 := dialWS(t, url)
	conn2 := dialWS(t, url)
	joinRoom(t, conn1, "aaaAAA11111")
	joinRoom(t, conn2, "bbbBBB22222")
	before := promtest.WSResyncCount()

	redis.deliverResync("aaaAAA11111")

	expectRoomFrame(t, conn1, wsTypeResync, "aaaAAA11111")
	conn2.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	if _, data, err := conn2.ReadMessage(); err == nil {
		t.Fatalf("conn2 received %q, want nothing", data)
	}
	if got := promtest.WSResyncCount(); got != before+1 {
		t.Errorf("resync counter = %v, want %v", got, before+1)
	}
}

// leave 之後（handleLeave 把 c.room 清成 ""）不該再收到舊房間的廣播
func TestWebsocketNoBroadcastAfterLeave(t *testing.T) {
	redis := &fakeRedis{}
	h, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"aaaAAA11111": true}})
	h.StartBroadcast()
	conn := dialWS(t, url)
	joinRoom(t, conn, "aaaAAA11111")
	sendFrame(t, conn, `{"type":"leave"}`)
	expectRoomFrame(t, conn, wsTypeLeaveOK, "aaaAAA11111")

	redis.deliver("aaaAAA11111", `{"type":"message","payload":"stale"}`)

	conn.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	if _, data, err := conn.ReadMessage(); err == nil {
		t.Fatalf("received %q after leave, want nothing", data)
	}
}

// ---- frameRateLimiter ----

// 固定視窗限流的邊界：視窗內最多 rateLimit 個；剛好滿 1 秒還在同一個視窗（條件是嚴格 >），超過才重置
// 時間完全由 test 注入，不 sleep
func TestFrameRateLimiterWindowBoundaries(t *testing.T) {
	t0 := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	l := &frameRateLimiter{windowStart: t0}

	steps := []struct {
		name  string
		at    time.Time
		count int  // 這一步連續呼叫幾次
		want  bool // 每一次呼叫預期的結果
	}{
		{"視窗內前 rateLimit 個放行", t0, rateLimit, true},
		{"第 rateLimit+1 個被擋", t0, 1, false},
		{"剛好 t0+1s 還在同一視窗，仍被擋", t0.Add(time.Second), 1, false},
		{"t0+1s+1ns 重置視窗，放行", t0.Add(time.Second + time.Nanosecond), 1, true},
		{"新視窗內剩下的額度放行", t0.Add(time.Second + time.Nanosecond), rateLimit - 1, true},
		{"新視窗額度用完，下一個被擋", t0.Add(time.Second + time.Nanosecond), 1, false},
	}
	for _, s := range steps {
		for i := range s.count {
			if got := l.allow(s.at); got != s.want {
				t.Fatalf("%s: call #%d allow = %v, want %v", s.name, i+1, got, s.want)
			}
		}
	}
}

// 寫失敗 / 慢 client（B3）的 test 已移到 internal/ws（TestWriteFailureClosesConnection、
// TestSlowClientKickedWithoutBlockingBroadcast），改用真的 websocket 連線直接測 Hub + Client
// 它們原本順便驗的「被關掉的連線 LeaveRoom == [a]」由 TestWebsocketDisconnectLeavesRoom 涵蓋
// （任何原因的 Close 都是同一條路：ReadLoop return → hub.Unregister → LeaveRoom）

// 輪詢等 LeaveRoom 被呼叫：讀取迴圈的清理在 server 端 goroutine 做
func waitForLeftRooms(t *testing.T, redis *fakeRedis, timeout time.Duration) []string {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for len(redis.leftRooms()) == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	return redis.leftRooms()
}

// slog 會從多個 goroutine 寫，test 也在讀
type syncBuffer struct {
	mu sync.Mutex
	sb strings.Builder
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.sb.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.sb.String()
}

// 視窗內剛好 rateLimit 個：每個都有回覆，連線保持開著
func TestWebsocketFramesWithinLimitAreAllAnswered(t *testing.T) {
	_, url := newRoomTestServer(t, &fakeRedis{}, &wsFakeDB{})
	conn := dialWS(t, url)

	for range rateLimit {
		sendFrame(t, conn, `{"type":"ping"}`)
	}
	for range rateLimit {
		if f := readFrame(t, conn, 2*time.Second); f.Type != wsTypePong {
			t.Fatalf("frame = %s, want pong", f.Type)
		}
	}
	// 沒被關：讀到的是逾時、不是 close
	conn.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	var netErr net.Error
	if _, data, err := conn.ReadMessage(); !errors.As(err, &netErr) || !netErr.Timeout() {
		t.Fatalf("read = %q, %v, want timeout (connection still open)", data, err)
	}
}

// 超過限流的第一個 frame 就關連線（1008），之後的 frame 不處理、只記一次 WARN；清理照常（移出 Hub、LeaveRoom）
func TestWebsocketFrameFloodClosesConnection(t *testing.T) {
	logs := &syncBuffer{}
	prev := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(logs, &slog.HandlerOptions{Level: slog.LevelWarn})))
	t.Cleanup(func() { slog.SetDefault(prev) })
	redis := &fakeRedis{}
	h, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)
	joinRoom(t, conn, "abcDEF12345") // 視窗內第 1 個

	for range 200 {
		// 第 6 個之後 server 就在關了，寫失敗沒關係，結果看讀到什麼
		if err := conn.WriteMessage(websocket.TextMessage, []byte(`{"type":"ping"}`)); err != nil {
			break
		}
	}
	conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	pongs := 0
	var readErr error
	for readErr == nil {
		var data []byte
		if _, data, readErr = conn.ReadMessage(); readErr == nil && strings.Contains(string(data), wsTypePong) {
			pongs++
		}
	}
	var ce *websocket.CloseError
	if !errors.As(readErr, &ce) || ce.Code != websocket.ClosePolicyViolation || ce.Text != "too many messages" {
		t.Fatalf("read err = %v, want close 1008 \"too many messages\"", readErr)
	}
	if pongs > rateLimit-1 {
		t.Errorf("pongs = %d, want <= %d (nothing over the limit is processed)", pongs, rateLimit-1)
	}

	if got := waitForLeftRooms(t, redis, 3*time.Second); len(got) != 1 || got[0] != "abcDEF12345" {
		t.Errorf("LeaveRoom calls = %v, want [abcDEF12345]", got)
	}
	if n := len(h.hub.PresenceSnapshot()); n != 0 {
		t.Errorf("connections in rooms = %d, want 0", n)
	}
	if got := logs.String(); strings.Count(got, "level=WARN") != 1 || !strings.Contains(got, "too many msgs") {
		t.Errorf("WARN logs = %q, want exactly one \"too many msgs\"", got)
	}
}

// 超過限流後一直送 pong 也不能讓連線多活：拒絕的等待時間是總上限
func TestWebsocketFloodWithPongsIsStillClosed(t *testing.T) {
	redis := &fakeRedis{}
	_, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"abcDEF12345": true}})
	conn := dialWS(t, url)
	joinRoom(t, conn, "abcDEF12345")
	for range rateLimit {
		sendFrame(t, conn, `{"type":"ping"}`)
	}
	// 不讀，所以不會回 close frame；只送 pong
	deadline := time.Now().Add(4 * time.Second)
	for len(redis.leftRooms()) == 0 && time.Now().Before(deadline) {
		_ = conn.WriteControl(websocket.PongMessage, nil, time.Now().Add(time.Second))
		time.Sleep(100 * time.Millisecond)
	}
	if got := redis.leftRooms(); len(got) != 1 {
		t.Fatalf("LeaveRoom calls = %v, want the connection closed within about 2s", got)
	}
}

// ---- user_hidden ----

// 從 Redis 收到 user_hidden：同房間的其他人（含匿名）收到原樣的 frame，被 ban 的人所有分頁都收不到
func TestWebsocketUserHiddenSkipsTheBannedUser(t *testing.T) {
	redis := &fakeRedis{}
	db := &wsFakeDB{users: map[int64]string{7: "jay", 8: "amy"}, rooms: map[string]bool{"aaaAAA11111": true}}
	h, url := newRoomTestServer(t, redis, db)
	h.StartBroadcast()
	login := func(token string, wantID int64, wantName string) *websocket.Conn {
		c := dialWS(t, url)
		sendAuth(t, c, token)
		expectAuthOK(t, c, wantID, wantName)
		joinRoom(t, c, "aaaAAA11111")
		return c
	}
	jayTab1, jayTab2 := login("user7", 7, "jay"), login("user7", 7, "jay")
	amy := login("user8", 8, "amy")
	anon := dialWS(t, url)
	joinRoom(t, anon, "aaaAAA11111")

	const frame = `{"type":"user_hidden","payload":{"user_id":7}}`
	redis.deliver("aaaAAA11111", frame)
	for name, c := range map[string]*websocket.Conn{"amy": amy, "anonymous": anon} {
		if got := readRawFrame(t, c, 2*time.Second); got != frame {
			t.Errorf("%s received %s, want %s", name, got, frame)
		}
	}
	// 之後的訊息照樣送到被 ban 者的連線，而且是他們收到的第一個 frame：證明前面那一個是被過濾掉、不是延遲
	redis.deliver("aaaAAA11111", `{"type":"message","payload":"hi"}`)
	for name, c := range map[string]*websocket.Conn{"jay tab 1": jayTab1, "jay tab 2": jayTab2} {
		if got := readRawFrame(t, c, 2*time.Second); got != `{"type":"message","payload":"hi"}` {
			t.Errorf("%s first frame = %s, want the message (user_hidden must not reach the banned user)", name, got)
		}
	}
}

// 前綴是 user_hidden 但 payload 壞掉：丟掉，不能當一般訊息廣播給所有人（包括本人）
func TestWebsocketMalformedUserHiddenDropped(t *testing.T) {
	redis := &fakeRedis{}
	h, url := newRoomTestServer(t, redis, &wsFakeDB{rooms: map[string]bool{"aaaAAA11111": true}})
	h.StartBroadcast()
	conn := dialWS(t, url)
	joinRoom(t, conn, "aaaAAA11111")

	for _, bad := range []string{
		`{"type":"user_hidden","payload":{"user_id":"x"}}`,
		`{"type":"user_hidden","payload":{"user_id":0}}`,
		`{"type":"user_hidden","payload":{}}`,
		`{"type":"user_hidden"`,
	} {
		redis.deliver("aaaAAA11111", bad)
	}
	redis.deliver("aaaAAA11111", `{"type":"message","payload":"ok"}`)

	if got := readRawFrame(t, conn, 2*time.Second); got != `{"type":"message","payload":"ok"}` {
		t.Errorf("first frame = %s, want only the valid message", got)
	}
}

// Hub 的連線上限：沒設時是 production 的 100（鎖住預設值）；WithMaxClients 設了就照設的
func TestWebsocketHandlerMaxClients(t *testing.T) {
	fill := func(h *WebsocketHandler, n int) (lastOK bool) {
		for range n {
			lastOK = h.hub.Register(context.Background(), ws.NewClient(nil, time.Second, time.Second), "192.0.2.1") == nil
		}
		return lastOK
	}

	t.Run("default is 100", func(t *testing.T) {
		h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil, WithMaxClientsPerIP(1000))
		if !fill(h, 100) {
			t.Fatal("the 100th Register failed, want default cap 100")
		}
		if fill(h, 1) {
			t.Error("the 101st Register succeeded, want it rejected at the default cap")
		}
	})

	t.Run("WithMaxClients is honoured", func(t *testing.T) {
		h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil, WithMaxClients(3))
		if !fill(h, 3) {
			t.Fatal("the 3rd Register failed, want cap 3")
		}
		if fill(h, 1) {
			t.Error("the 4th Register succeeded, want it rejected at cap 3")
		}
	})

	t.Run("non-positive value keeps the default", func(t *testing.T) {
		h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil, WithMaxClients(0), WithMaxClientsPerIP(1000))
		if !fill(h, 100) || fill(h, 1) {
			t.Error("cap is not the default 100")
		}
	})

	// 以下是整條路徑：真的 WS 連線
	// 起一台上限 maxClients 的 server，回傳 ws URL
	serve := func(t *testing.T, maxClients int) string {
		h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil, WithMaxClients(maxClients))
		srv := httptest.NewServer(serveWS(h))
		t.Cleanup(srv.Close)
		return "ws" + strings.TrimPrefix(srv.URL, "http")
	}
	dial := func(t *testing.T, url string) *websocket.Conn {
		t.Helper()
		c, _, err := websocket.DefaultDialer.Dial(url, nil)
		if err != nil {
			t.Fatalf("dial: %v", err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	// 送一個 frame、等到回覆 = 連線開著，而且已經進了 Hub（讀取迴圈在跑）
	roundTrip := func(c *websocket.Conn) error {
		if err := c.WriteMessage(websocket.TextMessage, []byte("hello")); err != nil {
			return err
		}
		c.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, _, err := c.ReadMessage()
		return err
	}
	assertOpen := func(t *testing.T, c *websocket.Conn) {
		t.Helper()
		if err := roundTrip(c); err != nil {
			t.Fatalf("connection is not open: %v", err)
		}
	}
	// 模擬 client 在 onopen 就送 auth / join
	sendOnOpen := func(t *testing.T, c *websocket.Conn) {
		t.Helper()
		for _, frame := range []string{`{"type":"auth"}`, `{"type":"join"}`} {
			if err := c.WriteMessage(websocket.TextMessage, []byte(frame)); err != nil {
				t.Fatalf("write: %v", err)
			}
		}
	}
	assertServerFull := func(t *testing.T, c *websocket.Conn) {
		t.Helper()
		c.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, _, err := c.ReadMessage()
		var ce *websocket.CloseError
		if !errors.As(err, &ce) || ce.Code != websocket.CloseTryAgainLater || ce.Text != "server full" {
			t.Fatalf("read err = %v, want close 1013 \"server full\"", err)
		}
	}

	t.Run("over the cap gets 1013 and the others stay open", func(t *testing.T) {
		url := serve(t, 2)
		first, second := dial(t, url), dial(t, url)
		assertOpen(t, first)
		assertOpen(t, second)

		over := dial(t, url)
		sendOnOpen(t, over)
		assertServerFull(t, over)

		assertOpen(t, first)
		assertOpen(t, second)
	})

	t.Run("a new client is accepted after one leaves", func(t *testing.T) {
		url := serve(t, 1)
		first := dial(t, url)
		assertOpen(t, first)
		first.Close()

		// server 端的 Unregister 是非同步的：被拒絕就重連，直到收進去
		deadline := time.Now().Add(2 * time.Second)
		for {
			next := dial(t, url)
			err := roundTrip(next)
			if err == nil {
				assertOpen(t, next)
				return
			}
			if !websocket.IsCloseError(err, websocket.CloseTryAgainLater) || time.Now().After(deadline) {
				t.Fatalf("new client was not accepted: %v", err)
			}
			time.Sleep(10 * time.Millisecond)
		}
	})

	t.Run("rejection ends with FIN, not RST", func(t *testing.T) {
		url := serve(t, 1)
		assertOpen(t, dial(t, url))

		over := dial(t, url)
		sendOnOpen(t, over)
		// gorilla 預設的 close handler 讀到 close frame 會自動回一個
		assertServerFull(t, over)

		raw := over.NetConn()
		raw.SetReadDeadline(time.Now().Add(4 * time.Second))
		if _, err := raw.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
			t.Errorf("tcp read err = %v, want io.EOF", err)
		}
	})

	t.Run("a client that never replies and keeps sending is cut at about 2s", func(t *testing.T) {
		url := serve(t, 1)
		assertOpen(t, dial(t, url))

		start := time.Now()
		over := dial(t, url)
		over.SetCloseHandler(func(int, string) error { return nil })
		assertServerFull(t, over)

		stop := make(chan struct{})
		stopped := make(chan struct{})
		go func() {
			defer close(stopped)
			tick := time.NewTicker(50 * time.Millisecond)
			defer tick.Stop()
			for {
				select {
				case <-stop:
					return
				case <-tick.C:
					if err := over.WriteMessage(websocket.TextMessage, []byte("still here")); err != nil {
						return
					}
				}
			}
		}()
		defer func() { close(stop); <-stopped }()

		// 直接讀 TCP：EOF 或 reset 都算被 server 斷掉，只有 timeout 代表還沒斷
		raw := over.NetConn()
		raw.SetReadDeadline(start.Add(4 * time.Second))
		_, err := raw.Read(make([]byte, 1))
		elapsed := time.Since(start)
		var ne net.Error
		switch {
		case err == nil:
			t.Fatal("tcp read returned data, want the connection closed")
		case errors.As(err, &ne) && ne.Timeout():
			t.Fatalf("still connected after %v, want closed at about 2s", elapsed)
		case elapsed < 1500*time.Millisecond:
			t.Errorf("closed after %v (%v), want the server to wait about 2s", elapsed, err)
		}
	})
}

// ---- 每個 IP 的連線上限 ----

// 起一台每 IP 上限 perIP 的 server；trustedHeader 非空時 client IP 從那個 header 讀
func newPerIPTestServer(t *testing.T, trustedHeader string, perIP int) string {
	t.Helper()
	h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil, WithMaxClientsPerIP(perIP))
	srv := httptest.NewServer(middleware.ClientIP(trustedHeader)(http.HandlerFunc(h.HandleWebsocket)))
	t.Cleanup(srv.Close)
	return "ws" + strings.TrimPrefix(srv.URL, "http")
}

// 送一個 frame 等回覆：nil = 連線開著（已經進了 Hub）；被拒絕的話回 close error
func wsRoundTrip(t *testing.T, conn *websocket.Conn) error {
	t.Helper()
	// 被拒絕的連線可能已經關了，寫失敗沒關係，結果看讀到什麼
	_ = conn.WriteMessage(websocket.TextMessage, []byte("hello"))
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err := conn.ReadMessage()
	return err
}

func assertWSOpen(t *testing.T, conn *websocket.Conn) {
	t.Helper()
	if err := wsRoundTrip(t, conn); err != nil {
		t.Fatalf("connection is not open: %v", err)
	}
}

func assertTooManyFromIP(t *testing.T, conn *websocket.Conn) {
	t.Helper()
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err := conn.ReadMessage()
	var ce *websocket.CloseError
	if !errors.As(err, &ce) || ce.Code != websocket.ClosePolicyViolation || ce.Text != "too many connections from this ip" {
		t.Fatalf("read err = %v, want close 1008 \"too many connections from this ip\"", err)
	}
}

func TestWebsocketPerIPLimit(t *testing.T) {
	// 預設值鎖在 10；0 = 沒設
	for name, opts := range map[string][]WebsocketOption{
		"default is 10":                    nil,
		"non-positive value keeps default": {WithMaxClientsPerIP(0)},
	} {
		t.Run(name, func(t *testing.T) {
			h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil, opts...)
			srv := httptest.NewServer(serveWS(h))
			t.Cleanup(srv.Close)
			url := "ws" + strings.TrimPrefix(srv.URL, "http")
			var conns []*websocket.Conn
			for range 10 {
				c := dialWS(t, url)
				assertWSOpen(t, c)
				conns = append(conns, c)
			}
			assertTooManyFromIP(t, dialWS(t, url))
			for _, c := range conns {
				assertWSOpen(t, c)
			}
		})
	}

	t.Run("closing a connection frees its slot", func(t *testing.T) {
		url := newPerIPTestServer(t, "", 1)
		first := dialWS(t, url)
		assertWSOpen(t, first)
		assertTooManyFromIP(t, dialWS(t, url))
		first.Close()

		// server 端的 Unregister 是非同步的：被拒絕就重連，直到收進去
		deadline := time.Now().Add(2 * time.Second)
		for {
			err := wsRoundTrip(t, dialWS(t, url))
			if err == nil {
				return
			}
			if !websocket.IsCloseError(err, websocket.ClosePolicyViolation) || time.Now().After(deadline) {
				t.Fatalf("new client was not accepted: %v", err)
			}
			time.Sleep(10 * time.Millisecond)
		}
	})

	t.Run("IPv6 addresses in the same /64 share the limit", func(t *testing.T) {
		url := newPerIPTestServer(t, "X-Real-IP", 1)
		dialFrom := func(ip string) *websocket.Conn {
			t.Helper()
			conn, _, err := websocket.DefaultDialer.Dial(url, http.Header{"X-Real-IP": []string{ip}})
			if err != nil {
				t.Fatalf("dial: %v", err)
			}
			t.Cleanup(func() { conn.Close() })
			return conn
		}
		assertWSOpen(t, dialFrom("2001:db8:aaaa:1::1"))
		assertTooManyFromIP(t, dialFrom("2001:db8:aaaa:1::2"))
		assertWSOpen(t, dialFrom("2001:db8:aaaa:2::1"))
	})

	t.Run("without the ClientIP middleware it is a 500 and no upgrade", func(t *testing.T) {
		h := NewWebsocketHandler(&fakeRedis{}, nil, nil, nil)
		srv := httptest.NewServer(http.HandlerFunc(h.HandleWebsocket))
		t.Cleanup(srv.Close)
		conn, resp, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(srv.URL, "http"), nil)
		if err == nil {
			conn.Close()
			t.Fatal("dial succeeded, want HTTP 500")
		}
		if resp == nil || resp.StatusCode != http.StatusInternalServerError {
			t.Fatalf("dial err = %v, response = %v, want HTTP 500", err, resp)
		}
	})
}
