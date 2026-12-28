// 啟動設定：集中讀 env、套預設值、檢查格式。設定錯誤一次全部回報
package config

import (
	"cmp"
	"errors"
	"fmt"
	"log/slog"
	"net/url"
	"strconv"
	"strings"

	"github.com/jay41chen/danmaku/server/internal/auth"
	"github.com/jay41chen/danmaku/server/internal/middleware"
)

// 沒設時的預設值：都是本機開發用的（docker-compose 對外的 port）
const (
	defaultPort        = "8080"
	defaultMetricsPort = "9091" // /metrics 專用，跟公開的 API 分開
	defaultDatabaseURL = "postgres://danmaku:danmaku@localhost:3192/danmaku"
	defaultRedisURL    = "redis://localhost:2907"

	// 預設值 = 沒有壓測時 production 的行為；WS_MAX_CLIENTS 只給壓測調整用
	DefaultWSMaxClients = 100
	// 每個 client IP 的 WS 連線上限。這個不只給壓測：很多人共用同一個出口 IP（公司、學校、CGNAT）時可以調高；
	// 壓測的連線全部來自同一個 IP，一定要調高
	DefaultWSMaxClientsPerIP = 10
	// 每個 client IP 的 HTTP request 上限（token bucket）：每秒補幾個、最多累積幾個
	// 壓測一定要調高：壓測的流量全部來自同一個 IP
	DefaultAPIRatePerIP  = 20
	DefaultAPIBurstPerIP = 100
	// 上限只是擋誤設
	maxPositiveSetting = 1_000_000
)

type Config struct {
	Port           string
	MetricsPort    string // 只開 /metrics 的內部 listener
	DatabaseURL    string
	RedisURL       string
	CORSOrigins    []string // 已經用 middleware.ParseOrigins 解析過
	ClientIPHeader string   // 空字串 = 用 RemoteAddr
	JWTSecret      string
	// OTLP 的 base URL；空字串 = 不推 metrics。認證的 OTEL_EXPORTER_OTLP_HEADERS 刻意不讀：函式庫自己從 env 讀，token 不經過 Config
	MetricsPushEndpoint string

	LogLevel          slog.Level // 沒設 = Info
	WSMaxClients      int        // 這台 server 的 WS 連線上限（Hub）
	WSMaxClientsPerIP int        // 每個 client IP 的 WS 連線上限（Hub）
	APIRatePerIP      int        // 每個 client IP 每秒補幾個 request 額度
	APIBurstPerIP     int        // 每個 client IP 最多累積幾個 request 額度
	LoadtestTimingLog bool       // 壓測用：每 5 秒 log 一行 DB 計時（見 internal/loadtiming），預設關

	// Turnstile 的兩把 key：都空 = captcha 功能關閉
	TurnstileSiteKey   string
	TurnstileSecretKey string
}

// 讀一個「正整數」env：沒設用預設值；不是整數、<= 0、超過上限都回 error（錯誤訊息帶 env 名稱，但不帶使用者輸入以外的東西）
func positiveIntEnv(getenv func(string) string, name string, def int) (int, error) {
	raw := getenv(name)
	if raw == "" {
		return def, nil
	}
	n, err := strconv.Atoi(raw)
	if err != nil || n <= 0 || n > maxPositiveSetting {
		return 0, fmt.Errorf("%s: want an integer between 1 and %d, got %q", name, maxPositiveSetting, raw)
	}
	return n, nil
}

// 讀一個 bool env（1 / true / 0 / false 等 strconv.ParseBool 接受的寫法）：沒設 = false，寫錯就 error，不默默當成 false
func boolEnv(getenv func(string) string, name string) (bool, error) {
	raw := getenv(name)
	if raw == "" {
		return false, nil
	}
	b, err := strconv.ParseBool(raw)
	if err != nil {
		return false, fmt.Errorf("%s: want a boolean (1, true, 0, false), got %q", name, raw)
	}
	return b, nil
}

// METRICS_PORT 不能跟 PORT 一樣：兩個 listener 搶同一個 port，而且分開 port 就是為了不讓 /metrics 公開
// 比數值不比字串："08080" 和 "8080" 是同一個 port
func validateMetricsPort(metricsPort, port string) error {
	n, err := strconv.Atoi(metricsPort)
	if err != nil || n < 1 || n > 65535 {
		return fmt.Errorf("METRICS_PORT: want an integer between 1 and 65535, got %q", metricsPort)
	}
	if p, err := strconv.Atoi(port); err == nil && p == n {
		return fmt.Errorf("METRICS_PORT: must differ from PORT (both are %d)", n)
	}
	return nil
}

