package usecase

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/model"
)

// 房間 use case 的假 store：記錄收到的參數和呼叫次數，回傳值由 test 設定
type fakeRoomStore struct {
	room    model.Room
	rooms   []model.Room
	next    *model.RoomCursor
	err     error
	listErr error

	createCalls  int
	gotOwnerID   int64
	gotName      string
	gotMaxRooms  int
	gotPublicID  string
	listCalls    int
	gotListOwner *int64
	gotListAfter *model.RoomCursor
	gotListLimit int

	byIDRooms []model.Room
	byIDErr   error
	byIDCalls int
	gotIDs    []string
	// GetRoomsByPublicIDs 收到的 ctx 有沒有期限（確認排行的時間預算沒有漏到查 DB）
	byIDHasDeadline bool
}

func (f *fakeRoomStore) CreateRoom(ctx context.Context, ownerID int64, name string, maxRooms int) (model.Room, error) {
	f.createCalls++
	f.gotOwnerID, f.gotName, f.gotMaxRooms = ownerID, name, maxRooms
	return f.room, f.err
}

func (f *fakeRoomStore) GetRoomByPublicID(ctx context.Context, publicID string) (model.Room, error) {
	f.gotPublicID = publicID
	return f.room, f.err
}

func (f *fakeRoomStore) GetRoomLists(ctx context.Context, userID *int64, after *model.RoomCursor, limit int) ([]model.Room, *model.RoomCursor, error) {
	f.listCalls++
	f.gotListOwner, f.gotListAfter, f.gotListLimit = userID, after, limit
	return f.rooms, f.next, f.listErr
}

func (f *fakeRoomStore) GetRoomsByPublicIDs(ctx context.Context, publicIDs []string) ([]model.Room, error) {
	f.gotIDs = publicIDs
	f.byIDCalls++
	_, f.byIDHasDeadline = ctx.Deadline()
	return f.byIDRooms, f.byIDErr
}

func TestRoomCreateRoom(t *testing.T) {
	t.Run("invalid name returns CodedError and does not call store", func(t *testing.T) {
		cases := []struct {
			name, input, code string
		}{
			{"empty", "", "room_name_length"},
			{"leading space", " a", "room_name_surrounding_space"},
			{"control char", "a\x00b", "room_name_invalid"},
		}
		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				store := &fakeRoomStore{}
				_, err := NewRoomUseCase(store, nil).CreateRoom(t.Context(), 7, tc.input)

				var coded *model.CodedError
				if !errors.As(err, &coded) || coded.Code != tc.code {
					t.Fatalf("err = %v, want CodedError with code %q", err, tc.code)
				}
				if store.createCalls != 0 {
					t.Errorf("store called %d times, want 0", store.createCalls)
				}
			})
		}
	})

	t.Run("valid name calls store with original name and the limit", func(t *testing.T) {
		want := model.Room{PublicID: "abcDEF12345", Name: "我的房間"}
		store := &fakeRoomStore{room: want}

		got, err := NewRoomUseCase(store, nil).CreateRoom(t.Context(), 7, "我的房間")

		if err != nil {
			t.Fatalf("err = %v, want nil", err)
		}
		if got != want {
			t.Errorf("room = %+v, want %+v", got, want)
		}
		if store.createCalls != 1 {
			t.Fatalf("store called %d times, want 1", store.createCalls)
		}
		if store.gotOwnerID != 7 || store.gotName != "我的房間" {
			t.Errorf("store got owner=%d name=%q, want 7 / 我的房間", store.gotOwnerID, store.gotName)
		}
		if store.gotMaxRooms != model.MaxRoomsPerUser {
			t.Errorf("maxRooms = %d, want %d", store.gotMaxRooms, model.MaxRoomsPerUser)
		}
	})

	t.Run("store errors are returned as-is", func(t *testing.T) {
		generic := errors.New("db down")
		for _, want := range []error{model.ErrRoomLimitReached, model.ErrRoomOwnerNotFound, generic} {
			t.Run(want.Error(), func(t *testing.T) {
				_, err := NewRoomUseCase(&fakeRoomStore{err: want}, nil).CreateRoom(t.Context(), 7, "房間")
				if !errors.Is(err, want) {
					t.Errorf("err = %v, want %v", err, want)
				}
			})
		}
	})
}

func TestRoomGetRoom(t *testing.T) {
	t.Run("passes publicID and result through", func(t *testing.T) {
		want := model.Room{PublicID: "abcDEF12345", Name: "房間"}
		store := &fakeRoomStore{room: want}

		got, err := NewRoomUseCase(store, nil).GetRoom(t.Context(), "abcDEF12345")

		if err != nil || got != want {
			t.Errorf("got (%+v, %v), want (%+v, nil)", got, err, want)
		}
		if store.gotPublicID != "abcDEF12345" {
			t.Errorf("publicID = %q, want abcDEF12345", store.gotPublicID)
		}
	})

	t.Run("passes errors through", func(t *testing.T) {
		_, err := NewRoomUseCase(&fakeRoomStore{err: model.ErrRoomNotFound}, nil).GetRoom(t.Context(), "x")
		if !errors.Is(err, model.ErrRoomNotFound) {
			t.Errorf("err = %v, want ErrRoomNotFound", err)
		}
	})
}

