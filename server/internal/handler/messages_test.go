package handler

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/jay41chen/danmaku/server/internal/httpx"
	middleware "github.com/jay41chen/danmaku/server/internal/middleware"
	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/prometheus/promtest"
	"github.com/jay41chen/danmaku/server/internal/usecase"
)

// 組真的 use case + 真的 notifier，只有 DB / Redis / limiter 是 fake：handler 測試測的是 HTTP 行為加上整條流程
func newTestMessageHandler(db *fakeDBStore, redis *fakeRedis, limiter *fakeRateLimiter) *MessageHandler {
	return NewMessageHandler(usecase.NewMessageUseCase(db, NewMessageNotifier(redis), limiter))
}

// 用 RequireAuth 包起來送 Bearer token，user id 才會進到 ctx（context key 沒有也不該 export setter）
// RequireAuth 還是 stub 時會 panic：recover 成 test 失敗，不然整個 package 的 test 都會被中斷
// 打 POST /rooms/{public_id}/messages
func serveCreateRoomMessage(t *testing.T, h *MessageHandler, userID int64, publicID, body string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/rooms/"+publicID+"/messages", strings.NewReader(body))
	req.SetPathValue("public_id", publicID)
	return serveAuthed(t, http.HandlerFunc(h.HandleCreateRoomMessage), userID, req)
}

func serveAuthed(t *testing.T, handler http.Handler, userID int64, req *http.Request) *httptest.ResponseRecorder {
	t.Helper()
	defer func() {
		if r := recover(); r != nil {
			t.Fatalf("RequireAuth panicked (not implemented yet?): %v", r)
		}
	}()
	token, _, err := testTokens.IssueAccessToken(userID)
	if err != nil {
		panic(err)
	}
	wrapped := middleware.RequireAuth(testTokens)(handler)
	req.Header.Set("Authorization", "Bearer "+token)
	rec := httptest.NewRecorder()
	wrapped.ServeHTTP(rec, req)
	return rec
}

func contentBody(content string) string {
	b, _ := json.Marshal(map[string]string{"content": content})
	return string(b)
}

