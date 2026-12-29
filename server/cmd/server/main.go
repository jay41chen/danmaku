package main

import (
	"context"
	"log"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/jay41chen/danmaku/server/internal/auth"
	"github.com/jay41chen/danmaku/server/internal/config"
	"github.com/jay41chen/danmaku/server/internal/handler"
	"github.com/jay41chen/danmaku/server/internal/hibp"
	"github.com/jay41chen/danmaku/server/internal/httpx"
	"github.com/jay41chen/danmaku/server/internal/loadtiming"
	logging "github.com/jay41chen/danmaku/server/internal/logging"
	middleware "github.com/jay41chen/danmaku/server/internal/middleware"
	"github.com/jay41chen/danmaku/server/internal/model"
	"github.com/jay41chen/danmaku/server/internal/pgstore"
	metrics "github.com/jay41chen/danmaku/server/internal/prometheus"
	"github.com/jay41chen/danmaku/server/internal/ratelimit"
	"github.com/jay41chen/danmaku/server/internal/redisstore"
	"github.com/jay41chen/danmaku/server/internal/supervise"
	"github.com/jay41chen/danmaku/server/internal/turnstile"
	"github.com/jay41chen/danmaku/server/internal/usecase"
	"github.com/jay41chen/danmaku/server/internal/ws"

	"github.com/prometheus/client_golang/prometheus/promhttp"
)

const accessTokenTTL = time.Hour

// 多久清一次 per-IP 限流裡已經補滿的 bucket
const ipLimiterSweepInterval = time.Minute

// 讀一個 request（header + body）的上限：body 只送一半的連線不能一直佔著，關機時會卡住整個排空
const publicReadTimeout = 5 * time.Second

// keep-alive 連線閒置多久才關：不設的話會沿用 ReadTimeout
const publicIdleTimeout = 120 * time.Second

// 不讓只送一半 header 的連線一直佔著 metrics listener
const metricsReadHeaderTimeout = 5 * time.Second

// 整個關機流程的時間上限
const shutdownTimeout = 10 * time.Second

// 關機時移除 Redis 裡在線成員最多等多久；排空 request 和關 WS 連線要留這麼多時間給它
const presenceStopTimeout = 1 * time.Second

// 關機時最後一次 metrics 推送最多等多久：接收端沒回應時不能把整個關機時間吃掉；排空 request 和關 WS 連線也要留這麼多時間給它
const metricsPushStopTimeout = 3 * time.Second

// logger 在讀 config 之前就要建好（config 錯誤本身也要能 log），所以 level 用 LevelVar：
// 先用預設的 Info，config.Load 成功後再 Set 成 LOG_LEVEL 的值
var logLevel = new(slog.LevelVar)

