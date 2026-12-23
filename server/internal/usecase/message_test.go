package usecase

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
)

// 訊息 use case 的假 store
type fakeMessageStore struct {
	created      model.Message
	banned       bool
	createErr    error
	createCalls  int
	gotRoom      string
	gotUserID    int64
	gotContent   string
	room         model.Room
	getRoomErr   error
	msgs         []model.Message
	queryErr     error
	queryCalls   int
	gotQueryRoom int64
	gotLimit     int
	gotViewerID  int64

	// 游標
	inRoom        bool // MessageInRoom 回傳值
	inRoomErr     error
	inRoomCalls   int
	gotInRoomMsg  int64
	gotInRoomRoom int64
	queryKind     string // 最後呼叫的查詢："newest" / "before" / "after"
	gotCursorID   int64
	hasMore       bool // 三個查詢回傳的 hasMore

	// 帶 key 的路徑
	findMsg       model.Message
	findFound     bool
	findErr       error
	findCalls     int
	gotFindUserID int64
	gotFindKey    string
	keyedReplayed bool // CreateMessageWithKey 回傳的 replayed
	keyedCalls    int
	gotKeyedKey   string
	gotKeyedRoom  string
}

func (f *fakeMessageStore) CreateMessageWithKey(ctx context.Context, roomPublicID string, userID int64, content, key string) (model.Message, bool, bool, error) {
	f.keyedCalls++
	f.gotKeyedRoom, f.gotKeyedKey = roomPublicID, key
	return f.created, f.banned, f.keyedReplayed, f.createErr
}

func (f *fakeMessageStore) FindMessageByKey(ctx context.Context, userID int64, key string) (model.Message, bool, error) {
	f.findCalls++
	f.gotFindUserID, f.gotFindKey = userID, key
	return f.findMsg, f.findFound, f.findErr
}

func (f *fakeMessageStore) CreateMessage(ctx context.Context, roomPublicID string, userID int64, content string) (model.Message, bool, error) {
	f.createCalls++
	f.gotRoom, f.gotUserID, f.gotContent = roomPublicID, userID, content
	return f.created, f.banned, f.createErr
}

func (f *fakeMessageStore) QueryMessage(ctx context.Context, roomID, viewerID int64, limit int) ([]model.Message, bool, error) {
	f.queryCalls++
	f.gotQueryRoom, f.gotLimit, f.gotViewerID = roomID, limit, viewerID
	f.queryKind = "newest"
	return f.msgs, f.hasMore, f.queryErr
}

func (f *fakeMessageStore) QueryMessagesBefore(ctx context.Context, roomID, viewerID, beforeID int64, limit int) ([]model.Message, bool, error) {
	f.queryCalls++
	f.gotQueryRoom, f.gotLimit, f.gotViewerID = roomID, limit, viewerID
	f.queryKind, f.gotCursorID = "before", beforeID
	return f.msgs, f.hasMore, f.queryErr
}

func (f *fakeMessageStore) QueryMessagesAfter(ctx context.Context, roomID, viewerID, afterID int64, limit int) ([]model.Message, bool, error) {
	f.queryCalls++
	f.gotQueryRoom, f.gotLimit, f.gotViewerID = roomID, limit, viewerID
	f.queryKind, f.gotCursorID = "after", afterID
	return f.msgs, f.hasMore, f.queryErr
}

func (f *fakeMessageStore) MessageInRoom(ctx context.Context, roomID, messageID int64) (bool, error) {
	f.inRoomCalls++
	f.gotInRoomRoom, f.gotInRoomMsg = roomID, messageID
	return f.inRoom, f.inRoomErr
}

func (f *fakeMessageStore) GetRoomByPublicID(ctx context.Context, publicID string) (model.Room, error) {
	return f.room, f.getRoomErr
}

type fakeMessageNotifier struct {
	calls   int
	gotRoom string
	gotMsg  model.Message
}