func TestRoomListRooms(t *testing.T) {
	owner := int64(7)
	after := &model.RoomCursor{PublicID: "aaaaaaaaaaa"}
	next := &model.RoomCursor{PublicID: "bbbbbbbbbbb"}
	rooms := []model.Room{{PublicID: "r1", Name: "一"}, {PublicID: "r2", Name: "二"}}

	cases := []struct {
		name  string
		owner *int64
		after *model.RoomCursor
		limit int
	}{
		{"no owner, first page", nil, nil, 20},
		{"owner and cursor", &owner, after, 5},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			store := &fakeRoomStore{rooms: rooms, next: next}

			gotRooms, gotNext, err := NewRoomUseCase(store, nil).ListRooms(t.Context(), tc.owner, tc.after, tc.limit)

			if err != nil {
				t.Fatalf("err = %v, want nil", err)
			}
			if len(gotRooms) != 2 || gotRooms[0] != rooms[0] || gotRooms[1] != rooms[1] || gotNext != next {
				t.Errorf("got (%+v, %+v), want (%+v, %+v)", gotRooms, gotNext, rooms, next)
			}
			if store.listCalls != 1 || store.gotListOwner != tc.owner || store.gotListAfter != tc.after || store.gotListLimit != tc.limit {
				t.Errorf("store got owner=%v after=%v limit=%d calls=%d, want %v / %v / %d / 1",
					store.gotListOwner, store.gotListAfter, store.gotListLimit, store.listCalls, tc.owner, tc.after, tc.limit)
			}
		})
	}

	t.Run("passes errors through", func(t *testing.T) {
		boom := errors.New("db down")
		_, _, err := NewRoomUseCase(&fakeRoomStore{listErr: boom}, nil).ListRooms(t.Context(), nil, nil, 20)
		if !errors.Is(err, boom) {
			t.Errorf("err = %v, want %v", err, boom)
		}
	})
}

type fakeRanking struct {
	top   []model.RoomViewers
	err   error
	gotN  int
	calls int
}

func (f *fakeRanking) TopRooms(ctx context.Context, n int) ([]model.RoomViewers, error) {
	f.calls++
	f.gotN = n
	return f.top, f.err
}

// 一直擋到 ctx 結束才回傳（模擬 Redis 不回應）；3 秒的保險：沒套期限的話回 errRankingNoDeadline，測試會失敗而不是卡住
var errRankingNoDeadline = errors.New("ranking ctx was never canceled")

type blockingRanking struct{}

func (blockingRanking) TopRooms(ctx context.Context, n int) ([]model.RoomViewers, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-time.After(3 * time.Second):
		return nil, errRankingNoDeadline
	}
}

// Redis 不回應時，排行這一步要在 topRoomsTimeout 內放棄，回 ErrViewerRankingUnavailable
func TestRoomListPopularRoomsRankingTimeout(t *testing.T) {
	store := &fakeRoomStore{}

	start := time.Now()
	_, err := NewRoomUseCase(store, blockingRanking{}).ListPopularRooms(t.Context(), 20)
	elapsed := time.Since(start)

	if !errors.Is(err, model.ErrViewerRankingUnavailable) {
		t.Fatalf("error = %v, want ErrViewerRankingUnavailable", err)
	}
	if errors.Is(err, errRankingNoDeadline) {
		t.Fatalf("TopRooms got a ctx without deadline")
	}
	if elapsed > time.Second {
		t.Errorf("took %v, want about %v", elapsed, topRoomsTimeout)
	}
	if store.byIDCalls != 0 {
		t.Errorf("store should not be called")
	}
}

// client 在等排行時斷線：回 context.Canceled，不能算成排行不可用（handler 才會走 499 而不是 503）
func TestRoomListPopularRoomsClientCanceled(t *testing.T) {
	store := &fakeRoomStore{}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	time.AfterFunc(10*time.Millisecond, cancel)

	_, err := NewRoomUseCase(store, blockingRanking{}).ListPopularRooms(ctx, 20)

	if !errors.Is(err, context.Canceled) {
		t.Fatalf("error = %v, want context.Canceled", err)
	}
	if errors.Is(err, model.ErrViewerRankingUnavailable) {
		t.Errorf("error = %v, should not be ErrViewerRankingUnavailable", err)
	}
	if store.byIDCalls != 0 {
		t.Errorf("store should not be called")
	}
}

