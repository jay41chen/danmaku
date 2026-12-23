package ws

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
	"github.com/jay41chen/danmaku/server/internal/randx"
)

const testIP = "192.0.2.1"

// 不需要網路的 Client：Hub 只會對它 Enqueue（讀 send）；這些 test 的路徑不會踢人，所以不會呼叫 Close（conn 是 nil）
func newTestClient() *Client {
	return &Client{ID: randx.URLText(8), send: make(chan []byte, SendBuffer), done: make(chan struct{})}
}

// 重複 Unregister 不會重複扣總連線數，第二次回傳 ""
func TestUnregisterTwice(t *testing.T) {
	h := NewHub(10, 10)
	c := newTestClient()
	ctx := context.Background()
	before := promtest.WSConnectionsActive()
	totalBefore := promtest.WSConnectionsTotal()

	if err := h.Register(ctx, c, testIP); err != nil {
		t.Fatal("Register failed")
	}
	// 累計連線數：Register 成功就 +1，Unregister 不扣（counter 只增不減）
	if got := promtest.WSConnectionsTotal(); got != totalBefore+1 {
		t.Errorf("websocket_connections_total after Register = %v, want %v", got, totalBefore+1)
	}
	if room := h.Unregister(ctx, c); room != "" {
		t.Errorf("first Unregister room = %q, want empty (never joined)", room)
	}
	if room := h.Unregister(ctx, c); room != "" {
		t.Errorf("second Unregister room = %q, want empty", room)
	}

	after := promtest.WSConnectionsActive()
	if before != after {
		t.Errorf("before gauge %v, after gauge %v", before, after)
	}
}

// 登入成為會員（7）、exp = 現在 + ttl，回傳該 client 的 state；排在 send 的 auth_ok 先讀掉
func registerMember(t *testing.T, h *Hub, ttl time.Duration) (*Client, *clientState) {
	t.Helper()
	ctx := context.Background()
	c := newTestClient()
	if err := h.Register(ctx, c, testIP); err != nil {
		t.Fatal("Register failed")
	}
	t.Cleanup(func() { h.Unregister(ctx, c) })
	h.Authenticate(ctx, c, 7, "jay", time.Now().Add(ttl), []byte("auth_ok"), []byte("expired"))
	select {
	case got := <-c.send:
		if string(got) != "auth_ok" {
			t.Fatalf("first frame = %q, want auth_ok", got)
		}
	default:
		t.Fatal("auth_ok was not queued")
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	return c, h.clients[c]
}

func expectNoFrame(t *testing.T, c *Client, wait time.Duration) {
	t.Helper()
	select {
	case got := <-c.send:
		t.Fatalf("unexpected frame %q", got)
	case <-time.After(wait):
	}
}

// 競態：expiry timer 已觸發、callback 卡在等 h.mu 時，連線因壞掉的 auth frame 被降級成匿名
// callback 拿到鎖後必須靠第三個 guard（st.userID == 0）直接 return，不能再送 expired
func TestExpiryTimerAfterDowngradeToAnonymous(t *testing.T) {
	h := NewHub(10, 10)
	c, st := registerMember(t, h, 100*time.Millisecond)

	// 在 exp 之前搶下 Hub 的鎖，讓 timer callback 觸發後卡在 Lock()
	h.mu.Lock()
	time.Sleep(250 * time.Millisecond) // 超過 exp，並確保 callback 已經在等鎖

	if st.userID != 7 {
		h.mu.Unlock()
		t.Fatalf("userID = %d, want 7", st.userID)
	}
	// 持鎖期間模擬壞 auth frame 造成的降級（不能走 Downgrade：它也要拿鎖）
	h.downgradeLocked(context.Background(), c, st, ReasonAuthFailed)
	h.mu.Unlock()

	// callback 拿到鎖後不該再送 expired
	expectNoFrame(t, c, 300*time.Millisecond)

	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.members) != 0 {
		t.Errorf("members = %v, want empty", h.members)
	}
	if st.userID != 0 {
		t.Errorf("userID = %d, want 0 (anonymous)", st.userID)
	}
	if got := promtest.MemberViewers(); got != 0 {
		t.Errorf("member gauge = %v, want 0", got)
	}
}