func main() {
	initApp()
	// 設定：只讀 env + 檢查，沒有副作用；設錯就在這裡停，不會先連 DB、跑 migration
	cfg, err := config.Load(os.Getenv)
	if err != nil {
		slog.Error("invalid config", "error", err)
		os.Exit(1)
	}
	logLevel.Set(cfg.LogLevel)
	logClientIPHeader(cfg.ClientIPHeader)
	logLoadtestSettings(cfg)
	tokens := initTokenIssuer(cfg.JWTSecret)

	db := initDatabase(cfg.DatabaseURL)
	redis := initRedis(cfg.RedisURL)

	roomUseCase := usecase.NewRoomUseCase(db, redis)
	// 逾時在 hibp client 裡面用 context 控制，http.Client 不另外設
	leakChecker := hibp.NewClient(&http.Client{}, hibp.DefaultBaseURL)
	authUseCase := usecase.NewAuthUseCase(db, redis, tokens, leakChecker, captchaVerifierFor(cfg.TurnstileSecretKey)) // WS auth frame 和 auth handler 共用

	// RedisStore 同時實作 Pub/Sub 和限流器（use case 的 limiter），同一條連線共用
	wsHandler := handler.NewWebsocketHandler(redis, roomUseCase, authUseCase, tokens, handler.WithMaxClients(cfg.WSMaxClients), handler.WithMaxClientsPerIP(cfg.WSMaxClientsPerIP))
	msgDeps := messageDepsFor(db, redis, cfg.LoadtestTimingLog)
	// 訊息和 user_hidden 的廣播共用同一個 ResyncPublisher：每台 server 只有一份 pending map
	resyncPub := handler.NewResyncPublisher(msgDeps.publisher)
	messageHandler := handler.NewMessageHandler(usecase.NewMessageUseCase(msgDeps.store, handler.NewMessageNotifier(resyncPub), msgDeps.limiter))
	mux := http.NewServeMux()
	registerRoutes(mux, tokens, appHandlers{
		messages: messageHandler,
		rooms:    handler.NewRoomHandler(roomUseCase),
		roles:    handler.NewRoleHandler(usecase.NewRoleUseCase(db, handler.NewRoomNotifier(resyncPub))),
		health:   handler.NewHealthHandler(db, redis),
		auth:     handler.NewAuthHandler(authUseCase, cfg.TurnstileSiteKey),
		ws:       wsHandler,
	})
	// 全站共用的 worker，依「能不能安全重啟」選策略（ADR 0023）：
	// - Broadcast 用 Escalate（第一次 panic 就讓 process 掛掉）：不能重啟。watchdog 重建 PubSub 時是先換新的、再關舊的，
	//   consumer 還在消化舊 channel 時 panic 的話，重啟後會直接讀新的，舊的剩下的訊息丟掉、resetAfterRebuild 也不會跑
	//   → 所有房間以為還訂閱著、新的 PubSub 卻只訂了心跳，整台 server 靜靜收不到訊息
	// - Presence 用 Restart（在 startPresence 裡）：每 10 秒整份重新同步，狀態在 Hub 和 Redis。代價：重啟會重建 presence worker，
	//   它記錄「這台 server 寫過哪些人」的 lastWritten 從空的開始，重啟前寫進去、之後已離線的成員不會被主動移除，
	//   要等它們的 entry 過期（約 30 秒）才會消失
	go supervise.Escalate(context.Background(), slog.Default(), "broadcast", func(context.Context) { wsHandler.StartBroadcast() })
	stopPresence := startPresence(func(ctx context.Context) { wsHandler.StartPresence(ctx, redis) })
	startCleanupJobs(context.Background(), slog.Default(), db)

	// 每 IP 的 request 上限放在 process 記憶體、不放 Redis：要保護的是這個 process，放 Redis 的話每個 request 都要多一次來回
	ipLimiter := ratelimit.NewIPLimiter(float64(cfg.APIRatePerIP), cfg.APIBurstPerIP)
	// 可以安全重啟：狀態在 ipLimiter 上，不在 goroutine 裡
	go supervise.Restart(context.Background(), slog.Default(), "ip_limiter_sweep", func(ctx context.Context) {
		ipLimiter.SweepEvery(ctx, ipLimiterSweepInterval)
	})

	stopMetricsPush := initMetricsPush(cfg.MetricsPushEndpoint)

	startServer(mux, cfg.Port, cfg.MetricsPort, cfg.CORSOrigins, cfg.ClientIPHeader, ipLimiter, wsHandler.CloseAll, stopPresence, stopMetricsPush)
}

// 在背景跑 presence worker；回傳的 stop 取消它並等它收完尾（移除 Redis 裡的成員），或等到 ctx 到期
func startPresence(run func(context.Context)) (stop func(context.Context) error) {
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		supervise.Restart(ctx, slog.Default(), "presence", run)
	}()
	return func(stopCtx context.Context) error {
		cancel()
		select {
		case <-done:
			return nil
		case <-stopCtx.Done():
			return stopCtx.Err()
		}
	}
}

type captchaVerifier interface {
	Verify(ctx context.Context, token string) (bool, error)
}

// secretKey 空字串 = captcha 功能關閉，回 nil
// 回傳型別要是 interface：回 nil 的 *turnstile.Client 的話，use case 的 == nil 會判斷成「有開」
func captchaVerifierFor(secretKey string) captchaVerifier {
	if secretKey == "" {
		return nil
	}
	return turnstile.NewClient(&http.Client{}, turnstile.DefaultVerifyURL, secretKey)
}

