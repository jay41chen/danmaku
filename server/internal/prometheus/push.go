// 把 default registry 的 metrics 定時推到 OTLP endpoint（prod 是 Grafana Cloud）。/metrics 照舊可以 scrape，兩邊是同一份數字
package prometheus

import (
	"context"
	"fmt"
	"log/slog"
	"net/url"
	"time"

	bridge "go.opentelemetry.io/contrib/bridges/prometheus"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/exporters/otlp/otlpmetric/otlpmetrichttp"
	"go.opentelemetry.io/otel/sdk/metric"
	"go.opentelemetry.io/otel/sdk/resource"

	"github.com/jay41chen/danmaku/server/internal/randx"
)

// 跟函式庫的預設值一樣；明寫出來，看 code 就知道資料點的間隔
const pushInterval = 60 * time.Second

// 啟動時那一次推送最多等多久
// 只限制我們這條 goroutine 等多久，SDK 的推送本身可能更晚才結束
const firstPushTimeout = 10 * time.Second

// StartPush 開始定時推送。endpoint 是 OTLP 的 base URL（例如 .../otlp），要先由 config 檢查過格式。
// 啟動後立刻在背景推第一次。回傳的 stop 會停止推送，並在 ctx 到期前做最後一次推送
func StartPush(endpoint string) (stop func(context.Context) error, err error) {
	return startPush(endpoint, pushInterval)
}

// interval 拆成參數只是為了讓測試不用等 60 秒
func startPush(endpoint string, interval time.Duration) (func(context.Context) error, error) {
	metricsURL, err := url.JoinPath(endpoint, "/v1/metrics")
	if err != nil {
		// 不包原本的 error：它會帶出整個 endpoint
		return nil, fmt.Errorf("metrics push: invalid endpoint")
	}
	// 推送失敗只記 log，不能影響服務本身
	otel.SetErrorHandler(otel.ErrorHandlerFunc(func(err error) {
		slog.Warn("metrics push failed", "error", err)
	}))
	// 認證用的 OTEL_EXPORTER_OTLP_HEADERS 由函式庫自己從 env 讀，這裡不經手 token
	exporter, err := otlpmetrichttp.New(context.Background(), otlpmetrichttp.WithEndpointURL(metricsURL))
	if err != nil {
		return nil, fmt.Errorf("metrics push exporter: %w", err)
	}
	provider := metric.NewMeterProvider(
		metric.WithResource(resource.NewSchemaless(
			attribute.String("service.name", "danmaku-server"),
			// 每次啟動換一個 id：重啟後 counter 從 0 開始，部署期間又有兩台同時在跑，每個 process 要是自己的一條時間序列
			attribute.String("service.instance.id", randx.URLText(8)),
		)),
		metric.WithReader(metric.NewPeriodicReader(exporter,
			metric.WithInterval(interval),
			// bridge 預設讀 default gatherer，也就是 /metrics 那一份
			metric.WithProducer(bridge.NewMetricProducer()),
		)),
	)
	// 不等第一個 interval：第一分鐘內增加的 counter 如果第一次出現就是 1，alert 的 increase() 算不到
	// 開 goroutine：接收端沒回應時不能卡住啟動
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), firstPushTimeout)
		defer cancel()
		// ForceFlush 的錯誤只回傳、不會自己進 error handler，要自己交出去才有 log
		if err := provider.ForceFlush(ctx); err != nil {
			otel.Handle(err)
		}
	}()
	// Shutdown 會先推最後一次再關掉
	return provider.Shutdown, nil
}