// 競態：expiry timer 已觸發、callback 卡在等 h.mu 時，續期剛好成功（st.exp 被推到未來）
// callback 拿到鎖後必須靠第二個 guard（time.Now().Before(st.exp)）重查 exp 後直接 return，不能把剛續期的會員降級
func TestExpiryTimerAfterRenewal(t *testing.T) {
	h := NewHub(10, 10)
	c, st := registerMember(t, h, 100*time.Millisecond)

	h.mu.Lock()
	time.Sleep(250 * time.Millisecond) // 超過 exp，並確保 callback 已經在等鎖
	if st.userID != 7 {
		h.mu.Unlock()
		t.Fatalf("userID = %d, want 7", st.userID)
	}
	// 持鎖期間模擬續期成功：exp 推到未來（舊 timer 的 Stop 已來不及）
	st.exp = time.Now().Add(10 * time.Second)
	h.mu.Unlock()

	// callback 拿到鎖後不該降級，也就不會送 expired
	expectNoFrame(t, c, 400*time.Millisecond)

	// 仍是會員
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.members[7] != 1 || st.userID != 7 {
		t.Errorf("members = %v, userID = %d, want member 7 kept", h.members, st.userID)
	}
}

// 正常到期：timer 觸發 → 降回匿名並送 expired
func TestExpiryTimerDowngradesAndNotifies(t *testing.T) {
	h := NewHub(10, 10)
	c, _ := registerMember(t, h, 50*time.Millisecond)

	select {
	case got := <-c.send:
		if string(got) != "expired" {
			t.Errorf("frame = %q, want expired", got)
		}
	case <-time.After(time.Second):
		t.Fatal("no expired frame")
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.members) != 0 {
		t.Errorf("members = %v, want empty", h.members)
	}
}

// 把已排隊的 wake 訊號讀掉；回傳有沒有訊號
func drainWake(h *Hub) bool {
	select {
	case <-h.PresenceChanged():
		return true
	default:
		return false
	}
}

// 快照的規則：只收在房間裡的連線，身分跟著 auth / 降級 / 離開房間即時變化
func TestPresenceSnapshot(t *testing.T) {
	h := NewHub(10, 10)
	ctx := context.Background()
	c := newTestClient()
	h.Register(ctx, c, testIP)
	t.Cleanup(func() { h.Unregister(ctx, c) })

	want := func(label string, entries ...model.PresenceEntry) {
		t.Helper()
		got := h.PresenceSnapshot()
		if len(got) != len(entries) {
			t.Fatalf("%s: snapshot = %v, want %v", label, got, entries)
		}
		for _, e := range entries {
			if _, ok := got[e]; !ok {
				t.Fatalf("%s: snapshot = %v, want %v", label, got, entries)
			}
		}
	}

	want("registered but not in room")
	h.Join(ctx, c, "R", nil)
	want("joined anonymous", model.PresenceEntry{Room: "R", ConnID: c.ID, UserID: 0})
	h.Authenticate(ctx, c, 7, "jay", time.Now().Add(time.Hour), nil, nil)
	want("authenticated", model.PresenceEntry{Room: "R", ConnID: c.ID, UserID: 7})
	h.Downgrade(ctx, c, ReasonAuthFailed, nil)
	want("downgraded", model.PresenceEntry{Room: "R", ConnID: c.ID, UserID: 0})
	h.Leave(ctx, c, nil)
	want("left room")
}