// 訊息 use case / notifier 需要的三個依賴；型別是 usecase 的 messageStore、handler 的 messagePublisher、ratelimit.Limiter 的超集合，
// 所以可以直接傳給 NewMessageUseCase / NewMessageNotifier
type messageStoreAPI interface {
	CreateMessage(ctx context.Context, roomPublicID string, userID int64, content string) (model.Message, bool, error)
	CreateMessageWithKey(ctx context.Context, roomPublicID string, userID int64, content, key string) (model.Message, bool, bool, error)
	FindMessageByKey(ctx context.Context, userID int64, key string) (model.Message, bool, error)
	QueryMessage(ctx context.Context, roomID, viewerID int64, limit int) ([]model.Message, bool, error)
	QueryMessagesBefore(ctx context.Context, roomID, viewerID, beforeID int64, limit int) ([]model.Message, bool, error)
	QueryMessagesAfter(ctx context.Context, roomID, viewerID, afterID int64, limit int) ([]model.Message, bool, error)
	MessageInRoom(ctx context.Context, roomID, messageID int64) (bool, error)
	GetRoomByPublicID(ctx context.Context, publicID string) (model.Room, error)
}

type messagePublisherAPI interface {
	Publish(ctx context.Context, roomID, msg string) error
}

type messageLimiterAPI interface {
	Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error)
	Reset(ctx context.Context, keys []string) error
	Refund(ctx context.Context, key string) error
}

type messageDeps struct {
	store     messageStoreAPI
	publisher messagePublisherAPI
	limiter   messageLimiterAPI
}

// 壓測用的計時：LOADTEST_TIMING_LOG 沒開時原封不動回傳 db / redis（沒有 wrapper、沒有背景 goroutine）；
// 開了才用 wrapper 包住 CreateMessage、限流 Allow、Redis PUBLISH 各自計時，並啟動每 5 秒 log 一行的 goroutine
func messageDepsFor(db *pgstore.DBStore, redis *redisstore.RedisStore, timingLog bool) messageDeps {
	if !timingLog {
		return messageDeps{store: db, publisher: redis, limiter: redis}
	}
	slog.Warn("LOADTEST_TIMING_LOG on: logging DB / limiter / publish timing every 5s (load test only)")
	hists := loadtiming.Hists{Create: loadtiming.NewHistogram(), Limiter: loadtiming.NewHistogram(), Publish: loadtiming.NewHistogram()}
	poolSample := func() loadtiming.PoolSample {
		s := db.PoolStat()
		return loadtiming.PoolSample{
			AcquireCount:         s.AcquireCount(),
			AcquireDuration:      s.AcquireDuration(),
			EmptyAcquireCount:    s.EmptyAcquireCount(),
			CanceledAcquireCount: s.CanceledAcquireCount(),
			Acquired:             s.AcquiredConns(),
			Idle:                 s.IdleConns(),
			Max:                  s.MaxConns(),
		}
	}
	logger := slog.Default().With("component", "loadtiming")
	go supervise.Restart(context.Background(), logger, "loadtiming", func(ctx context.Context) {
		loadtiming.Run(ctx, logger, loadtiming.DefaultInterval, hists, poolSample)
	})
	return messageDeps{
		store:     timedStore{DBStore: db, hist: hists.Create},
		publisher: timedPublisher{messagePublisherAPI: redis, hist: hists.Publish},
		limiter:   timedLimiter{messageLimiterAPI: redis, hist: hists.Limiter},
	}
}

// 只覆寫 CreateMessage 計時，其餘方法沿用內嵌的 *pgstore.DBStore
type timedStore struct {
	*pgstore.DBStore
	hist *loadtiming.Histogram
}

func (s timedStore) CreateMessage(ctx context.Context, roomPublicID string, userID int64, content string) (model.Message, bool, error) {
	start := time.Now()
	msg, banned, err := s.DBStore.CreateMessage(ctx, roomPublicID, userID, content)
	s.hist.Observe(time.Since(start), err != nil)
	return msg, banned, err
}

// 只覆寫 Allow 計時（POST 每次問兩條規則，所以每個 POST 記兩筆），Reset / Refund 沿用內嵌的 limiter
type timedLimiter struct {
	messageLimiterAPI
	hist *loadtiming.Histogram
}