func (f *fakeMessageNotifier) NotifyMessage(ctx context.Context, roomPublicID string, msg model.Message) {
	f.calls++
	f.gotRoom, f.gotMsg = roomPublicID, msg
}

// 假 limiter：blocks 的 key → 等待時間；err 不是 nil 就回錯
type fakeMessageLimiter struct {
	blocks map[string]time.Duration
	err    error
	keys   []string
}

func (f *fakeMessageLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	f.keys = append(f.keys, key)
	if f.err != nil {
		return false, 0, f.err
	}
	if d, ok := f.blocks[key]; ok {
		return false, d, nil
	}
	return true, 0, nil
}

const (
	burstKey   = "rl:message:burst:7"
	sustainKey = "rl:message:sustain:7"
)

func TestPostInvalidContentTouchesNothing(t *testing.T) {
	store, lim, n := &fakeMessageStore{}, &fakeMessageLimiter{}, &fakeMessageNotifier{}
	uc := NewMessageUseCase(store, n, lim)

	_, err := uc.Post(context.Background(), "room", 7, "", "")

	var coded *model.CodedError
	if !errors.As(err, &coded) {
		t.Fatalf("err = %v, want *model.CodedError", err)
	}
	if len(lim.keys) != 0 || store.createCalls != 0 || n.calls != 0 {
		t.Errorf("limiter %v / store %d / notify %d called, want none", lim.keys, store.createCalls, n.calls)
	}
}

func TestPostRateLimited(t *testing.T) {
	cases := []struct {
		name   string
		blocks map[string]time.Duration
		want   time.Duration
	}{
		{"burst only", map[string]time.Duration{burstKey: time.Second}, time.Second},
		{"sustain only", map[string]time.Duration{sustainKey: 8 * time.Second}, 8 * time.Second},
		{"both uses max (burst longer)", map[string]time.Duration{burstKey: 9 * time.Second, sustainKey: 2 * time.Second}, 9 * time.Second},
		{"both uses max (sustain longer)", map[string]time.Duration{burstKey: time.Second, sustainKey: 8 * time.Second}, 8 * time.Second},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			store, lim, n := &fakeMessageStore{}, &fakeMessageLimiter{blocks: tc.blocks}, &fakeMessageNotifier{}
			uc := NewMessageUseCase(store, n, lim)

			_, err := uc.Post(context.Background(), "room", 7, "hi", "")

			var limited *model.RateLimitedError
			if !errors.As(err, &limited) {
				t.Fatalf("err = %v, want *model.RateLimitedError", err)
			}
			if limited.RetryAfter != tc.want {
				t.Errorf("RetryAfter = %v, want %v", limited.RetryAfter, tc.want)
			}
			if !slices.Equal(lim.keys, []string{burstKey, sustainKey}) {
				t.Errorf("asked keys = %v, want both rules", lim.keys)
			}
			if store.createCalls != 0 || n.calls != 0 {
				t.Errorf("store %d / notify %d called, want none", store.createCalls, n.calls)
			}
		})
	}
}

func TestPostLimiterErrorFailsOpen(t *testing.T) {
	store := &fakeMessageStore{created: model.Message{ID: 1}}
	n := &fakeMessageNotifier{}
	uc := NewMessageUseCase(store, n, &fakeMessageLimiter{err: errors.New("redis down")})

	msg, err := uc.Post(context.Background(), "room", 7, "hi", "")

	if err != nil || msg.ID != 1 {
		t.Fatalf("msg %+v err %v, want success", msg, err)
	}
	if store.createCalls != 1 {
		t.Errorf("store calls = %d, want 1", store.createCalls)
	}
}