// 所有可能改變快照的操作都要叫醒 worker（漏一個 = 人數晚更新）
func TestPresenceWakeOnChanges(t *testing.T) {
	h := NewHub(10, 10)
	ctx := context.Background()
	c := newTestClient()
	h.Register(ctx, c, testIP)

	steps := []struct {
		name string
		do   func()
	}{
		{"join", func() { h.Join(ctx, c, "R", nil) }},
		{"auth", func() { h.Authenticate(ctx, c, 7, "jay", time.Now().Add(time.Hour), nil, nil) }},
		{"downgrade", func() { h.Downgrade(ctx, c, ReasonAuthFailed, nil) }},
		{"leave", func() { h.Leave(ctx, c, nil) }},
		{"unregister in room", func() {
			h.Join(ctx, c, "R", nil)
			drainWake(h)
			h.Unregister(ctx, c)
		}},
	}
	for _, s := range steps {
		drainWake(h)
		s.do()
		if !drainWake(h) {
			t.Errorf("%s: no wake signal", s.name)
		}
	}
}

// token 到期的 timer 降級也要叫醒 worker
func TestPresenceWakeOnExpiry(t *testing.T) {
	h := NewHub(10, 10)
	ctx := context.Background()
	c := newTestClient()
	h.Register(ctx, c, testIP)
	t.Cleanup(func() { h.Unregister(ctx, c) })
	h.Join(ctx, c, "R", nil)
	h.Authenticate(ctx, c, 7, "jay", time.Now().Add(200*time.Millisecond), nil, nil)
	drainWake(h) // 清掉 Authenticate 本身的 wake，剩下的只會是到期那次

	select {
	case <-h.PresenceChanged():
	case <-time.After(2 * time.Second):
		t.Fatal("no wake signal after token expiry")
	}
	snap := h.PresenceSnapshot()
	if len(snap) != 1 {
		t.Fatalf("snapshot len = %d, want 1", len(snap))
	}
	for e := range snap {
		if e.UserID != 0 {
			t.Errorf("entry %+v, want anonymous after expiry", e)
		}
	}
}

// 沒人讀 wake channel 時，連續變動不能卡住 Hub（鎖裡不能阻塞）
func TestPresenceWakeNonBlocking(t *testing.T) {
	h := NewHub(10, 10)
	ctx := context.Background()
	c := newTestClient()
	h.Register(ctx, c, testIP)
	t.Cleanup(func() { h.Unregister(ctx, c) })

	done := make(chan struct{})
	go func() {
		h.Join(ctx, c, "R", nil)
		h.Leave(ctx, c, nil)
		h.Join(ctx, c, "S", nil)
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("Hub blocked when nobody reads the wake channel")
	}
	if !drainWake(h) {
		t.Error("want a pending wake signal")
	}
	if drainWake(h) {
		t.Error("signals should coalesce into one")
	}
}

// BroadcastExceptUser：同房間裡，登入身分等於 exceptUserID 的連線（包含同一人的多個分頁）收不到；
// 其他會員、匿名連線、都收得到；別間房的人收不到
func TestBroadcastExceptUser(t *testing.T) {
	h := NewHub(10, 10)
	ctx := context.Background()
	mk := func(room string, userID int64) *Client {
		c := newTestClient()
		if err := h.Register(ctx, c, testIP); err != nil {
			t.Fatal("Register failed")
		}
		if userID != 0 {
			h.Authenticate(ctx, c, userID, "u", time.Now().Add(time.Hour), nil, nil)
		}
		h.Join(ctx, c, room, nil)
		return c
	}
	tab1, tab2 := mk("r1", 7), mk("r1", 7)
	other, anon := mk("r1", 8), mk("r1", 0)
	elsewhere := mk("r2", 8)
	frame := []byte("hidden")

	h.BroadcastExceptUser(ctx, "r1", 7, frame)

	received := func(c *Client) bool {
		select {
		case got := <-c.send:
			return string(got) == "hidden"
		default:
			return false
		}
	}
	if received(tab1) || received(tab2) {
		t.Error("the banned user's connection received the frame")
	}
	if !received(other) {
		t.Error("another member did not receive the frame")
	}
	if !received(anon) {
		t.Error("anonymous connection did not receive the frame (documented limitation: server cannot tell who it is)")
	}
	if received(elsewhere) {
		t.Error("a client in another room received the frame")
	}
}