func (l timedLimiter) Allow(ctx context.Context, key string, limit int, window time.Duration) (bool, time.Duration, error) {
	start := time.Now()
	allowed, retryAfter, err := l.messageLimiterAPI.Allow(ctx, key, limit, window)
	l.hist.Observe(time.Since(start), err != nil)
	return allowed, retryAfter, err
}

// 只覆寫 Publish 計時
type timedPublisher struct {
	messagePublisherAPI
	hist *loadtiming.Histogram
}

func (p timedPublisher) Publish(ctx context.Context, roomID, msg string) error {
	start := time.Now()
	err := p.messagePublisherAPI.Publish(ctx, roomID, msg)
	p.hist.Observe(time.Since(start), err != nil)
	return err
}

// WS 連線上限或每 IP 的 request 上限一旦偏離 production 預設就在啟動時 log 出來，免得壓測完忘了改回、或拿壓測的 server 當成正常設定
// 每 IP 的兩種上限不只給壓測（共用出口 IP 時可能調高），所以也在這裡提醒
func logLoadtestSettings(cfg config.Config) {
	if cfg.WSMaxClients != ws.DefaultMaxClients || cfg.WSMaxClientsPerIP != ws.DefaultMaxClientsPerIP ||
		cfg.APIRatePerIP != config.DefaultAPIRatePerIP || cfg.APIBurstPerIP != config.DefaultAPIBurstPerIP {
		slog.Warn("non-default connection or request limits",
			"ws_max_clients", cfg.WSMaxClients, "ws_max_clients_per_ip", cfg.WSMaxClientsPerIP,
			"api_rate_per_ip", cfg.APIRatePerIP, "api_burst_per_ip", cfg.APIBurstPerIP)
	}
}

func initApp() {
	// init slog
	jsonHandler := slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: logLevel})
	contextHandler := logging.NewContextHandler(jsonHandler)
	slog.SetDefault(slog.New(contextHandler))
}

func initDatabase(dbURL string) *pgstore.DBStore {
	// 先等 DB 收得下連線；migration 本身不重試
	err := waitForDependency("postgres", startupWait, func(ctx context.Context) error {
		return pgstore.CheckConnection(ctx, dbURL)
	}, pgstore.IsPermanentConnectError)
	if err != nil {
		slog.Error("db not reachable", "error", err)
		os.Exit(1)
	}
	// 這邊隱含了semantic上的順序，先準備好schema再建立DB
	if err := pgstore.RunMigration(dbURL); err != nil {
		slog.Error("db migration failed", "error", err)
		os.Exit(1)
	}
	dbStore, err := pgstore.NewDBStore(context.Background(), dbURL)
	if err != nil {
		// fatal will terminate the execution!!
		slog.Error("db init failed", "error", err)
		os.Exit(1)
	}

	return dbStore
}

func initRedis(redisURL string) *redisstore.RedisStore {
	redisStore, err := connectRedis(context.Background(), redisURL, startupWait)
	if err != nil {
		slog.Error("redis init failed", "error", err)
		os.Exit(1)
	}
	return redisStore
}

// 限流、WS 每 IP 連線上限和 access log（client_ip）要用的 client IP 從哪裡讀。只能設成「最前面那層 trusted proxy 會覆蓋」的 header，
// 否則 client 可以自己偽造（docker-compose：nginx，用 X-Real-IP；prod 是 Render，用 True-Client-IP）
// 沒設不算設定錯誤（config 不擋），只在啟動時提醒
func logClientIPHeader(header string) {
	if header == "" {
		// 不 fail fast：本機直接 go run（前面沒有 proxy）時 RemoteAddr 就是對的
		// 但在 proxy 後面忘了設，RemoteAddr 會是 proxy 的 IP，所有人共用同一個限流計數，access log 的 client_ip 也都是 proxy
		slog.Warn("CLIENT_IP_HEADER not set, rate limiting, the per-IP WebSocket cap and access log client_ip use RemoteAddr; behind a proxy all clients share one limit and are logged with the proxy IP")
		return
	}
	slog.Info("client ip from header", "header", header)
}