// burst 就出錯（client 取消）：直接回，不再問 sustain，也不碰 store
func TestPostBurstErrorSkipsSustain(t *testing.T) {
	store := &fakeMessageStore{created: model.Message{ID: 1}}
	lim := &fakeMessageLimiter{err: fmt.Errorf("redis: %w", context.Canceled)}
	uc := NewMessageUseCase(store, &fakeMessageNotifier{}, lim)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()

	_, err := uc.Post(ctx, "room", 7, "hi", "")

	if !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v, want wrapping context.Canceled", err)
	}
	if len(lim.keys) != 1 {
		t.Errorf("Allow calls = %v, want exactly 1", lim.keys)
	}
	if store.createCalls != 0 {
		t.Errorf("store calls = %d, want 0", store.createCalls)
	}
}

func TestPostNotify(t *testing.T) {
	created := model.Message{ID: 42, Content: "hi"}
	for _, banned := range []bool{false, true} {
		store := &fakeMessageStore{created: created, banned: banned}
		n := &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, &fakeMessageLimiter{})

		msg, err := uc.Post(context.Background(), "room-x", 7, "hi", "")

		if err != nil || msg.ID != 42 {
			t.Fatalf("banned=%v msg %+v err %v, want created msg", banned, msg, err)
		}
		if store.gotRoom != "room-x" || store.gotUserID != 7 || store.gotContent != "hi" {
			t.Errorf("store got %q/%d/%q", store.gotRoom, store.gotUserID, store.gotContent)
		}
		if banned {
			if n.calls != 0 {
				t.Errorf("banned author notified %d times, want 0", n.calls)
			}
			continue
		}
		if n.calls != 1 || n.gotRoom != "room-x" || n.gotMsg.ID != 42 {
			t.Errorf("notify calls %d room %q msg %+v, want once with room-x / msg 42", n.calls, n.gotRoom, n.gotMsg)
		}
	}
}

func TestPostStoreErrorPassesThroughWithoutNotify(t *testing.T) {
	for _, want := range []error{model.ErrRoomNotFound, model.ErrMessageUserNotFound, errors.New("db down")} {
		n := &fakeMessageNotifier{}
		uc := NewMessageUseCase(&fakeMessageStore{createErr: want}, n, &fakeMessageLimiter{})

		_, err := uc.Post(context.Background(), "room", 7, "hi", "")

		if err != want {
			t.Errorf("err = %v, want %v as-is", err, want)
		}
		if n.calls != 0 {
			t.Errorf("notified %d times on error, want 0", n.calls)
		}
	}
}

func TestHistoryReversesAndPassesLimit(t *testing.T) {
	store := &fakeMessageStore{
		room: model.Room{ID: 9},
		msgs: []model.Message{{ID: 3}, {ID: 2}, {ID: 1}}, // DB 是新到舊
	}
	uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

	got, _, err := uc.History(context.Background(), "room", 0, model.HistoryCursor{})

	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 3 || got[0].ID != 1 || got[1].ID != 2 || got[2].ID != 3 {
		t.Errorf("order = %+v, want oldest first (1,2,3)", got)
	}
	if store.gotQueryRoom != 9 || store.gotLimit != HistoryLimit {
		t.Errorf("query room %d limit %d, want 9 / %d", store.gotQueryRoom, store.gotLimit, HistoryLimit)
	}
}

func TestHistoryPassesViewerID(t *testing.T) {
	for _, viewerID := range []int64{0, 7} {
		store := &fakeMessageStore{room: model.Room{ID: 9}}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		if _, _, err := uc.History(context.Background(), "room", viewerID, model.HistoryCursor{}); err != nil {
			t.Fatal(err)
		}
		if store.gotViewerID != viewerID {
			t.Errorf("store got viewer %d, want %d", store.gotViewerID, viewerID)
		}
	}
}

