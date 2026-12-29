// Package ws 是 WebSocket 的傳輸層（Client）和連線註冊表（Hub）：只處理 []byte，不認識 JSON protocol（envelope）
// Client 只管 conn、outbox、keepalive，不知道 Hub 的存在；Hub 管連線在哪間房、身分與到期
package ws

import (
	"context"
	"errors"
	"log/slog"
	"runtime/debug"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	"github.com/jay41chen/danmaku/server/internal/randx"
)

const (
	maxMessageBytes = 500
	writeWait       = 10 * time.Second
	// 拒絕連線時，從送出 close frame 到等到 client 回覆的總上限（Reject）
	rejectWait = 2 * time.Second
	// 每條連線 outbox（Client.send）的容量：滿了 = 這條連線消化不了 → 踢掉，讓 client 重連後補撈歷史
	// 不開大：越大代表 client 落後越多才被踢（熱門房每秒 50 則時，256 ≈ 落後 5 秒）
	SendBuffer = 256
)

// 一條連線的傳輸層：只擁有 conn、send（outbox）、done
// 發現連線壞了只 Close() 叫醒讀取迴圈，絕不自己從任何 map 移除或呼叫 Redis（清理 owner 是呼叫 ReadLoop 的那一方）
// 寫 conn 不用拿鎖：gorilla 同一條連線只能一個 writer，這個 writer 就是 WriteLoop，其他人一律用 Enqueue 排進 send
type Client struct {
	// 連線 ID，只給 presence 用（跨 server 的 Redis 成員要靠它區分每條連線）；Hub 的 map 仍然用 *Client 當 key
	ID   string
	conn *websocket.Conn
	// outbox：要寫給這條連線的 frame（已經編碼好的 bytes），只有 WriteLoop 會讀出來寫進 conn
	// 不 close：往裡面送的有好幾個人（廣播、讀取迴圈），close 了別人再送會 panic；WriteLoop 靠 done 結束
	send chan []byte
	// 由 Close close（closeOnce 保證只一次），同時叫醒 WriteLoop 和 PingLoop
	// 類似在kotlin裡面呼叫 `job.cancel()`的感覺
	done       chan struct{}
	pingPeriod time.Duration
	pongWait   time.Duration
	logger     *slog.Logger
	// 讓 Close 重複呼叫也只 close(done) 一次（第二次 close 會 panic）；每個 Client 一份，跟著它保護的 done 走
	closeOnce sync.Once
}

// 不碰 conn（只是存起來）：keepalive 的設定在 ReadLoop 開頭做
// logger 在這裡才取 slog.Default()：main 會 slog.SetDefault，package 初始化時取會拿到舊的
func NewClient(conn *websocket.Conn, pingPeriod, pongWait time.Duration) *Client {
	return &Client{
		ID:         randx.URLText(16),
		conn:       conn,
		send:       make(chan []byte, SendBuffer),
		done:       make(chan struct{}),
		pingPeriod: pingPeriod,
		pongWait:   pongWait,
		logger:     slog.Default().With("component", "websocket"),
	}
}

// 讀取迴圈：先設定 keepalive，再一直 ReadMessage 直到失敗，失敗就 return（清理由呼叫端在 return 後做）
// 每收到一個 frame 都延長 read deadline（收到任何訊息都代表 client 還活著），再交給 onMessage
// 限流不在這裡：由呼叫端包在 onMessage 裡
func (c *Client) ReadLoop(ctx context.Context, onMessage func(msg []byte)) {
	// 連線成功，設定每次發送的上限
	c.conn.SetReadLimit(maxMessageBytes)
	// 加上pingpong的keepalive mechanism
	if err := c.addPongReadDeadline(); err != nil {
		// 不 return：addPongReadDeadline 失敗時已經 Close，下面的 ReadMessage 會失敗後 return，呼叫端接著 Unregister
		// 在這裡 return 一樣會讓呼叫端走清理，只是讓 ReadLoop 維持只有一個 return 出口
		c.logger.WarnContext(ctx, "set read deadline failed", "error", err)
	}

	// 掛上pong handler
	c.conn.SetPongHandler(func(appData string) error {
		err := c.addPongReadDeadline()
		return err
	})

	for {
		_, msg, err := c.conn.ReadMessage()
		if err != nil {
			return
		}
		// 收到任何訊息都代表 client 還活著
		if err := c.addPongReadDeadline(); err != nil {
			c.logger.WarnContext(ctx, "set read deadline failed", "error", err)
		}
		// auth frame 裡有 access token，不能進 log；誰送的看身分變化的 INFO log
		c.logger.DebugContext(ctx, "frame received", "bytes", len(msg))
		onMessage(msg)
	}
}