// 以下測的是共用的 createMessage 行為（驗證 / 限流 / 發佈），透過房間 handler 呼叫
func TestCreateMessage(t *testing.T) {
	const userID = int64(7)
	created := func() model.Message {
		uid, name := userID, "Jay"
		return model.Message{ID: 42, UserID: &uid, Username: &name, Content: "哈哈",
			CreatedAt: time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)}
	}

	t.Run("success returns 201 with message and publishes envelope", func(t *testing.T) {
		db := &fakeDBStore{createdMsg: created()}
		redis := &fakeRedis{}
		h := newTestMessageHandler(db, redis, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("哈哈"))

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusCreated, rec.Body.String())
		}
		if db.gotMsgRoomPublic != model.LegacyRoomPublicID {
			t.Errorf("CreateMessage room = %q, want legacy %q", db.gotMsgRoomPublic, model.LegacyRoomPublicID)
		}
		if db.gotMsgUserID != userID || db.gotMsgContent != "哈哈" {
			t.Errorf("CreateMessage got (%d, %q), want (%d, %q)", db.gotMsgUserID, db.gotMsgContent, userID, "哈哈")
		}
		// response body 是 message 本身
		var body model.Message
		if err := json.NewDecoder(rec.Body).Decode(&body); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		if body.ID != 42 || body.Content != "哈哈" || body.Username == nil || *body.Username != "Jay" {
			t.Errorf("body = %+v, want the created message", body)
		}
		// Redis 上的是 envelope
		if len(redis.published) != 1 {
			t.Fatalf("published %d messages, want 1", len(redis.published))
		}
		if redis.publishedRooms[0] != model.LegacyRoomPublicID {
			t.Errorf("published room = %q, want %q", redis.publishedRooms[0], model.LegacyRoomPublicID)
		}
		var env struct {
			Type    string        `json:"type"`
			Payload model.Message `json:"payload"`
		}
		if err := json.Unmarshal([]byte(redis.published[0]), &env); err != nil {
			t.Fatalf("decode published: %v", err)
		}
		if env.Type != wsTypeMessage || env.Payload.ID != 42 || env.Payload.Content != "哈哈" {
			t.Errorf("published = %+v, want message envelope with the created message", env)
		}
	})

	// INSERT 成功後 client 斷線（request ctx 被 cancel）：已存 DB 的訊息仍要廣播
	// 廣播收到的 ctx 必須：沒被取消、有 publishTimeout 內的 deadline、保留 request ctx 的 value
	t.Run("broadcast survives client disconnect after insert", func(t *testing.T) {
		type ctxKey struct{}
		base, cancel := context.WithCancel(context.WithValue(context.Background(), ctxKey{}, "req-123"))
		defer cancel()
		db := &fakeDBStore{createdMsg: created(), onCreateMessage: cancel}
		redis := &fakeRedis{}
		h := newTestMessageHandler(db, redis, &fakeRateLimiter{})
		publicID := model.LegacyRoomPublicID
		req := httptest.NewRequest(http.MethodPost, "/rooms/"+publicID+"/messages", strings.NewReader(contentBody("哈哈"))).WithContext(base)
		req.SetPathValue("public_id", publicID)

		start := time.Now()
		rec := serveAuthed(t, http.HandlerFunc(h.HandleCreateRoomMessage), userID, req)

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusCreated, rec.Body.String())
		}
		if len(redis.publishCtxs) != 1 {
			t.Fatalf("Publish called %d times, want 1", len(redis.publishCtxs))
		}
		pctx := redis.publishCtxs[0]
		if err := pctx.err; err != nil {
			t.Errorf("publish ctx Err() = %v, want nil (should not follow request cancel)", err)
		}
		deadline, ok := pctx.deadline, pctx.hasDeadline
		if !ok {
			t.Fatalf("publish ctx has no deadline, want one within %v", publishTimeout)
		}
		if deadline.After(start.Add(publishTimeout + 100*time.Millisecond)) {
			t.Errorf("publish deadline = %v after start, want <= ~%v", deadline.Sub(start), publishTimeout)
		}
		if got := pctx.ctx.Value(ctxKey{}); got != "req-123" {
			t.Errorf("publish ctx value = %v, want req-123 (WithoutCancel should keep values)", got)
		}
	})

	// 驗證失敗的 case：fake DB 不會被呼叫到
	invalid := []struct {
		name string
		body string
	}{
		{"broken json", `{"content":`},
		{"empty content", contentBody("")},
		{"missing content", `{}`},
		{"whitespace only", contentBody("   \t\n")},
		{"full-width space only", contentBody("　　")},
		{"101 runes", contentBody(strings.Repeat("哈", 101))},
		// precis Freeform 擋掉的字元
		{"zero-width space only", contentBody("\u200b")},
		{"zero-width space inside text", contentBody("哈\u200b哈")},
		{"right-to-left override", contentBody("abc\u202eevil")},
		{"newline in middle", contentBody("a\nb")},
		{"tab in middle", contentBody("a\tb")},
		{"ZWJ family emoji", contentBody("\U0001F468\u200d\U0001F469\u200d\U0001F467")},
	}
	for _, tc := range invalid {
		t.Run(tc.name+" returns 400", func(t *testing.T) {
			db := &fakeDBStore{createdMsg: created()}
			redis := &fakeRedis{}
			h := newTestMessageHandler(db, redis, &fakeRateLimiter{})

			rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, tc.body)

			if rec.Code != http.StatusBadRequest {
				t.Errorf("status = %d, want %d", rec.Code, http.StatusBadRequest)
			}
			if db.createMsgCalled || len(redis.published) != 0 {
				t.Error("invalid request reached DB or Redis")
			}
		})
	}

	// 合法內容必須原樣存進去（byte-for-byte，不 normalize）
	// 這張表是防止規則寫太嚴（例如改成白名單）而誤殺正常訊息
	valid := []struct {
		name    string
		content string
	}{
		{"full-width punctuation", "好喔！"},
		{"bopomofo", "ㄏㄏ"},
		{"kaomoji", "(╯°□°)╯"},
		{"emoji", "\U0001F602"},
		{"NFD accent stays un-normalized", "cafe\u0301"},
		// Zalgo 訊息允許，渲染交給前端處理
		{"zalgo combining marks", "Z\u0301\u0301\u0301\u0301"},
	}
	for _, tc := range valid {
		t.Run(tc.name+" is stored as-is", func(t *testing.T) {
			db := &fakeDBStore{createdMsg: created()}
			h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

			rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody(tc.content))

			if rec.Code != http.StatusCreated {
				t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusCreated, rec.Body.String())
			}
			if db.gotMsgContent != tc.content {
				t.Errorf("saved content = %q, want %q", db.gotMsgContent, tc.content)
			}
		})
	}

	// 長度用字元數算：100 個中文（300 bytes）要通過
	t.Run("exactly 100 runes is ok", func(t *testing.T) {
		content := strings.Repeat("哈", 100)
		db := &fakeDBStore{createdMsg: created()}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody(content))

		if rec.Code != http.StatusCreated {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusCreated)
		}
		if db.gotMsgContent != content {
			t.Error("content was altered before saving")
		}
	})

	// 判斷空白用 trim，但存進去的是原樣
	t.Run("stores content untrimmed", func(t *testing.T) {
		db := &fakeDBStore{createdMsg: created()}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("哈 "))

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusCreated)
		}
		if db.gotMsgContent != "哈 " {
			t.Errorf("saved content = %q, want %q", db.gotMsgContent, "哈 ")
		}
	})

	t.Run("deleted user returns same 401 as RequireAuth", func(t *testing.T) {
		db := &fakeDBStore{createMsgErr: model.ErrMessageUserNotFound}
		redis := &fakeRedis{}
		h := newTestMessageHandler(db, redis, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("hi"))

		// 期望值直接用 middleware 的 helper 產生：兩邊永遠是同一份
		want := httptest.NewRecorder()
		httpx.WriteUnauthorized(want)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
		if rec.Body.String() != want.Body.String() {
			t.Errorf("body = %q, want %q", rec.Body.String(), want.Body.String())
		}
		if got := rec.Header().Get("WWW-Authenticate"); got != "Bearer" {
			t.Errorf("WWW-Authenticate = %q, want Bearer", got)
		}
		if len(redis.published) != 0 {
			t.Error("published despite failed save")
		}
	})

	t.Run("db error returns 500", func(t *testing.T) {
		redis := &fakeRedis{}
		h := newTestMessageHandler(&fakeDBStore{createMsgErr: errors.New("db down")}, redis, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("hi"))

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		if len(redis.published) != 0 {
			t.Error("published despite failed save")
		}
	})

	// 已經存進 DB 了，廣播失敗不能讓 client 以為沒送出去（重送會變重複訊息）
	t.Run("publish error still returns 201", func(t *testing.T) {
		h := newTestMessageHandler(&fakeDBStore{createdMsg: created()}, &fakeRedis{publishErr: errors.New("redis down")}, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("hi"))

		if rec.Code != http.StatusCreated {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusCreated)
		}
	})
	t.Run("publish error increments failure metric", func(t *testing.T) {
		h := newTestMessageHandler(&fakeDBStore{createdMsg: created()}, &fakeRedis{publishErr: errors.New("redis down")}, &fakeRateLimiter{})
		before := promtest.PublishFailedCount()

		serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("hi"))

		if got := promtest.PublishFailedCount(); got != before+1 {
			t.Errorf("publish failed counter = %v, want %v", got, before+1)
		}
	})

	// handler 沒經過 RequireAuth（route 註冊錯）：fail closed 回 500，不存任何東西
	t.Run("missing user id in context returns 500", func(t *testing.T) {
		db := &fakeDBStore{}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})
		req := httptest.NewRequest(http.MethodPost, "/rooms/abcDEF12345/messages", strings.NewReader(contentBody("hi")))
		req.SetPathValue("public_id", "abcDEF12345")
		rec := httptest.NewRecorder()

		h.HandleCreateRoomMessage(rec, req)

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		if db.createMsgCalled {
			t.Error("saved without a user id")
		}
	})
}

