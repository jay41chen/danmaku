package pgstore

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"testing"

	"github.com/jay41chen/danmaku/server/internal/model"
)

func TestQueryMessage(t *testing.T) {
	// 三個 case 形狀一樣：存哪些訊息、limit 多少、預期拿回哪些內容（新→舊）
	cases := []struct {
		name  string
		saved []string
		limit int
		want  []string
	}{
		{name: "empty table", limit: 50, want: []string{}},
		{name: "fewer than limit", saved: []string{"a", "b", "c"}, limit: 50, want: []string{"c", "b", "a"}},
		// 最新的 3 則，新→舊
		{name: "more than limit", saved: []string{"a", "b", "c", "d", "e"}, limit: 3, want: []string{"e", "d", "c"}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := newTestDBStore(t)
			// 用 raw SQL 存（不經 CreateMessage）：這個 test 只驗查詢，不該被 CreateMessage 的 SQL 影響
			// 照順序存：id 由 DB 遞增，所以先存的就是比較舊的
			for _, content := range tc.saved {
				if _, err := s.dbPool.Exec(t.Context(), "INSERT INTO messages(room_id, content) VALUES ($1, $2)", legacyRoomID, content); err != nil {
					t.Fatalf("setup insert %q error = %v", content, err)
				}
			}

			msgs, _, err := s.QueryMessage(t.Context(), legacyRoomID, 0, tc.limit)

			if err != nil {
				t.Fatalf("QueryMessage(%d) error = %v, want nil", tc.limit, err)
			}
			// nil slice 經 json.Encode 會變 null，client 預期的是 []
			// slices.Equal 不分 nil 跟空 slice，所以要另外檢查
			if msgs == nil {
				t.Errorf("QueryMessage(%d) = nil, want non-nil slice", tc.limit)
			}
			got := make([]string, 0, len(msgs))
			for _, m := range msgs {
				got = append(got, m.Content)
			}
			if !slices.Equal(got, tc.want) {
				t.Errorf("QueryMessage(%d) contents = %q, want %q", tc.limit, got, tc.want)
			}
		})
	}
}

func TestCreateMessage(t *testing.T) {
	t.Run("returns full message with username", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "Jay")

		msg, _, err := s.CreateMessage(t.Context(), model.LegacyRoomPublicID, userID, "哈哈")

		if err != nil {
			t.Fatalf("CreateMessage error = %v, want nil", err)
		}
		if msg.ID <= 0 {
			t.Errorf("ID = %d, want > 0", msg.ID)
		}
		if msg.UserID == nil || *msg.UserID != userID {
			t.Errorf("UserID = %v, want %d", msg.UserID, userID)
		}
		// 回傳 users 表存的大小寫，不是別處傳進來的
		if msg.Username == nil || *msg.Username != "Jay" {
			t.Errorf("Username = %v, want Jay", msg.Username)
		}
		if msg.Content != "哈哈" {
			t.Errorf("Content = %q, want %q", msg.Content, "哈哈")
		}
		if msg.CreatedAt.IsZero() {
			t.Error("CreatedAt is zero, want DB timestamp")
		}
	})

	// user 已刪除但 access token 還有效：FK 違反要變成 sentinel，而且不能留下任何列
	t.Run("nonexistent user returns model.ErrMessageUserNotFound and inserts nothing", func(t *testing.T) {
		s := newTestDBStore(t)

		_, _, err := s.CreateMessage(t.Context(), model.LegacyRoomPublicID, 999999, "hi")

		if !errors.Is(err, model.ErrMessageUserNotFound) {
			t.Fatalf("CreateMessage error = %v, want model.ErrMessageUserNotFound", err)
		}
		if n := countMessages(t, s); n != 0 {
			t.Errorf("messages count = %d, want 0", n)
		}
	})
}

func countMessages(t *testing.T, s *DBStore) int {
	t.Helper()
	var count int
	if err := s.dbPool.QueryRow(t.Context(), "SELECT count(*) FROM messages").Scan(&count); err != nil {
		t.Fatalf("count messages: %v", err)
	}
	return count
}