func TestHistoryErrorsAreWrappedWithStep(t *testing.T) {
	t.Run("get room", func(t *testing.T) {
		store := &fakeMessageStore{getRoomErr: model.ErrRoomNotFound}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		_, _, err := uc.History(context.Background(), "room", 0, model.HistoryCursor{})

		if !errors.Is(err, model.ErrRoomNotFound) {
			t.Errorf("err = %v, want errors.Is ErrRoomNotFound", err)
		}
		if err == nil || !strings.HasPrefix(err.Error(), "get room: ") {
			t.Errorf("err = %v, want prefix %q", err, "get room: ")
		}
		if store.queryCalls != 0 {
			t.Errorf("QueryMessage called %d times, want 0", store.queryCalls)
		}
	})
	t.Run("query messages", func(t *testing.T) {
		cause := errors.New("db down")
		store := &fakeMessageStore{queryErr: cause}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		_, _, err := uc.History(context.Background(), "room", 0, model.HistoryCursor{})

		if !errors.Is(err, cause) {
			t.Errorf("err = %v, want errors.Is cause", err)
		}
		if err == nil || !strings.HasPrefix(err.Error(), "query messages: ") {
			t.Errorf("err = %v, want prefix %q", err, "query messages: ")
		}
	})
}

const testKey = "11111111-2222-3333-4444-555555555555"

func TestPostWithKey(t *testing.T) {
	ctx := context.Background()

	t.Run("pre-check hit returns original without limiter, notify or create", func(t *testing.T) {
		store := &fakeMessageStore{findFound: true, findMsg: model.Message{ID: 501, Content: "hi"}}
		lim, n := &fakeMessageLimiter{}, &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, lim)

		msg, err := uc.Post(ctx, "room", 7, "hi", testKey)

		if err != nil || msg.ID != 501 {
			t.Fatalf("msg %+v err %v, want original 501", msg, err)
		}
		if store.gotFindUserID != 7 || store.gotFindKey != testKey {
			t.Errorf("find got %d/%q, want 7/%q", store.gotFindUserID, store.gotFindKey, testKey)
		}
		if len(lim.keys) != 0 || n.calls != 0 || store.createCalls != 0 || store.keyedCalls != 0 {
			t.Errorf("limiter %v / notify %d / create %d / keyed %d, want none", lim.keys, n.calls, store.createCalls, store.keyedCalls)
		}
	})

	t.Run("pre-check error is wrapped and stops", func(t *testing.T) {
		boom := errors.New("db down")
		store := &fakeMessageStore{findErr: boom}
		lim, n := &fakeMessageLimiter{}, &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, lim)

		_, err := uc.Post(ctx, "room", 7, "hi", testKey)

		if !errors.Is(err, boom) || !strings.Contains(err.Error(), "find message by key") {
			t.Errorf("err = %v, want wrapped db down with step name", err)
		}
		if len(lim.keys) != 0 || store.keyedCalls != 0 || n.calls != 0 {
			t.Errorf("limiter %v / keyed %d / notify %d, want none", lim.keys, store.keyedCalls, n.calls)
		}
	})

	t.Run("replayed from store does not notify", func(t *testing.T) {
		store := &fakeMessageStore{created: model.Message{ID: 501}, keyedReplayed: true}
		n := &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, &fakeMessageLimiter{})

		msg, err := uc.Post(ctx, "room", 7, "hi", testKey)

		if err != nil || msg.ID != 501 {
			t.Fatalf("msg %+v err %v, want 501", msg, err)
		}
		if n.calls != 0 {
			t.Errorf("notified %d times on replay, want 0", n.calls)
		}
	})

	t.Run("key set uses CreateMessageWithKey with the key and notifies", func(t *testing.T) {
		store := &fakeMessageStore{created: model.Message{ID: 42}}
		n := &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, &fakeMessageLimiter{})

		msg, err := uc.Post(ctx, "room-x", 7, "hi", testKey)

		if err != nil || msg.ID != 42 {
			t.Fatalf("msg %+v err %v, want 42", msg, err)
		}
		if store.keyedCalls != 1 || store.createCalls != 0 || store.gotKeyedKey != testKey || store.gotKeyedRoom != "room-x" {
			t.Errorf("keyed %d (key %q, room %q) / create %d, want keyed once with key", store.keyedCalls, store.gotKeyedKey, store.gotKeyedRoom, store.createCalls)
		}
		if n.calls != 1 {
			t.Errorf("notify calls = %d, want 1", n.calls)
		}
		if n.gotMsg.IdempotencyKey != testKey || msg.IdempotencyKey != testKey {
			t.Errorf("notified key %q / returned key %q, want %q", n.gotMsg.IdempotencyKey, msg.IdempotencyKey, testKey)
		}
	})

	t.Run("banned author with key still returns the message but does not notify", func(t *testing.T) {
		store := &fakeMessageStore{created: model.Message{ID: 42}, banned: true}
		n := &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, &fakeMessageLimiter{})

		msg, err := uc.Post(ctx, "room", 7, "hi", testKey)

		if err != nil || msg.ID != 42 {
			t.Fatalf("msg %+v err %v, want 42", msg, err)
		}
		if n.calls != 0 {
			t.Errorf("notify calls = %d, want 0 for banned author", n.calls)
		}
		if store.keyedCalls != 1 || store.createCalls != 0 {
			t.Errorf("keyed %d / create %d, want keyed once and no create", store.keyedCalls, store.createCalls)
		}
	})

	t.Run("empty key uses CreateMessage and skips find", func(t *testing.T) {
		store := &fakeMessageStore{created: model.Message{ID: 42}}
		n := &fakeMessageNotifier{}
		uc := NewMessageUseCase(store, n, &fakeMessageLimiter{})

		_, err := uc.Post(ctx, "room", 7, "hi", "")

		if err != nil {
			t.Fatal(err)
		}
		if n.calls != 1 || n.gotMsg.IdempotencyKey != "" {
			t.Errorf("notify %d / key %q, want 1 / empty", n.calls, n.gotMsg.IdempotencyKey)
		}
		if store.createCalls != 1 || store.keyedCalls != 0 || store.findCalls != 0 {
			t.Errorf("create %d / keyed %d / find %d, want 1/0/0", store.createCalls, store.keyedCalls, store.findCalls)
		}
	})
}