func TestHandleGetRoomMessagesCursor(t *testing.T) {
	serveQuery := func(h *MessageHandler, rawQuery string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/rooms/abcDEF12345/messages", nil)
		req.URL.RawQuery = rawQuery
		req.SetPathValue("public_id", "abcDEF12345")
		rec := httptest.NewRecorder()
		h.HandleGetRoomMessages(rec, req)
		return rec
	}
	errorCode := func(t *testing.T, rec *httptest.ResponseRecorder) string {
		t.Helper()
		var body struct {
			Error struct {
				Code string `json:"code"`
			} `json:"error"`
		}
		if err := json.NewDecoder(rec.Body).Decode(&body); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		return body.Error.Code
	}

	bad := map[string]string{
		"after non-numeric":   "after=abc",
		"after overflow":      "after=9223372036854775808",
		"after negative":      "after=-5",
		"after zero":          "after=0",
		"after empty":         "after=",
		"after float":         "after=1.5",
		"before non-numeric":  "before=abc",
		"before overflow":     "before=99999999999999999999",
		"before negative":     "before=-1",
		"before zero":         "before=0",
		"before empty":        "before=",
		"both present":        "after=1&before=2",
		"after plus sign":     "after=%2B5", // 原始的 + 在 query 裡會被解成空白，要用 %2B 才真的送出 +
		"after leading zero":  "after=005",
		"before plus sign":    "before=%2B5",
		"before leading zero": "before=007",
	}
	for name, q := range bad {
		t.Run("400 "+name, func(t *testing.T) {
			db := &fakeDBStore{room: model.Room{ID: 9}, cursorInRoom: true, msgs: []model.Message{}}
			h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

			rec := serveQuery(h, q)

			if rec.Code != http.StatusBadRequest || errorCode(t, rec) != "invalid_cursor" {
				t.Errorf("status = %d, want 400 invalid_cursor", rec.Code)
			}
			if db.queryMsgCalled {
				t.Error("messages queried, want not")
			}
			if got := rec.Header().Get("Cache-Control"); got != "no-store" {
				t.Errorf("Cache-Control = %q on 400, want no-store", got)
			}
		})
	}
	t.Run("malformed cursor on missing room is still 400", func(t *testing.T) {
		db := &fakeDBStore{getRoomErr: model.ErrRoomNotFound}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "after=abc")

		if rec.Code != http.StatusBadRequest || errorCode(t, rec) != "invalid_cursor" {
			t.Errorf("status = %d, want 400 invalid_cursor", rec.Code)
		}
	})
	t.Run("valid cursor on missing room is 404", func(t *testing.T) {
		db := &fakeDBStore{getRoomErr: model.ErrRoomNotFound}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "before=5")

		if rec.Code != http.StatusNotFound || errorCode(t, rec) != "room_not_found" {
			t.Errorf("status = %d, want 404 room_not_found", rec.Code)
		}
	})
	t.Run("cursor not in room is 400", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, cursorInRoom: false}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "after=5")

		if rec.Code != http.StatusBadRequest || errorCode(t, rec) != "invalid_cursor" {
			t.Errorf("status = %d, want 400 invalid_cursor", rec.Code)
		}
		if db.queryMsgCalled {
			t.Error("messages queried, want not")
		}
	})
	t.Run("cursor check db error is 500", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, cursorCheckErr: errors.New("db down")}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "after=5")

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want 500", rec.Code)
		}
	})
	t.Run("after passes parsed cursor, keeps order, cache headers unchanged", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, cursorInRoom: true, msgs: []model.Message{{ID: 6}, {ID: 7}}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "after=5")

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200", rec.Code)
		}
		if db.gotCursorMsgID != 5 || db.gotQueryKind != "after" || db.gotQueryCursorID != 5 || db.gotQueryLimit != usecase.HistoryLimit {
			t.Errorf("check %d, query %s %d limit %d, want 5 / after 5 / %d", db.gotCursorMsgID, db.gotQueryKind, db.gotQueryCursorID, db.gotQueryLimit, usecase.HistoryLimit)
		}
		var got []model.Message
		if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		if len(got) != 2 || got[0].ID != 6 || got[1].ID != 7 {
			t.Errorf("got %+v, want [6 7]", got)
		}
		if got := rec.Header().Get("Cache-Control"); got != "public, s-maxage=1" {
			t.Errorf("Cache-Control = %q, want public, s-maxage=1", got)
		}
		if got := rec.Header().Get("Vary"); got != "Authorization" {
			t.Errorf("Vary = %q, want Authorization", got)
		}
	})
	t.Run("before passes parsed cursor and returns oldest first", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, cursorInRoom: true, msgs: []model.Message{{ID: 4}, {ID: 3}}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "before=5")

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200", rec.Code)
		}
		if db.gotQueryKind != "before" || db.gotQueryCursorID != 5 {
			t.Errorf("query %s %d, want before 5", db.gotQueryKind, db.gotQueryCursorID)
		}
		var got []model.Message
		if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		if len(got) != 2 || got[0].ID != 3 || got[1].ID != 4 {
			t.Errorf("got %+v, want [3 4]", got)
		}
	})
	t.Run("empty page is 200 []", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, cursorInRoom: true, msgs: []model.Message{}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveQuery(h, "after=5")

		if rec.Code != http.StatusOK || strings.TrimSpace(rec.Body.String()) != "[]" {
			t.Errorf("status %d body %q, want 200 []", rec.Code, rec.Body.String())
		}
	})
}