func TestCreateMessageRooms(t *testing.T) {
	t.Run("message lands in the given room", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		room, err := s.CreateRoom(t.Context(), userID, "r", model.MaxRoomsPerUser)
		if err != nil {
			t.Fatalf("setup CreateRoom: %v", err)
		}

		msg, _, err := s.CreateMessage(t.Context(), room.PublicID, userID, "hi")

		if err != nil {
			t.Fatalf("CreateMessage error = %v, want nil", err)
		}
		var roomID int64
		if err := s.dbPool.QueryRow(t.Context(), "SELECT room_id FROM messages WHERE id = $1", msg.ID).Scan(&roomID); err != nil {
			t.Fatalf("query room_id: %v", err)
		}
		if roomID != room.ID {
			t.Errorf("room_id = %d, want %d", roomID, room.ID)
		}
	})

	t.Run("nonexistent room returns model.ErrRoomNotFound and inserts nothing", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")

		_, _, err := s.CreateMessage(t.Context(), "nope0000000", userID, "hi")

		if !errors.Is(err, model.ErrRoomNotFound) {
			t.Fatalf("CreateMessage error = %v, want model.ErrRoomNotFound", err)
		}
		if n := countMessages(t, s); n != 0 {
			t.Errorf("messages count = %d, want 0", n)
		}
	})

	// room 跟 user 都不存在：插入 0 列、FK 不會被檢查 → 房間優先（handler 回 404 不是 401）
	t.Run("nonexistent room and user returns model.ErrRoomNotFound", func(t *testing.T) {
		s := newTestDBStore(t)

		_, _, err := s.CreateMessage(t.Context(), "nope0000000", 999999, "hi")

		if !errors.Is(err, model.ErrRoomNotFound) {
			t.Fatalf("CreateMessage error = %v, want model.ErrRoomNotFound", err)
		}
	})

	t.Run("soft-deleted room returns model.ErrRoomNotFound", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		room, err := s.CreateRoom(t.Context(), userID, "r", model.MaxRoomsPerUser)
		if err != nil {
			t.Fatalf("setup CreateRoom: %v", err)
		}
		if _, err := s.dbPool.Exec(t.Context(), "UPDATE rooms SET deleted_at = now() WHERE id = $1", room.ID); err != nil {
			t.Fatalf("soft delete room: %v", err)
		}

		_, _, err = s.CreateMessage(t.Context(), room.PublicID, userID, "hi")

		if !errors.Is(err, model.ErrRoomNotFound) {
			t.Fatalf("CreateMessage error = %v, want model.ErrRoomNotFound", err)
		}
		if n := countMessages(t, s); n != 0 {
			t.Errorf("messages count = %d, want 0", n)
		}
	})

	t.Run("nonexistent user in existing room still returns model.ErrMessageUserNotFound", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		room, err := s.CreateRoom(t.Context(), userID, "r", model.MaxRoomsPerUser)
		if err != nil {
			t.Fatalf("setup CreateRoom: %v", err)
		}

		_, _, err = s.CreateMessage(t.Context(), room.PublicID, 999999, "hi")

		if !errors.Is(err, model.ErrMessageUserNotFound) {
			t.Fatalf("CreateMessage error = %v, want model.ErrMessageUserNotFound", err)
		}
	})
}

func TestQueryMessageRooms(t *testing.T) {
	t.Run("only returns messages of the given room", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		roomA, err := s.CreateRoom(t.Context(), userID, "a", model.MaxRoomsPerUser)
		if err != nil {
			t.Fatalf("setup CreateRoom a: %v", err)
		}
		roomB, err := s.CreateRoom(t.Context(), userID, "b", model.MaxRoomsPerUser)
		if err != nil {
			t.Fatalf("setup CreateRoom b: %v", err)
		}
		for _, c := range []struct {
			room    string
			content string
		}{{roomA.PublicID, "a1"}, {roomB.PublicID, "b1"}, {roomA.PublicID, "a2"}} {
			if _, _, err := s.CreateMessage(t.Context(), c.room, userID, c.content); err != nil {
				t.Fatalf("setup CreateMessage %q: %v", c.content, err)
			}
		}

		msgs, _, err := s.QueryMessage(t.Context(), roomA.ID, 0, 50)

		if err != nil {
			t.Fatalf("QueryMessage error = %v", err)
		}
		got := []string{}
		for _, m := range msgs {
			got = append(got, m.Content)
		}
		if !slices.Equal(got, []string{"a2", "a1"}) {
			t.Errorf("contents = %q, want [a2 a1]", got)
		}
	})

	t.Run("room without messages returns empty non-nil slice", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		room, err := s.CreateRoom(t.Context(), userID, "empty", model.MaxRoomsPerUser)
		if err != nil {
			t.Fatalf("setup CreateRoom: %v", err)
		}

		msgs, _, err := s.QueryMessage(t.Context(), room.ID, 0, 50)

		if err != nil {
			t.Fatalf("QueryMessage error = %v", err)
		}
		if msgs == nil || len(msgs) != 0 {
			t.Errorf("msgs = %#v, want empty non-nil slice", msgs)
		}
	})
}