// 排除的 user 登出 / 降回匿名後，身分以當下為準
func TestBroadcastExceptUserUsesCurrentIdentity(t *testing.T) {
	h := NewHub(10, 10)
	ctx := context.Background()
	c := newTestClient()
	h.Register(ctx, c, testIP)
	h.Join(ctx, c, "r1", nil)

	h.BroadcastExceptUser(ctx, "r1", 7, []byte("x"))
	select {
	case <-c.send:
	default:
		t.Fatal("anonymous client should receive")
	}
	h.Authenticate(ctx, c, 7, "u", time.Now().Add(time.Hour), nil, nil)
	h.BroadcastExceptUser(ctx, "r1", 7, []byte("x"))
	select {
	case <-c.send:
		t.Fatal("authenticated client of the excluded user should not receive")
	default:
	}
}

// Hub 的連線上限就是建構時給的數字：滿了 Register 回 ErrServerFull、不加進 registry；有人離開後又有位置
func TestHubHonoursMaxClients(t *testing.T) {
	for _, limit := range []int{1, 3, 100} {
		h := NewHub(limit, limit)
		ctx := context.Background()
		var clients []*Client
		for i := range limit {
			c := newTestClient()
			if err := h.Register(ctx, c, testIP); err != nil {
				t.Fatalf("limit %d: Register #%d = false, want true", limit, i+1)
			}
			clients = append(clients, c)
		}
		extra := newTestClient()
		if err := h.Register(ctx, extra, "other"); !errors.Is(err, ErrServerFull) {
			t.Fatalf("limit %d: Register beyond the cap = %v, want ErrServerFull", limit, err)
		}
		if len(h.clients) != limit {
			t.Errorf("limit %d: clients = %d, want %d (rejected one must not be added)", limit, len(h.clients), limit)
		}
		h.Unregister(ctx, clients[0])
		if err := h.Register(ctx, extra, testIP); err != nil {
			t.Errorf("limit %d: Register after a disconnect = false, want true", limit)
		}
	}
}

// 同一個 IP 只能佔 N 個名額，別的 IP 不受影響
func TestHubLimitsPerIP(t *testing.T) {
	h := NewHub(10, 3)
	ctx := context.Background()
	for i := range 3 {
		if err := h.Register(ctx, newTestClient(), "a"); err != nil {
			t.Fatalf("Register #%d = %v, want nil", i+1, err)
		}
	}
	if err := h.Register(ctx, newTestClient(), "a"); !errors.Is(err, ErrTooManyFromIP) {
		t.Errorf("Register #4 = %v, want ErrTooManyFromIP", err)
	}
	if err := h.Register(ctx, newTestClient(), "b"); err != nil {
		t.Errorf("Register from another ip = %v, want nil", err)
	}
}

// 離開一條就空出一個名額；同一條 Unregister 兩次不會空出兩個
func TestHubPerIPSlotFreedOnce(t *testing.T) {
	h := NewHub(10, 2)
	ctx := context.Background()
	first := newTestClient()
	for _, c := range []*Client{first, newTestClient()} {
		if err := h.Register(ctx, c, "a"); err != nil {
			t.Fatalf("Register = %v", err)
		}
	}
	h.Unregister(ctx, first)
	h.Unregister(ctx, first)
	if err := h.Register(ctx, newTestClient(), "a"); err != nil {
		t.Fatalf("Register after one left = %v, want nil", err)
	}
	if err := h.Register(ctx, newTestClient(), "a"); !errors.Is(err, ErrTooManyFromIP) {
		t.Errorf("second Register after one left = %v, want ErrTooManyFromIP", err)
	}
}

