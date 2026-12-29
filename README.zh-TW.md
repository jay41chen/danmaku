# Danmaku

[English](README.md) · 繁體中文

直播房間的即時彈幕系統：觀眾送出的訊息會即時飛過所有人的畫面。後端用 Go 寫，設計成可以水平擴充（多台 server）；client 有 React 網頁版和原生 Android（Kotlin、Jetpack Compose）。

**線上 Demo**：<https://jay41chen.github.io/danmaku/>（後端在免費方案上，閒置會休眠，第一次開啟要等 30–60 秒喚醒）

**Android APK**：GitHub Releases 的[最新版](https://github.com/jay41chen/danmaku/releases/latest)（Android 8.0 以上）

![左邊是 Android、右邊是網頁版，在同一個房間：兩邊各送一則，兩邊的列表都即時出現、彈幕帶上也都飛過](docs/media/demo.gif)

**Shadow ban**：被 ban 的人送出的訊息其他人都看不到，但他自己看得到，離開房間再進來也還在（[ADR 0039](docs/design/0039-history-get-optional-auth.md)）。

![左邊是被 ban 的 Android、右邊是另一個帳號的網頁版：Android 送出的訊息只在 Android 上飛過，重新進房後還在，網頁版從頭到尾都沒出現](docs/media/shadow-ban.gif)

我原本做 mobile（Kotlin / Flutter），這個專案是用來學後端的。重點放在教學文章通常不會講的部分：server 不只一台時、Redis 卡住時、client 很慢時、新舊版本同時在線時，會壞在哪裡、要怎麼設計。比較重要的設計決策都寫在 [`docs/design/`](docs/design/README.md)（目前只有英文）。

## 功能

- **房間**：有房主，用猜不到的 public id 當網址；soft delete；每人房間數上限
- **即時廣播**：WebSocket + Redis Pub/Sub（每個房間一個 channel），跨多台 server
- **帳號**：註冊 / 登入、JWT access token、會 rotate 的 refresh token（偵測 token 被偷）
- 不登入也能看；在已經連上的 WebSocket 裡登入就會升級身分
- **自動恢復**：client 重連後補上最新訊息；server 收不到 Redis 訊息時會自己發現並恢復
- **房間人數**：跨 server 計算，多個分頁算一人；掛掉的 server 上的觀眾會自己過期。首頁把人最多的房間排在前面
- **防濫用**：按 user、IP、username（登入）限流；登入防帳號列舉（timing）；認得 Unicode 的輸入驗證
- **可維運**：JSON 結構化 log + request ID（WebSocket 也串得起來）、Prometheus metrics 與告警、panic recovery、graceful shutdown、啟動時自動跑 migration
- **網頁版**：房間列表與熱門房間、即時彈幕與飛過畫面的彈幕層、房主與房管的管理功能（ban、指派房管）、免費主機啟動時的等待畫面
- **Android**：訪客瀏覽、登入與自動換 token、同時登入多個帳號並切換、房間列表與建房、房間頁（歷史、往上捲載入更舊的、發彈幕、即時彈幕、飛的彈幕）；連線只在前景開著，斷線退避重連並補回漏掉的訊息

## 設計重點

每類舉三個例子。全部的問題和決定在[設計總表](docs/design/summary.zh-TW.md)，每一條都連到完整紀錄（英文）。

### 即時訊息與 Redis

- Redis 的連線看起來正常，卻收不到訊息：server 會自己發現並重連，約 40 秒恢復（[0011](docs/design/0011-message-delivery-recovery.md)）
- 一支網路很慢的手機，曾經會讓所有人的訊息最多停 10 秒；現在只會斷它自己（[0003](docs/design/0003-slow-client-outbox.md)）
- 一台 server 掛掉，觀眾 1 秒內連到另一台，漏掉的訊息會補回來（[0019](docs/design/0019-server-kill-fast-connect-failover.md)）

### 登入、權限與限流

- Refresh token 被偷後，「全部登出」原本有漏洞，小偷可以繼續用（[0004](docs/design/0004-refresh-token-revocation.md)）
- 限流會被拿來鎖別人的帳號，所以次數用完後，可以用人機驗證換一次機會（[0049](docs/design/0049-captcha-buys-one-login-attempt.md)）
- 一個 IP 不能佔滿整台 server 的連線（[0044](docs/design/0044-per-ip-limits-in-server-memory.md)）

### 資料庫與 API

- 訊息重送也只會存一則（[0037](docs/design/0037-post-idempotency-key-and-android-outbox.md)）
- 歷史訊息用 id 翻頁（[0041](docs/design/0041-history-id-cursor.md)）
- 加 index 時不擋寫入（[0040](docs/design/0040-concurrent-index-migrations.md)）

### 架構、測試與維運

- 背景工作 panic 後，哪些可以重啟、哪些要讓整台 server 重開（[0023](docs/design/0023-goroutine-panic-policy.md)）
- 免費主機讀不到 metrics，改成 server 自己推出去；本機測試時，Redis 壞掉 48 秒後告警（[0047](docs/design/0047-push-metrics-and-ratio-alerts.md)）
- CI 用真的 Postgres 和 Redis 跑測試（[0016](docs/design/0016-minimal-ci.md)）

### Android

- 多個 request 同時遇到 token 過期，只換一次（[0025](docs/design/0025-android-auth-refresh-and-session-navigation.md)）
- 多帳號切換時，A 的 request 不會用到 B 的 token（[0033](docs/design/0033-android-multi-account.md)）
- 訊息順序亂掉或斷線，列表還是對的（[0032](docs/design/0032-android-room-message-catch-up.md)）

## 架構

```mermaid
flowchart LR
    sender["Web / Android"] -- "POST /rooms/{id}/messages" --> A["Server A"]
    A -- INSERT --> pg[("PostgreSQL")]
    A -- "PUBLISH room:{id}" --> ps[["Redis Pub/Sub<br/>每個房間一個 channel"]]
    ps -- "只有身上有該房間觀眾的<br/>server 會訂閱" --> B["Server B"]
    B -- "WebSocket<br/>進房 · 收彈幕" --> viewer["Web / Android"]
```

- 前面有 load balancer：本機是 Nginx（`least_conn`），production 是主機平台的。server 沒有不能重建的狀態（token 用共用的 secret 驗、refresh token 在 PostgreSQL、各種動作的限流計數和廣播在 Redis），所以**不需要 sticky session**。每個 IP 的總 request 數和連線數則記在各台 server 的記憶體（[0044](docs/design/0044-per-ip-limits-in-server-memory.md)）
- 發彈幕走 HTTP；WebSocket 只用來收訊息、進房和登入
- 本機兩台 server + Nginx、Railway replicas = 2 都驗證過；production 目前是 Render 免費方案、一台

每台 server 只訂閱自己身上有人的房間：第一個人進房時 `SUBSCRIBE`，最後一個人離開後**等 30 秒**才 `UNSUBSCRIBE`（這段時間內有人回來就不用重新訂閱，避免冷門房人數在 0↔1 之間跳時一直送指令）。所以用 `redis-cli PUBSUB CHANNELS 'room:*'` 排查時，房間沒人後 channel 還會留約 30 秒，不是訂閱洩漏。

### server 內部

request 怎麼走（箭頭是**呼叫**）：

```mermaid
flowchart TD
    req(["HTTP request / WebSocket frame"]) --> handler
    handler["<b>handler</b><br/>decode · 讀 client IP · 決定 status code · 管 WebSocket 連線"]
    handler -- "呼叫 roleUseCase、authUseCase…<br/><i>interface 寫在 handler 裡</i>" --> usecase
    usecase["<b>usecase</b><br/>規則：先 400 再 429 · 限流規則 · timing 防護"]
    usecase -- "呼叫 roomStore、authLimiter…<br/><i>interface 寫在 usecase 裡</i>" --> stores
    usecase -- "呼叫 roomNotifier、messageNotifier<br/><i>interface 寫在 usecase 裡</i>" --> notifier
    usecase -- "呼叫 leakedPasswordChecker、captchaVerifier<br/><i>interface 寫在 usecase 裡</i>" --> external
    stores["<b>pgstore / redisstore</b><br/>SQL · Redis"]
    external["<b>hibp / turnstile</b><br/>密碼外洩 · 人機驗證（外部服務）"]
    notifier["<b>handler.RoomNotifier</b><br/>WebSocket 訊息格式 · PUBLISH"]
```

同一批 package 對照 Clean Architecture 的同心圓。這張圖的箭頭是**「需要知道誰」**：哪一方得認識另一方的合約，全部往內指。所以上一張圖裡在 usecase「下面」的 store，這裡在 usecase「外面」：use case 定義自己需要什麼，store 接上去。在 Go 裡只有 `usecase → model` 是真的 import，其他箭頭都靠 interface 接上（見最後一條）

```mermaid
flowchart LR
    subgraph FD["Frameworks & drivers（做 I/O 的框架）"]
        libs["net/http · gorilla/websocket · pgx · go-redis"]
        subgraph IA["Interface adapters（轉接層）"]
            handler["<b>handler + ws</b><br/>HTTP / WebSocket 進來"]
            notifier["<b>handler.RoomNotifier</b><br/>廣播出去"]
            stores["<b>pgstore / redisstore</b><br/>存取資料（出去）"]
            external["<b>hibp / turnstile</b><br/>外部服務（出去）"]
            subgraph UC["Use cases（業務規則）"]
                usecase["<b>usecase</b>"]
                subgraph EN["Entities（領域型別）"]
                    model["<b>model</b>"]
                end
            end
        end
    end
    handler -- 呼叫 --> usecase
    notifier -. "實作 usecase 的 port" .-> usecase
    stores -. "實作 usecase 的 port" .-> usecase
    external -. "實作 usecase 的 port" .-> usecase
    usecase -- 使用 --> model
```

- **Entities：`model`**。資料型別、domain error（`ErrRoomNotFound`…）和小規則（`ValidPublicID`），只依賴標準函式庫
- **Use cases：`usecase`**。業務規則，一個領域一個 struct（房間、角色、彈幕、auth），不碰 HTTP、SQL、WebSocket 格式。每個 use case 自己宣告 **port**，也就是「需要外面提供什麼」的 interface（`roomStore`、`authLimiter`、`roomNotifier`…）。另外會用到不做 I/O 的純函式工具：`auth`（bcrypt、JWT）、`textrule`、`ratelimit`。見 [ADR 0013](docs/design/0013-use-case-layer.md)
- **Interface adapters（轉接層）**。進來：`handler`（加上它的 HTTP 工具 `httpx`、`middleware`）把 HTTP / WebSocket 轉成 use case 呼叫、把結果轉成回應；它也管 WebSocket 的連線狀態（`ws` 的 Hub、每間房的訂閱），這是傳輸層的事，不是業務規則。出去：`pgstore`、`redisstore`、`handler.RoomNotifier`、`hibp`（Have I Been Pwned）、`turnstile`（Cloudflare 的人機驗證）實作 use case 的 port。handler 自己傳輸層的需求（`wsPubSub`、`healthChecker`…）也是小 interface，由 store 直接符合
- **Frameworks & drivers**。只有轉接層會碰做 I/O 的套件（net/http、gorilla/websocket、pgx、go-redis）。例外是 metrics：`internal/prometheus` 是 process 全域的 facade，哪一層都可以呼叫
- **`cmd/server`**（`main.go`）在同心圓外面：composition root，唯一看得到所有具體型別、也唯一知道後端是 Postgres 和 Redis 的地方
- 多數語言裡，adapter 要 import use case 才能實作它的 port；Go 的 interface 是隱式實作，所以 `handler` 和 store 都不用 import `usecase`（測試除外）。見 [ADR 0009](docs/design/0009-consumer-side-interfaces.md)
- 其他 package：`config`、`logging`、`randx`、`supervise`（背景 worker panic 後，重啟它或結束整個 process）

### 網頁版

- 邏輯放在不依賴 React 的純 TypeScript 模組：session 狀態機（`auth/session.ts`：登入、refresh、登出）、WebSocket 連線（`realtime/connection.ts`：讓 socket 的身分和房間跟著 session、`join` 沒回應就重送、`join_ok` / `resync` 後抓歷史並重試），以及訊息、房間狀態、自己角色的小 store。彈幕要飛哪一條軌道是純函式（`realtime/danmaku.ts`）
- component 透過 `useSyncExternalStore` 讀 store、呼叫模組的函式，自己不存連線狀態
- `api/client.ts` 包 `fetch`：帶 access token、`401` 時換 token 重送一次、每次嘗試 10 秒逾時
- 各分頁共用同一份存著的 session：在一個分頁登出或換帳號，其他分頁會跟著變
- 登入收到 `captcha_required` 時，表單會跑 Turnstile，再帶著 token 重送一次登入

### Android

箭頭是「依賴」；`:data` 的實作由 Hilt 接到 `:domain` 的介面上。

```mermaid
flowchart LR
    subgraph app[":app（啟動與接線）"]
        boot["DanmakuApp · MainActivity<br/>Hilt module"]
    end
    subgraph uimod[":ui"]
        ui["Compose 畫面<br/>Navigation 3 + 導航 reducer"]
        vm["ViewModel<br/>UI state 是 StateFlow"]
    end
    subgraph domain[":domain（純 Kotlin）"]
        uc["use case"]
        port["repository 介面 · model"]
    end
    subgraph data[":data"]
        repo["repository 實作"]
        net["Retrofit + OkHttp<br/>ApiResult adapter · token refresh"]
        rt["RealtimeManager<br/>共用一條 WebSocket"]
        ds["DataStore<br/>token"]
    end
    boot --> ui
    boot --> data
    ui --> vm --> uc --> port
    repo -. 實作 .-> port
    repo --> net
    repo --> rt
    repo --> ds
```

- **`:ui`**：所有畫面和 ViewModel，只依賴 `:domain`，UI 要碰 `:data` 會被編譯器擋下。**`:app`** 只負責啟動和接線；它另外依賴 `:data`，是因為 Hilt 要看得到實作
- **`:lint`**：專案自己的 Android Lint 規則（use case 只有一個公開的 `execute`、不能對它呼叫 `run`，ViewModel 只能從 `onIntent` 進入，`:data` 的 `@Serializable` 類別要是 `internal`／`private`）；用 `./gradlew lint` 執行，pre-push 和 CI 也會跑
- **`:domain`**：model、repository 介面、一個動作一個 use case，不依賴 Android。ViewModel 只呼叫 use case。repository 不注入別的 repository：一個功能需要兩個時（房間訊息需要目前使用者的 id），由 use case 組合、把值往下傳
- **`:data`**：在 Retrofit 裡把每種 API 結果轉成 `ApiResult`（[0026](docs/design/0026-android-apiresult-call-adapter.md)），token refresh 在 OkHttp interceptor（[0025](docs/design/0025-android-auth-refresh-and-session-navigation.md)）
- **狀態從存著的 session 推出來**：目前使用者、導航、即時連線都跟著它（[0027](docs/design/0027-android-navigation3-and-nav-reducer.md)、[0028](docs/design/0028-android-realtime-manager.md)、[0029](docs/design/0029-android-guest-mode-and-current-user.md)）。socket 只在有畫面訂閱、而且 app 在前景時開著（[0031](docs/design/0031-android-realtime-connection-lifetime.md)）
- **房間的訊息 list** 由純函式 reducer 處理事件（歷史、自己送出、即時訊息、`user_hidden`），所以事件到達的順序不影響結果（[0030](docs/design/0030-android-room-message-pipeline.md)、[0032](docs/design/0032-android-room-message-catch-up.md)）
- **送訊息**走 `:data` 裡的 outbox：`MessageOutbox` 收下訊息、記住狀態，`MessageDeliverer` 帶著 `Idempotency-Key` 送出（[0037](docs/design/0037-post-idempotency-key-and-android-outbox.md)）
- **登入的人機驗證**頁包在 App 裡、用 WebView 跑，網站掛掉也不影響（[0049](docs/design/0049-captcha-buys-one-login-attempt.md)）

## 怎麼做的

我做這個專案是為了學後端，也練習自己手寫核心邏輯。架構和設計由我決定；測試、搬移 code、網頁版、CI/CD 等其他部分交給 AI（Claude Code）。

**TL;DR：最想給你看的手寫部分**

- [`room_subscriptions_worker.go`](server/internal/redisstore/room_subscriptions_worker.go)：訂閱房間的 reconciliation loop：Redis 卡住時，不會拖住整台 server
- [`client.go`](server/internal/ws/client.go)：每條連線自己的待送佇列，慢 client 不會拖垮其他人
- [`token_bucket.go`](server/internal/ratelimit/token_bucket.go)：每個 IP 的限流（token bucket）
- [`idempotency.go`](server/internal/pgstore/idempotency.go)：訊息重送也只存一則的 transaction
- [`finish_in_background.go`](server/internal/redisstore/finish_in_background.go)：Redis 太慢時，指令在背景跑完
- [`TokenSessionManager.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/interceptor/TokenSessionManager.kt)：多個 request 同時遇到 token 過期，只換一次
- [`realtime/`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/realtime/)：WebSocket 包成 Flow，重連後回到原本的房間
- [`MessageOutbox.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/repository/MessageOutbox.kt)：送訊息與失敗重送

<details>
<summary>其他核心由我手寫的部分</summary>

**Server（Go）**

- [`pubsub_watchdog.go`](server/internal/redisstore/pubsub_watchdog.go)：發現 Redis 連線收不到訊息，自己重連
- [`CloseAll`](server/internal/ws/hub.go)：關機時通知所有 WebSocket，等它們結束
- [`token.go`](server/internal/auth/token.go)：JWT 的簽發和驗證
- [`ws_presence.go`](server/internal/handler/ws_presence.go)：跨 server 的在線人數
- [`hibp/`](server/internal/hibp/)：密碼外洩檢查
- [`requireCaptcha`](server/internal/usecase/auth.go)：登入次數用完後的人機驗證
- [`metrics_hook.go`](server/internal/redisstore/metrics_hook.go)：量每個 Redis 指令的時間和錯誤
- [`auth.go`](server/internal/middleware/auth.go)：必須登入和可選登入的 middleware
- [`supervise.go`](server/internal/supervise/supervise.go)、[`recovery.go`](server/internal/middleware/recovery.go)：panic 之後怎麼處理
- [`metrics.go`](server/internal/middleware/metrics.go)：HTTP metrics，label 不會無限增加
- [`room.go`](server/internal/pgstore/room.go)、[`page_token.go`](server/internal/handler/page_token.go)：建立房間、房間列表翻頁
- [`text_validation.go`](server/internal/textrule/text_validation.go)：認得 Unicode 的輸入檢查
- [`WriteError`](server/internal/httpx/httpx.go)：統一的 HTTP 錯誤格式
- [`room_role.go`](server/internal/model/room_role.go)、[`room_role.go`](server/internal/usecase/room_role.go)：誰可以 ban 誰、查角色
- [`cleanup.go`](server/internal/usecase/cleanup.go)：定期刪除過期資料

**Android（Kotlin）**

- [`MessageListReducer.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/repository/MessageListReducer.kt)：訊息列表的 reducer
- [`RoomReducer.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/room/RoomReducer.kt)：房間頁的狀態（MVI）
- [`NavReducer.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/navigation/NavReducer.kt)：頁面切換的規則
- [`AccountList.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/local/AccountList.kt)：多帳號切換
- [`ApiResultCall.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/adapter/ApiResultCall.kt)：把 API 結果統一成 `ApiResult`
- [`danmakuX`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/room/DanmakuLanes.kt)：飛過畫面的彈幕
- [`MessageListScroll.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/room/MessageListScroll.kt)：自動捲動、往上載入舊訊息
- [`LoginViewModel.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/login/LoginViewModel.kt)、[`CaptchaWebView.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/login/captcha/CaptchaWebView.kt)：App 裡的人機驗證
- [`CreateRoomViewModel.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/createroom/CreateRoomViewModel.kt)、[`RoomListPagingDataSource.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/RoomListPagingDataSource.kt)：建立房間、房間列表

</details>

清單上的核心邏輯是我寫的；周圍的骨架、測試和後來的部分修改由 AI 完成。

開發流程：

- 每個改動都走「設計 → 實作 → 獨立審查」；修正用 **mutation testing** 驗證：故意把 code 改壞，確認有 test 會 fail
- Integration test 打真的 PostgreSQL 和 Redis，並開 `-race`；push 前在本機跑，push 後在 GitHub Actions 用全新的 DB、不吃測試快取再跑一次，CI 上缺測試環境變數會 fail 而不是 skip
- 問題先在本機重現再修：讓 Redis 暫停（`CLIENT PAUSE`）、用 proxy 丟包或延遲回應、砍掉 Pub/Sub 連線、永遠不讀的 client
- Android 的邏輯用 JVM unit test 測（fake、`kotlinx-coroutines-test`、MockWebServer）；每個功能也在模擬器上連實際的 server 跑過 E2E

## 進度與接下來

2026-10-08 開始。

- **Server**：第一輪 milestone（M1–M10）在 2026-11-24 全部完成，2026-12-01 起部署在 Render 免費方案。第二輪（資料與 API、安全、可靠性與即時性）在 2026-12-29 完成
  - 已完成：不擋寫入的加 index 方式、歷史訊息用 id 翻頁、不能偽造的 client IP、每個 IP 的 request 和連線上限、Redis 和背景 worker 的 metrics 與告警、帳號安全（跨分頁登出、密碼外洩檢查、用人機驗證取代鎖帳號）、client 自己放棄的 request 記成 `499`、啟動時等資料庫和 Redis、乾淨的關機
- **網頁版**：跟著 server 的 milestone 一起做。backlog：沒收到 `user_hidden` 時移除被 ban 者的訊息（照 Android 的規則）、加測試框架
- **Android**：上面列的功能都完成了，簽名的 APK 放在 GitHub Releases。backlog：app 重開後還在的待送列表、多則訊息同時傳送

日期和細節見 [ROADMAP](ROADMAP.md#現況)。

## Tech Stack

- **Backend**: Go + gorilla/websocket + pgx
- **Frontend**: React + TypeScript + Vite
- **Android**: Kotlin、Coroutines + Flow、Jetpack Compose、Hilt、Retrofit + OkHttp、kotlinx.serialization、DataStore、Navigation 3、Paging 3
- **Database**: PostgreSQL 17
- **Cache**: Redis 7 (Pub/Sub)
- **Reverse Proxy**: Nginx 1.27
- **Infrastructure**: Docker Compose；Render 免費方案（backend）+ Neon（PostgreSQL）+ GitHub Pages（網頁版）；GitHub Actions（server 和 Android 的 CI、網頁部署、簽名 APK）
- **Observability**：本機是 Promtail → Loki → Grafana、Prometheus → Grafana；production 用 OpenTelemetry（OTLP）把 metrics 推到 Grafana Cloud
- **Middleware**: Request ID → Request logging → Metrics → Panic recovery → CORS（`net/http` + 自製 chain）
- **Metrics labels**：`http_requests_total` / `http_request_duration_seconds` 的 `path` 是 route pattern（如 `/rooms/{public_id}`，沒比對到 route 記成 `unmatched`），`method` 只收 HTTP 標準的九個（其他記成 `other`）；label 值不由 client 決定，避免被亂打 URL 撐爆 time series
- **Logging**: slog JSON，透過 context 自動帶 `request_id`
- **Reliability**: Panic recovery middleware, graceful shutdown (SIGTERM/SIGINT)
- **Schema Migration**: golang-migrate，server 啟動時自動套用，SQL embed 進 binary
- **Auth**: JWT access token（HS256，1 小時）+ opaque refresh token（rotation + duplicate use detection）；route 預設要登入，公開的要明寫 `publicGet` / `publicPost`；可選登入（沒帶 token 當訪客、帶了就要有效）用 `optionalAuthGet`，目前只有歷史訊息 `GET`

## Getting Started

### Prerequisites

- Go 1.27+
- Node.js 18+
- Docker

### Docker Compose（多 instance）

```bash
docker compose up --build
```

啟動後包含：PostgreSQL、Redis、兩個 Go server、Nginx load balancer、Loki + Promtail + Grafana（log aggregation）、Prometheus（metrics）。

| Service | URL |
|---|---|
| Nginx 入口 | `http://localhost:5390` |
| Server-1 / Server-2（直連，方便對 log） | `http://localhost:5388` / `http://localhost:5389` |
| Grafana | `http://localhost:5392`（admin / admin） |
| Prometheus | `http://localhost:5393` |

前端連線：

```bash
VITE_WS_URL=ws://localhost:5390/ws VITE_API_URL=http://localhost:5390 npm run dev
```

### Local Development（單機開發）

1. 單獨啟動 PostgreSQL 和 Redis：

```bash
docker run -d --name danmaku-db -p 127.0.0.1:3192:5432 -e POSTGRES_USER=danmaku -e POSTGRES_PASSWORD=danmaku -e POSTGRES_DB=danmaku -v danmaku_pgdata:/var/lib/postgresql/data postgres:17
docker run -d --name danmaku-redis -p 127.0.0.1:2907:6379 --tmpfs /data redis:7 --save ""
```

2. 啟動 Go server（啟動時會自動建立 / 更新資料表，見 [Database Migration](#database-migration)）：

```bash
cd server
go run ./cmd/server
```

3. 啟動前端：

```bash
cd client
npm install
npm run dev
```

4. 開啟 http://localhost:5173/danmaku/

### Git hooks

每個 clone 設定一次。pre-commit 檢查 `gofmt`、`go vet`、server 的 import 規則（要先 `brew install golangci-lint`，規則在 `server/.golangci.yml`）和前端 lint；pre-push 依 `server/`、`client/`、`android/` 有沒有變動，分別跑 server 測試、前端 build、Android lint。測試用獨立的 DB，以及被 gitignore 的 `server/.env.test`（從 `.env.test.example` 複製），也要設定一次：

```bash
git config core.hooksPath .githooks
docker exec danmaku-db createdb -U danmaku danmaku_test
cp server/.env.test.example server/.env.test
```

跑測試用 `server/test.sh`：它會載入 `.env.test`，再跑 `go test -race -p 1`（預設 `./...`，參數會原樣傳下去，例如 `server/test.sh ./internal/pgstore -run X -count=1`）。直接跑 `go test` 而沒設這兩個變數時，integration test 會 skip。

### 壓測工具

`server/cmd/loadtest` 用來在本機判斷「寫入是不是第一個瓶頸」。答案是不是，基準數字見 [ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)。同一台 Mac 的數字只能比較前後，不代表容量上限；本機每秒 25 萬個 frame 正常、50 萬個時整台機器的連線一起卡住（證據指向核心網路記憶體耗盡）。

- **只打本機：** 只接受 `localhost` / `127.0.0.1`、`danmaku_test` 和 Redis db 15，其他一律拒絕，結束時只清掉自己這次建立的資料。
- **情境：** `write`（純寫入）、`mixed`（單間熱門房，流量逐步加大）、`fanout`（大量觀眾、少量彈幕）、`rooms`（500 間小房）。
- **延遲：** 以固定速率發送，從排程時間開始算，所以 server 變慢不會讓延遲被低估；timeout 也計入 p99。
- **有效性：** 機器不夠閒、工具自己來不及、錯誤達 1% 時，那一級會標成無效。要在 Mac 閒置時跑。

先起 2 台 server，都連 `danmaku_test`，並設 `LOADTEST_TIMING_LOG=true`、`WS_MAX_CLIENTS=6000`、`WS_MAX_CLIENTS_PER_IP=6000`、`API_RATE_PER_IP=1000000`、`API_BURST_PER_IP=1000000`（工具的連線和 request 都來自同一個 IP）和同一把 `JWT_SECRET`；兩台的 `METRICS_PORT` 要不同（例如 9091、9092）。工具用同樣的 `JWT_SECRET`、`TEST_DATABASE_URL`、`TEST_REDIS_URL`：

```bash
cd server && go build -o /tmp/loadtest ./cmd/loadtest
/tmp/loadtest -scenario write -write-rate 100 \
  -servers http://127.0.0.1:6388,http://127.0.0.1:6389 \
  -metrics-servers http://127.0.0.1:9091,http://127.0.0.1:9092 \
  -server-pids "$PID1,$PID2" -server-logs s1.log,s2.log -out write.json
```

## API

| Method | Path | 要登入 | 說明 |
|---|---|---|---|
| `GET` | `/rooms/{public_id}/messages` | 可選 | 該房間的歷史訊息，一律由舊到新、最多 100 則。不帶參數是最新的 100 則；`?after=<id>` 是緊接在這則之後的 100 則（補斷線期間），`?before=<id>` 是緊接在這則之前的 100 則（往上捲）。翻頁：看 `Has-More` header，`true` 就用最新（`after`）或最舊（`before`）那則的 id 再拿一次，`false` 就是到底了（不帶參數時指有沒有更舊的）。不要用則數判斷，一頁幾則以後可能會改。`after` / `before` 只能擇一，必須是這間房裡存在的訊息 id、正整數的標準寫法（不收 `+5`、`005`），否則回 `400 invalid_cursor`；`after` 是最新那則、`before` 是第一則時回 `[]`。id 在寫入時決定，不是 commit 的順序：同時送出的兩則，id 小的可能比較晚出現，`after` 會漏掉它（不帶參數重新整理時，若它還在最新 100 則內會補回來）（[ADR 0041](docs/design/0041-history-id-cursor.md)）。房間不存在或已刪除回 `404`，沒有訊息回 `[]`。發送者已刪除的訊息 `username` 是 `null`。被 ban 的人的訊息不回；帶 `Authorization: Bearer` 時，自己的訊息照樣回（被 ban 的人看得到自己的）。沒帶 header 當訪客；帶了但格式錯、token 無效或過期回 `401`（client 應 refresh 後重送）。訪客回 `Cache-Control: public, s-maxage=1`，帶 token 回 `private, no-store`，兩者都有 `Vary: Authorization` |
| `POST` | `/rooms/{public_id}/messages` | ✓ | 在該房間發彈幕 `{"content": "..."}`：最多 100 字、不可全空白、不可含控制字元 / 零寬字元 / 雙向控制字元（PRECIS Freeform，RFC 8264；換行也不行）。只檢查不改寫：存的是原樣；按 user 限流（3 則 / 1 秒 + 20 則 / 10 秒）。房間不存在或已刪除回 `404`。成功回 `201` + 訊息，並廣播給已 `join` 這個房間的 WS 連線。可帶 `Idempotency-Key: <UUID>`（格式錯回 `400 invalid_idempotency_key`）：同一個使用者 24 小時內用同一個 key 重送，回 `201` + 原本那則（不新增、不廣播、不受限流；內容不同也回原本那則）；帶 key 時回應和廣播多一個 `idempotency_key` 欄位；沒帶就照舊 |
| 任何 method | `/messages` | | **已移除**：回 `410 Gone`，請改用 `/rooms/{public_id}/messages` |
| `POST` | `/rooms` | ✓ | 建立房間 `{"room_name": "..."}`：1～30 字（彈幕的 100 字也一樣：以 Unicode code point 計，❤️ = U+2764 + U+FE0F 算 2 個），字元規則同彈幕，另外**頭尾不可有空白**（不幫忙 trim，直接回 `400`）、不可有連續空白、不可有超過 2 個連續的 combining mark；每個 user 最多 3 個未刪除的房間，超過回 `403`。成功回 `201` + 房間 `{"public_id", "room_name", "owner_username", "created_at"}` |
| `GET` | `/rooms/{public_id}` | | 查房間；不存在或已刪除一律回 `404` |
| `GET` | `/rooms` | | 房間列表（未刪除，新的在前），cursor 分頁：`?limit=`（預設 20、最多 50）、`?page_token=`（上一頁回的 `next_page_token`，原樣帶回）。回 `{"rooms": [{"room_name", "public_id"}], "next_page_token"}`，沒有下一頁時不帶 `next_page_token`；`limit` 超過 50 視為 50，不是正整數才回 `400`（`invalid_limit`），token 不合法回 `400`（`invalid_cursor`）。`?sort=viewers`：人最多的房間在前，每筆多 `viewer_count`，`limit` 規則同上，不分頁（帶 `page_token` 回 `400 page_token_not_supported`），`sort` 其他值回 `400 invalid_sort`，讀不到排行回 `503 viewer_ranking_unavailable` |
| `GET` | `/me/rooms` | ✓ | 自己的房間列表，參數和回應同 `GET /rooms`。`Cache-Control: no-store` |
| `GET` | `/rooms/{public_id}/me` | ✓ | 自己在這間房的角色 `{"role": "owner" \| "moderator" \| "viewer"}`；被 ban 的人也回 `viewer`。`Cache-Control: no-store` |
| `GET` | `/rooms/{public_id}/roles` | ✓ | 房管和被 ban 的人（只有房主和房管能看，否則 `403 room_forbidden`），分頁參數同 `GET /rooms`。回 `{"roles": [{"user_id", "username", "role", "assigned_by", "assigned_by_username", "created_at"}], "next_page_token"}`。`Cache-Control: no-store` |
| `PUT` | `/rooms/{public_id}/roles/{user_id}` | ✓ | 指派房管或 ban：`{"role": "moderator" \| "banned"}`，回 `204`，可重送。規則見下方 |
| `DELETE` | `/rooms/{public_id}/roles/{user_id}` | ✓ | 撤銷房管或解除 ban，回 `204`，可重送 |
| `GET` | `/ws` | | WebSocket，接收即時廣播。連上後要送 `join` 進房才收得到該房間的彈幕；連上是匿名，可在連線內送 auth frame 登入（見下方） |
| `POST` | `/register`、`/login` | | 註冊 / 登入，`/login` 回 access token + refresh token |
| `GET` | `/me` | ✓ | 目前登入的 user `{"id", "username"}`；F5 後 client 用它取得身分。`Cache-Control: no-store` |
| `POST` | `/refresh`、`/logout` | | 用 refresh token 換新的一組 / 作廢 |
| `GET` | `/healthcheck` | | 健康檢查 |
| `GET` | `/metrics`（只在 `METRICS_PORT`） | | Prometheus metrics；不在公開的 API port 上 |

- 要登入的 endpoint 帶 `Authorization: Bearer <access token>`。沒帶、token 無效或過期一律回同一個 `401`（`WWW-Authenticate: Bearer`），client 用 refresh token 換新的再重送
- HTTP 錯誤一律回 `{"error": {"code": "...", "message": "..."}}`，`Cache-Control: no-store`。`code` 給程式判斷、client 用來對應翻譯，`message` 是後備文字。例外：打錯路徑或用錯 method 時，mux 內建的 `404` / `405` 是純文字
- `/register` 的密碼要 8–72 bytes（否則 `400 password_length`），而且不能是常見密碼或曾經外洩的密碼（`400 password_too_common`）。外洩資料查 Have I Been Pwned，server 要能連到 `api.pwnedpasswords.com`；連不上時照常註冊，log 會有一筆 WARN
- `/login` 失敗（格式不合法、帳號不存在、密碼錯）一律回同一個 `400`（`invalid_credentials`），不是 `401`：讓 `401` 只代表 access token 失效，client 的自動 refresh 不用排除 `/login`
- 同一個帳號 15 分鐘內最多試 10 次登入，成功就歸零。用完後 `/login` 回 `429`：沒設 Turnstile 時是 `rate_limited`；有設時是 `captcha_required`，`error` 裡多一個 `captcha_site_key`。client 用它跑 Cloudflare Turnstile，把拿到的 token 放進選填的 `captcha_token`，連同帳號密碼重送一次。一個 token 換一次機會，每個帳號 15 分鐘最多 10 次；token 無效會再回 `captcha_required`，不扣次數。`Retry-After` 是「不驗證的話要等多久」
- 角色：房主 > 房管 > 一般觀眾，只能上對下；只有房主能指派或撤銷房管；房管能解除房主 ban 的以外的 ban。沒有權限回 `403 room_forbidden`，動不了這個對象回 `403 room_target_forbidden`，指派被 ban 的人回 `409 room_role_conflict`，對象不存在回 `404 user_not_found`，`role` 不合法回 `400 invalid_role`
- Ban 是房間級的 shadow ban：被 ban 的人一樣回 `201`，但不廣播，`GET` 也會濾掉；解除後全部回來。不影響登入
- WS 訊息格式是 `{"type": ..., "payload": ...}`：
  - `message`：新彈幕，payload 跟 `POST /rooms/{public_id}/messages` 的回應相同（帶 `Idempotency-Key` 送出的才有 `idempotency_key`，讓發送者的 client 對應自己的待送訊息；歷史 `GET` 不帶）
  - `user_hidden`：`{"user_id": ...}`，有人剛被 ban，client 移除他的彈幕。不發給本人，不保證送達
  - `error`：只送給那條連線，連線不會斷，`code` 有：
    - `ws_write_forbidden`：client 從 WS 送訊息（發彈幕要走 `POST /rooms/{public_id}/messages`）
    - `ws_auth_failed`：auth 失敗（token 無效、user 不存在），連線退回匿名
    - `ws_auth_expired`：token 到期，連線退回匿名
    - `ws_room_not_found`：`join` 的房間不存在或已刪除（payload 格式錯也是這個），重試沒用
    - `ws_join_unavailable`：server 暫時無法進房（DB / Redis 出問題或逾時），client 用 backoff + jitter 重試
    - `ws_already_in_room`：已經在房間裡又送 `join`（要先 `leave`）
    - `ws_not_in_room`：不在任何房間卻送 `leave`
  - `auth_ok`：auth 成功，payload `{"user": {"id", "username"}, "expires_in": 秒數}`
  - `join_ok` / `leave_ok`：進房 / 離房成功，payload `{"room": "<public_id>"}`
  - `pong`：回應 client 的 `ping`
- WS keepalive：client 每 25 秒送 `{"type": "ping"}`，server 回 `{"type": "pong"}`；server 也每 25 秒送 WebSocket protocol ping（瀏覽器自動回 pong），75 秒沒收到任何東西就斷線。目的是讓閒置連線不被 nginx `proxy_read_timeout`（60s）切掉，並偵測半開連線
- WS 關閉：server 關機（例如部署）時對每條連線送 close code `1001 Going Away`，等 client 回 close frame 再斷（期限內沒回就強制斷）。client 不用特別處理，照一般斷線重連即可（[ADR 0024](docs/design/0024-websocket-graceful-shutdown.md)）
- 連線數滿了（`WS_MAX_CLIENTS`）：仍然先完成 upgrade，再送 close code `1013 Try Again Later`（reason `server full`），等 client 回 close frame 再斷，總共最多 2 秒。client 一樣退避重連；網路太差時仍可能只看到 `1006`，要確定原因就查 server log 的 `too many connections`，用同一個 `request_id` 可以在 access log 找到 `client_ip`
- 同一個 IP 開太多條（`WS_MAX_CLIENTS_PER_IP`）：流程同上，close code 是 `1008`（reason `too many connections from this ip`）；兩個上限同時碰到時回 `1008`。送太多 frame 也是 `1008`（reason `too many messages`，見下方「WS 限流」）
- 同一個 IP 的 HTTP request 太密（`API_RATE_PER_IP`）：`/ws` 在 upgrade 之前就回 `429`，瀏覽器只看得到 `1006`，照一般斷線退避重連
- WS 進房：client 送 `{"type": "join", "payload": {"room": "<public_id>"}}`，收到 `join_ok` 之後才會收到該房間的 `message`。一條連線同時最多在一個房間；換房 = 先送 `{"type": "leave"}` 再 `join`。斷線時 server 自動離房。`join_ok` 之前發出的彈幕不會補送（Redis Pub/Sub 不存訊息），client 收到 `join_ok` 後要再抓一次歷史訊息（server 等 Redis 確認訂閱好了才回 `join_ok`，所以兩者中間不會有漏掉的訊息）
- WS 登入：client 送 `{"type": "auth", "payload": {"token": "<access token>"}}`。快到期時在同一條連線再送一次新的 token 續期；送別人的 token 會直接換身分
- WS 限流：每條連線每秒最多 5 個 frame（`auth` / `join` / `leave` / `ping` 都算），1 秒內的第 6 個就**斷線**（close code `1008`，reason `too many messages`），client 照一般斷線重連。聊天訊息走 `POST`，不算在內。client 不能假設送出的 frame 一定有回應：送 `join` 後要自己設 timeout（前端是 5 秒），逾時就用 backoff 重送；重送後收到 `ws_already_in_room` 代表第一次的 `join` 其實成功了

## Request ID & Log 追蹤

每個 request 都有 request ID：client 帶合法的 `X-Request-ID`（`[A-Za-z0-9_-]{1,64}`）就沿用，否則由 server 產生，並回傳在 response header。同一個 request 的所有 log 都帶相同的 `request_id`；WebSocket 連線沿用 upgrade request 的 ID，所以整條連線的 log 可以用同一個 ID 串起來。

```bash
curl -si -H 'X-Request-ID: test-123' localhost:5388/healthcheck   # response header 會帶 X-Request-ID
docker logs danmaku-server-1 2>&1 | grep '"request_id":"test-123"'
```

經過 nginx（`localhost:5390`）時，nginx 不驗證 ID（規則只寫在 server，避免兩邊不同步）：client 有帶就原樣轉給 server，沒帶才補上 nginx 的 `$request_id`。access log 記的是 server 回傳的 `X-Request-ID`，也就是 server 驗證後最後採用的值，所以 nginx 和 server 的 log 一定一致：

```bash
curl -si -H 'X-Request-ID: test-456' localhost:5390/healthcheck
docker logs danmaku-nginx 2>&1 | grep 'request_id=test-456'          # 也會顯示轉發到哪台 upstream
docker compose logs server-1 server-2 | grep '"request_id":"test-456"'
```

## CORS

CORS middleware 依 `CORS_ORIGINS` 決定哪些網站的前端可以讀取 API response（只影響瀏覽器，curl / mobile app 不受影響）：

- `*`（預設）：所有網站都允許
- allowlist：Origin 在清單內才回寫 `Access-Control-Allow-Origin`，並加上 `Vary: Origin`
- Preflight（`OPTIONS` + `Origin` + `Access-Control-Request-Method`）由 middleware 直接回 `204`，不進 handler
- 允許的 request header：`Content-Type`、`Authorization`、`Idempotency-Key`
- 允許的實際 response 會加 `Access-Control-Expose-Headers: Retry-After, Has-More`：瀏覽器預設只讓 JS 讀少數幾個 response header，前端要讀 `429` 的 `Retry-After` 和歷史 API 的 `Has-More` 必須 expose（DevTools / curl 一律看得到，不受影響）
- 設定格式錯誤（含 path、缺 scheme、`*` 與其他 origin 混用）時 server 啟動失敗，log 會指出是哪一項
- 比對是字串完全相等，所以 origin 必須跟瀏覽器送的寫法一樣（全小寫、不寫預設 port `:443` / `:80`、沒有 query / fragment / 帳號），否則啟動失敗並提示正確寫法

GitHub Pages 前端的 origin 是 `https://jay41chen.github.io`（不含 `/danmaku/` 路徑）。

```bash
curl -si -X OPTIONS localhost:5388/rooms/legacy00000/messages \
  -H 'Origin: https://a.com' -H 'Access-Control-Request-Method: POST'   # 204 + Access-Control-Allow-* headers
```

## Database Migration

Schema 由 [golang-migrate](https://github.com/golang-migrate/migrate) 管理。server 啟動時，在建立 DB 連線池之前先執行 `m.Up()`，把還沒跑過的 migration 依序套用；已經是最新版本時直接略過。

- SQL 檔在 `server/migrations/`，compile 時 embed 進 binary，部署只需要執行檔
- 檔名格式 `{version}_{title}.{up|down}.sql`：`up` 套用變更，`down` 撤銷變更
- DB 目前的版本記在 `schema_migrations` 表（`version`、`dirty`）

| Version | 內容 |
|---|---|
| `000001_create_messages` | 導入 migration 前手動建的 schema（baseline）。用 `IF NOT EXISTS`，已有資料表的 DB 只會記成 version 1 |
| `000002_messages_created_at_timestamptz` | `created_at` 改為 `TIMESTAMPTZ NOT NULL`（舊值當成 UTC） |
| `000003_messages_id_identity` | `id` 從 `SERIAL` 改為 `BIGINT GENERATED ALWAYS AS IDENTITY`，編號接續原本的最大值 |
| `000004_create_users` | `users` 表；`lower(username)` unique index（不分大小寫唯一） |
| `000005_create_refresh_tokens` | `refresh_tokens` 表（存 SHA-256 hash、`expires_at`、`revoked_at`），`user_id` FK + index |
| `000006_add_refresh_token_revoked_reason` | 加 `revoked_reason`，並 CHECK 它跟 `revoked_at` 要同時有值或同時是 NULL |
| `000007_rename_revoked_reason_reuse` | `revoked_reason` 的值 `reuse` 改名為 `reuse_detected` |
| `000008_rename_revoked_reason_duplicate_use` | `reuse_detected` 改名為 `duplicate_use_detected`（目前的值：`rotated` / `logout` / `duplicate_use_detected`） |
| `000009_messages_add_user_id` | `messages` 加 `user_id`（nullable FK → `users.id`，`ON DELETE SET NULL`，訊息保留）+ index |
| `000010_create_rooms` | `rooms` 表（`public_id` unique、soft delete）；種下系統帳號 `admin`（不能登入）和 `legacy00000` 房間（id 1）；`messages` 加 `room_id`（`DEFAULT 1`，由 000011 拿掉）+ index |
| `000011_messages_room_id_drop_default` | 拿掉 `messages.room_id` 的 `DEFAULT 1`（expand / contract 的 contract 步驟），INSERT 一定要帶 `room_id`。上線後若要把後端退回 `2c17ac8` 之前的版本（INSERT 不帶 `room_id`），要先手動跑 000011 的 down |
| `000012_create_user_credential_state` | `user_credential_state` 表（`user_id` PK/FK，`valid_after`）：refresh token 「撤銷全部」改成只寫 `valid_after`，`created_at` 在這之前（含）的 token 一律無效，不再 UPDATE `refresh_tokens`。並依既有的 `duplicate_use_detected` 資料 backfill `valid_after`（每個 user 取最晚的 `revoked_at` / `created_at`），舊 token 部署後再出現不會再觸發撤銷。只新增表，部署一次就好 |
| `000013_rooms_created_at_public_id_idx` | `rooms(created_at, public_id) WHERE deleted_at IS NULL` 的 partial index，給房間列表的 cursor 分頁用（`ORDER BY created_at DESC, public_id DESC`，`public_id` 當 tiebreaker） |
| `000014_create_room_roles` | `room_roles` 表（`room_id` + `user_id` PK，`role` 是 `moderator` / `banned`，`assigned_by`）：房管和房間級 ban。房主看 `rooms.owner_id` |
| `000015_create_idempotency_keys` | `idempotency_keys` 表（`user_id` + `key` UUID PK，`message_id` FK cascade，`created_at` 有 index）：POST 訊息的 idempotency key；每台 server 每小時刪掉超過 24 小時的 |

### 新增 migration

1. 在 `server/migrations/` 建立下一號的 `.up.sql` 和 `.down.sql`
2. 整份 SQL 用 `BEGIN;` / `COMMIT;` 包起來，失敗時整個 rollback
   - pgx driver 把整份檔案用一次 `Exec` 送出，Postgres 會自動當成一個 transaction（implicit transaction），所以 `000004`～`000009` 沒包也是 atomic；仍然明確寫出來，避免日後開 `x-multi-statement`（改成逐句送）或換 driver 時失去保護。已套用的不回頭補
   - 例外：`CREATE INDEX CONCURRENTLY` 不能放在 transaction 裡，寫法見下方「大表加 index」
   - 不管有沒有 rollback，失敗後版本都會被標成 `dirty`，要手動處理（見下方「查詢版本 / 手動退版」）
3. 重新 build / 重啟 server 即套用（SQL 是 embed 的，只改 SQL 不重新 build 不會生效）

注意：

- **已經套用（部署）過的 migration 不能修改**：DB 記錄該版本已執行，改了也不會重跑。要修正請新增下一號
- **不要留空的 migration 檔**：空檔一樣會被執行並記錄版本，之後補上的內容永遠不會跑
- 寫完先在臨時 DB 測 up → down → up，並確認結果（例如下一筆的 `id`），不要只看有沒有報錯

### 大表加 index：`CREATE INDEX CONCURRENTLY`

一般的 `CREATE INDEX` 在建立期間會擋住這張表的**寫入**（讀取不受影響），擋住的時間跟表的大小成正比。`CONCURRENTLY` 建立期間寫入照常，代價是比較慢、不能在 transaction 裡、失敗時會留下半成品（[ADR 0040](docs/design/0040-concurrent-index-migrations.md)）。

本機實測（`danmaku_test`，`messages` 約 200 萬列，Postgres 17，MacBook Air M1，只能相對比較）：

| | 建 index | 建立期間的 INSERT | 建立期間的 SELECT |
|---|---|---|---|
| `CREATE INDEX` | 3.65 秒 | 等了 3.12 秒（直到 index 建完） | 0.11 秒 |
| `CREATE INDEX CONCURRENTLY` | 4.15 秒 | 0.11 秒 | 0.11 秒 |

**什麼時候用**：新 index 所在的表**又大、又一直被寫入**才用，目前是 `messages`。`rooms`、`users` 這類小表用一般的 `CREATE INDEX`，照上面的規則包 `BEGIN` / `COMMIT`。`refresh_tokens`、`idempotency_keys` 到時候看表的大小再決定。

**寫法**：

- 一份 migration 只放**一句** `CREATE INDEX CONCURRENTLY`，旁邊不放任何其他 statement，也不包 `BEGIN` / `COMMIT`。要建兩個 index 就拆成兩份 migration
  - 原因：pgx driver 把整份檔案用一次 `Exec` 送出。檔案裡有兩句以上時，Postgres 會自動當成一個 transaction（implicit transaction），`CONCURRENTLY` 就會失敗：`CREATE INDEX CONCURRENTLY cannot run inside a transaction block`（SQLSTATE 25001）。實測兩句放同一份時，兩個 index 都沒建、版本被標成 `dirty`；只有一句時正常建好
  - 明確寫 `BEGIN` 也一樣會失敗
- **up 不加 `IF NOT EXISTS`**：上一次失敗留下的半成品同名，`IF NOT EXISTS` 會印出 `NOTICE ... already exists, skipping` 然後回報成功，版本被記成完成，壞掉的 index 留在 DB 裡，查詢永遠不會用到它
  - `server/migrations/concurrent_index_test.go` 會擋下同時有 `CONCURRENTLY` 和 `IF NOT EXISTS` 的檔案。「一份只放一句」不另外檢查：放了兩句的話，整合 test 對乾淨的 `danmaku_test` 跑 migration 時就會失敗（本機 `./test.sh`、pre-push、CI 都會跑）
- down 用 `DROP INDEX CONCURRENTLY IF EXISTS`，同樣一份只放一句。up 嚴格、down 寬鬆：up 每次部署自動跑，有問題要當場失敗；down 是人在處理事故時手動跑，要能重跑

**失敗時會留下兩樣東西**（實測：在有重複值的欄位建 `UNIQUE` index）：

| | 在哪裡 | 看起來像 | 為什麼 |
|---|---|---|---|
| 半成品 index | Postgres 的 `pg_index` | `indisvalid = false`（`\d messages` 顯示 `INVALID`） | `CONCURRENTLY` 分好幾個階段各自 commit，失敗時沒辦法整個 rollback |
| dirty 版本 | `schema_migrations` | `dirty = true`，之後 server 每次啟動都在 migration 這步報錯 | golang-migrate 執行失敗時都會這樣標 |

表裡的資料不受影響。一般的 migration 失敗時整份 rollback，只會留下 dirty；`CONCURRENTLY` 是唯一會多留一個半成品的情況。收拾的步驟見下一節。

檢查 index 是否可用：

```sql
SELECT c.relname, i.indisvalid, i.indisready
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE NOT i.indisvalid;
```

`indisready = true` 但 `indisvalid = false` 的 index 最浪費：每次寫入都要維護它，查詢卻不會用。

### 查詢版本 / 手動退版

目前沒有引入 migrate CLI，down 用 psql 手動執行（以 local DB 為例）：

```bash
# 查目前版本
docker exec -i danmaku-db psql -U danmaku -c "SELECT * FROM schema_migrations"

# 退回一版：執行該版的 down，再把版本改成前一版
docker exec -i danmaku-db psql -U danmaku -v ON_ERROR_STOP=1 < server/migrations/000003_messages_id_identity.down.sql
docker exec -i danmaku-db psql -U danmaku -c "UPDATE schema_migrations SET version = 2"
```

`000001` 的 down 會 `DROP TABLE`，刪除所有訊息，只在本機重建 DB 時使用。

#### migration 失敗後（`dirty = true`）

golang-migrate 看到 `dirty = true` 就拒絕再跑任何 migration，server 每次啟動都會在這步報錯，直到有人手動處理。

**「退版」和「改版本號」是兩件事**：

| | 版本號 | schema | 什麼時候用 |
|---|---|---|---|
| 退版（跑 down） | N → N-1 | 執行 N 的 `.down.sql`，**真的撤銷** N 做的改動 | N 已經成功套用，想把它撤掉 |
| 改版本號（相當於 `migrate force N-1`） | 直接改成 N-1、清掉 dirty | **完全不動** | N 失敗了，要讓紀錄跟 DB 的實際狀態一致 |

這個專案沒有引入 migrate CLI，「改版本號」就是一句 SQL：

```sql
UPDATE schema_migrations SET version = <N-1>, dirty = false;
```

這句 SQL 等於宣告「DB 現在就是 N-1 的樣子」，**這句話必須是真的**。所以要先讓 DB 回到 N-1，再改紀錄，順序不能反過來：

1. **修好失敗的原因**：例如資料有重複值、或檔案裡放了兩句 `CONCURRENTLY`。已經部署過的檔案不能改（見上方），但失敗的版本沒有被記成完成，可以修正那份檔案後重新部署
2. **把 DB 恢復成 N-1 的樣子**：
   - 一般的 migration：整份已經 rollback，什麼都不用做
   - `CONCURRENTLY`：刪掉半成品，`DROP INDEX CONCURRENTLY <index 名稱>;`（不能和其他 statement 一起送）
3. **改版本號**：`UPDATE schema_migrations SET version = <N-1>, dirty = false;`
4. **重新啟動 server**：`m.Up()` 看到版本是 N-1，會重新跑一次 N

常見的錯：

- **改成 N 而不是 N-1**：等於宣告 N 已經完成，下次啟動直接跳過，index 永遠不會建
- **沒做第 2 步就改版本號**：重跑 N 時撞到 `relation "..." already exists`，又變回 dirty
- **為了跳過第 2 步在 up 加 `IF NOT EXISTS`**：重跑「成功」，但留下來的是那個 INVALID 的 index

## Local Dev vs Production

| | Local (Docker Compose) | Production (Render) |
|---|---|---|
| Server | Go x2 + Nginx LB | Go x1（Render 免費方案只能一台，閒置 15 分鐘會休眠） |
| Database | PostgreSQL container | Neon PostgreSQL（免費方案） |
| Cache | Redis container | Render Key Value（Valkey，免費方案） |
| Logs | Promtail → Loki → Grafana | Render dashboard 的 Logs |
| Metrics | Prometheus（每 15 秒來抓）+ Grafana | server 每 60 秒推到 Grafana Cloud（OTLP） |
| Alerts | `config/alert-rules.yml`，在 Prometheus 的 `/alerts` 看 | 同一份檔案匯入 Grafana Cloud |

Loki、Promtail、Grafana、Prometheus 這些 container 只存在於 local dev 環境，不部署到 production。

告警目前只顯示狀態，沒有設通知。改了 `config/alert-rules.yml` 之後，production 那份要手動重新匯入：Grafana Cloud 的 Alerting → Alert rules → More → Import alert rules，匯入時不要選暫停（Pause）。規則有單元測試：`promtool test rules config/alert-rules.test.yml`。

## Deployment

| | 平台 | 觸發方式 |
|---|---|---|
| Frontend | GitHub Pages | push 到 `dev` 且有改到 `client/**`（`.github/workflows/deploy-frontend.yml`），也可在 Actions 手動跑 `workflow_dispatch`；`VITE_API_URL` / `VITE_WS_URL` 放在 GitHub Secrets |
| Backend | Render web service（Root Directory `server`，build `server/Dockerfile`）+ Neon（PostgreSQL）+ Render Key Value（Valkey），都在 Singapore | Render 從 GitHub repo build 並部署；migration 在 server 啟動時自動套用。免費方案閒置 15 分鐘會休眠，第一個 request 要等 30–60 秒喚醒（web 和 Android 都有 `WakeGate` 先打 `/ping` 等它醒） |
| Android APK | GitHub Releases | push `android-vX.Y[.Z]` tag → `android-release` workflow：版本號從 tag 算（versionCode = major*10000+minor*100+patch），用 repo secrets 的 keystore 簽章，驗憑證 SHA-256 與版本號後建 draft release；手動填 release notes 再按 Publish。本機 build 的版本是 `dev` / 1，不拿來發布 |
| Server CI | GitHub Actions | push 到 `dev` 且有改到 `server/**`（`.github/workflows/server-ci.yml`）：測試（Postgres、Redis 用 service container，`-count=1` 不吃測試快取）+ `docker build`，不擋部署 |

Render 上的 env（`DATABASE_URL`、`REDIS_URL`、`JWT_SECRET`、`CORS_ORIGINS`、`CLIENT_IP_HEADER=True-Client-IP`）都在 dashboard 設定，**不進 repo**。`DATABASE_URL` 用 Neon 的 direct 連線（不經 PgBouncer：transaction mode 會讓 migration 的 advisory lock 失效），`pool_max_conns=4`。`JWT_SECRET` 沒設時 server 會 fail fast 起不來，部署前先確認。

不做 keep-alive 定時喚醒：`/healthcheck` 會 ping Neon，讓 server 一直醒著會用掉超過 Neon 免費額度的運算時數。

### 多台（replicas）

Render 免費方案只能跑一台，所以 production 目前是單台；跨 instance 的行為在本機 Docker Compose（兩台 + Nginx）驗證。

- server 本身沒有不能重建的狀態（JWT 各台用同一把 `JWT_SECRET` 驗、refresh token 在 PostgreSQL、限流計數在 Redis、彈幕透過 Redis Pub/Sub 廣播），所以**不需要 sticky session**；換成付費方案開多台時不用改程式。
- 2026-10-29 在舊平台 Railway 用 replicas = 2 驗證過：落在不同台的 A（登入）發彈幕、B（訪客）收得到。
- `/metrics` 在另一個 port（`METRICS_PORT`），Render 只對外開放 `PORT`，所以從網路上讀不到，免費方案也不收內網流量。production 改由每台 server 自己把 metrics 推到 Grafana Cloud；每次啟動用一個新的 `instance`，多台時各是各的時間序列，不會只看到其中一台。

### 換部署平台（backend）

server 只依賴 Dockerfile、env、Postgres / Redis 標準協定，沒有平台專屬設定檔，換平台照下面清單做即可。前端固定在 GitHub Pages，只需要改它指向的 API 位址。

1. **建 service**：從 `server/Dockerfile` build（build context 是 `server/`），image 入口 `/server`、會讀平台給的 `PORT`。確認平台只對外開放 `PORT`，不會開 `METRICS_PORT`（預設 9091）。平台必須支援 WebSocket；health check 設 `/healthcheck`。
2. **Postgres**：開新的空 DB 即可，server 啟動時會自動套 migration。要保留資料時用 `pg_dump --no-owner --no-acl` 匯出再匯入。託管服務常要求 TLS，`DATABASE_URL` 加 `sslmode=require`；`pool_max_conns` 在新主機上重新決定（[ADR 0021](docs/design/0021-resync-get-spike-and-pool-size.md)）。
3. **Redis**：**不用搬資料**（只放 Pub/Sub 和限流計數，都是暫時的），開一個新的即可。
   - 託管的可能是 Redis 也可能是 Valkey（Redis 改授權後的 fork，協定相容，用到的指令兩邊都有），server 不用改；本機 `docker-compose.yml` 和 `deploy/fault/` 的 image 改成跟 prod 同一個，故障實驗的結果才有參考價值。
   - 啟動時 Postgres 和 Redis 連不上，server 會每秒重試，各最多 30 秒，還是連不上才退出；密碼錯這類設定錯誤會馬上退出（[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md) Fix 5）。
4. **env**：照下方 [Environment Variables](#environment-variables) 填 `DATABASE_URL`、`REDIS_URL`、`JWT_SECRET`、`CORS_ORIGINS`、`CLIENT_IP_HEADER`；要看 metrics 的話再加 `OTEL_EXPORTER_OTLP_ENDPOINT`、`OTEL_EXPORTER_OTLP_HEADERS`。`JWT_SECRET` 沿用舊值，已登入的使用者就不會被登出；換新值也只是大家要重新登入。
5. **`CLIENT_IP_HEADER`（最容易錯，而且設錯不會報錯）**：查新平台的 proxy 會**覆蓋**哪個 header，而且值要是**單一 IP**。目前程式只接受單一 IP；值是 `X-Forwarded-For` 那種逗號分隔的清單時會解析失敗、退回 RemoteAddr，所有人共用同一個限流計數，**整台也只收得下 `WS_MAX_CLIENTS_PER_IP`（預設 10）條 WS、每秒只收 `API_RATE_PER_IP`（預設 20）個 request**；設錯時 log 會出現一筆 `client ip header unusable` 開頭的 warn（auth 和 WS 各一次），`client_ip_fallback_total` 也會增加（在 Grafana Cloud 或 `METRICS_PORT` 看）。已知的值：Render 用 `True-Client-IP`、Railway 用 `X-Real-IP`、本機 Nginx 用 `X-Real-IP`（`config/nginx.conf` 用 `$remote_addr` 覆蓋）。
6. **前端**：改 GitHub Secrets 的 `VITE_API_URL`、`VITE_WS_URL`（`wss://`），在 Actions 手動跑 Deploy Frontend（`workflow_dispatch`）。新的 API 位址要在 `CORS_ORIGINS` 允許的前端 origin 下測。
7. **驗證**：
   - `curl https://<新位址>/healthcheck` 回 200。
   - 前端登入、發彈幕，另一個瀏覽器（訪客）收得到。
   - 限流讀到真實 IP：用同一個網路連續註冊直到 429，再換另一個網路（如手機熱點）註冊，應該不受影響。
   - 不能偽造：帶 `-H "<CLIENT_IP_HEADER>: 203.0.113.1"` 連打註冊，每次換不同的假 IP；如果一直不會 429，代表平台沒有覆蓋這個 header，client 可以偽造。
8. **收尾**：驗證通過後再關掉舊平台的 service 和 DB；更新本文件的 [Deployment](#deployment) 表和 [Local Dev vs Production](#local-dev-vs-production)。

## Environment Variables

Docker Compose 模式下由 `docker-compose.yml` 的 `environment` 覆蓋，以下為 Local Development 的預設值。

| Variable | Description | Local Default |
|---|---|---|
| `REDIS_URL` | Redis 連線 URL（`redis://` 或 `rediss://`）；密碼有特殊字元時要 percent-encode（如 `@` → `%40`） | `redis://localhost:2907` |
| `DATABASE_URL` | PostgreSQL 連線字串（URL 或 `host=... user=...` 格式）；URL 的密碼有特殊字元時要 percent-encode（如 `@` → `%40`、`#` → `%23`）。連線池上限用 `pool_max_conns=N` 加在 URL 上；沒設時是 pgx 預設的 max(4, CPU 數)。上線時從 CPU 數 × 2 開始，在目標主機上實測（[ADR 0021](docs/design/0021-resync-get-spike-and-pool-size.md)） | `postgres://danmaku:danmaku@localhost:3192/danmaku` |
| `PORT` | Server 監聽 port | `8080` |
| `METRICS_PORT` | `/metrics` 監聽的 port，不能和 `PORT` 相同。**不要對外開放**：它沒有任何驗證。同一台機器直接跑兩個 server 時，兩個要設不同的值 | `9091` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | 把 metrics 推到哪裡：OTLP 的 base URL，server 會自己接上 `/v1/metrics`。有設就每 60 秒推一次，推失敗只記 warn log；格式錯誤時拒絕啟動。值從 Grafana Cloud 帳號頁的 OpenTelemetry → Configure 取得 | 空（不推） |
| `OTEL_EXPORTER_OTLP_HEADERS` | 推 metrics 用的認證 header，格式 `Authorization=Basic%20...`，**裡面有 token**。前後不要加引號 | 空 |
| `CLIENT_IP_HEADER` | 限流、每 IP 的 WS 連線上限和 access log 的 `client_ip` 從哪個 header 讀（如 `X-Real-IP`）；只能設成前面那層 proxy 會**覆蓋**的 header，否則 client 可以偽造。沒設時用連線的 RemoteAddr，在 proxy 後面會變成所有人共用同一個計數。有設但 request 沒帶或值不是單一 IP 時也會退回 RemoteAddr，此時 metric `client_ip_fallback_total{reason="missing"\|"unparsable"}` 會增加，auth 和 WS 各在第一次發生時記一筆 warn log | 空（用 RemoteAddr） |
| `JWT_SECRET` | 簽 access token（JWT，HS256）用的 secret，**至少 32 bytes**，所有 server instance 要用同一把；沒設或太短時拒絕啟動。產生方式：`openssl rand -base64 48` | **必填**，無預設值 |
| `TURNSTILE_SITE_KEY` | Cloudflare Turnstile 的 sitekey（公開的），登入需要驗證時回給 client。要跟 `TURNSTILE_SECRET_KEY` 一起設，只設一個會拒絕啟動。**網頁支援驗證後才設** | 空（關閉，登入額度用完只能等） |
| `TURNSTILE_SECRET_KEY` | Cloudflare Turnstile 的 secret，server 用它驗證 token | 空 |
| `CORS_ORIGINS` | 允許的 CORS origin，逗號分隔（如 `https://a.com,http://localhost:5173`）；只含 scheme + host + port，不含 path 和結尾 `/`；全小寫、不寫預設 port；不可與 `*` 混用 | `*` |
| `LOG_LEVEL` | log 的最低等級：`DEBUG`、`INFO`、`WARN`、`ERROR`（不分大小寫）；寫錯時拒絕啟動 | `INFO` |
| `WS_MAX_CLIENTS` | 每台 server 的 WS 連線上限，1 到 1,000,000 的整數；壓測時才需要調高。滿了之後新連線會收到 close code `1013` | `100` |
| `WS_MAX_CLIENTS_PER_IP` | 同一個 IP 在每台 server 最多幾條 WS 連線（IPv6 按 /64 算），1 到 1,000,000 的整數。每台各數各的，2 台就是 2 倍。很多人共用一個 IP（辦公室、學校）或壓測時調高。超過的連線會收到 close code `1008` | `10` |
| `API_RATE_PER_IP` | 同一個 IP（IPv6 按 /64 算）每秒可以打幾個 HTTP request，1 到 1,000,000 的整數。每台 server 各算各的。除了 `/healthcheck` 都算，連 `/ws` 的連線請求也算。超過回 `429 rate_limited` 和 `Retry-After`。很多人共用一個 IP 或壓測時調高 | `20` |
| `API_BURST_PER_IP` | 同一個 IP 閒置一陣子後，可以一次連續打幾個 request（token bucket 的容量），1 到 1,000,000 的整數。開一個頁面會同時送出好幾個 request，所以要比 `API_RATE_PER_IP` 大 | `100` |
| `LOADTEST_TIMING_LOG` | 設成 true 時，每 5 秒輸出一行 `loadtest_timing`（DB 連線池、`CreateMessage`、限流、`PUBLISH` 的耗時）。**只給壓測用**；關閉時沒有額外的 wrapper 和 goroutine | `false` |
| `VITE_API_URL` | 前端 API 位址 | `http://localhost:8080` |
| `VITE_WS_URL` | 前端 WebSocket 位址 | `ws://localhost:8080/ws` |