func TestQueryMessageUserColumns(t *testing.T) {
	// LEFT JOIN 的重點：沒有發送者的舊資料不能被丟掉，Username / UserID 要是 nil
	t.Run("rows without user come back with nil user fields", func(t *testing.T) {
		s := newTestDBStore(t)
		if _, err := s.dbPool.Exec(t.Context(), "INSERT INTO messages(room_id, content) VALUES ($1, 'old')", legacyRoomID); err != nil {
			t.Fatalf("setup insert: %v", err)
		}

		msgs, _, err := s.QueryMessage(t.Context(), legacyRoomID, 0, 50)

		if err != nil {
			t.Fatalf("QueryMessage error = %v", err)
		}
		if len(msgs) != 1 {
			t.Fatalf("len(msgs) = %d, want 1", len(msgs))
		}
		if msgs[0].UserID != nil || msgs[0].Username != nil {
			t.Errorf("UserID = %v, Username = %v, want both nil", msgs[0].UserID, msgs[0].Username)
		}
	})

	// 刪 user 後訊息要留著（ON DELETE SET NULL），並且仍查得到
	t.Run("deleting user keeps message with NULL user_id", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "jay")
		if _, err := s.dbPool.Exec(t.Context(),
			"INSERT INTO messages(room_id, content, user_id) VALUES ($1, 'bye', $2)", legacyRoomID, userID); err != nil {
			t.Fatalf("setup insert: %v", err)
		}
		if _, err := s.dbPool.Exec(t.Context(), "DELETE FROM users WHERE id = $1", userID); err != nil {
			t.Fatalf("delete user: %v", err)
		}

		msgs, _, err := s.QueryMessage(t.Context(), legacyRoomID, 0, 50)

		if err != nil {
			t.Fatalf("QueryMessage error = %v", err)
		}
		if len(msgs) != 1 || msgs[0].Content != "bye" {
			t.Fatalf("msgs = %+v, want the one 'bye' message kept", msgs)
		}
		if msgs[0].UserID != nil || msgs[0].Username != nil {
			t.Errorf("UserID = %v, Username = %v, want both nil", msgs[0].UserID, msgs[0].Username)
		}
	})

	t.Run("rows with user carry username", func(t *testing.T) {
		s := newTestDBStore(t)
		userID := createTestUser(t, s, "Jay")
		if _, err := s.dbPool.Exec(t.Context(),
			"INSERT INTO messages(room_id, content, user_id) VALUES ($1, 'hi', $2)", legacyRoomID, userID); err != nil {
			t.Fatalf("setup insert: %v", err)
		}

		msgs, _, err := s.QueryMessage(t.Context(), legacyRoomID, 0, 50)

		if err != nil {
			t.Fatalf("QueryMessage error = %v", err)
		}
		if len(msgs) != 1 || msgs[0].Username == nil || *msgs[0].Username != "Jay" ||
			msgs[0].UserID == nil || *msgs[0].UserID != userID {
			t.Errorf("msgs = %+v, want user %d / Jay", msgs, userID)
		}
	})
}

// 在新房間依序存 n 則訊息（內容 "m1".."mn"），回傳房間 id 和每則的 id（ids[0] 是第 1 則）
func seedMessages(t *testing.T, s *DBStore, owner int64, n int) (int64, []int64) {
	t.Helper()
	return seedRoomMessages(t, s, owner, "paging", n)
}