func (c *Client) addPongReadDeadline() error {
	t := time.Now().Add(c.pongWait)
	err := c.conn.SetReadDeadline(t)
	if err != nil {
		c.Close()
		return err
	}
	return nil
}

// 實作細節：HandlePingLoop / HandleWriteLoop 共用的 panic 保護，panic 時只結束這條連線、不讓整個 process 掛掉
// 必須跑在 loop 自己的 goroutine 上（呼叫端 go HandleXxx → HandleXxx → handleLoop，同一條堆疊）：
// recover 只接得住同一個 goroutine 的 panic，go 開出去的 goroutine 外面沒人接得住
// 接住後的處理跟寫入失敗一樣：記 log + Close 叫醒讀取迴圈，由它負責清理（清理 owner 不變）
// 只 log 不 Close 的話，連線會「假活著」：留在 Hub、畫面不動，要等 client keepalive（最慢約 45 秒）或 outbox 滿才被清
// （TestLoopPanicClosesConnection）
func (c *Client) handleLoop(ctx context.Context, name string, loop func(context.Context)) {
	defer func() {
		rec := recover()
		switch {
		case rec != nil:
			c.logger.ErrorContext(ctx, "ws loop panic recovered",
				"loop", name, // 哪條 goroutine：PingLoop 還是 WriteLoop
				"panic", rec,
				"stacktrace", string(debug.Stack()),
			)
			c.Close()
		}

	}()
	loop(ctx)
}

// HandlePingLoop 定期對這條連線送 WebSocket ping，用來發現已經斷掉的連線：
// client 要在 pongWait 內回 pong，否則讀取逾時、ReadLoop return，連線被清掉。
//
// 會一直卡住，直到連線被 Close 或送 ping 失敗（ErrCloseSent 除外）才 return，所以呼叫端要自己開 goroutine：
//
//	go client.HandlePingLoop(ctx)
//
// 每條連線在 Hub.Register 成功後呼叫一次（跟 HandleWriteLoop 一起）。
// 要停止就呼叫 Close；ctx 只拿來記 log，取消 ctx 不會讓它結束。
// 送 ping 失敗時會自己 Close 連線（ErrCloseSent 除外：close frame 已經送出，忽略）；內部 panic 也只會 Close 這條連線並記 error log，不會讓 process 掛掉。
func (c *Client) HandlePingLoop(ctx context.Context) {
	c.handleLoop(ctx, "PingLoop", c.pingLoop)
}

// 實作細節：每 pingPeriod 送一次 ping（WriteControl 可以跟 writeLoop 並行，不用經過 outbox）
// 結束條件：done 被 close，或送 ping 失敗（ErrCloseSent 除外）（失敗時先看 done，分辨是不是別人先關的）
func (c *Client) pingLoop(ctx context.Context) {
	ticker := time.NewTicker(c.pingPeriod)
	defer ticker.Stop()
	for {
		select {
		case <-c.done:
			// done 被 close = 有人呼叫了 Close（連線已經或正在關掉），直接結束，不需要再處理
			return
		case <-ticker.C:
			// 送ping
			deadline := time.Now().Add(writeWait)
			if err := c.conn.WriteControl(websocket.PingMessage, nil, deadline); err != nil {
				// close frame 已經送出、正在等對方回覆：關連線是送的那一方的事，這裡關掉的話對方可能收不到 close code
				if errors.Is(err, websocket.ErrCloseSent) {
					continue
				}
				// 送失敗先看 done（跟 WriteLoop 同一個模式）
				select {
				case <-c.done:
					// 別人先 Close 了（done 和 ticker 同時就緒時 select 隨機選，可能選到 ticker）
					// 失敗是預期中的，不log
					return
				default:
					// 真的出錯：連線有問題，或等 gorilla 內部寫入鎖逾時（WriteLoop 正卡在寫這條慢 client，最多 writeWait）
					// 一律視為不健康、關掉
					// PingLoop 跟 ReadLoop 在不同 goroutine，要主動 Close，不然 ReadLoop 要等到 pongWait 逾時才醒
					c.logger.WarnContext(ctx, "write ping failed", "error", err)
					c.Close()
					return
				}
			}
		}

	}
}