func TestHandleGetRoomMessages(t *testing.T) {
	serve := func(h *MessageHandler, publicID string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/rooms/"+publicID+"/messages", nil)
		req.SetPathValue("public_id", publicID)
		rec := httptest.NewRecorder()
		h.HandleGetRoomMessages(rec, req)
		return rec
	}

	t.Run("uses path public id and room id", func(t *testing.T) {
		db := &fakeDBStore{
			room: model.Room{ID: 9, PublicID: "abcDEF12345"},
			msgs: []model.Message{{ID: 2, Content: "b"}, {ID: 1, Content: "a"}},
		}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "abcDEF12345")

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusOK)
		}
		if db.gotRoomPublic != "abcDEF12345" || db.gotQueryRoomID != 9 {
			t.Errorf("got room (%q, %d), want (abcDEF12345, 9)", db.gotRoomPublic, db.gotQueryRoomID)
		}
		var got []model.Message
		if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		if len(got) != 2 || got[0].ID != 1 || got[1].ID != 2 {
			t.Errorf("got %+v, want oldest first [1 2]", got)
		}
		// s-maxage 只給 CDN / 共用快取，瀏覽器不存
		if got := rec.Header().Get("Cache-Control"); got != "public, s-maxage=1" {
			t.Errorf("Cache-Control = %q, want %q", got, "public, s-maxage=1")
		}
	})
	t.Run("guest: public cache, viewer 0, Vary Authorization", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, msgs: []model.Message{}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "abcDEF12345")

		if db.gotQueryViewer != 0 {
			t.Errorf("viewer = %d, want 0", db.gotQueryViewer)
		}
		if got := rec.Header().Get("Cache-Control"); got != "public, s-maxage=1" {
			t.Errorf("Cache-Control = %q, want %q", got, "public, s-maxage=1")
		}
		if got := rec.Header().Get("Vary"); got != "Authorization" {
			t.Errorf("Vary = %q, want Authorization", got)
		}
	})
	t.Run("viewer: private no-store, viewer id passed, Vary Authorization", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, msgs: []model.Message{}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})
		req := httptest.NewRequest(http.MethodGet, "/rooms/abcDEF12345/messages", nil)
		req.SetPathValue("public_id", "abcDEF12345")

		// serveAuthed 用 RequireAuth 把 user id 放進 ctx（效果等同 OptionalAuth 驗過 token）
		rec := serveAuthed(t, http.HandlerFunc(h.HandleGetRoomMessages), 7, req)

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusOK)
		}
		if db.gotQueryViewer != 7 {
			t.Errorf("viewer = %d, want 7", db.gotQueryViewer)
		}
		if got := rec.Header().Get("Cache-Control"); got != "private, no-store" {
			t.Errorf("Cache-Control = %q, want %q", got, "private, no-store")
		}
		if got := rec.Header().Get("Vary"); got != "Authorization" {
			t.Errorf("Vary = %q, want Authorization", got)
		}
	})
	t.Run("queries historyLimit messages", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, msgs: []model.Message{}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		serve(h, "abcDEF12345")

		if db.gotQueryLimit != 100 || usecase.HistoryLimit != 100 {
			t.Errorf("QueryMessage limit = %d (historyLimit = %d), want 100", db.gotQueryLimit, usecase.HistoryLimit)
		}
	})
	// 沒有發送者的訊息：user_id / username 要序列化成 null，不是省略也不是空字串
	t.Run("user fields serialize as id/username or null", func(t *testing.T) {
		uid, name := int64(7), "Jay"
		h := newTestMessageHandler(&fakeDBStore{msgs: []model.Message{
			{ID: 2, UserID: &uid, Username: &name, Content: "hi"},
			{ID: 1, Content: "old"},
		}}, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "abcDEF12345")

		var got []map[string]any
		if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		// 反轉後：舊的在前
		if v, ok := got[0]["user_id"]; !ok || v != nil {
			t.Errorf("old message user_id = %v (present=%v), want null", v, ok)
		}
		if v, ok := got[0]["username"]; !ok || v != nil {
			t.Errorf("old message username = %v (present=%v), want null", v, ok)
		}
		if got[1]["user_id"] != float64(7) || got[1]["username"] != "Jay" {
			t.Errorf("message = %v, want user_id 7 / username Jay", got[1])
		}
	})
	t.Run("room not found returns 404", func(t *testing.T) {
		db := &fakeDBStore{getRoomErr: model.ErrRoomNotFound}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "zzzZZZ99999")

		if rec.Code != http.StatusNotFound {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusNotFound)
		}
		// 查不到房間就不該再查訊息
		if db.queryMsgCalled {
			t.Errorf("QueryMessage called with room id %d, want not called", db.gotQueryRoomID)
		}
		// 錯誤回應一律 no-store，不然 CDN 可能把 404 存起來
		if got := rec.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q on 404, want no-store", got)
		}
	})
	t.Run("other room lookup error returns 500", func(t *testing.T) {
		db := &fakeDBStore{getRoomErr: errors.New("db down")}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "abcDEF12345")

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		// 查房間失敗就不該再查訊息
		if db.queryMsgCalled {
			t.Errorf("QueryMessage called with room id %d, want not called", db.gotQueryRoomID)
		}
		if got := rec.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q on 500, want no-store", got)
		}
	})
	t.Run("query messages error returns 500", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, err: errors.New("db down")}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "abcDEF12345")

		if rec.Code != http.StatusInternalServerError {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusInternalServerError)
		}
		if got := rec.Header().Get("Cache-Control"); got != "no-store" {
			t.Errorf("Cache-Control = %q on 500, want no-store", got)
		}
	})
	// client 斷線：request ctx 已取消、store 回 Canceled → 499（不是 500）
	t.Run("client canceled returns 499", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, err: fmt.Errorf("query messages: %w", context.Canceled)}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		req := httptest.NewRequest(http.MethodGet, "/rooms/abcDEF12345/messages", nil).WithContext(ctx)
		req.SetPathValue("public_id", "abcDEF12345")
		rec := httptest.NewRecorder()

		h.HandleGetRoomMessages(rec, req)

		if rec.Code != httpx.StatusClientClosedRequest {
			t.Errorf("status = %d, want %d", rec.Code, httpx.StatusClientClosedRequest)
		}
	})
	// 空房間：非 nil 的空 slice 會編成 []；不是 null（client 不用特別處理）
	t.Run("empty room returns empty array", func(t *testing.T) {
		db := &fakeDBStore{room: model.Room{ID: 9}, msgs: []model.Message{}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "abcDEF12345")

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusOK)
		}
		if got := strings.TrimSpace(rec.Body.String()); got != "[]" {
			t.Errorf("body = %q, want []", got)
		}
	})
}