// 同 seedMessages，可指定房名（一個 test 要多間房時用）
func seedRoomMessages(t *testing.T, s *DBStore, owner int64, roomName string, n int) (int64, []int64) {
	t.Helper()
	_, roomID := createRoleTestRoom(t, s, owner, roomName)
	for i := 1; i <= n; i++ {
		insertRawMessage(t, s, roomID, &owner, fmt.Sprintf("m%d", i))
	}
	msgs, _, err := s.QueryMessage(t.Context(), roomID, 0, n)
	if err != nil {
		t.Fatalf("setup QueryMessage: %v", err)
	}
	ids := make([]int64, n)
	for i, m := range msgs { // 新 → 舊
		ids[n-1-i] = m.ID
	}
	return roomID, ids
}

func rangeContents(from, to int) []string { // m<from> .. m<to>
	out := []string{}
	for i := from; i <= to; i++ {
		out = append(out, fmt.Sprintf("m%d", i))
	}
	return out
}

func TestQueryMessagesAfterBefore(t *testing.T) {
	s := newTestDBStore(t)
	owner := createTestUser(t, s, "owner")
	roomID, ids := seedMessages(t, s, owner, 150)

	t.Run("after returns the 100 immediately after, ascending", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesAfter(t.Context(), roomID, 0, ids[9], 100)
		if err != nil {
			t.Fatalf("error = %v", err)
		}
		if got := contents(msgs); !slices.Equal(got, rangeContents(11, 110)) {
			t.Errorf("got %d msgs first %q last %q, want m11..m110", len(got), got[0], got[len(got)-1])
		}
	})
	t.Run("after near the end returns the remainder", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesAfter(t.Context(), roomID, 0, ids[139], 100)
		if err != nil {
			t.Fatalf("error = %v", err)
		}
		if got := contents(msgs); !slices.Equal(got, rangeContents(141, 150)) {
			t.Errorf("got %q, want m141..m150", got)
		}
	})
	t.Run("before returns the 100 immediately before, descending", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesBefore(t.Context(), roomID, 0, ids[139], 100)
		if err != nil {
			t.Fatalf("error = %v", err)
		}
		want := rangeContents(40, 139)
		slices.Reverse(want)
		if got := contents(msgs); !slices.Equal(got, want) {
			t.Errorf("got %d msgs first %q last %q, want m139..m40", len(got), got[0], got[len(got)-1])
		}
	})
	t.Run("before near the start returns the remainder", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesBefore(t.Context(), roomID, 0, ids[4], 100)
		if err != nil {
			t.Fatalf("error = %v", err)
		}
		if got := contents(msgs); !slices.Equal(got, []string{"m4", "m3", "m2", "m1"}) {
			t.Errorf("got %q, want m4..m1", got)
		}
	})
	t.Run("after newest is empty non-nil", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesAfter(t.Context(), roomID, 0, ids[149], 100)
		if err != nil || msgs == nil || len(msgs) != 0 {
			t.Errorf("msgs = %#v err = %v, want empty non-nil", msgs, err)
		}
	})
	t.Run("before first is empty non-nil", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesBefore(t.Context(), roomID, 0, ids[0], 100)
		if err != nil || msgs == nil || len(msgs) != 0 {
			t.Errorf("msgs = %#v err = %v, want empty non-nil", msgs, err)
		}
	})
}

