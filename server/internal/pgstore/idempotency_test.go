package pgstore

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
)

const (
	testKeyA = "11111111-2222-3333-4444-555555555555"
	testKeyB = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
)

func countMessagesWithContent(t *testing.T, s *DBStore, content string) int {
	t.Helper()
	var n int
	if err := s.dbPool.QueryRow(t.Context(), "SELECT count(*) FROM messages WHERE content = $1", content).Scan(&n); err != nil {
		t.Fatalf("count messages: %v", err)
	}
	return n
}

func countKeys(t *testing.T, s *DBStore) int {
	t.Helper()
	var n int
	if err := s.dbPool.QueryRow(t.Context(), "SELECT count(*) FROM idempotency_keys").Scan(&n); err != nil {
		t.Fatalf("count keys: %v", err)
	}
	return n
}

// ---- CreateMessageWithKey ----

func TestCreateMessageWithKey(t *testing.T) {
	t.Run("banned author is reported as banned", func(t *testing.T) {
		s := newTestDBStore(t)
		owner := createTestUser(t, s, "owner")
		troll := createTestUser(t, s, "troll")
		room, _ := createRoleTestRoom(t, s, owner, "r")
		mustChange(t, s, room, owner, troll, model.RoomRoleBanned)

		msg, banned, replayed, err := s.CreateMessageWithKey(t.Context(), room, troll, "hi", testKeyA)

		if err != nil || replayed {
			t.Fatalf("err = %v, replayed = %v, want nil/false", err, replayed)
		}
		if !banned {
			t.Error("banned = false, want true")
		}
		if msg.ID == 0 {
			t.Errorf("banned author's message must still be stored and returned, got %+v", msg)
		}
	})

	t.Run("same user same key twice returns the original and stores once", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")

		first, _, replayed1, err := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, userID, "hi", testKeyA)
		if err != nil || replayed1 {
			t.Fatalf("first call: err = %v, replayed = %v, want nil/false", err, replayed1)
		}
		second, _, replayed2, err := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, userID, "hi", testKeyA)

		if err != nil {
			t.Fatalf("second call error = %v, want nil", err)
		}
		if !replayed2 {
			t.Error("second call replayed = false, want true")
		}
		if second.ID != first.ID {
			t.Errorf("second ID = %d, want %d", second.ID, first.ID)
		}
		if n := countMessagesWithContent(t, s, "hi"); n != 1 {
			t.Errorf("messages with content = %d, want 1", n)
		}
		if n := countKeys(t, s); n != 1 {
			t.Errorf("key rows = %d, want 1", n)
		}
	})

	t.Run("different users same key both create", func(t *testing.T) {
		s := newTestDBStore(t)
		u1 := createTestUser(t, s, "jay")
		u2 := createTestUser(t, s, "amy")

		m1, _, r1, err1 := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, u1, "hi", testKeyA)
		m2, _, r2, err2 := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, u2, "hi", testKeyA)

		if err1 != nil || err2 != nil {
			t.Fatalf("errors = %v / %v, want nil", err1, err2)
		}
		if r1 || r2 {
			t.Errorf("replayed = %v / %v, want false/false", r1, r2)
		}
		if m1.ID == m2.ID {
			t.Errorf("both got ID %d, want different messages", m1.ID)
		}
		if n := countMessagesWithContent(t, s, "hi"); n != 2 {
			t.Errorf("messages = %d, want 2", n)
		}
	})

	t.Run("same key different content returns the original content", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		first, _, _, err := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, userID, "original", testKeyA)
		if err != nil {
			t.Fatalf("setup: %v", err)
		}

		second, _, replayed, err := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, userID, "changed", testKeyA)

		if err != nil || !replayed {
			t.Fatalf("err = %v, replayed = %v, want nil/true", err, replayed)
		}
		if second.ID != first.ID || second.Content != "original" {
			t.Errorf("got %d %q, want %d %q", second.ID, second.Content, first.ID, "original")
		}
		if n := countMessagesWithContent(t, s, "changed"); n != 0 {
			t.Errorf("changed messages = %d, want 0", n)
		}
	})

	// 決定性的併發：T1 先寫了 message + key 但還沒 commit，同 key 的第二個請求 INSERT key 時要等 T1
	t.Run("concurrent: waits for in-flight tx, then replays after it commits", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		t1 := beginWithKey(t, s, userID, "racing", testKeyA)

		type result struct {
			msg      model.Message
			replayed bool
			err      error
		}
		ch := make(chan result, 1)
		go func() {
			m, _, r, err := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, userID, "racing", testKeyA)
			ch <- result{m, r, err}
		}()

		select {
		case r := <-ch:
			t.Fatalf("returned before T1 finished: %+v, want it to wait", r)
		case <-time.After(200 * time.Millisecond):
		}
		if err := t1.tx.Commit(t.Context()); err != nil {
			t.Fatalf("commit T1: %v", err)
		}

		select {
		case r := <-ch:
			if r.err != nil || !r.replayed || r.msg.ID != t1.msgID {
				t.Errorf("got %+v, want replayed with T1's message %d", r, t1.msgID)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("did not return after T1 committed")
		}
		if n := countMessagesWithContent(t, s, "racing"); n != 1 {
			t.Errorf("messages = %d, want 1", n)
		}
	})

	t.Run("concurrent: in-flight tx rolls back, waiter creates its own", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		t1 := beginWithKey(t, s, userID, "racing", testKeyA)

		type result struct {
			msg      model.Message
			replayed bool
			err      error
		}
		ch := make(chan result, 1)
		go func() {
			m, _, r, err := s.CreateMessageWithKey(t.Context(), model.LegacyRoomPublicID, userID, "racing", testKeyA)
			ch <- result{m, r, err}
		}()

		select {
		case r := <-ch:
			t.Fatalf("returned before T1 finished: %+v, want it to wait", r)
		case <-time.After(200 * time.Millisecond):
		}
		if err := t1.tx.Rollback(t.Context()); err != nil {
			t.Fatalf("rollback T1: %v", err)
		}

		select {
		case r := <-ch:
			if r.err != nil || r.replayed || r.msg.ID == 0 || r.msg.ID == t1.msgID {
				t.Errorf("got %+v, want own new message (not T1's %d), replayed=false", r, t1.msgID)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("did not return after T1 rolled back")
		}
		if n := countMessagesWithContent(t, s, "racing"); n != 1 {
			t.Errorf("messages = %d, want 1", n)
		}
		if n := countKeys(t, s); n != 1 {
			t.Errorf("key rows = %d, want 1", n)
		}
	})

	t.Run("nonexistent room returns ErrRoomNotFound and leaves no key", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")

		_, _, _, err := s.CreateMessageWithKey(t.Context(), "nope0000000", userID, "hi", testKeyA)

		if !errors.Is(err, model.ErrRoomNotFound) {
			t.Fatalf("error = %v, want model.ErrRoomNotFound", err)
		}
		if n := countKeys(t, s); n != 0 {
			t.Errorf("key rows = %d, want 0", n)
		}
	})
}