func TestHandleCreateRoomMessage(t *testing.T) {
	const userID = int64(7)

	t.Run("success passes path public id and returns 201", func(t *testing.T) {
		db := &fakeDBStore{createdMsg: model.Message{ID: 42, Content: "hi"}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, "abcDEF12345", contentBody("hi"))

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want %d (body: %q)", rec.Code, http.StatusCreated, rec.Body.String())
		}
		if db.gotMsgRoomPublic != "abcDEF12345" || db.gotMsgUserID != userID {
			t.Errorf("CreateMessage got (%q, %d), want (abcDEF12345, %d)", db.gotMsgRoomPublic, db.gotMsgUserID, userID)
		}
	})
	t.Run("room not found returns 404 and does not publish", func(t *testing.T) {
		redis := &fakeRedis{}
		h := newTestMessageHandler(&fakeDBStore{createMsgErr: model.ErrRoomNotFound}, redis, &fakeRateLimiter{})

		rec := serveCreateRoomMessage(t, h, userID, "zzzZZZ99999", contentBody("hi"))

		if rec.Code != http.StatusNotFound {
			t.Errorf("status = %d, want %d", rec.Code, http.StatusNotFound)
		}
		if len(redis.published) != 0 {
			t.Error("published despite failed save")
		}
	})
}