func TestQueryMessagesAfterBeforeShadowBan(t *testing.T) {
	s := newTestDBStore(t)
	owner := createTestUser(t, s, "owner")
	troll := createTestUser(t, s, "troll")
	fan := createTestUser(t, s, "fan")
	room, roomID := createRoleTestRoom(t, s, owner, "r")
	// 舊 → 新：f1 t1 f2 t2 f3 t3 f4
	insertRawMessage(t, s, roomID, &fan, "f1")
	insertRawMessage(t, s, roomID, &troll, "t1")
	insertRawMessage(t, s, roomID, &fan, "f2")
	insertRawMessage(t, s, roomID, &troll, "t2")
	insertRawMessage(t, s, roomID, &fan, "f3")
	insertRawMessage(t, s, roomID, &troll, "t3")
	insertRawMessage(t, s, roomID, &fan, "f4")
	mustChange(t, s, room, owner, troll, model.RoomRoleBanned)
	all, _, err := s.QueryMessage(t.Context(), roomID, troll, 50) // troll 看得到全部（新 → 舊）
	if err != nil {
		t.Fatal(err)
	}
	id := map[string]int64{}
	for _, m := range all {
		id[m.Content] = m.ID
	}

	t.Run("after hides banned and fills the limit", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesAfter(t.Context(), roomID, 0, id["f1"], 2)
		if err != nil {
			t.Fatal(err)
		}
		if got := contents(msgs); !slices.Equal(got, []string{"f2", "f3"}) {
			t.Errorf("got %q, want [f2 f3]", got)
		}
	})
	t.Run("before hides banned and fills the limit", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesBefore(t.Context(), roomID, 0, id["f4"], 2)
		if err != nil {
			t.Fatal(err)
		}
		if got := contents(msgs); !slices.Equal(got, []string{"f3", "f2"}) {
			t.Errorf("got %q, want [f3 f2]", got)
		}
	})
	t.Run("banned viewer sees own messages in both directions", func(t *testing.T) {
		msgs, _, err := s.QueryMessagesAfter(t.Context(), roomID, troll, id["f1"], 100)
		if err != nil {
			t.Fatal(err)
		}
		if got := contents(msgs); !slices.Equal(got, []string{"t1", "f2", "t2", "f3", "t3", "f4"}) {
			t.Errorf("after = %q", got)
		}
		msgs, _, err = s.QueryMessagesBefore(t.Context(), roomID, troll, id["f4"], 100)
		if err != nil {
			t.Fatal(err)
		}
		if got := contents(msgs); !slices.Equal(got, []string{"t3", "f3", "t2", "f2", "t1", "f1"}) {
			t.Errorf("before = %q", got)
		}
	})
}

func TestMessageInRoom(t *testing.T) {
	s := newTestDBStore(t)
	owner := createTestUser(t, s, "owner")
	roomA, idsA := seedMessages(t, s, owner, 1)
	_, roomB := createRoleTestRoom(t, s, owner, "other")

	cases := []struct {
		name      string
		room, msg int64
		want      bool
	}{
		{"message in the room", roomA, idsA[0], true},
		{"message of another room", roomB, idsA[0], false},
		{"missing message id", roomA, idsA[0] + 1_000_000, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, err := s.MessageInRoom(t.Context(), tc.room, tc.msg)
			if err != nil || got != tc.want {
				t.Errorf("MessageInRoom = %v, %v, want %v, nil", got, err, tc.want)
			}
		})
	}
}

// request ctx 取消時，查詢回的錯誤要能 errors.Is(context.Canceled)：handler 靠它判斷是 client 斷線（499）
func TestQueryMessageCanceledContext(t *testing.T) {
	s := newTestDBStore(t)
	ctx, cancel := context.WithCancel(t.Context())
	cancel()

	_, _, err := s.QueryMessage(ctx, legacyRoomID, 0, 50)

	if !errors.Is(err, context.Canceled) {
		t.Errorf("QueryMessage with canceled ctx error = %T %v, want errors.Is context.Canceled", err, err)
	}
}

