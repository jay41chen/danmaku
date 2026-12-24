package prometheus

import (
	"testing"

	"github.com/prometheus/client_golang/prometheus"
)

// config/alert-rules.yml 的 RedisSlow 用 le="0.1" 的 bucket 算慢指令比例：
// 這個 bucket 不見的話 alert 不會報錯，只會算出錯的結果
func TestRedisCommandDurationHasAlertRuleBucket(t *testing.T) {
	RedisCommand("t-bucket", 0)

	families, err := prometheus.DefaultGatherer.Gather()
	if err != nil {
		t.Fatalf("gather: %v", err)
	}
	for _, f := range families {
		if f.GetName() != "redis_command_duration_seconds" {
			continue
		}
		for _, b := range f.GetMetric()[0].GetHistogram().GetBucket() {
			if b.GetUpperBound() == 0.1 {
				return
			}
		}
	}
	t.Error("redis_command_duration_seconds has no bucket with upper bound 0.1")
}