// 格式不對的話函式庫不會報錯，會默默改推 localhost，所以在這裡擋
// 錯誤訊息不帶使用者輸入的值：有人可能把 token 貼錯欄位
func validateMetricsPushEndpoint(raw string) error {
	u, err := url.Parse(raw)
	// url.Parse 的 error 會帶出原字串，不能往外包
	// "#" 另外查：結尾只有 # 時 u.Fragment 是空的
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" ||
		u.User != nil || u.RawQuery != "" || u.ForceQuery || strings.Contains(raw, "#") {
		return errors.New("OTEL_EXPORTER_OTLP_ENDPOINT: want an http or https URL with a host and no user info, query or fragment")
	}
	return nil
}

// getenv 由呼叫端傳入：main 傳 os.Getenv，test 傳假的，config 本身不碰全域狀態
func Load(getenv func(string) string) (Config, error) {
	var errs []error
	// cmp.Or 的規則
	// 從左到右，回傳第一個「不是空的」參數；如果全部都是空的，就回傳空字串。
	port := cmp.Or(getenv("PORT"), defaultPort)
	metricsPort := cmp.Or(getenv("METRICS_PORT"), defaultMetricsPort)
	if err := validateMetricsPort(metricsPort, port); err != nil {
		errs = append(errs, err)
	}
	metricsPushEndpoint := getenv("OTEL_EXPORTER_OTLP_ENDPOINT")
	if metricsPushEndpoint != "" {
		if err := validateMetricsPushEndpoint(metricsPushEndpoint); err != nil {
			errs = append(errs, err)
		}
	}
	dbURL := cmp.Or(getenv("DATABASE_URL"), defaultDatabaseURL)
	redisURL := cmp.Or(getenv("REDIS_URL"), defaultRedisURL)
	clientIPHeader := cmp.Or(getenv("CLIENT_IP_HEADER"))
	// cors origin要走parser檢查一下
	corsOrigin := cmp.Or(getenv("CORS_ORIGINS"))
	validOrigins, err := middleware.ParseOrigins(corsOrigin)
	if err != nil {
		errs = append(errs, fmt.Errorf("CORS_ORIGINS: %w", err))
	}
	// jwt secret要檢查長度
	jwtSecret := cmp.Or(getenv("JWT_SECRET"))
	if err := auth.ValidateJWTSecretLength(jwtSecret); err != nil {
		errs = append(errs, fmt.Errorf("JWT_SECRET: %w", err))
	}

	// 只設一個多半是漏設；錯誤訊息只帶 env 名稱，不帶值
	turnstileSiteKey := getenv("TURNSTILE_SITE_KEY")
	turnstileSecretKey := getenv("TURNSTILE_SECRET_KEY")
	if turnstileSiteKey != "" && turnstileSecretKey == "" {
		errs = append(errs, errors.New("TURNSTILE_SECRET_KEY: required when TURNSTILE_SITE_KEY is set"))
	}
	if turnstileSiteKey == "" && turnstileSecretKey != "" {
		errs = append(errs, errors.New("TURNSTILE_SITE_KEY: required when TURNSTILE_SECRET_KEY is set"))
	}

	logLevel := slog.LevelInfo
	if raw := getenv("LOG_LEVEL"); raw != "" {
		if err := logLevel.UnmarshalText([]byte(raw)); err != nil {
			errs = append(errs, fmt.Errorf("LOG_LEVEL: want one of DEBUG, INFO, WARN, ERROR, got %q", raw))
		}
	}

	wsMaxClients, err := positiveIntEnv(getenv, "WS_MAX_CLIENTS", DefaultWSMaxClients)
	if err != nil {
		errs = append(errs, err)
	}
	wsMaxClientsPerIP, err := positiveIntEnv(getenv, "WS_MAX_CLIENTS_PER_IP", DefaultWSMaxClientsPerIP)
	if err != nil {
		errs = append(errs, err)
	}
	apiRatePerIP, err := positiveIntEnv(getenv, "API_RATE_PER_IP", DefaultAPIRatePerIP)
	if err != nil {
		errs = append(errs, err)
	}
	apiBurstPerIP, err := positiveIntEnv(getenv, "API_BURST_PER_IP", DefaultAPIBurstPerIP)
	if err != nil {
		errs = append(errs, err)
	}
	timingLog, err := boolEnv(getenv, "LOADTEST_TIMING_LOG")
	if err != nil {
		errs = append(errs, err)
	}

	if err := errors.Join(errs...); err != nil {
		return Config{}, err
	}
	return Config{
		Port:           port,
		MetricsPort:    metricsPort,
		DatabaseURL:    dbURL,
		RedisURL:       redisURL,
		ClientIPHeader: clientIPHeader,
		CORSOrigins:    validOrigins,
		JWTSecret:      jwtSecret,

		MetricsPushEndpoint: metricsPushEndpoint,

		LogLevel:          logLevel,
		WSMaxClients:      wsMaxClients,
		WSMaxClientsPerIP: wsMaxClientsPerIP,
		APIRatePerIP:      apiRatePerIP,
		APIBurstPerIP:     apiBurstPerIP,
		LoadtestTimingLog: timingLog,

		TurnstileSiteKey:   turnstileSiteKey,
		TurnstileSecretKey: turnstileSecretKey,
	}, nil
}