func TestFindMessageByKey(t *testing.T) {
	t.Run("found returns the message fields", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "Jay")
		msgID := insertKeyedMessage(t, s, userID, "hi", testKeyA)

		got, found, err := s.FindMessageByKey(t.Context(), userID, testKeyA)

		if err != nil || !found {
			t.Fatalf("err = %v, found = %v, want nil/true", err, found)
		}
		if got.ID != msgID || got.Content != "hi" || got.Username == nil || *got.Username != "Jay" ||
			got.UserID == nil || *got.UserID != userID || got.CreatedAt.IsZero() {
			t.Errorf("got %+v, want id %d content hi username Jay user %d with created_at", got, msgID, userID)
		}
	})

	t.Run("not found returns found=false and nil error", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")

		_, found, err := s.FindMessageByKey(t.Context(), userID, testKeyB)

		if err != nil || found {
			t.Errorf("err = %v, found = %v, want nil/false", err, found)
		}
	})

	t.Run("another user's key is not visible", func(t *testing.T) {
		s := newTestDBStore(t)
		owner := createTestUser(t, s, "jay")
		other := createTestUser(t, s, "amy")
		insertKeyedMessage(t, s, owner, "hi", testKeyA)

		_, found, err := s.FindMessageByKey(t.Context(), other, testKeyA)

		if err != nil || found {
			t.Errorf("err = %v, found = %v, want nil/false", err, found)
		}
	})
}