// hasMore = 查詢方向上還有沒有看得到的訊息；limit 用 100 測剛好 100 / 101
func TestQueryMessagesHasMore(t *testing.T) {
	s := newTestDBStore(t)
	owner := createTestUser(t, s, "owner")
	roomID, ids := seedMessages(t, s, owner, 102)
	exactRoom, _ := seedRoomMessages(t, s, createTestUser(t, s, "exactowner"), "exact", 100)
	overRoom, _ := seedRoomMessages(t, s, createTestUser(t, s, "overowner"), "over", 101)
	_, emptyRoom := createRoleTestRoom(t, s, owner, "empty")

	newest := func(room int64) func() ([]model.Message, bool, error) {
		return func() ([]model.Message, bool, error) { return s.QueryMessage(t.Context(), room, 0, 100) }
	}
	before := func(id int64) func() ([]model.Message, bool, error) {
		return func() ([]model.Message, bool, error) { return s.QueryMessagesBefore(t.Context(), roomID, 0, id, 100) }
	}
	after := func(id int64) func() ([]model.Message, bool, error) {
		return func() ([]model.Message, bool, error) { return s.QueryMessagesAfter(t.Context(), roomID, 0, id, 100) }
	}
	desc := func(from, to int) []string {
		out := rangeContents(from, to)
		slices.Reverse(out)
		return out
	}

	cases := []struct {
		name    string
		query   func() ([]model.Message, bool, error)
		want    []string // SQL 順序
		hasMore bool
	}{
		{"newest exactly 100", newest(exactRoom), desc(1, 100), false},
		{"newest 101 drops the oldest", newest(overRoom), desc(2, 101), true},
		{"newest empty room", newest(emptyRoom), []string{}, false},
		{"before exactly 100", before(ids[100]), desc(1, 100), false},
		{"before 101 drops the oldest", before(ids[101]), desc(2, 101), true},
		{"before last page", before(ids[2]), desc(1, 2), false},
		{"after exactly 100", after(ids[1]), rangeContents(3, 102), false},
		{"after 101 drops the newest", after(ids[0]), rangeContents(2, 101), true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			msgs, hasMore, err := tc.query()
			if err != nil {
				t.Fatalf("error = %v", err)
			}
			if got := contents(msgs); msgs == nil || !slices.Equal(got, tc.want) {
				t.Errorf("got %d msgs %q, want %q", len(got), got, tc.want)
			}
			if hasMore != tc.hasMore {
				t.Errorf("hasMore = %v, want %v", hasMore, tc.hasMore)
			}
		})
	}
}

// 頁面外只剩被 ban 的訊息：訪客沒有下一段，作者本人有
func TestQueryMessagesHasMoreShadowBan(t *testing.T) {
	s := newTestDBStore(t)
	owner := createTestUser(t, s, "owner")
	troll := createTestUser(t, s, "troll")
	room, roomID := createRoleTestRoom(t, s, owner, "r")
	// 舊 → 新：t1 f1 f2 t2
	insertRawMessage(t, s, roomID, &troll, "t1")
	insertRawMessage(t, s, roomID, &owner, "f1")
	insertRawMessage(t, s, roomID, &owner, "f2")
	insertRawMessage(t, s, roomID, &troll, "t2")
	mustChange(t, s, room, owner, troll, model.RoomRoleBanned)
	all, _, err := s.QueryMessage(t.Context(), roomID, troll, 50)
	if err != nil {
		t.Fatal(err)
	}
	id := map[string]int64{}
	for _, m := range all {
		id[m.Content] = m.ID
	}

	for _, viewer := range []struct {
		name string
		id   int64
		// 作者看得到自己的訊息，所以三個查詢都還有下一段
		hasMore                     bool
		newest, before, afterResult []string
	}{
		{"guest", 0, false, []string{"f2", "f1"}, []string{"f2", "f1"}, []string{"f1", "f2"}},
		{"author", troll, true, []string{"t2", "f2"}, []string{"f2", "f1"}, []string{"f1", "f2"}},
	} {
		t.Run(viewer.name, func(t *testing.T) {
			check := func(name string, want []string, msgs []model.Message, hasMore bool, err error) {
				t.Helper()
				if err != nil {
					t.Fatalf("%s error = %v", name, err)
				}
				if got := contents(msgs); !slices.Equal(got, want) || hasMore != viewer.hasMore {
					t.Errorf("%s = %q hasMore %v, want %q %v", name, got, hasMore, want, viewer.hasMore)
				}
			}
			msgs, hasMore, err := s.QueryMessage(t.Context(), roomID, viewer.id, 2)
			check("newest", viewer.newest, msgs, hasMore, err)
			msgs, hasMore, err = s.QueryMessagesBefore(t.Context(), roomID, viewer.id, id["t2"], 2)
			check("before", viewer.before, msgs, hasMore, err)
			msgs, hasMore, err = s.QueryMessagesAfter(t.Context(), roomID, viewer.id, id["t1"], 2)
			check("after", viewer.afterResult, msgs, hasMore, err)
		})
	}
}