// JWT_SECRET 沒有安全的預設值（寫死 = 進 git 誰都能簽；隨機 = 兩台 server 互不認、每次部署全部登出）
// → config.Load 已經 fail fast 檢查過長度；這裡的 error 理論上不會發生，保留是因為 NewTokenIssuer 自己也守不變式
func initTokenIssuer(secret string) *auth.TokenIssuer {
	tokens, err := auth.NewTokenIssuer(secret, accessTokenTTL)
	if err != nil {
		// error 只帶長度，不帶 secret 本身
		slog.Error("token issuer init failed", "error", err)
		os.Exit(1)
	}
	return tokens
}

// 有設 endpoint 才推 metrics；沒開時回傳的 stop 什麼都不做，關機流程不用分兩種
func initMetricsPush(endpoint string) func(context.Context) error {
	if endpoint == "" {
		slog.Info("metrics push off")
		return func(context.Context) error { return nil }
	}
	stop, err := metrics.StartPush(endpoint)
	if err != nil {
		slog.Error("metrics push init failed", "error", err)
		os.Exit(1)
	}
	// 不 log endpoint 和 headers
	slog.Info("metrics push on")
	return stop
}

// 所有 route 用到的 handler，集中在一起，registerRoutes 才好在 test 裡換成假的依賴
type appHandlers struct {
	messages *handler.MessageHandler
	rooms    *handler.RoomHandler
	roles    *handler.RoleHandler
	health   *handler.HealthHandler
	auth     *handler.AuthHandler
	ws       *handler.WebsocketHandler
}

// route 註冊的唯一入口：每條 route 要嘛 get / post（要登入），要嘛 publicGet / publicPost（公開），要嘛 removed（已下架，回 410）
// 預設 = 要登入（fail closed）：忘了想這件事時，結果是「多擋了人」而不是「多開了洞」
// 公開要明寫 public，code review 看得到；如果預設是公開，少寫一個 middleware 在 diff 裡是看不出來的
type routes struct {
	mux          *http.ServeMux
	auth         func(http.Handler) http.Handler
	optionalAuth func(http.Handler) http.Handler // 沒帶 token 照樣放行；帶了就驗，驗不過回 401
}

func (rt *routes) get(path string, h http.Handler) { rt.handle(http.MethodGet, path, rt.auth(h)) }
func (rt *routes) post(path string, h http.Handler) {
	rt.handle(http.MethodPost, path, rt.auth(h))
}
func (rt *routes) put(path string, h http.Handler) { rt.handle(http.MethodPut, path, rt.auth(h)) }
func (rt *routes) delete(path string, h http.Handler) {
	rt.handle(http.MethodDelete, path, rt.auth(h))
}
func (rt *routes) publicGet(path string, h http.Handler) {
	rt.handle(http.MethodGet, path, h)
}

// 公開的 GET，但有帶 token 時會認出登入者（user id 放進 context）
// 只給「登入者看到的內容和訪客不同」的 route 用；其他公開 GET 維持 publicGet
func (rt *routes) optionalAuthGet(path string, h http.Handler) {
	rt.handle(http.MethodGet, path, rt.optionalAuth(h))
}
func (rt *routes) publicPost(path string, h http.Handler) {
	rt.handle(http.MethodPost, path, h)
}

// 已移除的 route：任何 method 都回 410 Gone + 指路到 replacement
// 刻意不收 handler：只能拿來下架，沒辦法被拿去開「公開、不分 method」的 API（繞過上面的 fail closed）
// 公開：不讀不寫任何資料；如果要登入，沒帶 token 的舊 client 只會拿到 401、以為要去 /refresh，永遠不知道 API 沒了
// pattern 不帶 METHOD，所有 method 都比對得到（CORS preflight 一樣先被外層 CORS middleware 回掉）
func (rt *routes) removed(path, replacement string) {
	rt.mux.Handle(path, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		httpx.WriteError(w, http.StatusGone, "gone", "gone: use "+replacement)
	}))
}

