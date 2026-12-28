package config

import (
	"log/slog"
	"reflect"
	"strings"
	"testing"

	"github.com/jay41chen/danmaku/server/internal/auth"
)

var validSecret = strings.Repeat("k", auth.MinSecretLength)

func TestLoad(t *testing.T) {
	t.Run("unset optional values use defaults", func(t *testing.T) {
		cfg, err := Load(fakeEnv(map[string]string{"JWT_SECRET": validSecret}))

		if err != nil {
			t.Fatalf("Load() error = %v, want nil", err)
		}
		want := Config{
			Port:           defaultPort,
			MetricsPort:    "9091",
			DatabaseURL:    defaultDatabaseURL,
			RedisURL:       defaultRedisURL,
			CORSOrigins:    []string{"*"},
			ClientIPHeader: "",
			JWTSecret:      validSecret,
			// 預設不推 metrics
			MetricsPushEndpoint: "",
			// 鎖住預設值：不設這些 env 時 production 行為不變
			LogLevel:          slog.LevelInfo,
			WSMaxClients:      100,
			WSMaxClientsPerIP: 10,
			APIRatePerIP:      20,
			APIBurstPerIP:     100,
			LoadtestTimingLog: false,
			// 預設不開 captcha
			TurnstileSiteKey:   "",
			TurnstileSecretKey: "",
		}
		assertConfig(t, cfg, want)
	})

	t.Run("set values are used", func(t *testing.T) {
		cfg, err := Load(fakeEnv(map[string]string{
			"PORT":             "9000",
			"METRICS_PORT":     "9100",
			"DATABASE_URL":     "postgres://u:p@db:5432/x",
			"REDIS_URL":        "redis://cache:6379",
			"CORS_ORIGINS":     "https://a.com,http://localhost:5173",
			"CLIENT_IP_HEADER": "X-Real-IP",
			"JWT_SECRET":       validSecret,

			"WS_MAX_CLIENTS":        "6000",
			"WS_MAX_CLIENTS_PER_IP": "500",
			"LOADTEST_TIMING_LOG":   "1",
			"API_RATE_PER_IP":       "5000",
			"API_BURST_PER_IP":      "9000",

			"OTEL_EXPORTER_OTLP_ENDPOINT": "https://otlp.example.com/otlp",

			"TURNSTILE_SITE_KEY":   "site-key",
			"TURNSTILE_SECRET_KEY": "secret-key",
		}))

		if err != nil {
			t.Fatalf("Load() error = %v, want nil", err)
		}
		want := Config{
			LogLevel:          slog.LevelInfo,
			WSMaxClients:      6000,
			WSMaxClientsPerIP: 500,
			APIRatePerIP:      5000,
			APIBurstPerIP:     9000,
			LoadtestTimingLog: true,
			Port:              "9000",
			MetricsPort:       "9100",
			DatabaseURL:       "postgres://u:p@db:5432/x",
			RedisURL:          "redis://cache:6379",
			CORSOrigins:       []string{"https://a.com", "http://localhost:5173"},
			ClientIPHeader:    "X-Real-IP",
			JWTSecret:         validSecret,

			MetricsPushEndpoint: "https://otlp.example.com/otlp",

			TurnstileSiteKey:   "site-key",
			TurnstileSecretKey: "secret-key",
		}
		assertConfig(t, cfg, want)
	})
}

func TestLoadLogLevel(t *testing.T) {
	cases := []struct {
		raw  string
		want slog.Level
	}{
		{"", slog.LevelInfo},
		{"debug", slog.LevelDebug},
		{"WARN", slog.LevelWarn},
	}
	for _, tc := range cases {
		t.Run("LOG_LEVEL="+tc.raw, func(t *testing.T) {
			cfg, err := Load(fakeEnv(map[string]string{"JWT_SECRET": validSecret, "LOG_LEVEL": tc.raw}))

			if err != nil {
				t.Fatalf("Load() error = %v, want nil", err)
			}
			if cfg.LogLevel != tc.want {
				t.Errorf("LogLevel = %v, want %v", cfg.LogLevel, tc.want)
			}
		})
	}
}