func TestHistoryCursor(t *testing.T) {
	ctx := context.Background()
	desc := []model.Message{{ID: 3}, {ID: 2}, {ID: 1}} // DB 的 DESC 結果
	asc := []model.Message{{ID: 1}, {ID: 2}, {ID: 3}}  // DB 的 ASC 結果

	t.Run("after uses the after query and does not reverse", func(t *testing.T) {
		store := &fakeMessageStore{room: model.Room{ID: 9}, inRoom: true, msgs: slices.Clone(asc)}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		got, _, err := uc.History(ctx, "room", 7, model.HistoryCursor{Direction: model.HistoryAfter, ID: 50})

		if err != nil {
			t.Fatal(err)
		}
		if store.queryKind != "after" || store.gotCursorID != 50 || store.gotQueryRoom != 9 || store.gotViewerID != 7 || store.gotLimit != HistoryLimit {
			t.Errorf("query = %s cursor %d room %d viewer %d limit %d, want after 50 9 7 %d",
				store.queryKind, store.gotCursorID, store.gotQueryRoom, store.gotViewerID, store.gotLimit, HistoryLimit)
		}
		if store.gotInRoomRoom != 9 || store.gotInRoomMsg != 50 {
			t.Errorf("MessageInRoom(%d, %d), want (9, 50)", store.gotInRoomRoom, store.gotInRoomMsg)
		}
		if len(got) != 3 || got[0].ID != 1 || got[2].ID != 3 {
			t.Errorf("order = %+v, want 1,2,3", got)
		}
	})
	t.Run("before uses the before query and reverses", func(t *testing.T) {
		store := &fakeMessageStore{room: model.Room{ID: 9}, inRoom: true, msgs: slices.Clone(desc)}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		got, _, err := uc.History(ctx, "room", 0, model.HistoryCursor{Direction: model.HistoryBefore, ID: 50})

		if err != nil {
			t.Fatal(err)
		}
		if store.queryKind != "before" || store.gotCursorID != 50 || store.gotLimit != HistoryLimit {
			t.Errorf("query = %s cursor %d limit %d, want before 50 %d", store.queryKind, store.gotCursorID, store.gotLimit, HistoryLimit)
		}
		if len(got) != 3 || got[0].ID != 1 || got[2].ID != 3 {
			t.Errorf("order = %+v, want 1,2,3", got)
		}
	})
	t.Run("no cursor uses newest query and skips the cursor check", func(t *testing.T) {
		store := &fakeMessageStore{room: model.Room{ID: 9}, msgs: slices.Clone(desc)}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		got, _, err := uc.History(ctx, "room", 0, model.HistoryCursor{})

		if err != nil {
			t.Fatal(err)
		}
		if store.queryKind != "newest" || store.inRoomCalls != 0 {
			t.Errorf("query = %s, MessageInRoom calls = %d, want newest / 0", store.queryKind, store.inRoomCalls)
		}
		if got[0].ID != 1 || got[2].ID != 3 {
			t.Errorf("order = %+v, want 1,2,3", got)
		}
	})
	for name, cursor := range map[string]model.HistoryCursor{"after": {Direction: model.HistoryAfter, ID: 50}, "before": {Direction: model.HistoryBefore, ID: 50}} {
		t.Run(name+" cursor not in room returns ErrCursorNotInRoom without querying", func(t *testing.T) {
			store := &fakeMessageStore{room: model.Room{ID: 9}, inRoom: false}
			uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

			_, _, err := uc.History(ctx, "room", 0, cursor)

			if !errors.Is(err, model.ErrCursorNotInRoom) {
				t.Errorf("err = %v, want errors.Is ErrCursorNotInRoom", err)
			}
			if store.queryCalls != 0 {
				t.Errorf("messages queried %d times, want 0", store.queryCalls)
			}
		})
	}
	t.Run("cursor check error is wrapped", func(t *testing.T) {
		cause := errors.New("db down")
		store := &fakeMessageStore{room: model.Room{ID: 9}, inRoomErr: cause}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		_, _, err := uc.History(ctx, "room", 0, model.HistoryCursor{Direction: model.HistoryAfter, ID: 1})

		if !errors.Is(err, cause) || errors.Is(err, model.ErrCursorNotInRoom) {
			t.Errorf("err = %v, want cause only", err)
		}
	})
	t.Run("room not found takes precedence over the cursor check", func(t *testing.T) {
		store := &fakeMessageStore{getRoomErr: model.ErrRoomNotFound, inRoom: false}
		uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

		_, _, err := uc.History(ctx, "room", 0, model.HistoryCursor{Direction: model.HistoryAfter, ID: 1})

		if !errors.Is(err, model.ErrRoomNotFound) || errors.Is(err, model.ErrCursorNotInRoom) {
			t.Errorf("err = %v, want ErrRoomNotFound only", err)
		}
		if store.inRoomCalls != 0 {
			t.Errorf("MessageInRoom called %d times, want 0", store.inRoomCalls)
		}
	})
}

func TestHistoryReturnsStoreHasMore(t *testing.T) {
	for _, direction := range []model.HistoryDirection{model.HistoryNewest, model.HistoryAfter, model.HistoryBefore} {
		for _, want := range []bool{true, false} {
			store := &fakeMessageStore{room: model.Room{ID: 9}, inRoom: true, hasMore: want}
			uc := NewMessageUseCase(store, &fakeMessageNotifier{}, &fakeMessageLimiter{})

			_, hasMore, err := uc.History(context.Background(), "room", 0, model.HistoryCursor{Direction: direction, ID: 5})

			if err != nil || hasMore != want {
				t.Errorf("direction %d: hasMore = %v err = %v, want %v nil", direction, hasMore, err, want)
			}
		}
	}
}
