package ws

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// 一條 server 端連線結束（ReadLoop return、Unregister 完）的紀錄
type closedConn struct {
	client *Client
	room   string // hub.Unregister 回傳的房間
}

// 真的 websocket 伺服器：每條連線 Register + Join(room) + HandlePingLoop / HandleWriteLoop + ReadLoop，ReadLoop 結束後 Unregister
// 跟 handler.HandleWebsocket 的流程一樣，只是沒有 JSON protocol
type hubServer struct {
	hub    *Hub
	url    string
	opened chan *Client    // 每條連線 Register + Join 完成後送出
	closed chan closedConn // 每條連線清理完成後送出
	wg     sync.WaitGroup  // 每個 server 端 handler（含清理）結束才 Done
}

func newHubServer(t *testing.T, room string) *hubServer {
	t.Helper()
	s := &hubServer{hub: NewHub(10, 10), opened: make(chan *Client, 8), closed: make(chan closedConn, 8)}
	upgrader := websocket.Upgrader{CheckOrigin: func(r *http.Request) bool { return true }}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.wg.Add(1)
		defer s.wg.Done()
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		ctx := context.Background()
		c := NewClient(conn, time.Hour, time.Hour)
		// 跟 handler.HandleWebsocket 一樣：CloseAll 要等這條連線的清理（含 Unregister、送 closed）全部跑完
		stopTracking := s.hub.TrackConn()
		defer stopTracking()
		defer c.Close()
		if err := s.hub.Register(ctx, c, testIP); err != nil {
			return
		}
		s.hub.Join(ctx, c, room, nil)
		go c.HandlePingLoop(ctx) // pingPeriod 是 1 小時，測試期間不會送 ping
		go c.HandleWriteLoop(ctx)
		s.opened <- c
		c.ReadLoop(ctx, func([]byte) {})
		cc := closedConn{client: c, room: s.hub.Unregister(ctx, c)}
		select {
		case s.closed <- cc:
		default: // 沒人收就丟掉，不能讓 handler 卡住
		}
	}))
	t.Cleanup(srv.Close)
	// 等所有 server 端 handler 清理完（Unregister 跑完）才結束測試：
	// websocket_connections_active 是全域 gauge，handler 晚一步 Dec 會落進下一個測試
	// （例如 TestUnregisterTwice）的 before/after 區間造成偶發失敗。
	// t.Cleanup 是 LIFO：dial 之後註冊的「關 client conn」會先跑，handler 的 ReadLoop 才會醒來結束
	t.Cleanup(func() {
		done := make(chan struct{})
		go func() { s.wg.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			t.Errorf("server handlers did not finish")
		}
	})
	s.url = "ws" + strings.TrimPrefix(srv.URL, "http")
	return s
}

