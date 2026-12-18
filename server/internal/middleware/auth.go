package middleware

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/jay41chen/danmaku/server/internal/httpx"
)

var (
	errMissingAuthorization = errors.New("missing Authorization header")
	errNotBearer            = errors.New("authorization header is not a Bearer token")
	errEmptyBearerToken     = errors.New("empty bearer token")
)

// handler 只需要「能驗 access token」：*auth.TokenIssuer 不用宣告就自動符合
type AccessTokenParser interface {
	ParseAccessToken(token string) (int64, error)
}

// context key 用自己的 type：別的 package 的 key 就算字串一樣也不會撞
type userIDKey struct{}

// RequireAuth 驗 Authorization: Bearer <access token>，通過才進 next，並把 user id 放進 context
// 失敗一律用 httpx.WriteUnauthorized
func RequireAuth(tokens AccessTokenParser) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			token, err := bearerToken(r)
			if err != nil {
				httpx.WriteUnauthorized(w)
				return
			}
			userID, err := tokens.ParseAccessToken(token)
			if err != nil {
				httpx.WriteUnauthorized(w)
				return
			}
			ctx := withUserID(r.Context(), userID)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

// OptionalAuth 讓「登入與否都能進」的 route 順便認出登入者：有帶合法 token 就把 user id 放進 context，沒帶 Authorization 就原樣放行
// 帶了但格式錯或 token 驗不過 → httpx.WriteUnauthorized（同 RequireAuth）
// tokens 是驗 access token 的依賴；回傳值是包住 next 的 middleware
func OptionalAuth(tokens AccessTokenParser) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			token, err := bearerToken(r)
			if err != nil {
				if errors.Is(err, errMissingAuthorization) {
					// 沒帶 token，視為訪客
					next.ServeHTTP(w, r)
				} else {
					// 帶了但壞掉（不是 Bearer、token 是空的）不當訪客：回 401，client 才會去 refresh
					httpx.WriteUnauthorized(w)
				}
				return
			}
			userID, err := tokens.ParseAccessToken(token)
			if err != nil {
				// token 無效或過期也回 401：當成訪客的話，被 ban 的人 token 剛過期那次進房，自己的訊息又會被濾掉
				httpx.WriteUnauthorized(w)
				return
			}
			ctx := withUserID(r.Context(), userID)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

func bearerToken(r *http.Request) (string, error) {
	auth := r.Header.Get("Authorization")
	if auth == "" {
		return "", errMissingAuthorization
	}

	// The scheme is case-insensitive per RFC 6750 / RFC 7235
	const prefix = "bearer "
	if len(auth) < len(prefix) || !strings.EqualFold(auth[:len(prefix)], prefix) {
		return "", errNotBearer
	}

	token := strings.TrimSpace(auth[len(prefix):])
	if token == "" {
		return "", errEmptyBearerToken
	}
	return token, nil
}

func withUserID(ctx context.Context, userID int64) context.Context {
	return context.WithValue(ctx, userIDKey{}, userID)
}

// 取出 RequireAuth 放進去的 user id；沒經過 RequireAuth 的 request 回 (0, false)
func UserIDFromContext(ctx context.Context) (int64, bool) {
	id, ok := ctx.Value(userIDKey{}).(int64)
	return id, ok
}