// server 滿了回 ErrServerFull；兩個上限都超過時回 ErrTooManyFromIP
func TestHubRejectionReason(t *testing.T) {
	h := NewHub(2, 2)
	ctx := context.Background()
	for range 2 {
		if err := h.Register(ctx, newTestClient(), "a"); err != nil {
			t.Fatalf("Register = %v", err)
		}
	}
	if err := h.Register(ctx, newTestClient(), "b"); !errors.Is(err, ErrServerFull) {
		t.Errorf("server full = %v, want ErrServerFull", err)
	}
	if err := h.Register(ctx, newTestClient(), "a"); !errors.Is(err, ErrTooManyFromIP) {
		t.Errorf("both limits = %v, want ErrTooManyFromIP", err)
	}
}

// 被拒絕的 Register（兩種原因）不佔任何名額：空出一個就剛好能再收一個
func TestHubRejectedRegisterConsumesNothing(t *testing.T) {
	h := NewHub(3, 2)
	ctx := context.Background()
	a1 := newTestClient()
	for _, r := range []struct {
		c  *Client
		ip string
	}{{a1, "a"}, {newTestClient(), "a"}, {newTestClient(), "b"}} {
		if err := h.Register(ctx, r.c, r.ip); err != nil {
			t.Fatalf("Register = %v", err)
		}
	}
	for range 5 {
		if err := h.Register(ctx, newTestClient(), "a"); !errors.Is(err, ErrTooManyFromIP) {
			t.Fatalf("Register from a = %v, want ErrTooManyFromIP", err)
		}
		if err := h.Register(ctx, newTestClient(), "b"); !errors.Is(err, ErrServerFull) {
			t.Fatalf("Register from b = %v, want ErrServerFull", err)
		}
	}
	// b 只有 1 條成功過：被拒絕的那幾次不能算在它頭上
	h.Unregister(ctx, a1)
	if err := h.Register(ctx, newTestClient(), "b"); err != nil {
		t.Fatalf("Register from b after a slot freed = %v, want nil", err)
	}
	if err := h.Register(ctx, newTestClient(), "a"); !errors.Is(err, ErrServerFull) {
		t.Errorf("Register from a = %v, want ErrServerFull", err)
	}
}

// 全部離開後 per-IP map 要是空的，否則每個來過的 IP 都留一筆、一直長大
func TestHubPerIPMapEmptiesOut(t *testing.T) {
	h := NewHub(10, 2)
	ctx := context.Background()
	var clients []*Client
	for _, ip := range []string{"a", "a", "b", "c"} {
		c := newTestClient()
		if err := h.Register(ctx, c, ip); err != nil {
			t.Fatalf("Register = %v", err)
		}
		clients = append(clients, c)
	}
	for _, c := range clients {
		h.Unregister(ctx, c)
	}
	if len(h.perIP) != 0 {
		t.Errorf("perIP = %v, want empty", h.perIP)
	}
}

// 同一個 IP 同時湧入：檢查和 +1 在同一把鎖裡，剛好收 N 個
func TestHubConcurrentRegisterSameIP(t *testing.T) {
	const limit, attempts = 10, 200
	h := NewHub(1000, limit)
	ctx := context.Background()
	start := make(chan struct{})
	errs := make(chan error, attempts)
	var wg sync.WaitGroup
	for range attempts {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c := newTestClient()
			<-start
			errs <- h.Register(ctx, c, "a")
		}()
	}
	close(start)
	wg.Wait()
	close(errs)
	admitted := 0
	for err := range errs {
		switch {
		case err == nil:
			admitted++
		case !errors.Is(err, ErrTooManyFromIP):
			t.Errorf("Register = %v", err)
		}
	}
	if admitted != limit {
		t.Errorf("admitted = %d, want %d", admitted, limit)
	}
}