func TestCreateMessageRateLimit(t *testing.T) {
	const userID = int64(7)
	burstKey := usecase.MessageBurstRule.Key(strconv.FormatInt(userID, 10))
	sustainKey := usecase.MessageSustainRule.Key(strconv.FormatInt(userID, 10))

	cases := []struct {
		name           string
		limiter        *fakeRateLimiter
		wantStatus     int
		wantRetryAfter string
		wantSaved      bool
	}{
		{"burst blocked", &fakeRateLimiter{blockKey: burstKey, retryAfter: time.Second}, http.StatusTooManyRequests, "1", false},
		{"sustain blocked", &fakeRateLimiter{blockKey: sustainKey, retryAfter: 8 * time.Second}, http.StatusTooManyRequests, "8", false},
		// 兩條都擋：Retry-After 取比較長的
		{"both blocked uses longer retry after", &fakeRateLimiter{blocks: map[string]time.Duration{burstKey: time.Second, sustainKey: 8 * time.Second}}, http.StatusTooManyRequests, "8", false},
		// limiter 壞掉 fail open：照常存
		{"limiter error fails open", &fakeRateLimiter{err: errors.New("redis down")}, http.StatusCreated, "", true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			db := &fakeDBStore{}
			h := newTestMessageHandler(db, &fakeRedis{}, tc.limiter)

			rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("hi"))

			if rec.Code != tc.wantStatus {
				t.Errorf("status = %d, want %d", rec.Code, tc.wantStatus)
			}
			if got := rec.Header().Get("Retry-After"); got != tc.wantRetryAfter {
				t.Errorf("Retry-After = %q, want %q", got, tc.wantRetryAfter)
			}
			if db.createMsgCalled != tc.wantSaved {
				t.Errorf("saved = %v, want %v", db.createMsgCalled, tc.wantSaved)
			}
			// 兩條規則都要問過，key 是 user id
			if !slices.Equal(tc.limiter.allowKeys, []string{burstKey, sustainKey}) {
				t.Errorf("allow keys = %v, want [%s %s]", tc.limiter.allowKeys, burstKey, sustainKey)
			}
		})
	}
}