// Go 1.22 的 "METHOD /path" pattern：method 不符由 mux 自己回 405（附 Allow header），
// handler 裡不用再各自檢查 method
// 注意 "GET /x" 也會比對 HEAD（healthcheck 原本就是 GET + HEAD 都允許，行為不變）
// CORS preflight（OPTIONS）不會走到這裡：CORS middleware 包在 mux 外面，會先回 204
func (rt *routes) handle(method, path string, h http.Handler) {
	rt.mux.Handle(method+" "+path, h)
}

func registerRoutes(mux *http.ServeMux, tokens middleware.AccessTokenParser, h appHandlers) {
	r := &routes{mux: mux, auth: middleware.RequireAuth(tokens), optionalAuth: middleware.OptionalAuth(tokens)}

	// 同一個 path 的 GET 是公開的、POST 要登入：讀歷史訊息不用登入，發訊息要
	// GET 有帶 token 時會認出是誰：被 shadow ban 的人要看得到自己的訊息（別人的過濾不變）
	r.optionalAuthGet("/rooms/{public_id}/messages", http.HandlerFunc(h.messages.HandleGetRoomMessages))
	r.post("/rooms/{public_id}/messages", http.HandlerFunc(h.messages.HandleCreateRoomMessage))
	// 舊的 legacy 房間 API，前端已改用上面的 /rooms/{public_id}/messages
	r.removed("/messages", "/rooms/{public_id}/messages")

	r.post("/rooms", http.HandlerFunc(h.rooms.HandleCreateRoom))
	r.publicGet("/rooms/{public_id}", http.HandlerFunc(h.rooms.HandleGetRoom))
	// 公開：列出所有人的房間（分頁）
	r.publicGet("/rooms", http.HandlerFunc(h.rooms.HandleListRooms))

	// 房間角色（房管 / 房間級 shadow ban）：都要登入，權限由 use case 判斷
	r.put("/rooms/{public_id}/roles/{user_id}", http.HandlerFunc(h.roles.HandleSetRole))
	r.delete("/rooms/{public_id}/roles/{user_id}", http.HandlerFunc(h.roles.HandleDeleteRole))
	r.get("/rooms/{public_id}/roles", http.HandlerFunc(h.roles.HandleListRoles))
	r.get("/rooms/{public_id}/me", http.HandlerFunc(h.roles.HandleMyRole))

	r.publicGet("/ping", http.HandlerFunc(handler.HandlePing))
	r.publicGet("/healthcheck", http.HandlerFunc(h.health.HandleHealthCheck))
	// 公開 route：任何人都能連（匿名）；連上後可以在連線內送 auth frame 升級成登入身分（選擇性）
	// WS 不接受寫入（發訊息走 POST /rooms/{public_id}/messages），auth 失敗也不會斷線
	r.publicGet("/ws", http.HandlerFunc(h.ws.HandleWebsocket))

	r.publicPost("/register", http.HandlerFunc(h.auth.HandleRegister))
	r.publicPost("/login", http.HandlerFunc(h.auth.HandleLogin))
	r.publicPost("/refresh", http.HandlerFunc(h.auth.HandleRefresh))
	r.publicPost("/logout", http.HandlerFunc(h.auth.HandleLogout))
	// 要登入：回目前 token 對應的 user
	r.get("/me", http.HandlerFunc(h.auth.HandleMe))
	// 要登入：列出自己的房間（分頁）
	r.get("/me/rooms", http.HandlerFunc(h.rooms.HandleListMyRooms))
}