func TestDeleteExpiredIdempotencyKeys(t *testing.T) {
	s := newTestDBStore(t)
	userID := createTestUser(t, s, "jay")
	insertKeyedMessage(t, s, userID, "old", testKeyA)
	insertKeyedMessage(t, s, userID, "fresh", testKeyB)
	if _, err := s.dbPool.Exec(t.Context(),
		"UPDATE idempotency_keys SET created_at = now() - interval '25 hours' WHERE key = $1::uuid", testKeyA); err != nil {
		t.Fatalf("age key: %v", err)
	}

	n, err := s.DeleteExpiredIdempotencyKeys(t.Context(), 24*time.Hour)

	if err != nil || n != 1 {
		t.Fatalf("deleted = %d, err = %v, want 1/nil", n, err)
	}
	if _, found, _ := s.FindMessageByKey(t.Context(), userID, testKeyA); found {
		t.Error("old key still present")
	}
	if _, found, _ := s.FindMessageByKey(t.Context(), userID, testKeyB); !found {
		t.Error("fresh key was deleted")
	}
	// 訊息本身不受影響
	if n := countMessagesWithContent(t, s, "old"); n != 1 {
		t.Errorf("old message count = %d, want 1 (only the key expires)", n)
	}
}

// 測試資料：直接用 raw SQL 存訊息並寫 key（不經 CreateMessageWithKey，所以現在就能用）
func insertKeyedMessage(t *testing.T, s *DBStore, userID int64, content, key string) int64 {
	t.Helper()
	msg, _, err := s.CreateMessage(t.Context(), model.LegacyRoomPublicID, userID, content)
	if err != nil {
		t.Fatalf("setup CreateMessage: %v", err)
	}
	if _, err := s.dbPool.Exec(t.Context(),
		"INSERT INTO idempotency_keys(user_id, key, message_id) VALUES ($1, $2::uuid, $3)", userID, key, msg.ID); err != nil {
		t.Fatalf("setup insert key: %v", err)
	}
	return msg.ID
}

// 手動開一個 transaction（T1）：存訊息 + 寫 key，但先不 commit
type openKeyTx struct {
	tx interface {
		Commit(ctx context.Context) error
		Rollback(ctx context.Context) error
	}
	msgID int64
}

// 開 T1：存訊息 + 寫 key，不 commit；t.Cleanup 保險 rollback（已 commit / rollback 的再 rollback 是安全的）
func beginWithKey(t *testing.T, s *DBStore, userID int64, content, key string) openKeyTx {
	t.Helper()
	tx, err := s.dbPool.Begin(t.Context())
	if err != nil {
		t.Fatalf("begin T1: %v", err)
	}
	t.Cleanup(func() { _ = tx.Rollback(context.Background()) })
	msg, _, err := insertMessage(t.Context(), tx, model.LegacyRoomPublicID, userID, content)
	if err != nil {
		t.Fatalf("T1 insertMessage: %v", err)
	}
	if _, err := tx.Exec(t.Context(),
		"INSERT INTO idempotency_keys(user_id, key, message_id) VALUES ($1, $2::uuid, $3)", userID, key, msg.ID); err != nil {
		t.Fatalf("T1 insert key: %v", err)
	}
	return openKeyTx{tx: tx, msgID: msg.ID}
}