// shadow ban：被 ban 的作者照常拿 201 和同樣的 body、一樣吃限流，只是不廣播
func TestCreateMessageBannedAuthorGets201WithoutPublish(t *testing.T) {
	const userID = int64(7)
	uid, name := userID, "Jay"
	msg := model.Message{ID: 42, UserID: &uid, Username: &name, Content: "哈哈", CreatedAt: time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)}

	run := func(banned bool, limiter *fakeRateLimiter) (*httptest.ResponseRecorder, *fakeRedis, *fakeDBStore) {
		db := &fakeDBStore{createdMsg: msg, createBanned: banned}
		redis := &fakeRedis{}
		h := newTestMessageHandler(db, redis, limiter)
		return serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("哈哈")), redis, db
	}

	okRec, okRedis, _ := run(false, &fakeRateLimiter{})
	banRec, banRedis, banDB := run(true, &fakeRateLimiter{})

	if banRec.Code != http.StatusCreated {
		t.Fatalf("banned author status = %d, want 201 (body %q)", banRec.Code, banRec.Body.String())
	}
	if banRec.Body.String() != okRec.Body.String() {
		t.Errorf("banned body = %q, differs from normal %q", banRec.Body.String(), okRec.Body.String())
	}
	if len(okRedis.published) != 1 {
		t.Errorf("non-banned author published %d, want 1", len(okRedis.published))
	}
	if len(banRedis.published) != 0 {
		t.Errorf("banned author published %q, want nothing", banRedis.published)
	}
	if !banDB.createMsgCalled {
		t.Error("banned author's message was not stored")
	}

	// 限流對被 ban 的人一樣有效
	limiter := &fakeRateLimiter{blockKey: usecase.MessageBurstRule.Key(strconv.FormatInt(userID, 10)), retryAfter: time.Second}
	rec, _, _ := run(true, limiter)
	if rec.Code != http.StatusTooManyRequests {
		t.Errorf("rate-limited banned author status = %d, want 429", rec.Code)
	}
}

// 發彈幕的限流規則鎖住：burst 3 次 / 1 秒、sustain 20 次 / 10 秒；兩條都問 limiter，key 是 user id
func TestCreateMessageRateLimitRules(t *testing.T) {
	const userID = int64(7)
	if usecase.MessageBurstRule.Limit != 3 || usecase.MessageBurstRule.Window != time.Second {
		t.Errorf("burst rule = %d / %v, want 3 / 1s", usecase.MessageBurstRule.Limit, usecase.MessageBurstRule.Window)
	}
	if usecase.MessageSustainRule.Limit != 20 || usecase.MessageSustainRule.Window != 10*time.Second {
		t.Errorf("sustain rule = %d / %v, want 20 / 10s", usecase.MessageSustainRule.Limit, usecase.MessageSustainRule.Window)
	}

	limiter := &fakeRateLimiter{}
	h := newTestMessageHandler(&fakeDBStore{}, &fakeRedis{}, limiter)

	rec := serveCreateRoomMessage(t, h, userID, model.LegacyRoomPublicID, contentBody("hi"))

	if rec.Code != http.StatusCreated {
		t.Fatalf("status = %d, want 201", rec.Code)
	}
	id := strconv.FormatInt(userID, 10)
	if want := []string{usecase.MessageBurstRule.Key(id), usecase.MessageSustainRule.Key(id)}; !slices.Equal(limiter.allowKeys, want) {
		t.Errorf("allow keys = %v, want %v", limiter.allowKeys, want)
	}
	if want := []int{3, 20}; !slices.Equal(limiter.allowLimits, want) {
		t.Errorf("limits passed to limiter = %v, want %v", limiter.allowLimits, want)
	}
}