// 連一條 client，回傳 client 端 conn 和對應的 server 端 Client（一條一條連，所以 opened 的順序就是對應關係）
func (s *hubServer) dial(t *testing.T) (*websocket.Conn, *Client) {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial(s.url, nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	t.Cleanup(func() { conn.Close() })
	select {
	case c := <-s.opened:
		return conn, c
	case <-time.After(2 * time.Second):
		t.Fatal("server did not register the client")
		return nil, nil
	}
}

func (s *hubServer) waitClosed(t *testing.T, wait time.Duration) closedConn {
	t.Helper()
	select {
	case cc := <-s.closed:
		return cc
	case <-time.After(wait):
		t.Fatal("no connection was cleaned up")
		return closedConn{}
	}
}

// 背景 loop panic：process 不能掛（沒 recover 的話整個 test binary 會直接 crash），
// 而且要 Close 這條連線 → 讀取迴圈醒來清理（Unregister），不能留在 Hub「假活著」
func TestLoopPanicClosesConnection(t *testing.T) {
	s := newHubServer(t, "a")
	_, c := s.dial(t)

	go c.handleLoop(context.Background(), "test", func(context.Context) { panic("injected by test") })

	cc := s.waitClosed(t, 2*time.Second)
	if cc.client != c || cc.room != "a" {
		t.Errorf("cleaned up = %+v, want the panicked client in room a", cc)
	}
}

// WriteLoop 對某條連線寫失敗：Close 它 → 讀取迴圈醒來清理（Unregister），其他連線照收
// 用 CloseWrite 只關 server 端的寫入方向：寫會失敗，但讀取方向還活著，
// 讀取迴圈自己不會發現異常，所以它會醒來只可能是 WriteLoop 的 Close 造成的
// 「LeaveRoom == [a]」的部分由 handler 的 TestWebsocketDisconnectLeavesRoom 涵蓋；這裡只驗 Unregister 回傳 "a"（欠的 LeaveRoom）
func TestWriteFailureClosesConnection(t *testing.T) {
	s := newHubServer(t, "a")
	_, failing := s.dial(t)
	conn2, healthy := s.dial(t)

	tcp, ok := failing.conn.NetConn().(*net.TCPConn)
	if !ok {
		t.Fatalf("server conn is %T, want *net.TCPConn", failing.conn.NetConn())
	}
	if err := tcp.CloseWrite(); err != nil {
		t.Fatalf("CloseWrite: %v", err)
	}

	msg := []byte(`{"type":"message","payload":"hi"}`)
	s.hub.Broadcast(context.Background(), "a", msg)

	// 另一條連線照樣收到
	conn2.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, data, err := conn2.ReadMessage(); err != nil || string(data) != string(msg) {
		t.Fatalf("conn2 read = %q, %v, want the broadcast", data, err)
	}

	// 廣播本身不移除 client（只排進 outbox）：移除是 WriteLoop Close → 讀取迴圈清理，要等
	cc := s.waitClosed(t, 2*time.Second)
	if cc.client != failing || cc.room != "a" {
		t.Errorf("cleaned up client is failing = %v, room = %q, want the failing one and room a", cc.client == failing, cc.room)
	}
	if got := s.hub.Room(failing); got != "" {
		t.Errorf("failing room = %q, want unregistered", got)
	}
	if got := s.hub.Room(healthy); got != "a" {
		t.Errorf("healthy room = %q, want still registered in a", got)
	}
}

// Close 可以重複呼叫：done 只關一次、底層 conn 照樣被關，第二次不 panic
// 一定要在 test goroutine 呼叫：在 handler goroutine 裡 panic 會被 net/http recover 吞掉，測不出來
func TestCloseIsIdempotent(t *testing.T) {
	s := newHubServer(t, "a")
	conn, c := s.dial(t)

	// 沒有 Once 的話第二次會在 test goroutine panic，test 直接 fail，不會被 net/http recover 吞掉
	c.Close()
	c.Close()

	select {
	case <-c.done:
	default:
		t.Fatal("done is not closed after Close")
	}

	// client 端要看到連線被關：讀到錯誤；如果是 timeout 代表 server 根本沒關
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err := conn.ReadMessage()
	if err == nil {
		t.Fatal("client read succeeded, want connection closed")
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		t.Fatal("connection was not closed")
	}

	// server 端讀取迴圈醒來、清理完成；之後 handler 的 defer c.Close() 會是第三次 Close，同樣不能 panic
	cc := s.waitClosed(t, 2*time.Second)
	if cc.client != c || cc.room != "a" {
		t.Errorf("cleaned up client is c = %v, room = %q, want c and room a", cc.client == c, cc.room)
	}
}

// 慢 client（一直不讀）：廣播不能被它卡住；它的 outbox 滿了就被踢，同房的正常 client 照收
//
// 讓 slow 的 WriteLoop 卡住：client 端從不讀 → TCP buffer 滿 → WriteMessage 卡在 writeWait（10 秒）
// → 後面的訊息全堆在 outbox。buffer 多大看 OS，所以不算「剛好第幾則會滿」，而是一直送到它被踢為止（有上限）
//
// 每送一則都等 fast 讀到才送下一則：fast 的 outbox 最多只有 1 則，不會也被踢
// （不等的話 Broadcast 只是排進 outbox、非常快，一口氣送超過 SendBuffer 則，正常 client 也會被踢 —— 這是設計）
// 「LeaveRoom == [a]」的部分由 handler 的 TestWebsocketDisconnectLeavesRoom 涵蓋；這裡驗 Unregister 回傳 "a"
func TestSlowClientKickedWithoutBlockingBroadcast(t *testing.T) {
	s := newHubServer(t, "a")
	_, slowServer := s.dial(t)
	fast, fastServer := s.dial(t)

	// 大訊息：少送幾則就能塞滿 TCP buffer
	msg := []byte(`{"type":"message","payload":"` + strings.Repeat("x", 64<<10) + `"}`)
	// 上限：TCP buffer（OS 自動調整，loopback 通常幾 MB）+ outbox（SendBuffer 則）還綽綽有餘
	const maxDeliveries = 2000
	// 舊設計裡廣播會同步寫 slow、卡滿 writeWait（10 秒）；新設計 Broadcast 只排進 outbox，應該遠低於這個值
	const maxDeliverTime = 500 * time.Millisecond

	var cleaned *closedConn
	var slowest time.Duration
	for i := 0; i < maxDeliveries && cleaned == nil; i++ {
		start := time.Now()
		s.hub.Broadcast(context.Background(), "a", msg)
		slowest = max(slowest, time.Since(start))

		fast.SetReadDeadline(time.Now().Add(2 * time.Second))
		if _, data, err := fast.ReadMessage(); err != nil || len(data) != len(msg) {
			t.Fatalf("delivery #%d: fast read len = %d, %v, want the broadcast", i+1, len(data), err)
		}

		select {
		case cc := <-s.closed:
			cleaned = &cc
		default:
		}
	}

	if slowest > maxDeliverTime {
		t.Errorf("slowest Broadcast took %v, want < %v (broadcast must not wait on a slow client)", slowest, maxDeliverTime)
	}
	if cleaned == nil {
		// 最後一次 Broadcast 剛踢完，清理可能還在路上
		select {
		case cc := <-s.closed:
			cleaned = &cc
		case <-time.After(2 * time.Second):
			t.Fatalf("slow client still connected after %d deliveries, want kicked when its outbox (%d) is full", maxDeliveries, SendBuffer)
		}
	}
	// 被踢 = Close → 讀取迴圈清理 → Unregister 回傳欠的房間
	if cleaned.client != slowServer || cleaned.room != "a" {
		t.Errorf("cleaned up client is slow = %v, room = %q, want slow and room a", cleaned.client == slowServer, cleaned.room)
	}
	// fast 沒被波及
	if got := s.hub.Room(fastServer); got != "a" {
		t.Errorf("fast room = %q, want still registered in a", got)
	}
}

// 關機（正常 client）：每一條連線都收到 1001 Going Away（不是直接斷線的 1006），
// 而且 CloseAll 要等到 close handshake 完成、server 端清理完才 return，不是靠 ctx 到期強制關
//
// client 一定要在 CloseAll 執行期間讀：gorilla 的 client 是在 ReadMessage 裡收到 close frame 時才自動回 close frame，
// 先呼叫 CloseAll 再讀的話，沒有人回覆 → CloseAll 只能等到 ctx 到期
func TestCloseAllWaitsForCloseHandshake(t *testing.T) {
	s := newHubServer(t, "a")
	connA, _ := s.dial(t)
	connB, _ := s.dial(t)

	type readResult struct {
		name string
		err  error
	}
	results := make(chan readResult, 2)
	for name, conn := range map[string]*websocket.Conn{"a": connA, "b": connB} {
		go func() {
			conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _, err := conn.ReadMessage()
			results <- readResult{name, err}
		}()
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	s.hub.CloseAll(ctx)

	// 正常結束的路徑：return 時 ctx 還沒到期（到期 = 走了強制 Close 的路徑）
	if err := ctx.Err(); err != nil {
		t.Errorf("CloseAll returned after ctx expired (%v), want it to return as soon as every connection finished", err)
	}
	// 「等」的證據：CloseAll return 時兩條連線的清理都已經跑完，closed 裡已經有兩筆，不用再等
	for i := 0; i < 2; i++ {
		select {
		case <-s.closed:
		default:
			t.Fatalf("only %d connection(s) cleaned up when CloseAll returned, want 2 (CloseAll must wait for them)", i)
		}
	}
	for i := 0; i < 2; i++ {
		r := <-results
		if !websocket.IsCloseError(r.err, websocket.CloseGoingAway) {
			t.Errorf("client %s read err = %v, want close 1001 (going away)", r.name, r.err)
		}
	}
}

// 關機（不回覆的 client，例如網路斷了、筆電蓋上）：CloseAll 不能無限等，ctx 到期就強制 Close，
// server 端的讀取迴圈被叫醒、照樣清理（Unregister）
func TestCloseAllForceClosesUnresponsiveClient(t *testing.T) {
	s := newHubServer(t, "a")
	_, c := s.dial(t) // client 端從不讀 → 不會回 close frame

	const timeout = 300 * time.Millisecond
	start := time.Now() // 在 WithTimeout 之前取：期限從建立 ctx 時開始算，晚取的話 elapsed 可能比 timeout 少幾 µs
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	s.hub.CloseAll(ctx)

	if elapsed := time.Since(start); elapsed < timeout {
		t.Errorf("CloseAll returned after %v, want it to wait until ctx expires (%v)", elapsed, timeout)
	}
	// 沒有強制 Close 的話，讀取迴圈要等到 pongWait（測試裡是 1 小時）才會醒
	cc := s.waitClosed(t, 2*time.Second)
	if cc.client != c || cc.room != "a" {
		t.Errorf("cleaned up = %+v, want the unresponsive client in room a", cc)
	}
}

// PingLoop / WriteLoop 在跑的時候 Reject：close frame 送出後它們寫入會失敗，但不能因此關連線，
// 要留給 Reject 等 client 回覆（搶著關的話 client 可能收到 RST、讀不到 close code）
func TestRejectWithLoopsRunningWaitsForClientReply(t *testing.T) {
	const clientReadsAfter = 300 * time.Millisecond
	took := make(chan time.Duration, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := (&websocket.Upgrader{}).Upgrade(w, r, nil)
		if err != nil {
			return
		}
		client := NewClient(conn, 20*time.Millisecond, time.Minute)
		defer client.Close()
		go client.HandlePingLoop(r.Context())
		go client.HandleWriteLoop(r.Context())
		go func() {
			time.Sleep(50 * time.Millisecond) // close frame 送出之後才排進來的 frame
			client.Enqueue([]byte("late"))
		}()
		start := time.Now()
		client.Reject(r.Context(), websocket.ClosePolicyViolation, "no")
		took <- time.Since(start)
	}))
	defer srv.Close()
	conn, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(srv.URL, "http"), nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()

	time.Sleep(clientReadsAfter) // 還沒讀 = 還沒回 close frame
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err = conn.ReadMessage()
	var ce *websocket.CloseError
	if !errors.As(err, &ce) || ce.Code != websocket.ClosePolicyViolation {
		t.Errorf("read err = %v, want close 1008", err)
	}
	select {
	case d := <-took:
		if d < clientReadsAfter-50*time.Millisecond {
			t.Errorf("Reject returned after %v, want it to wait for the client's close reply (~%v)", d, clientReadsAfter)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Reject did not return")
	}
}
