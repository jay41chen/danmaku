package pgstore

import (
	"context"
	"errors"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"

	"github.com/jackc/pgx/v5"
)

// 用 (userID, key) 找之前存過的訊息，欄位跟 CreateMessage 回傳的一樣（id、user_id、username、content、created_at）
// key 是 UUID 字串（SQL 裡用 $2::uuid 轉型，格式不對會回 DB error，handler 要先擋）
// 第二個回傳值 = 有沒有找到；沒找到回 (零值, false, nil)，不是 error
// 只認同一個 user 的 key：別人的 key 看不到
func (s *DBStore) FindMessageByKey(ctx context.Context, userID int64, key string) (model.Message, bool, error) {
	var msg model.Message
	err := s.dbPool.QueryRow(ctx,
		`
			SELECT m.id, m.user_id, u.username, m.content, m.created_at
			FROM idempotency_keys k
			JOIN messages m ON m.id = k.message_id
			LEFT JOIN users u ON u.id = m.user_id
			WHERE k.user_id = $1 AND k.key = $2::uuid
		`, userID, key,
	).Scan(&msg.ID, &msg.UserID, &msg.Username, &msg.Content, &msg.CreatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return model.Message{}, false, nil
	}
	if err != nil {
		return model.Message{}, false, err
	}
	return msg, true, nil
}

// 帶 Idempotency-Key 存訊息：訊息和 key 在同一個 transaction 寫入，要嘛都有、要嘛都沒有
// 參數同 CreateMessage，多一個 key（UUID 字串）
// 回傳：msg / banned 同 CreateMessage；replayed = true 表示這個 (userID, key) 之前已經存過，msg 是「原本那則」（不是這次的 content），
// 這次沒有新增任何列；use case 看到 replayed 就不廣播
// error：房間不存在 → model.ErrRoomNotFound、user 不存在 → model.ErrMessageUserNotFound（同 CreateMessage），而且不會留下 key
func (s *DBStore) CreateMessageWithKey(ctx context.Context, roomPublicID string, userID int64, content, key string) (msg model.Message, banned bool, replayed bool, err error) {
	tx, err := s.dbPool.Begin(ctx)
	if err != nil {
		return model.Message{}, false, false, err
	}
	// commit 之後再 Rollback 是安全的（回 ErrTxClosed，這裡不在乎）
	defer tx.Rollback(ctx)

	msg, banned, err = insertMessage(ctx, tx, roomPublicID, userID, content)
	if err != nil {
		return model.Message{}, false, false, err
	}
	// 訊息先寫、key 後寫：key 要存 message_id，訊息寫進去才有 id
	// ON CONFLICT DO NOTHING：同一個 (user_id, key) 已經存在時不報錯，改成寫入 0 列；
	// 另一個 transaction 寫了同一個 key 但還沒 commit 時，這句會等它結束才決定（並行的重送靠這裡擋住）
	result, insertErr := tx.Exec(ctx,
		`
			INSERT INTO idempotency_keys(user_id, key, message_id, created_at)
			SELECT $1, $2::uuid, $3, now()
			ON CONFLICT DO NOTHING
		`, userID, key, msg.ID)
	if insertErr != nil {
		return model.Message{}, false, false, insertErr
	}
	if affected := result.RowsAffected(); affected == 0 {
		// 寫入 0 列 = 這個 key 已經有人存過（第一次的請求，或同時到的另一個重送）
		// 作廢這次 insertMessage 寫的那則：還沒 commit，別人從來沒看到它（id 會跳號，無害）
		// 先 rollback 再查：早點把這條連線還回連線池，不讓一個 request 同時佔兩條連線（之後 defer 的 Rollback 不做事）
		tx.Rollback(ctx)
		// 找回第一次存的那則：衝突代表它已經 commit，查得到
		original, found, findErr := s.FindMessageByKey(ctx, userID, key)
		if findErr != nil {
			return model.Message{}, false, false, findErr
		}
		// 理論上不會發生；只有清理 worker 剛好在這中間刪掉這個 key（要超過 24 小時）才會
		if !found {
			return model.Message{}, false, false, errors.New("idempotency key conflict but original message not found")
		}

		// ★ replayed = true：回的是「原本那則」（id、content 都是第一次的），這次什麼都沒新增
		// banned 回 false：use case 看到 replayed 就不廣播，用不到
		return original, false, true, nil
	}

	// ★ replayed = false：key 寫進去了 = 這是第一次，commit 讓訊息和 key 一起生效
	// banned 照 insertMessage 查到的回傳：作者被 shadow ban 時 use case 不廣播
	if err := tx.Commit(ctx); err != nil {
		return model.Message{}, false, false, err
	}
	return msg, banned, false, nil
}

// 刪掉 created_at 比 olderThan 以前還舊的 idempotency key（背景 worker 定期呼叫）
// 時間用 DB 的 now()（同 createRefreshToken 的說明），不用 Go 的時間
// 回傳刪了幾列
func (s *DBStore) DeleteExpiredIdempotencyKeys(ctx context.Context, olderThan time.Duration) (int64, error) {
	tag, err := s.dbPool.Exec(ctx,
		`DELETE FROM idempotency_keys WHERE created_at < now() - $1::interval`, olderThan,
	)
	if err != nil {
		return 0, err
	}
	return tag.RowsAffected(), nil
}