func TestHandleCreateRoomMessageIdempotencyKey(t *testing.T) {
	const userID = int64(7)
	const validKey = "11111111-2222-3333-4444-555555555555"
	serve := func(h *MessageHandler, key string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodPost, "/rooms/"+model.LegacyRoomPublicID+"/messages", strings.NewReader(contentBody("hi")))
		req.SetPathValue("public_id", model.LegacyRoomPublicID)
		if key != "" {
			req.Header.Set("Idempotency-Key", key)
		}
		return serveAuthed(t, http.HandlerFunc(h.HandleCreateRoomMessage), userID, req)
	}

	t.Run("no header: use case gets empty key, plain create path", func(t *testing.T) {
		db := &fakeDBStore{createdMsg: model.Message{ID: 1, Content: "hi"}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, "")

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want 201 (body %q)", rec.Code, rec.Body.String())
		}
		if !db.createMsgCalled || db.keyedCalled || db.findCalled {
			t.Errorf("create %v / keyed %v / find %v, want plain create only", db.createMsgCalled, db.keyedCalled, db.findCalled)
		}
	})

	t.Run("invalid header: 400 invalid_idempotency_key and nothing called", func(t *testing.T) {
		for _, bad := range []string{"not-a-uuid", "11111111222233334444555555555555", "11111111-2222-3333-4444-55555555555g", validKey + "0"} {
			db := &fakeDBStore{}
			h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

			rec := serve(h, bad)

			if rec.Code != http.StatusBadRequest {
				t.Errorf("key %q: status = %d, want 400", bad, rec.Code)
			}
			if !strings.Contains(rec.Body.String(), "invalid_idempotency_key") {
				t.Errorf("key %q: body = %q, want code invalid_idempotency_key", bad, rec.Body.String())
			}
			if db.createMsgCalled || db.keyedCalled || db.findCalled {
				t.Errorf("key %q: store called, want use case not reached", bad)
			}
		}
	})

	t.Run("valid header is passed through to the keyed path", func(t *testing.T) {
		db := &fakeDBStore{createdMsg: model.Message{ID: 1, Content: "hi"}}
		h := newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{})

		rec := serve(h, validKey)

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want 201 (body %q)", rec.Code, rec.Body.String())
		}
		if db.gotFindKey != validKey || db.gotKeyedKey != validKey || db.createMsgCalled {
			t.Errorf("find key %q / keyed key %q / plain create %v, want key passed through", db.gotFindKey, db.gotKeyedKey, db.createMsgCalled)
		}
	})

	t.Run("replay returns 201 with the original message and does not publish", func(t *testing.T) {
		db := &fakeDBStore{findFound: true, findMsg: model.Message{ID: 501, Content: "hi"}}
		redis := &fakeRedis{}
		h := newTestMessageHandler(db, redis, &fakeRateLimiter{})

		rec := serve(h, validKey)

		if rec.Code != http.StatusCreated {
			t.Fatalf("status = %d, want 201", rec.Code)
		}
		var got model.Message
		if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || got.ID != 501 {
			t.Errorf("body = %q (err %v), want original message 501", rec.Body.String(), err)
		}
		if len(redis.published) != 0 {
			t.Errorf("published %d, want 0 on replay", len(redis.published))
		}
	})
}

// WS 廣播的 JSON：有 key 時帶 idempotency_key，沒有時整個欄位省略
func TestMessageJSONIdempotencyKey(t *testing.T) {
	withKey, _ := json.Marshal(wsEnvelope{Type: wsTypeMessage, Payload: model.Message{ID: 1, IdempotencyKey: "k-1"}})
	if !strings.Contains(string(withKey), `"idempotency_key":"k-1"`) {
		t.Errorf("envelope = %s, want idempotency_key", withKey)
	}
	without, _ := json.Marshal(wsEnvelope{Type: wsTypeMessage, Payload: model.Message{ID: 1}})
	if strings.Contains(string(without), "idempotency_key") {
		t.Errorf("envelope = %s, want no idempotency_key", without)
	}
}

func TestGetRoomMessagesHasMoreHeader(t *testing.T) {
	serve := func(db *fakeDBStore, query string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/rooms/abcDEF12345/messages?"+query, nil)
		req.SetPathValue("public_id", "abcDEF12345")
		rec := httptest.NewRecorder()
		newTestMessageHandler(db, &fakeRedis{}, &fakeRateLimiter{}).HandleGetRoomMessages(rec, req)
		return rec
	}

	for _, query := range []string{"", "after=5", "before=5"} {
		for _, hasMore := range []bool{true, false} {
			rec := serve(&fakeDBStore{room: model.Room{ID: 9}, cursorInRoom: true, msgs: []model.Message{}, hasMore: hasMore}, query)

			// Result() 是寫出 body 那一刻的 header：之後才 Set 的不會出現
			want := strconv.FormatBool(hasMore)
			if got := rec.Result().Header.Get("Has-More"); rec.Code != http.StatusOK || got != want {
				t.Errorf("?%s: status %d Has-More %q, want 200 %q", query, rec.Code, got, want)
			}
			if got := strings.TrimSpace(rec.Body.String()); got != "[]" {
				t.Errorf("?%s: body = %q, want []", query, got)
			}
		}
	}

	errorCases := []struct {
		name   string
		db     *fakeDBStore
		query  string
		status int
	}{
		{"malformed cursor", &fakeDBStore{}, "after=x", http.StatusBadRequest},
		{"cursor not in room", &fakeDBStore{room: model.Room{ID: 9}}, "after=5", http.StatusBadRequest},
		{"room not found", &fakeDBStore{getRoomErr: model.ErrRoomNotFound}, "", http.StatusNotFound},
		{"query error", &fakeDBStore{room: model.Room{ID: 9}, err: errors.New("db down")}, "", http.StatusInternalServerError},
	}
	for _, tc := range errorCases {
		t.Run(tc.name, func(t *testing.T) {
			rec := serve(tc.db, tc.query)

			if rec.Code != tc.status {
				t.Fatalf("status = %d, want %d", rec.Code, tc.status)
			}
			if got, ok := rec.Result().Header["Has-More"]; ok {
				t.Errorf("Has-More = %q, want absent", got)
			}
		})
	}
}