// prod 和 test 共用的 middleware chain：test 走這裡，才測得到跟 prod 一樣的順序
// 順序限制：HttpMetrics 和 mux 中間不能有會複製 request 的 middleware（r.WithContext，例如 RequestID、ClientIP）
// mux 是把 r.Pattern 寫進「它拿到的那個 *Request」，中間被複製的話 HttpMetrics 讀到的是 ""，全部變成 unmatched
// 第一個在最外層（Chain 從後往前包）。位置理由：
//   - RequestID 最外層：後面所有 log（含 RecoverPanic 的 panic log）才帶得到 request_id
//   - ClientIP 在 Logging 外層：Logging 讀的是自己拿到的 request 的 context，放內層就讀不到 client_ip；它也會複製 request，所以一定要在 HttpMetrics 外層
//   - RateLimitPerIP 在最內層（CORS 裡面）：429 帶得到 CORS header（瀏覽器的 JS 才讀得到）、Logging / HttpMetrics 記得到；preflight 在 CORS 就回掉，不花額度
//     它也不能複製 request。429 到不了 mux，r.Pattern 是空的，所以 HttpMetrics 的 path label 是 unmatched
//   - RecoverPanic 在 Logging / HttpMetrics 內層：panic 在這裡被接住（response 還沒送出才寫 500），外層才記得到這個 request 和實際送出的 status；放外層的話 panic 會穿過它們，這個 request 不會被記錄
func serviceHandler(mux *http.ServeMux, origins []string, trustedHeaderKey string, ipLimiter *ratelimit.IPLimiter) http.Handler {
	return middleware.Chain(
		mux,
		middleware.RequestID,
		middleware.ClientIP(trustedHeaderKey),
		middleware.Logging(slog.Default()),
		middleware.HttpMetrics,
		middleware.RecoverPanic,
		middleware.CORS(origins...),
		middleware.RateLimitPerIP(ipLimiter),
	)
}

// /metrics 只掛在獨立的內部 port：公開的 API port 上任何人都讀得到
// 刻意不套 serviceHandler 的 middleware：scrape 不該算進 HTTP metrics 和 access log
func newMetricsMux() *http.ServeMux {
	mux := http.NewServeMux()
	// 如果要custom registry再換
	mux.Handle("GET /metrics", promhttp.Handler())
	return mux
}

// net/http 執行期間自己的錯誤（外層 panic、重複 WriteHeader、TLS/accept 失敗）走這裡，
// middleware 攔不到。不設的話會經由 slog.SetDefault 以 INFO 輸出，這裡改成 ERROR
func serverErrorLog(component string) *log.Logger {
	return slog.NewLogLogger(
		slog.Default().With("component", component).Handler(),
		slog.LevelError)
}

// 背景開始 listen。任一個 listener 起不來就整個結束（fail fast），name 用來分辨是哪一個
func listenInBackground(server *http.Server, name, port string) {
	go func() {
		slog.Info(name+" listening", "port", port)
		if err := server.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			slog.Error(name+" stopped unexpectedly", "port", port, "error", err)
			os.Exit(1)
		}
	}()
}

// 公開 API 的 server
func newPublicServer(addr string, h http.Handler) *http.Server {
	return &http.Server{
		Addr:        addr,
		Handler:     h,
		ReadTimeout: publicReadTimeout,
		IdleTimeout: publicIdleTimeout,
		ErrorLog:    serverErrorLog("http_server"),
	}
}

// origins 已經由 config.Load 用 middleware.ParseOrigins 解析、檢查過
func startServer(mux *http.ServeMux, port, metricsPort string, origins []string, trustedHeaderKey string, ipLimiter *ratelimit.IPLimiter, closeConns func(context.Context), stopPresence, stopMetricsPush func(context.Context) error) {

	// 建立SERVER
	server := newPublicServer(":"+port, serviceHandler(mux, origins, trustedHeaderKey, ipLimiter))
	metricsServer := http.Server{
		Addr:              ":" + metricsPort,
		Handler:           newMetricsMux(),
		ReadHeaderTimeout: metricsReadHeaderTimeout,
		ErrorLog:          serverErrorLog("metrics_server"),
	}

	// 監聽 SIGTERM（docker stop / Railway deploy）和 SIGINT（Ctrl+C）
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// for receive application service ex: api/ws request
	listenInBackground(server, "server", port)
	listenInBackground(&metricsServer, "metrics server", metricsPort)
	// main rountine suspend untill receive ctxDone,
	<-ctx.Done()
	slog.Info("shutting down server")

	shutdownCtx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
	defer cancel()
	// 傳 shutdownCtx 不傳 ctx：
	// ctx 收到 signal 時就已經取消了，之後要用 ctx 控制等待時間的話會一進去就放棄
	err := runShutdown(shutdownCtx, shutdownSteps{
		// server.Shutdown => graceful shutdown,
		// 會關閉tcp連線，等現有連線處理完或是timeout
		drainRequests:     server.Shutdown,
		cutRequests:       server.Close,
		closeConns:        closeConns,
		stopPresence:      stopPresence,
		stopMetricsPush:   stopMetricsPush,
		stopMetricsServer: metricsServer.Shutdown,
	})
	if err != nil {
		os.Exit(1)
	}
	slog.Info("server stopped gracefully")
}