// 每個錯誤訊息都要帶 env 名稱：看 log 的人才知道要去改哪一個
func TestLoadErrors(t *testing.T) {
	cases := []struct {
		name      string
		env       map[string]string
		wantInErr []string
	}{
		{"jwt secret missing", map[string]string{}, []string{"JWT_SECRET"}},
		{"jwt secret too short", map[string]string{"JWT_SECRET": "short-s3kr1t"}, []string{"JWT_SECRET"}},
		{"ws max clients zero", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS": "0"}, []string{"WS_MAX_CLIENTS"}},
		{"ws max clients negative", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS": "-5"}, []string{"WS_MAX_CLIENTS"}},
		{"ws max clients not a number", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS": "many"}, []string{"WS_MAX_CLIENTS"}},
		{"ws max clients decimal", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS": "1.5"}, []string{"WS_MAX_CLIENTS"}},
		{"ws max clients too large", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS": "99999999999"}, []string{"WS_MAX_CLIENTS"}},
		{"ws max clients per ip zero", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS_PER_IP": "0"}, []string{"WS_MAX_CLIENTS_PER_IP"}},
		{"ws max clients per ip negative", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS_PER_IP": "-5"}, []string{"WS_MAX_CLIENTS_PER_IP"}},
		{"ws max clients per ip not a number", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS_PER_IP": "many"}, []string{"WS_MAX_CLIENTS_PER_IP"}},
		{"ws max clients per ip decimal", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS_PER_IP": "1.5"}, []string{"WS_MAX_CLIENTS_PER_IP"}},
		{"ws max clients per ip too large", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS_PER_IP": "99999999999"}, []string{"WS_MAX_CLIENTS_PER_IP"}},
		{"api rate per ip zero", map[string]string{"JWT_SECRET": validSecret, "API_RATE_PER_IP": "0"}, []string{"API_RATE_PER_IP"}},
		{"api rate per ip negative", map[string]string{"JWT_SECRET": validSecret, "API_RATE_PER_IP": "-5"}, []string{"API_RATE_PER_IP"}},
		{"api rate per ip not a number", map[string]string{"JWT_SECRET": validSecret, "API_RATE_PER_IP": "many"}, []string{"API_RATE_PER_IP"}},
		{"api rate per ip decimal", map[string]string{"JWT_SECRET": validSecret, "API_RATE_PER_IP": "1.5"}, []string{"API_RATE_PER_IP"}},
		{"api rate per ip too large", map[string]string{"JWT_SECRET": validSecret, "API_RATE_PER_IP": "99999999999"}, []string{"API_RATE_PER_IP"}},
		{"api burst per ip zero", map[string]string{"JWT_SECRET": validSecret, "API_BURST_PER_IP": "0"}, []string{"API_BURST_PER_IP"}},
		{"api burst per ip negative", map[string]string{"JWT_SECRET": validSecret, "API_BURST_PER_IP": "-5"}, []string{"API_BURST_PER_IP"}},
		{"api burst per ip not a number", map[string]string{"JWT_SECRET": validSecret, "API_BURST_PER_IP": "many"}, []string{"API_BURST_PER_IP"}},
		{"api burst per ip decimal", map[string]string{"JWT_SECRET": validSecret, "API_BURST_PER_IP": "1.5"}, []string{"API_BURST_PER_IP"}},
		{"api burst per ip too large", map[string]string{"JWT_SECRET": validSecret, "API_BURST_PER_IP": "99999999999"}, []string{"API_BURST_PER_IP"}},
		{"log level invalid", map[string]string{"JWT_SECRET": validSecret, "LOG_LEVEL": "verbose"}, []string{"LOG_LEVEL"}},
		{"timing log not a bool", map[string]string{"JWT_SECRET": validSecret, "LOADTEST_TIMING_LOG": "maybe"}, []string{"LOADTEST_TIMING_LOG"}},
		{"reports every invalid load test setting at once", map[string]string{"JWT_SECRET": validSecret, "WS_MAX_CLIENTS": "0", "LOADTEST_TIMING_LOG": "x"},
			[]string{"WS_MAX_CLIENTS", "LOADTEST_TIMING_LOG"}},
		{"invalid cors origins", map[string]string{"JWT_SECRET": validSecret, "CORS_ORIGINS": "https://a.com/path"}, []string{"CORS_ORIGINS"}},
		{"metrics port not a number", map[string]string{"JWT_SECRET": validSecret, "METRICS_PORT": "metrics"}, []string{"METRICS_PORT"}},
		{"metrics port zero", map[string]string{"JWT_SECRET": validSecret, "METRICS_PORT": "0"}, []string{"METRICS_PORT"}},
		{"metrics port too large", map[string]string{"JWT_SECRET": validSecret, "METRICS_PORT": "65536"}, []string{"METRICS_PORT"}},
		{"metrics port equals port", map[string]string{"JWT_SECRET": validSecret, "PORT": "9000", "METRICS_PORT": "9000"}, []string{"METRICS_PORT", "PORT"}},
		{"metrics port equals default port", map[string]string{"JWT_SECRET": validSecret, "METRICS_PORT": "8080"}, []string{"METRICS_PORT"}},
		{"port equals default metrics port", map[string]string{"JWT_SECRET": validSecret, "PORT": "9091"}, []string{"METRICS_PORT"}},
		{"metrics port error reported with others", map[string]string{"METRICS_PORT": "0"}, []string{"METRICS_PORT", "JWT_SECRET"}},
		{"push endpoint without scheme", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "otlp.example.com/otlp"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint wrong scheme", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "grpc://otlp.example.com"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint without host", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "https:///otlp"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint with only a port", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "http://:4318"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint unparsable", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "https://otlp.example.com/%zz"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint with user info", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "https://user:pw@otlp.example.com"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint with query", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "https://otlp.example.com/otlp?a=1"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint with empty query", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "https://otlp.example.com/otlp?"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint with fragment", map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": "https://otlp.example.com/otlp#a"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT"}},
		{"push endpoint error reported with others", map[string]string{"OTEL_EXPORTER_OTLP_ENDPOINT": "nope"}, []string{"OTEL_EXPORTER_OTLP_ENDPOINT", "JWT_SECRET"}},
		// 一次回報全部：不能遇到第一個錯就 return
		{"reports all errors at once", map[string]string{"CORS_ORIGINS": "https://a.com/path"}, []string{"JWT_SECRET", "CORS_ORIGINS"}},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := Load(fakeEnv(tc.env))

			if err == nil {
				t.Fatalf("Load() error = nil, want error containing %q", tc.wantInErr)
			}
			for _, s := range tc.wantInErr {
				if !strings.Contains(err.Error(), s) {
					t.Errorf("error = %q, want it to contain %q", err, s)
				}
			}
		})
	}

	// 錯誤會被印進 log：只能說長度不夠，不能帶出 secret 本身
	t.Run("error does not leak jwt secret", func(t *testing.T) {
		_, err := Load(fakeEnv(map[string]string{"JWT_SECRET": "short-s3kr1t"}))

		if err == nil || strings.Contains(err.Error(), "s3kr1t") {
			t.Errorf("error = %v, want error without the secret", err)
		}
	})

	t.Run("error does not echo push endpoint", func(t *testing.T) {
		// 兩種失敗路徑：parse 得過但沒有 scheme、parse 就失敗（url 的 error 會帶原字串）
		for _, raw := range []string{"glc_s3kr1t", "https://s3kr1t/%zz"} {
			_, err := Load(fakeEnv(map[string]string{"JWT_SECRET": validSecret, "OTEL_EXPORTER_OTLP_ENDPOINT": raw}))

			if err == nil || strings.Contains(err.Error(), "s3kr1t") {
				t.Errorf("error = %v, want error without the value", err)
			}
		}
	})
}

// 兩把 key 只設一個是啟動錯誤：訊息要指出缺哪個 env，而且不能帶出已設的值
func TestLoadTurnstileKeyPair(t *testing.T) {
	cases := []struct {
		set, missing string
	}{
		{"TURNSTILE_SITE_KEY", "TURNSTILE_SECRET_KEY"},
		{"TURNSTILE_SECRET_KEY", "TURNSTILE_SITE_KEY"},
	}
	for _, tc := range cases {
		t.Run("only "+tc.set, func(t *testing.T) {
			_, err := Load(fakeEnv(map[string]string{"JWT_SECRET": validSecret, tc.set: "s3kr1t-value"}))

			if err == nil || !strings.Contains(err.Error(), tc.missing+":") {
				t.Fatalf("Load() error = %v, want it to name %s", err, tc.missing)
			}
			if strings.Contains(err.Error(), "s3kr1t") {
				t.Errorf("error = %q, want it without the value", err)
			}
		})
	}
}

// 假的 getenv：從 map 查，沒有的 key 回空字串（跟 os.Getenv 一樣）
func fakeEnv(env map[string]string) func(string) string {
	return func(key string) string {
		return env[key]
	}
}

func assertConfig(t *testing.T, got, want Config) {
	t.Helper()
	// struct 裡只要有 slice 欄位就不能用 == 比（compile error，即使 slice 是 nil）：
	// slice 是「指向底層陣列 + 長度 + 容量」，Go 不替你決定 == 是比「同一塊記憶體」還是「內容一樣」
	// reflect.DeepEqual（標準庫）在執行時遞迴比內容：slice 逐個元素、map 逐個 key/value
	// 注意：
	//   - nil slice 跟空 slice（[]string{}）會被當成不一樣
	//   - 比較慢（執行時檢查型別），通常只在 test 用
	//   - 不相等時不會告訴你哪裡不一樣 → 錯誤訊息用 %+v 把兩邊都印出來
	// 只比一個 slice 的話用 slices.Equal 就好
	if !reflect.DeepEqual(got, want) {
		t.Errorf("Config = %+v, want %+v", got, want)
	}
}
