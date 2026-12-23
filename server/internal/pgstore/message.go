package pgstore

import (
	"context"
	"errors"

	"github.com/jay41chen/danmaku/server/internal/model"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

// 存訊息並回傳完整的 Message（含 id、username、created_at），handler 直接拿去廣播 / 回給 client
// 房間用 public_id 指定：「房間存在且未刪除」和 INSERT 合成同一句 statement（INSERT ... SELECT FROM rooms）
// 第二個回傳值 = 作者此刻在這間房是否被 ban（同一句 statement 查，不多一次來回）：
// 被 ban 的訊息照常存，只是 handler 不廣播（shadow ban）
func (s *DBStore) CreateMessage(ctx context.Context, roomPublicID string, userID int64, content string) (model.Message, bool, error) {
	return insertMessage(ctx, s.dbPool, roomPublicID, userID, content)
}

// CreateMessage 的本體，抽出來讓「不在 transaction 裡」（傳 pool）和「在 transaction 裡」（傳 tx）共用
// 同 createRefreshToken 的手法：db 只要求有 QueryRow（*pgxpool.Pool 和 pgx.Tx 都有）
// 參數與回傳值的意義同 CreateMessage
func insertMessage(ctx context.Context, db interface {
	QueryRow(ctx context.Context, sql string, args ...any) pgx.Row
}, roomPublicID string, userID int64, content string) (model.Message, bool, error) {
	var msg model.Message
	var banned bool
	// 一個 statement 同時 INSERT 和 JOIN users 取 username，不用兩次來回
	err := db.QueryRow(ctx,
		`
			WITH m AS (
				INSERT INTO messages(room_id, user_id, content)
				SELECT id, $2, $3 FROM rooms WHERE public_id = $1 AND deleted_at IS NULL
				RETURNING id, room_id, user_id, content, created_at
			)
			SELECT m.id, m.user_id, u.username, m.content, m.created_at,
				EXISTS (
					SELECT 1 FROM room_roles r
					WHERE r.room_id = m.room_id AND r.user_id = m.user_id AND r.role = 'banned'
				)
			FROM m
			JOIN users u ON m.user_id = u.id
		`, roomPublicID, userID, content,
	).Scan(&msg.ID, &msg.UserID, &msg.Username, &msg.Content, &msg.CreatedAt, &banned)
	if err != nil {
		// 同 insertRoom 的手法：房間不存在或已 soft delete → SELECT 回 0 列 → 插入 0 列 → RETURNING 也是空 → ErrNoRows
		// 檢查跟插入在同一句裡，「查房間」和「插入」之間沒有空隙，而且省一次來回（熱門房間約 50 msgs/s）
		// user 不存在時 FK 會先失敗（23503），到不了 JOIN，所以這裡的 ErrNoRows 只可能是房間不存在
		// 房間跟 user 都不存在時回 model.ErrRoomNotFound：插入 0 列，根本不會觸發 FK 檢查（handler 會回 404 而不是 401）
		if errors.Is(err, pgx.ErrNoRows) {
			return model.Message{}, false, model.ErrRoomNotFound
		}
		var pgErr *pgconn.PgError
		// 23503 = foreign_key_violation：user_id 指向的 user 不存在（已被刪除）
		// messages 現在有兩個 FK（user_id、room_id），但這裡的 23503 只可能是 user 那個：
		// room_id 來自 SELECT（那一刻列一定存在）、房間只做 soft delete、ON DELETE RESTRICT 也擋住「刪有訊息的房間」
		// 之後若加了 hard delete，要用 pgErr.ConstraintName 區分
		if errors.As(err, &pgErr) && pgErr.Code == "23503" {
			return model.Message{}, false, model.ErrMessageUserNotFound
		}
		return model.Message{}, false, err
	}
	// 已接受的 race：Read Committed 下，若 owner 的 soft delete 在這句 statement 的 snapshot 之後才 commit，
	// 訊息仍會寫進剛被刪除的房間。可以接受，因為已刪除的房間不會再被讀取；
	// 要避免就得每則訊息都加鎖或提高 isolation level，不划算
	return msg, banned, nil
}

// 三個歷史查詢共用的 SQL 前半（SELECT / JOIN / 房間條件 / shadow-ban 過濾）；後半（游標條件、ORDER BY、LIMIT）各自固定
// 全部是常數字串，沒有任何使用者輸入拼進 SQL；不用 ($3 = 0 OR m.id < $3) 這種可選條件，免得影響索引的使用
// LEFT JOIN：舊資料和發送者已被刪除的訊息 user_id 是 NULL，INNER JOIN 會把這些列整個丟掉
// 所以 Message.Username / UserID 是指標：NULL 掃不進 string / int64，只能掃進 *string / *int64
// 本人不過濾：條件放在 NOT EXISTS 的子查詢裡（m.user_id != $2），作者就是看的人時子查詢一定找不到列，訊息就留下；
// 不用在外層寫 OR，也就不會因為 AND 比 OR 先結合而撈到看的人在別間房的訊息。訪客傳 0，不會跟任何作者相等
const queryMessageBase = `
	SELECT m.id, m.user_id, u.username, m.content, m.created_at
	FROM messages m
	LEFT JOIN users u ON u.id = m.user_id
	WHERE m.room_id = $1
		AND NOT EXISTS (
			SELECT 1 FROM room_roles r
			WHERE r.room_id = m.room_id
				AND r.user_id = m.user_id
				AND m.user_id != $2
				AND r.role = 'banned'
		)
`

const (
	queryMessageNewestSQL = queryMessageBase + `ORDER BY m.id DESC LIMIT $3`
	queryMessageBeforeSQL = queryMessageBase + `AND m.id < $3 ORDER BY m.id DESC LIMIT $4`
	queryMessageAfterSQL  = queryMessageBase + `AND m.id > $3 ORDER BY m.id ASC LIMIT $4`
)

// 查最新的 limit 則訊息，新到舊；第二個回傳值 = 還有沒有更舊的
// roomID 是房間的內部 id：handler 先用 GetRoomByPublicID 換到 id（同時負責回 404），這裡不再檢查房間狀態
// viewerID 是看的人：0 = 訪客；viewerID 自己的訊息就算他在這間房被 ban 也不過濾
// 被 ban 的作者的訊息不回傳（viewerID 本人除外）（NOT EXISTS 在讀取時過濾，訊息本身不標記；解除 ban 後全部回來）
// 一定要 NOT EXISTS：NOT IN / <> ALL 遇到 NULL（user_id 為 NULL 的舊訊息、已刪除的發送者）會變成 unknown，整批訊息消失
// 過濾在 LIMIT 之前，所以仍會回傳最多 limit 則「看得到的」訊息，第二個回傳值也不會算到看不到的
// 索引 (room_id, id) 讓 WHERE room_id ... ORDER BY id DESC LIMIT 直接走索引
func (s *DBStore) QueryMessage(ctx context.Context, roomID, viewerID int64, limit int) ([]model.Message, bool, error) {
	return s.queryMessages(ctx, limit, queryMessageNewestSQL, roomID, viewerID)
}

// 查 id 小於 beforeID 的訊息中「緊鄰 beforeID 前面」的 limit 則，新到舊（呼叫端自己反轉成舊到新）；第二個回傳值 = 這一段前面還有沒有更舊的
// 其他參數與過濾規則同 QueryMessage；beforeID 存不存在由呼叫端用 MessageInRoom 先確認
func (s *DBStore) QueryMessagesBefore(ctx context.Context, roomID, viewerID, beforeID int64, limit int) ([]model.Message, bool, error) {
	// 往前翻要拿「緊鄰」的那一段，所以 DESC 取最接近 beforeID 的 limit 則（ASC 會拿到房間最舊的）
	return s.queryMessages(ctx, limit, queryMessageBeforeSQL, roomID, viewerID, beforeID)
}

// 查 id 大於 afterID 的訊息中「緊鄰 afterID 後面」的 limit 則，舊到新（不用反轉）；第二個回傳值 = 這一段後面還有沒有更新的
// 其他參數與過濾規則同 QueryMessage；afterID 存不存在由呼叫端用 MessageInRoom 先確認
func (s *DBStore) QueryMessagesAfter(ctx context.Context, roomID, viewerID, afterID int64, limit int) ([]model.Message, bool, error) {
	// 往後翻直接 ASC 取最接近 afterID 的 limit 則，結果本來就是舊到新，不用反轉
	return s.queryMessages(ctx, limit, queryMessageAfterSQL, roomID, viewerID, afterID)
}

// messageID 這則訊息是否存在且屬於 roomID（不看 shadow ban：只用來驗證游標）
func (s *DBStore) MessageInRoom(ctx context.Context, roomID, messageID int64) (bool, error) {
	var ok bool
	err := s.dbPool.QueryRow(ctx,
		`SELECT EXISTS (SELECT 1 FROM messages WHERE id = $1 AND room_id = $2)`,
		messageID, roomID).Scan(&ok)
	return ok, err
}

// 三個歷史查詢共用的執行與掃描：sql 是上面的固定常數，args 是它除了 LIMIT 以外的參數；回傳順序就是 SQL 的 ORDER BY
// 多撈 1 筆（同 GetRoomLists）確定還有沒有下一段，回傳前丟掉
// 三個 SQL 都從靠近游標（沒游標 = 最新）的那端開始排，所以多的那筆一定在最後面（反轉前）
func (s *DBStore) queryMessages(ctx context.Context, limit int, sql string, args ...any) ([]model.Message, bool, error) {
	rows, err := s.dbPool.Query(ctx, sql, append(args, limit+1)...)
	if err != nil {
		return nil, false, err
	}
	defer rows.Close()

	msgs := []model.Message{}
	for rows.Next() {
		var msg model.Message
		if err := rows.Scan(&msg.ID, &msg.UserID, &msg.Username, &msg.Content, &msg.CreatedAt); err != nil {
			return nil, false, err
		}
		msgs = append(msgs, msg)
	}

	// rows.Next() 讀完跟讀到一半出錯（例如連線斷掉）都回 false，迴圈分不出來
	// pgx 把中途的錯誤存在 rows 裡，只能在迴圈結束後用 rows.Err() 問；放在迴圈前一定是 nil
	if err := rows.Err(); err != nil {
		return nil, false, err
	}

	if len(msgs) > limit {
		return msgs[:limit], true, nil
	}
	return msgs, false, nil
}