// 排行的 topRoomsTimeout 只套在排行那一步，不能漏到後面查 DB 的 ctx：request ctx 沒期限，DB 收到的 ctx 也不能有期限
func TestRoomListPopularRoomsDBCtxHasNoRankingDeadline(t *testing.T) {
	ranking := &fakeRanking{top: []model.RoomViewers{{PublicID: "a", Count: 1}}}
	store := &fakeRoomStore{byIDRooms: []model.Room{{PublicID: "a"}}}

	if _, err := NewRoomUseCase(store, ranking).ListPopularRooms(context.Background(), 1); err != nil {
		t.Fatalf("error = %v", err)
	}

	if store.byIDCalls != 1 {
		t.Fatalf("byIDCalls = %d, want 1", store.byIDCalls)
	}
	if store.byIDHasDeadline {
		t.Error("GetRoomsByPublicIDs ctx has a deadline, ranking budget leaked into DB query")
	}
}

func TestRoomListPopularRooms(t *testing.T) {
	t.Run("reorders by ranking, drops deleted rooms, attaches counts, passes limit", func(t *testing.T) {
		ranking := &fakeRanking{top: []model.RoomViewers{{PublicID: "c", Count: 9}, {PublicID: "gone", Count: 7}, {PublicID: "a", Count: 5}, {PublicID: "b", Count: 1}}}
		// DB 回傳順序故意跟排行不同
		store := &fakeRoomStore{byIDRooms: []model.Room{{PublicID: "a", Name: "A"}, {PublicID: "b", Name: "B"}, {PublicID: "c", Name: "C"}}}

		got, err := NewRoomUseCase(store, ranking).ListPopularRooms(t.Context(), 4)

		if err != nil {
			t.Fatalf("error = %v", err)
		}
		if ranking.gotN != 4 {
			t.Errorf("TopRooms n = %d, want 4", ranking.gotN)
		}
		if !slices.Equal(store.gotIDs, []string{"c", "gone", "a", "b"}) {
			t.Errorf("ids = %v", store.gotIDs)
		}
		var ids []string
		var counts []int
		for _, p := range got {
			ids = append(ids, p.Room.PublicID)
			counts = append(counts, p.ViewerCount)
		}
		if !slices.Equal(ids, []string{"c", "a", "b"}) || !slices.Equal(counts, []int{9, 5, 1}) {
			t.Errorf("ids = %v counts = %v, want [c a b] [9 5 1]", ids, counts)
		}
		if got[0].Room.Name != "C" {
			t.Errorf("room = %+v", got[0].Room)
		}
	})

	t.Run("empty ranking returns empty slice and skips store", func(t *testing.T) {
		store := &fakeRoomStore{}
		got, err := NewRoomUseCase(store, &fakeRanking{}).ListPopularRooms(t.Context(), 20)
		if err != nil || got == nil || len(got) != 0 || store.byIDCalls != 0 {
			t.Errorf("got %v, %v, store calls %d", got, err, store.byIDCalls)
		}
	})

	t.Run("ranking error becomes ErrViewerRankingUnavailable", func(t *testing.T) {
		boom := errors.New("redis down")
		store := &fakeRoomStore{}
		_, err := NewRoomUseCase(store, &fakeRanking{err: boom}).ListPopularRooms(t.Context(), 20)
		if !errors.Is(err, model.ErrViewerRankingUnavailable) || !errors.Is(err, boom) {
			t.Errorf("error = %v", err)
		}
		if store.byIDCalls != 0 {
			t.Errorf("store should not be called")
		}
	})

	// request ctx 還活著時的 context.Canceled 不是 client 斷線，仍算排行不可用
	t.Run("canceled error with live request ctx is still ErrViewerRankingUnavailable", func(t *testing.T) {
		ranking := &fakeRanking{err: fmt.Errorf("zrevrange: %w", context.Canceled)}
		store := &fakeRoomStore{}
		_, err := NewRoomUseCase(store, ranking).ListPopularRooms(t.Context(), 20)
		if !errors.Is(err, model.ErrViewerRankingUnavailable) || !errors.Is(err, context.Canceled) {
			t.Errorf("error = %v", err)
		}
		if store.byIDCalls != 0 {
			t.Errorf("store should not be called")
		}
	})

	// client 離開的同時 Redis 真的壞了，不能被當成 client 取消藏起來
	t.Run("redis error with canceled request ctx is still ErrViewerRankingUnavailable", func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		boom := errors.New("redis down")
		_, err := NewRoomUseCase(&fakeRoomStore{}, &fakeRanking{err: boom}).ListPopularRooms(ctx, 20)
		if !errors.Is(err, model.ErrViewerRankingUnavailable) || !errors.Is(err, boom) {
			t.Errorf("error = %v", err)
		}
	})

	t.Run("store error passes through", func(t *testing.T) {
		boom := errors.New("db down")
		ranking := &fakeRanking{top: []model.RoomViewers{{PublicID: "a", Count: 1}}}
		_, err := NewRoomUseCase(&fakeRoomStore{byIDErr: boom}, ranking).ListPopularRooms(t.Context(), 20)
		if !errors.Is(err, boom) || errors.Is(err, model.ErrViewerRankingUnavailable) {
			t.Errorf("error = %v", err)
		}
	})
}