// HandleWriteLoop 把排進這條連線 outbox 的 frame 依序寫給 client。
// Hub 的 Send / Broadcast 只負責排進 outbox，真正送出去靠它；沒有啟動的話 frame 永遠送不出去，outbox 滿了連線會被踢。
//
// 會一直卡住，直到連線被 Close 或寫入失敗（ErrCloseSent 除外）才 return，所以呼叫端要自己開 goroutine：
//
//	go client.HandleWriteLoop(ctx)
//
// 每條連線在 Hub.Register 成功後呼叫一次，而且只能一次：同一條 WebSocket 連線同時只能有一個 writer。
// 要停止就呼叫 Close；ctx 只拿來記 log，取消 ctx 不會讓它結束。
// 寫入失敗時會自己 Close 連線（ErrCloseSent 除外：close frame 已經送出，忽略）；內部 panic 也只會 Close 這條連線並記 error log，不會讓 process 掛掉。
func (c *Client) HandleWriteLoop(ctx context.Context) {
	c.handleLoop(ctx, "WriteLoop", c.writeLoop)
}

// 實作細節：每條連線一個，唯一會把資料 frame 寫進 conn 的 goroutine
// 結束條件：done 被 close（有人呼叫 Close），或寫入失敗（ErrCloseSent 除外）
// 失敗時只 Close 叫醒讀取迴圈，不自己 Unregister（清理 owner 是讀取迴圈）
// 寫入失敗時先看 done：已經 close = 別人先關的（被踢、正常斷線），失敗是預期中的 → 不 log
// 這要靠 Close 先 close(done) 再關 conn：conn 一關寫入就失敗，那時 done 必須已經 close
func (c *Client) writeLoop(ctx context.Context) {
	for {
		select {
		case <-c.done:
			// 收到done，已經完成，直接結束
			return
		case msg := <-c.send:
			// 收到send過來的訊息，寫入msg
			err := c.writeRaw(msg)
			if err != nil {
				// 同 pingLoop：close frame 之後排進來的 frame 直接丟掉，不能搶著關連線
				if errors.Is(err, websocket.ErrCloseSent) {
					continue
				}
				// 沒辦法預測writeRaw會花多少時間，所以還是要判斷client的狀況
				select {
				case <-c.done:
					// 能馬上讀到 = done 已經 close
					return
				default:
					// 讀不到 = done 還沒 close
					c.logger.WarnContext(ctx, "write frame failed", "error", err)
					c.Close()
					return
				}
			}
		}
	}
}

// 真的把一則訊息寫進 conn（只有 WriteLoop 呼叫，不拿鎖）
// SetWriteDeadline 或 WriteMessage 任一失敗就回傳 error，由 WriteLoop 負責 Close
func (c *Client) writeRaw(msg []byte) error {
	maxWaitingTime := time.Now().Add(writeWait)
	if err := c.conn.SetWriteDeadline(maxWaitingTime); err != nil {
		return err
	}
	return c.conn.WriteMessage(websocket.TextMessage, msg)
}

// 非阻塞排進 outbox，絕不等
// true = 已排進去；false = outbox 滿了（慢 client），由呼叫端記 log 並呼叫 Close 踢掉
// 這裡不 log、不 close
func (c *Client) Enqueue(msg []byte) bool {
	// Enqueue：「send 能不能馬上塞進去？能就塞，不能就走 default」
	select {
	case c.send <- msg:
		return true
	default:
		return false
	}
}