// 關機的每一步；欄位化是為了讓 test 不用送 signal 就能驗順序和期限
type shutdownSteps struct {
	drainRequests     func(context.Context) error // 停止收新連線、等處理中的 request
	cutRequests       func() error                // 排空失敗時直接切掉剩下的
	closeConns        func(context.Context)       // 關 WS 連線（server.Shutdown 不管 hijack 過的連線）
	stopPresence      func(context.Context) error
	stopMetricsPush   func(context.Context) error
	stopMetricsServer func(context.Context) error
}

// 依序關機。shutdownCtx 必須有期限。回傳排空 request 的錯誤；就算失敗，後面的步驟照做
// 排空和關 WS 共用的期限提早 presenceStopTimeout + metricsPushStopTimeout：
// 卡住的 request、不回 close frame 的 client 都會等到期限為止，不預留的話後面的步驟拿到的是已到期的 ctx
func runShutdown(shutdownCtx context.Context, steps shutdownSteps) error {
	deadline, _ := shutdownCtx.Deadline()
	connsCtx, cancelConns := context.WithDeadline(shutdownCtx, deadline.Add(-presenceStopTimeout-metricsPushStopTimeout))
	defer cancelConns()

	// 排空 request 把共用的時間用完時，WS client 會直接被切斷、收不到 1001，重連就好
	drainErr := steps.drainRequests(connsCtx)
	if drainErr != nil {
		slog.Error("shutdown failed", "error", drainErr)
		if err := steps.cutRequests(); err != nil {
			slog.Warn("server close failed", "error", err)
		}
	}
	steps.closeConns(connsCtx)

	// 排在 closeConns 後面：連線還開著時移除成員，下一次同步又會寫回去
	presenceCtx, cancelPresence := context.WithTimeout(shutdownCtx, presenceStopTimeout)
	defer cancelPresence()
	if err := steps.stopPresence(presenceCtx); err != nil {
		// 沒移除到的成員 30 秒後會過期，不算關機失敗
		slog.Warn("presence stop failed", "error", err)
	}

	// 排在最後面：最後一次推送要包含排空期間的數字
	pushCtx, cancelPush := context.WithTimeout(shutdownCtx, metricsPushStopTimeout)
	defer cancelPush()
	if err := steps.stopMetricsPush(pushCtx); err != nil {
		// 少一次推送不算關機失敗，不改 exit code
		slog.Warn("metrics push stop failed", "error", err)
	}
	// 最後才關：上面排空 request、關 WS 的期間還要能 scrape 到
	if err := steps.stopMetricsServer(shutdownCtx); err != nil {
		slog.Error("metrics server shutdown failed", "error", err)
	}
	return drainErr
}

// 啟動背景清理 job：狀態全在 DB，可以安全重啟（supervise.Restart）；每台 server 都跑，同時 DELETE 同樣的列是安全的
func startCleanupJobs(ctx context.Context, logger *slog.Logger, db *pgstore.DBStore) {
	jobs := []usecase.CleanupJob{
		{
			Name:     "refresh_token_cleanup",
			Interval: 24 * time.Hour, // 每天跑一次
			DeleteExpired: func(ctx context.Context) (int64, error) {
				// 只刪過期超過 7 天的（為什麼留 7 天見 DeleteExpiredRefreshTokens）
				return db.DeleteExpiredRefreshTokens(ctx, 7*24*time.Hour)
			},
		},
		{
			Name:     "idempotency_cleanup",
			Interval: time.Hour, // 每小時跑一次
			DeleteExpired: func(ctx context.Context) (int64, error) {
				// 只刪建立超過 24 小時的 key
				return db.DeleteExpiredIdempotencyKeys(ctx, 24*time.Hour)
			},
		},
	}
	for _, job := range jobs {
		go supervise.Restart(ctx, logger, job.Name, func(ctx context.Context) {
			job.Run(ctx, logger.With("component", job.Name))
		})
	}
}
