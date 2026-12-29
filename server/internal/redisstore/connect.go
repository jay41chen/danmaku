package redisstore

import (
	"errors"

	"github.com/redis/go-redis/v9"
)

var errInvalidURL = errors.New("invalid redis url: want redis:// or rediss://[[user]:password@]host[:port][/db-number], special characters in password must be percent-encoded")

// NewRedisStore 的 error 是不是重試也不會好：URL 寫錯，或 Redis 有回應但拒絕（密碼錯、DB 編號超出範圍）
// LOADING（還在載入資料）、連線數滿了、MASTERDOWN 和網路層的錯誤等一下就可能好
func IsPermanentConnectError(err error) bool {
	if errors.Is(err, errInvalidURL) {
		return true
	}
	var reply redis.Error
	if !errors.As(err, &reply) {
		return false
	}
	transient := redis.IsLoadingError(err) || redis.IsMaxClientsError(err) || redis.IsMasterDownError(err)
	return !transient
}