// 關掉這條連線：重複呼叫、多個 goroutine 同時呼叫都安全（closeOnce）
// 踢人、叫醒讀取迴圈、HandleWebsocket 的 defer 都用這個
// 順序：先 close(done)（叫醒 PingLoop、閒置的 WriteLoop），再關 conn（叫醒卡在讀寫的 ReadLoop / WriteLoop）
// 不能反過來：WriteLoop 寫入失敗時靠 done 判斷是不是別人關的，conn 先關的話它會看到 done 還開著 → 多印一行 warn
func (c *Client) Close() {
	c.closeOnce.Do(func() {
		// 關閉c.done，會停止[WriteLoop]跟[PingLoop]
		close(c.done)
		// 關閉websocket連線
		c.conn.Close()
	})
}

// 拒絕一條連線（連線數超過上限、frame 超過限流）：送帶 code / reason 的 close frame，等 client 回 close frame 再關，最多 rejectWait
// 會自己讀 conn，所以只能在負責讀的 goroutine 上呼叫（ReadLoop 開始前，或在它的 onMessage 裡）；會卡住到連線關掉
// PingLoop / WriteLoop 在跑也可以：WriteControl 能和其他寫入並行，兩個 loop 看到 ErrCloseSent 不會關連線
//
// 送完不能馬上關：client 在 onopen 就會送 auth / join，socket 裡還有沒讀的資料時 close，
// kernel 會送 RST 而不是 FIN（實測 nginx 會記 "Connection reset by peer"）
// read deadline 是總時限、只設一次：收到 frame 就延長的話，一直送資料的 client 可以永遠佔著
// 收到的內容一律丟掉、不處理也不 log（auth frame 裡有 token）
func (c *Client) Reject(ctx context.Context, code int, reason string) {
	ctx, cancel := context.WithTimeout(ctx, rejectWait)
	defer cancel()
	defer c.Close()

	c.conn.SetReadLimit(maxMessageBytes)
	// ReadLoop 掛的 pong handler 會延長 read deadline，client 一直送 pong 就能永遠佔著
	c.conn.SetPongHandler(func(string) error { return nil })
	deadline, _ := ctx.Deadline()
	if err := c.conn.SetReadDeadline(deadline); err != nil {
		c.logger.WarnContext(ctx, "set read deadline failed", "error", err)
		return
	}
	c.emitCloseSignal(ctx, code, reason)
	// 讀到任何 error 就結束：client 回了 close frame、斷線、或到期
	for {
		if _, _, err := c.conn.NextReader(); err != nil {
			return
		}
	}
}

// 送帶 code / reason 的 close frame，只送不關：關閉連線由呼叫端決定（Hub.CloseAll、Reject）
// gorilla 的 conn.Close() 只關 TCP、不送 close frame，要自己用 WriteControl 送
// 送失敗（連線本來就壞了、或慢 client 卡到寫入期限）只記 log；ctx 已經到期就不記：
// 那時每條連線都會失敗、一次噴出 N 行，CloseAll 強制 Close 時會記一行帶剩餘數量的 Warn，夠用
func (c *Client) emitCloseSignal(ctx context.Context, code int, reason string) {
	// 組 payload：前 2 byte 是 code，後面是原因文字
	msg := websocket.FormatCloseMessage(code, reason)
	// 寫入期限：now + writeWait 和 ctx 期限取早的
	deadline := writeDeadlineWithin(ctx)
	if err := c.conn.WriteControl(websocket.CloseMessage, msg, deadline); err != nil && ctx.Err() == nil {
		c.logger.WarnContext(ctx, "send close frame failed", "code", code, "error", err)
	}
}

// 寫入期限：平常是 now + writeWait；ctx 有期限而且比較早的話，改用 ctx 的期限
// 用途：關機時 ctx 只剩幾秒，寫網路不能卡超過 ctx，不然後面的步驟（等連線結束、強制 Close）沒時間跑
func writeDeadlineWithin(ctx context.Context) time.Time {
	limit := time.Now().Add(writeWait)
	if ctxDeadline, hasDeadline := ctx.Deadline(); hasDeadline && ctxDeadline.Before(limit) {
		return ctxDeadline
	}
	return limit
}
