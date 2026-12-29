# Roadmap

## 現況

> 2026-12-29 更新。三個部分各自的細項在下面：server 看 [Server milestones](#server-milestones)、[第二輪 M11–M19](#server-milestones-第二輪) 和 W1–W6，Android 看 [Android client](#android-client)，web 沒有獨立的計畫、跟著 server 的 milestone 一起做；還沒排進計畫的都在 [Backlog](#backlog)

| | 已完成 | 下一步 |
|---|---|---|
| Server（Go） | M1–M10 全部完成（2026-11-24）：跨 server 即時彈幕、auth（refresh token rotation）、房間與分頁、跨 server 人數與熱門排行、補撈與自動恢復、房間角色與 shadow ban、限流、壓測基準、CI、腳本化故障情境與各自的修正；2026-12-01 起部署在 Render 免費方案（Postgres 在 Neon、Redis 用 Render Key Value） | 第二輪 M11–M19（2026-12-18 排定：資料與 API、安全、可靠性與即時性）；M11、M12 完成（2026-12-22，[ADR 0040](docs/design/0040-concurrent-index-migrations.md)、[0041](docs/design/0041-history-id-cursor.md)）；M13 評估後不做（client 維持 `resync` 後抓最新 100 則）；M17 的「client 取消的 request 不記 500」完成（2026-12-22）；M14 完成（2026-12-22，[0043](docs/design/0043-client-ip-trust-and-ipv6-prefix.md)）；M15 完成（2026-12-23，[0044](docs/design/0044-per-ip-limits-in-server-memory.md)）；M16 完成（2026-12-24，[0046](docs/design/0046-slow-redis-commands-finish-in-background.md)、[0047](docs/design/0047-push-metrics-and-ratio-alerts.md)）；M19 完成（2026-12-29，[0048](docs/design/0048-leaked-password-check-fails-open.md)、[0049](docs/design/0049-captcha-buys-one-login-attempt.md)）；M17、M18 完成（2026-12-29），第二輪結束 |
| Web（React） | 登入與自動 refresh、房間列表與熱門、即時彈幕與彈幕層、重連補撈、房管名單（指派房管、ban）、冷啟動閘門（`WakeGate`）；GitHub Pages | Backlog：漏收 `user_hidden` 照 Android 的規則修、client 測試框架（vitest）、`/login` 等請求的 timeout |
| Android（Kotlin） | MVP 做到 D1：登入與 token refresh、訪客模式、房間列表與建房、房間頁（歷史、發送、即時彈幕、shadow ban 移除）、連線壽命與補撈（B3）、release build 連 Render、多帳號切換（U）、demo（D2：GIF、正式簽名 APK 放 GitHub Releases）、飛的彈幕（B4a，[ADR 0034](docs/design/0034-android-flying-danmaku.md)；B4b Canvas 版，[ADR 0035](docs/design/0035-android-canvas-danmaku-renderer.md)）、房間頁 MVI（[ADR 0036](docs/design/0036-android-room-mvi-reducer.md)）、清 known issues 第一輪與第二輪（登入過期提示、WakeGate 回前景重檢） | 整理專案（refactor）；Backlog：持久 outbox、多則同時傳送 |

## Server milestones

> 2026-11-03 訂，2026-11-24 全部完成。以下是當時的估計，留作紀錄

> 主軸：application + architecture。從 2026-11-03 起估 5 ～ 7 週（2026-11-04 重排 M3 之後的順序；2026-11-16 M6 決定不做 M7，M8 之後從 11/17 重算，M6.5 實際比估計慢約一倍 → 看慢的那端）。估計假設投入時間跟前一個月差不多，沒算做的過程中新長出來的項目 → 實際偏後半段。細項見下方 W4b / W6

| Milestone | 內容 | 估計（週） | 預計完成（快 ～ 慢） |
|---|---|---|---|
| M1 房間可瀏覽 ✅ | 房間列表（`GET /rooms` cursor 分頁、`/me/rooms`）+ 選房間 UI（2026-11-04 完成，[ADR 0008](docs/design/0008-cursor-pagination.md)） | 0.5 ～ 0.75 | 11/6 ～ 11/8 |
| M2 房間有人氣 ✅ | presence + 跨 server 不重複人數（同一套 TTL + heartbeat，從 W6 提前；2026-11-04 完成，[ADR 0010](docs/design/0010-room-presence.md)） | 0.75 ～ 1.25 | 11/12 ～ 11/17 |
| M3 Git hook ✅ | pre-commit：`gofmt` / `go vet` / 前端 lint；pre-push：全部測試（只用 `danmaku_test`）+ 前端 build（2026-11-04 完成） | < 0.1 | 11/4 ～ 11/5 |
| M4 不漏訊息 ✅ | 重連補最新 100 則 + `s-maxage=1` 快取 header + 重連退避修正 + PubSub half-open watchdog + 重建後 `resync` + SLI metrics；不做 `after`、Redis List、client timer（2026-11-05 完成，[ADR 0011](docs/design/0011-message-delivery-recovery.md)） | 1 ～ 1.5 | 11/11 ～ 11/16 |
| M5 房間有秩序 ✅ | HTTP 錯誤格式統一 → RBAC → 房間級 shadow ban（2026-11-06 完成，[ADR 0012](docs/design/0012-room-moderation.md)） | 1 ～ 1.5 | 11/18 ～ 11/26 |
| M6 壓測基準 ✅ | 本機 Mac 跑 `server/cmd/loadtest`（`e3a7b53`）：純寫入 100 則／秒 `POST` p99 5.7～6.6 ms（3 次），遠低於 200 ms → **不做 M7**；混合情境到 2,500 人 × 100 則都有效，寫入都在 3 ms 以下、不隨負載變慢，沒等過連線，CPU 花在發送（人數 × 則數）；5,000 人 × 100 則（50 萬 frame／秒）兩次都垮：同一台 Mac 先卡住（證據指向核心網路記憶體耗盡），第二次一台 server 因為卡在 kernel 的寫入用光 thread 而 crash（5,000 人 × 10 則有效）（2026-11-16 完成，[ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)） | 0.5 ～ 0.75 | 11/16 |
| M6.5 結構整理 ✅ | `main.go` 移到 `cmd/server/`；所有業務操作進 use case 層（一個領域一個 struct，不碰 HTTP；`/healthcheck`、`/metrics`、middleware 不用進），handler 測試的斷言不改（只換建構方式）、當作行為沒變的證據；順序：角色 → 房間 → 彈幕 → WS `join` → auth（有 timing 防護，最後做），一個領域一個 commit；角色那條由自己寫當範本，其他照範本做。進度：角色 ✅、`cmd/server` ✅、房間 ✅（2026-11-11；房名規則搬到 `internal/textrule`，額度 `model.MaxRoomsPerUser`）、彈幕 ✅（限流機制抽成 `internal/ratelimit`，規則和歷史則數由 use case 擁有）、metric facade ✅（2026-11-12）、WS `join` ✅（2026-11-13；沿用 `RoomUseCase.GetRoom`，Redis 訂閱 / Hub 留在 handler）、auth ✅（2026-11-16；register / login，IP 限流拆成 `CheckLoginIP` → decode → `Login`；refresh / logout 同樣拆法，`/me` 和 WS auth 共用 `CurrentUser`；2026-11-16 完成，[ADR 0013](docs/design/0013-use-case-layer.md)） | 0.5 ～ 1 | 11/16 |
| ~~M7 寫入路徑~~ 不做 | 彈幕非同步保存：M6 量出寫入不是瓶頸（[ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)），不做；真實流量顯示要優化時，先看發送（fan-out），不是寫入 | — | — |
| M8 依人數排序 ✅ | `GET /rooms?sort=viewers` 前 N 名（不分頁）+ 首頁「熱門」區塊（每 30 秒刷新）。排行是 Redis Sorted Set `room:viewer_ranking`，presence worker 每次算完人數就寫；房間還在不在榜上看 `room:<id>:members` 存不存在，讀的人順手 `ZREM`。實測（本機、單次）：觀眾離開後下一次讀取就消失（約 10 ms）；持有唯一觀眾的 server 被 `kill -9` 後，另一台 28.6 秒後不再列出（理論 20～30 秒）（2026-11-16 完成，[ADR 0015](docs/design/0015-popular-rooms-ranking.md)） | 0.5 ～ 0.75 | 11/16 |
| M9 最小 CI ✅ | `server-ci.yml`：push 到 `dev` 且改到 `server/**` 時，用 service container 的 Postgres / Redis 跑 `go test -race -p 1 -count=1 ./...`（文件 Judge 抓到 setup-go 會快取測試結果 → Q452 A 加 `-count=1`），另一個 job 只 `docker build`；不擋部署、不走 PR，client 照舊由 deploy workflow build。`testenv.Require`：有 `CI` 時缺測試變數 fail、本機照舊 skip。第一次 CI 故意不修就推（Q448 C）：`cmd/loadtest` 在全新 DB 上 `relation "users" does not exist`（本機靠 pgstore 先 migrate 才會過）→ 測試自己 migrate 後轉綠。multi-stage + distroless nonroot + 白名單 `.dockerignore`：image 1.87 GB → 39.8 MB、context 23.85 MB → 約 521 kB（2026-11-16 完成，[ADR 0016](docs/design/0016-minimal-ci.md)） | 0.1 ～ 0.25 | 11/16 |
| M10 驗收 ✅ | 本機 docker-compose 腳本化故障情境（kill Redis、`kill -9` server、網路丟包 / 黑洞）+ 重跑 M6 的壓測，檢查不漏訊息、人數恢復、重連成功。先修壓測工具（M6 留下的）：校準「其他程式」CPU 門檻（疑似算到 Docker Desktop VM）後重跑 `fanout` / `rooms`；清理要等進行中的 `POST` 結束；server 中途死掉時工具算出負的 CPU。本機 25 萬 frame／秒正常、50 萬會垮（上限在中間某處），更高的級別要用多房間或低速率。加一項（Q415）：Linux 容器裡的 server 遇到不讀資料的 client，`writeWait` / outbox 踢人有沒有生效、thread 數會不會暴增（驗 W6 的 crash known issue；用 M9 的 multi-stage image，沒有 shell：thread 數看 `/metrics` 的 `go_threads` 或 host 端 `docker top`）。進度：M10a 不讀資料的 client ✅（2026-11-17，[ADR 0017](docs/design/0017-stuck-clients-fault-env.md)：獨立 compose project `deploy/fault/`；1 條卡住 → 76 秒被 pong 踢；3,000 條 → 核心 TCP 記憶體過 high 線後才開始 outbox 踢人（時間吻合、非因果）、44 秒內全踢，`go_threads` 最多 22、沒 crash（Docker Desktop VM 單次、比 M6 輕；`writeWait` 沒單獨驗））→ M10b 故障情境：Redis 停掉 / 凍住 ✅（2026-11-17，[ADR 0018](docs/design/0018-redis-restart-best-effort-resync.md)：stop 時 go-redis 自己重連、停機期間訊息靜默遺失（10 秒 52 則、60 秒 303 則）→ 產品定位是彈幕、送達盡力而為；已訂閱的房間又收到確認 = 重連 → 送 `resync`，client 隨機等 0～2 秒再補撈；60 秒補回最新 99 則，10 秒全補或缺最後 1～3 則（發送比接收晚恢復，3 次分別約 0.06～0.63 秒）；pause 時 timeout 的 POST 被 ctx 取消、推論沒寫 DB（沒直接查），沒丟拿到 201 的訊息；都是單次），→ `kill -9` server ✅（2026-11-18，[ADR 0019](docs/design/0019-server-kill-fast-connect-failover.md)：連到死掉容器的 IP 會卡住、nginx `proxy_connect_timeout` 預設 60 秒比 client 10 秒長 → nginx 從沒記到失敗、一直轉給死掉那台；斷線 0.85～25.7 秒、撈歷史 timeout 不重試 → 永久缺 105 則、35 個 POST 499。改 `proxy_connect_timeout 2s` + client 撈歷史重試（最多 3 次）→ 斷線 0.6～0.9 秒、缺 18 全補、600 個 POST 全 201；登入者去重首次驗到；都是單次，client 重試沒被觸發、只靠型別檢查），→ server-1↔Redis 黑洞 ✅（2026-11-18，[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md)：netshoot iptables DROP 60 秒；HTTP 健康所以流量照進，限流卡住 → 128 個 POST client 10 秒放棄、沒存（log 500 `context canceled`）；約 55 秒後 go-redis 連線池 fail-fast，改成 201 但 publish 失敗（13 則）；server-1 觀眾約 93 秒什麼都收不到（含 server-2 的），resync 補 100、永久缺 1140；server-2 觀眾永久缺 65（13 × 5）；人數兩邊不一致；watchdog 在 publish 失敗時不算 miss → 恢復後 32 秒才重建；2026-11-20 修：ctx 期限套到 socket + 限流 200 ms + presence 每次 1 s → POST 全 201、presence 2.6 秒內記錯；代價是 server-2 觀眾默默缺 770 → 2026-11-23 延後補發 resync：server-2 觀眾 5 人都在恢復後約 1 秒收到、每人補回 46、永久缺 530（超出最新 100 則，彈幕盡力而為接受），恢復當下只補發 1 次；都是單次；丟包沒做）→ ~~M10c 修壓測工具~~（Q542 A 不做）→ M10d resync 的 GET 尖峰 ✅（2026-11-24，[ADR 0021](docs/design/0021-resync-get-spike-and-pool-size.md)：新的 `resync-spike` 情境；連線池 8 時 1,000 人沒事、5,000 人變慢、10,000 人 GET timeout；每人收到 3 個 resync、撈約 2 次 → client 改成固定等 2.5 秒再隨機 0～2 秒，每人剛好撈 1 次，5,000 人 p99 351 → 21 ms、10,000 人零失敗；連線池 16 比 8 和 32 都好（U 型），順手修 `RunMigration` 吃不下 `pool_max_conns`；故障前偶發過載排除 GC、開新連線、過熱，最可能是測試筆電只有 4 顆快核心；發現過載時限流會 fail open） | 0.75 ～ 1 | 11/22 ～ 11/24（2026-11-16 重排：M8、M9 都在 11/16 完成，從 11/17 起算） |

選做（infra 向）：2026-12-18 大多排進 [第二輪 M11–M19](#server-milestones-第二輪)；其餘見最下方 Backlog

## Server milestones 第二輪

> 2026-12-18 訂。三個方向：資料與 API、安全、可靠性與即時性；照依賴排成一條線、方向交錯（不是一個方向做完才換下一個）。每個 milestone 開工時再 Think，順序可再調。原本在 Backlog 的項目搬到各 milestone 底下；W4b / W6 的項目留在原處、標 **→ M1x**

| Milestone | 方向 | 內容 | 為什麼排這裡 |
|---|---|---|---|
| M11 ✅ | 資料與 API | 大表加 index 改用 `CREATE INDEX CONCURRENTLY`（W6；2026-12-22 完成，[ADR 0040](docs/design/0040-concurrent-index-migrations.md)） | 小；M12 要加 index，先把做法定下來 |
| M12 ✅ | 資料與 API | 歷史 API cursor：`?after=<id>`（原本寫 `?since=<time>`，改用 id，不需要新 index）＋ `?before=<id>` 往上捲（2026-12-22 完成，[ADR 0041](docs/design/0041-history-id-cursor.md)；只做 server） | M13 要用 |
| M13 ⛔ | 可靠性與即時性 | `resync` 後 client 用 `?after=<最後收到的 id>` 補那段期間（2026-12-22 評估後不做：client 推不出空窗起點，見下方 M13） | 依賴 M12 |
| M14 | 安全 | Trusted proxy 收尾、IPv6 限流 key 改 /64、access log 補 `client_ip` | 限流認得出 client IP 的前提 |
| M15 | 安全＋可靠性 | Rate limiting 其餘（全域每 IP、每 IP WS 連線數）＋ `maxClients` 要不要在 upgrade 前拒絕 | 都是「被灌爆」，依賴 M14 |
| M16 ✅ | 可靠性 | Observability：Redis 指令延遲／錯誤 metric、Alerts、多 replica 的 `/metrics`（2026-12-24 完成，production 推到 Grafana Cloud） | |
| M17 ✅ | 資料與 API | client 取消的 request 不記 500（499／分類）；歷史 API 帶 idempotency key 評估後不做（2026-12-29） | 錯誤語意與 API 契約收尾 |
| M18 ✅ | 可靠性 | 關機時清掉 Redis 在線名單、啟動時等 Postgres 和 Redis、狂送 frame 就斷線；goroutine 洩漏實測沒有，不加自動檢查（2026-12-29） | 生命週期邊界情況 |
| M19 ✅ | 安全 | 跨分頁登出同步（web）、HIBP 密碼外洩檢查、Login CAPTCHA（2026-12-29 完成，[ADR 0048](docs/design/0048-leaked-password-check-fails-open.md)、[0049](docs/design/0049-captcha-buys-one-login-attempt.md)；Android 在 v1.3） | 帳號安全 |
| 之後 | 混合 | 跨 server 不同會員數、熱門排行分頁、Chaos testing／流量爬升／k6、Hub＋SSE、API versioning、CORS 剩餘缺口 | 價值較低或規模較大，留在 W6 / Backlog |

先不排：Refresh token 改 HttpOnly cookie、接 CDN（要自訂網域）；prod 重跑 `resync-spike`（prod 不打）；刪帳號時區分匿名（還沒有刪帳號功能）；web / Android 的 client 項目留在 Backlog

### M11 大表加 index 用 CONCURRENTLY ✅

- 2026-12-22 完成：只有又大又一直被寫入的表（目前是 `messages`）用 `CONCURRENTLY`，一份 migration 只放一句、up 不加 `IF NOT EXISTS`（`server/migrations/concurrent_index_test.go` 守這條）；失敗收拾步驟寫在 README.zh-TW 的 Database Migration 段落；[ADR 0040](docs/design/0040-concurrent-index-migrations.md)
- 本機實測（200 萬列）：一般建法讓 INSERT 等 3.12 秒，`CONCURRENTLY` 不擋
- M12 加 `messages` 的新 index 時照這套做

### M12 歷史 API cursor ✅

- [x] server：`?after=<id>`、`?before=<id>`，回應一律由舊到新、最多 100 則；cursor 必須是這間房存在的訊息，否則 `400 invalid_cursor`（2026-12-22，[ADR 0041](docs/design/0041-history-id-cursor.md)）。不需要新 index（`EXPLAIN` 實測）
- [ ] client 往上捲載入更舊的（web＋Android，用 `before`；Android ✅ 2026-12-23，剩 web）：直播彈幕很少往回翻；前端要處理往上插入時固定捲動位置 → 放 Backlog。若之後做回放（彈幕綁影片時間軸），翻頁依據會變成時間點而不是 id，到時再設計

### M13 resync 後往後補（⛔ 2026-12-22 評估後不做）

- 不做的原因（2026-12-22，M13 Think，Q936–Q938、D5 A）：client 推不出空窗從哪一則開始。(1) 延遲 resync 是在恢復後第一則訊息廣播成功之後才發（`resync_publisher.go`），所以 resync 到的時候 list 裡最大的 id 已經在空窗之後；(2) 只有一台 server 廣播失敗時，別台 server 的訊息照常送到、夾在空窗中間，「resync 前倒數第 N 則」也會漏；(3) 訊息 id 是全房間共用一個 sequence，跳號是常態，不能從 id 判斷空窗。要準確就要 server 在 resync frame 帶起點（第 1 種 resync 目前只記時間，還要改成記 id），跟盡力而為的定位（ADR 0018）不相稱。client 維持 `resync` 後抓最新 100 則；`after` / `before` 參數留著（D7 A），給下方 Backlog 的重連補抓與往上捲用（[ADR 0041](docs/design/0041-history-id-cursor.md) Update）

- [ ] ~~`resync` 後 client 用 `?after=<最後收到的 id>` 撈那段期間的歷史~~（2026-11-23，Q555 A，ADR 0020 Fix 2；2026-12-22 M12 改成 id cursor，不帶時間，見 [ADR 0041](docs/design/0041-history-id-cursor.md)，server API 已完成）：現在只補最新 100 則（`HistoryLimit`），黑洞 60 秒時每人還缺約 106 則，而且已收到的訊息會佔掉這 100 則的額度。**目前只補最新 100 則是刻意的**：彈幕送達本來就是盡力而為（ADR 0018），幾秒前飛過去的彈幕價值很低，觀眾不需要每一則。client 手上有最後收到的訊息 id，所以做得到；代價是改 client、GET 尖峰變大。產品定位變了（例如要當聊天記錄）再做

### M14 Client IP 可信

- Trusted proxy 收尾、IPv6 /64：細項見 W6
- [x] access log 補 `client_ip`（✅ 2026-12-22，[ADR 0043](docs/design/0043-client-ip-trust-and-ipv6-prefix.md)：記完整 IP，靠 Render 7 天保留期降低個資風險；`ClientIP` middleware 算一次，限流和 log 共用；compose 除了 nginx 都只綁 `127.0.0.1`）。原本的問題（2026-12-01，Render 部署驗證 `CLIENT_IP_HEADER` 時發現）：只有被擋下的 `rate limited` warn 記了 IP，沒被擋的請求看不出 server 把它算在哪個 IP 上。偽造測試因此只能直接看到被擋的那幾次，前面的請求要從計數推論。要補的話先想清楚：IP 算個資，是否完整記錄或遮罩、log 保留多久

### M15 限流與連線上限

- ✅ 2026-12-23 完成：Rate limiting（middleware）、`maxClients`，細項見 W6；`/metrics` 搬到 `METRICS_PORT`。以下是 Judge 發現、還沒做的：

- [ ] Android：access token 過期、同時 `/refresh` 拿到 `429`（或網路錯誤、`503`）時（2026-12-23，M15 Judge）：上層只看到原本的 401，歷史不重試，發訊息顯示「登入已過期，請重新登入」，但帳號其實還在；一個 API call 最多送出 4 個 request。WS 也維持訪客，直到別的 HTTP 換到 token 或重連
- [ ] 喚醒畫面把 `/ping` 的 `429` 當成 server 還沒醒（2026-12-23，M15 Judge）：web `WakeGate.tsx`、Android `ServerRepositoryImpl.ping()`；`429` 代表 server 醒著。web 每 2 秒會再試，90 秒都被擋才顯示失敗
- [ ] web 沒有自動化 test（2026-12-23，M15 Judge）：`429` 重試、換 token 的規則只用臨時 script 驗過，之後改壞不會有東西變紅；要先選測試框架（新套件）

### M16 Observability

- ✅ 2026-12-24 完成（[ADR 0046](docs/design/0046-slow-redis-commands-finish-in-background.md)、[0047](docs/design/0047-push-metrics-and-ratio-alerts.md)）：
  - go-redis hook 記 `redis_command_duration_seconds{cmd}`、`redis_command_errors_total{cmd,kind}`
  - Redis 慢的時候，限流和廣播改成「呼叫端到期就走，指令在背景跑完（最多 1 秒）」，連線不會被丟掉。原本 Redis 每個回應慢 250 ms 起，廣播就幾乎全漏
  - 四條告警（`config/alert-rules.yml`）：5 分鐘內超過 10% 的指令超過 100 ms、超過 10% 失敗、PubSub 聾掉 1 次、worker panic 1 次。門檻比原本想的 p99 > 250 ms 早：限流 200 ms 就放棄等 Redis；用比例不用 p99：沒人用時 5 分鐘只有約 20 個指令
  - production 每 60 秒用 OTLP 把同一份 metrics 推到 Grafana Cloud；每台自己推、`instance` 不同，所以多台也收得齊
- 已知限制：
  - 告警只看得到狀態，沒有設通知
  - server 整台掛掉在 Grafana 上跟休眠一樣是「沒有數字」，只能靠 Render 的通知
  - 讓 process 直接結束的 panic（`broadcast` 等）來不及推出去，不會響
  - Redis 每個回應慢到約 700 ms 以上，廣播仍會漏，靠 `resync` 補

### M17 錯誤語意與 API 契約

- [x] client 自己取消的 request 被記成 ERROR + 500（2026-12-10，Android B3c E2E 發現；✅ 2026-12-22：request ctx 已取消且錯誤包著 `context.Canceled` 才算 client 取消（`model.CanceledByClient`），handler 共用 `httpx.WriteUnexpectedError` 回 499、自己那行 log 記 INFO，access log 照規則記 WARN；限流器碰到 client 取消不計 `RateLimiterError`、不記 ERROR，不分 fail open / closed 都回錯誤讓 handler 走 499；本機鎖表＋`curl --max-time 1` 實測：INFO＋499 WARN、INSERT 在 client 斷線當下被取消、沒寫入）：handler 對所有錯誤一律 `ErrorContext` + 500（例如 `handler/messages.go:62-64`，handler 共約 21 處同樣寫法），`context canceled` 也一樣；access log（`middleware/logging.go`）與 Prometheus `status_code` 都記 500。Android 在同一條 socket 上換房（5 秒寬限內）時 JoinOk 約 50 ms 就到，`collectLatest` 取消進行中的進房 GET → E2E 2 次中 1 次出現。使用者看不到（client 已放棄），但 ERROR log 與 5xx 計數被灌高，之後用 5xx 比例告警會誤報。同類：ADR 0020（client 放棄的 POST 記 500）、ADR 0022（限流器的取消也算錯誤）。修法方向：共用 helper / middleware 判斷 `errors.Is(err, context.Canceled)` 或 `r.Context().Err()`，改記 499（nginx 慣例）、log 降成 INFO，限流器計數一起處理；client 不用改（Initial 快照可能早於 join 完成，JoinOk 那次仍要抓）
- [x] client 取消時熱門排行回 503（2026-12-22 發現，Q944c A；✅ 2026-12-29）：`ListPopularRooms` 先判斷是不是 client 取消，再包成 `ErrViewerRankingUnavailable`；本機讓 Redis 不回應實測，ERROR＋503 變成 INFO＋499，[ADR 0042](docs/design/0042-client-canceled-requests-499.md)
- [ ] ~~歷史 API 帶 idempotency key~~（2026-12-29 評估後不做：要三件事同時發生才會看到，點一次重送就好，不值得每次進房多一次 join）。原本的紀錄（2026-12-16，Q916）：這次只有 WS `new_message` 帶 key，Android 用它收掉對應的 pending 列。server 已寫入但 response 沒回來、WS 又剛好漏掉、重連後從 `GET /messages` 拿到這則時，畫面會同時有正常的訊息和「失敗」的 pending 列，點重送才收斂成一則。要做就讓歷史查詢 `LEFT JOIN idempotency_keys`，並在 `message_id` 加 index（新 migration）；每次進房、resync 都多一次 join。不選把 key 搬進 `messages`（key 只在送出後幾分鐘有用，永久存是浪費，同 Q898）

### M18 生命週期邊界 ✅

- [x] 關機時清掉 Redis 的在線名單（2026-12-29，[ADR 0024](docs/design/0024-websocket-graceful-shutdown.md)）：原本以為只有強制關閉的連線會殘留，實測正常關機 10 人也留下 7～9 人。現在等 presence worker 刪完才結束；只送一半的 request 5 秒就切斷，不再卡住關機
- [x] 啟動時等 Postgres 和 Redis（2026-12-29，[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md) Fix 5）：每秒重試，各最多 30 秒；設定錯誤馬上退出
- [x] WS 狂送 frame 就斷線（2026-12-29，[ADR 0044](docs/design/0044-per-ip-limits-in-server-memory.md)）：檢查 goroutine 時意外發現，10 條連線不到 30 秒寫出 513 MB log。1 秒內第 6 個 frame 就用 `1008` 斷線
- [ ] ~~goroutine 洩漏的自動化檢查~~（2026-12-29 評估後不加）：實測正常關閉、直接斷線、不回應、收太慢、token 過期、request 取消、Redis 或 DB 卡住，同時最多 1,600 多個 goroutine，結束後回到原本的 18～19 個；故意弄壞的版本會剩 598 個，代表測法有效。以後懷疑洩漏時看 `go_goroutines` 和 `websocket_connections_active`

### M19 帳號安全 ✅

- [x] 跨分頁登出同步（2026-12-28）：細項見 W4b
- [x] 密碼外洩檢查（2026-12-28）：register 時查 HIBP Pwned Passwords API，補強 W4-3 embed 的常見密碼清單（清單留著，先擋、不用網路）
  - k-anonymity：只送 SHA-1 前 5 碼，比對在本機做，原密碼與完整 hash 都不離開 server
  - 最多等 1 秒（含讀 body）；查詢失敗 fail open：放行並記 WARN。外洩的密碼回既有的 `password_too_common`
  - 部署後待確認：Render 連不連得到 HIBP、延遲多少
- [ ] ~~NFKC 正規化（`golang.org/x/text/unicode/norm`，新套件），避免同字不同編碼登不進去~~（2026-12-29 評估後不做）：帳號只允許英數和底線，不受影響；只有密碼含重音或全形這類字的人，換輸入法時才可能遇到。要做得加套件，登入還要新舊兩種寫法都試，否則已註冊的人可能登不進去。有人回報再做
- [x] Login CAPTCHA（2026-12-29 上線）：Cloudflare Turnstile。帳號的登入額度用完後，通過一次驗證可以多試 1 次密碼（每個帳號 15 分鐘 10 次），所以別人不能再用亂試的方式把帳號鎖住，每個帳號的次數上限也還在
  - [x] server（2026-12-28）：`captcha_required`、向 Turnstile 驗證 token；驗證服務沒回答時維持 429
  - [x] web（2026-12-28）：登入表單顯示驗證，通過後自動重送一次；上線後才在 Render 設 `TURNSTILE_SITE_KEY`、`TURNSTILE_SECRET_KEY`
  - [x] Android（2026-12-28）：驗證頁包在 App 裡，用 WebView 載入；2026-12-29 隨 v1.3 發佈
  - known issue：攻擊者分散到大量 IP、每個帳號只試一次時，每條限流都碰不到；靠註冊時擋外洩密碼降低風險

## W1 — 基礎彈幕系統 ✅

- [x] Go HTTP server（net/http）
- [x] WebSocket 即時廣播（gorilla/websocket）
- [x] PostgreSQL 訊息持久化（pgx）
- [x] Redis Pub/Sub 跨 instance 廣播
- [x] REST API（POST /messages、GET /messages、GET /healthcheck）
- [x] React 前端（TypeScript + Vite）
- [x] 部署：Railway（server）+ GitHub Pages（前端）
- [x] CORS 處理

## W2 — 架構改善 & 多 instance 驗證 ✅

- [x] DI 重構（interface 抽取、依賴注入）
- [x] Dockerfile（layer caching 優化）
- [x] Docker Compose 編排（PostgreSQL、Redis、server x2、nginx）
- [x] Nginx reverse proxy + load balancer（least_conn）
- [x] WebSocket 透過 nginx 轉發（upgrade headers）
- [x] 跨 instance WebSocket 廣播驗證

## W3 — Structured Logging + Metrics + Error Handling ✅

- [x] Structured logging（slog，JSON format）
- [x] Log aggregation（Promtail → Loki → Grafana） ← local dev only
- [x] Metrics（Prometheus + Grafana） ← local dev only
- [x] Production error handling 強化
  - [x] Sanitize error responses（不洩漏內部錯誤訊息）
  - [x] Panic recovery middleware
  - [x] Graceful shutdown（SIGTERM/SIGINT + 10s timeout）

## Pre-W4 — 重構

- [x] 移除 ApplicationStore，改用 function params DI（Go 慣例）
- [x] WebSocket race condition 修復（upgrade 先、lock 內 check + add）
- [x] SetReadLimit 防止過大訊息
- [x] API method validation（405 Method Not Allowed）
- [x] Redis Subscribe exponential backoff retry

## W4a — Middleware + Migration + Auth ✅

- [x] HTTP middleware pattern（request logging + request ID）
  - [x] Middleware chain + Request ID（`X-Request-ID`，沿用合法的 client header，否則自動產生）
  - [x] Request logging（依 status 決定 level，略過 `/metrics`）
  - [x] ContextHandler：handler 的 log 透過 ctx 自動帶 request_id（WS 同一條連線共用同一個 ID）
  - [x] `http.Server.ErrorLog` 接 slog（ERROR level）
  - [x] CORS middleware（取代 handler 內的 `setCors`）：allowlist + `Vary: Origin`、preflight 回 204、`CORS_ORIGINS` 設定錯誤時 fail fast
  - [x] Panic recovery 修正（變數改名、`ErrorContext`、`http.ErrAbortHandler` re-panic）
  - [x] StatusCodeRecorder 修正：記錄 client 實際收到的 status（只記第一次 `WriteHeader`、`Write` 隱含 200）
  - [x] Nginx 傳遞 `X-Request-ID`（原樣轉發，驗證只在 server；沒帶才補 `$request_id`；access log 記 server 回傳的 ID）
  - [x] Review 修正
    - [x] StatusCodeRecorder：Hijack 後維持 101，WS 連線期間的 panic 不會被誤記成 500
    - [x] WS connection gauge：broadcast 寫入失敗與讀取失敗都會 remove，只減一次
    - [x] CORS origin 必須是 canonical 寫法（大寫、預設 port、空 port、query / fragment / userinfo 啟動失敗）
    - [x] Broadcast 加 10s write deadline，避免單一卡住的 client 無限期佔住 lock
    - [x] 補 test：Chain 順序、RequestID middleware、RecoverPanic（含 `ErrAbortHandler`）
- [x] Database migration tool（golang-migrate）：SQL embed 進 binary、啟動時自動跑；DB URL 用 pgx 解析、Redis URL 錯誤時不洩漏密碼
- [x] Authentication（JWT middleware）
  - [x] `/register`、`/login`（bcrypt、timing 防帳號列舉、rate limit）
  - [x] Access token（JWT HS256，1 小時，`JWT_SECRET` fail fast）
  - [x] Refresh token（opaque、存 SHA-256、7 天、rotation + duplicate use detection、15s grace）、`/refresh`、`/logout`
  - [x] `requireAuth` + route helper（`post` 預設要登入、`publicGet` 公開）、加回 `POST /messages`、廣播改 JSON；WS 寫入一律拒絕、回 error frame 不斷線（Step 8）
  - [x] WS 驗證：token 可選，連線內送 auth frame（失敗 / 過期退回匿名、不斷線；過期 timer 拿鎖後重查 exp）；會員 / 非會員分開統計（`websocket_viewers`，只算單台 server；跨 server 去重見 W6）（Step 9）
  - [x] Client：存 token、401 自動 refresh（Step 10）
    - 發彈幕改走 `POST /messages`；WS 訊息格式 `{type, payload}`（`message` / `error`，error 的 `code` 如 `ws_write_forbidden` 可接 popup）
    - POST 回 201 + payload，WS 廣播也會再收到一次 → 用 `payload.id` 去重；依 `id` 插入而不是依到達順序 append（response / 廣播都可能晚到）
    - `username: null` → client 顯示「匿名」（000009 之前的匿名彈幕和已刪除的 user 目前不區分，見 W4b）
    - Token 存放（Step 10 定案）：access token 只放 memory；refresh token 放 `localStorage`（F5 / 重開頁面時打 `/refresh` 換新的）。防 XSS 靠源頭：彈幕一律純文字渲染（禁用 `dangerouslySetInnerHTML`）+ `index.html` 的 CSP meta；損害由 rotation + duplicate use 限制
    - 新增 `GET /me`（要登入）：F5 後取得目前 user
    - 上線檢查（2026-10-29 已驗證：replicas = 2，不同台的 A 發、B 收）：前端部署後在 Railway 開 replicas = 2，實測跨 instance（不需要 sticky session：WS 建立後固定在一台、廣播走 Redis、限流 / refresh 狀態在 Redis / Postgres）
  - [x] **→ M19** 跨分頁登出同步（✅ 2026-12-28）：refresh token 在 `localStorage`，同一個瀏覽器的分頁共用。A 分頁登出後，B 分頁的 access token 還在 memory（JWT stateless，server 撤不掉）→ B 還能發彈幕，最多到 B 下一次 refresh（約 55 分鐘）才發現 refresh token 不見而登出
    - 做法：登入時另存 `danmaku.userId`，其他分頁用 `storage` 事件監聽它：被刪 = 登出，變成別的 id = 換帳號，兩者都只清本分頁的 memory（WS 跟著降回訪客）。不監聽 refresh token：它每次 rotate 都會變，分不出換新和換人
    - 只有 `logout()` 會刪 `danmaku.userId`；refresh 失敗的分頁只登出自己，也不刪其他分頁剛換好的 token
    - Known issue（都很少見）：(1) A 登出時 B 的 `/refresh` 剛好在路上，server 若先處理 `/logout`，會把 B 的請求判成 duplicate use、登出該帳號所有裝置，要根治需要跨分頁鎖（Web Locks）；(2) 同樣的時機，B 的回應若比 `storage` 事件先處理，會把新 token 寫回去，重新整理又會登入
    - 也可用 `BroadcastChannel`；兩者都只在同一個瀏覽器內有效，跨裝置登出要靠 server（W4b「登出所有裝置」）
  - [ ] Refresh token 改 HttpOnly cookie：前端 `github.io`、後端 `railway.app` 是 cross-site → third-party cookie，Safari 預設擋。等有自訂網域（同 site）再改，同時處理 CSRF（`SameSite`）、CORS `Allow-Credentials`、WS `CheckOrigin`
  - WS `CheckOrigin` 目前全部放行：若改用 cookie 驗證，要依 `CORS_ORIGINS` 檢查 Origin，防 CSWSH（跨站 WebSocket 劫持）；token 放在 header / query 則不受影響
  - Refresh token 延後的項目：
    - [x] 清理 job（✅ 2026-12-18）：每 24 小時刪 `expires_at` 超過 7 天的列（只看 `expires_at`；作廢但沒過期的要留給 duplicate use 判斷；保留 7 天讓「撤銷全部之前發的 token」的 Warn 多留一週）；和 idempotency key 清理共用 `runPeriodicCleanup`（量大時改成依日期 partition、整個 drop）
    - 「登出所有裝置」endpoint：store 已有 `WHERE user_id` 撤銷全部的 SQL（duplicate use 用），要再決定要不要驗證密碼
      - 到時候 `revoked_reason` 會變成 Go 的參數（例如 `revokeAll(userID, reason)`）→ 改成 typed string const。目前值只出現在 SQL 字串裡：寫入打錯有 CHECK 擋，讀取端（r2 的 `in_grace`）打錯 DB 不會報錯，只靠 store 測試擋
    - client（Step 10）：refresh 要 single-flight；登出前要等進行中的 refresh 結束，否則登出後那個 refresh 會被當成 duplicate use、把所有裝置一起登出
      - refresh 的重試總時間必須小於 server grace（15s）：照一般 API 的 5s timeout × 3 retry，第 3 次約在 15s 才到 → 被當成 duplicate use、所有裝置登出。改 client，不加大 grace（grace = 攻擊者拿舊 token 換新的不被抓的時間）
      - 最外層加總 deadline，但要比 grace 小並留緩衝（例如 10s）：client 從「送出」起算、grace 從 server 的 `revoked_at` 起算，而且取消 request 不會讓已送出的封包消失
      - deadline 到期後丟掉舊 token、跳登入頁：舊 token 可能已被 rotate，下次再拿它 refresh 會被當成 duplicate use，把所有裝置登出（猜錯的代價：只有這台要重新登入 vs 全部裝置）
      - client deadline 與 server grace 各寫一個 const、註解互相指向；有 mobile app（舊版殘留）時才值得改成 remote config，原則是 server 為準、放寬 grace 安全、縮短要等舊 client 淘汰

## W4b — Room + Authorization

> Room 排在 RBAC 前面：有「房主」之後，權限規則才具體（房主刪訊息、踢人）

- [x] Room 概念（房間 + 房主）
  - 房間 = 長期存在的 channel（跟著擁有者，不是一次直播）；「一次直播」之後需要時再加 `streams` 子實體 + `messages.stream_id`（見 go-notes 3.28）
  - 網址 `/{username}/{public_id}`：只用 `public_id`（11 字元 base64url，`randx.URLText(8)` 產生，跟 refresh token 共用，unique index 擋碰撞）找房間，username 對不上就 301 導向；內部 PK / FK 仍用 `BIGINT id`
    - **暫時做法（待改）**：前端先用 `?room={public_id}`，沒帶就進 `legacy00000`。原因：GitHub Pages 是純靜態 hosting，直接開 `/{username}/{public_id}` 這種深層路徑會 404（沒有 SPA fallback）。等有自訂網域 / 換 hosting，或用 `404.html` 轉址做 SPA fallback 時，改回上面的路徑格式
    - ✅ 彈幕 API 改成 `POST` / `GET /rooms/{public_id}/messages`（2c17ac8），前端已換過去（91b3940）
    - [x] 移除已棄用的 `/messages`：改成 tombstone route，任何 method 回 `410 Gone` + 指路（`routes.removed` 不收 handler，避免被拿去開公開 API）
    - ~~Known issue：WS 仍是全站一個 Redis channel，在房間 X 的觀眾會收到所有房間的彈幕~~ → 已由下一項修掉
  - [x] Pub/Sub 每個房間一個 channel（`room:{public_id}`，過濾交給 Redis）+ WS `join` / `leave`：store a33e3f5、前端 c4eedc0、backend e0eac93（含 ws.go 長函式拆小）。本機 2 台 server 實測 NUMSUB / MONITOR 行為符合預期（見 go-notes 3.29）
    - 每台 server 只看自己身上的連線：某房間的 `viewers` 0→1 時 `SUBSCRIBE`、1→0 時 `UNSUBSCRIBE`（lazy subscribe），全部走同一條 Redis Pub/Sub 連線
    - 進房走 WS frame（不用 `?room=`、不用 HTTP API：要改變某條連線的狀態，資訊就要從那條連線進來；只留一套進房機制）：`join` 只負責加入，一條連線最多一間房，已在房間內再 `join` 回 error；成功回 `join_ok`（同 `auth_ok` 模式）；換房 = client 先 `leave` 再 `join`（以後做多房只要放寬這條限制，不改語意，舊前端不受影響）。代價：`join` 失敗後連線不在任何房間，前端要能顯示
    - `join` 查房間存不存在（沿用 `GetRoom` 的 store method）帶 200 ms timeout（含等 DB pool 的時間）；錯誤只分兩種：`ws_room_not_found`（≈ 404，含 soft delete，重試沒用）、`ws_join_unavailable`（≈ 503，DB / Redis 出問題或 timeout，真正原因只寫 log）。前端收到後者用現有的 `equalJitter` backoff 重試
    - channel 名稱 `room:{public_id}`（client 送來的、`createMessage` 手上的都是 public_id，不用轉換）
    - 一把鎖（`roomSubscriptions.mu`）保護 `viewers map[public_id]int` + 0↔1 時的 SUBSCRIBE / UNSUBSCRIBE，降到 0 啟動 `unsubscribeDelay` timer、expire 時才刪 entry（debounce 之後；原本是直接刪）。原本設計的 per-room keyed mutex + refcount 換不到平行度：整台 server 只有一個 go-redis `PubSub`，它的 `Subscribe` / `Unsubscribe` 本來就在內部 `c.mu` 排隊（見 go-notes）。跟 `WebsocketHandler.mutex` 永不巢狀：拿著全域鎖時不呼叫 `Join` / `Leave`
    - 連線目前在哪間房由讀取迴圈的 goroutine 自己記（join / leave / 斷線清理都在它身上），結束時在鎖外 `Leave`；`wsClient.room` 另存一份給廣播過濾
    - 部署分兩次 push：先上前端（舊 backend 對 `join` 回 `ws_write_forbidden`，前端要當無害忽略），再上 backend；backend 上線後還開著舊頁面的人要重新整理
  - [x] Pub/Sub flapping debounce（`unsubscribeDelay` 30 秒，generation check 擋過期 timer；fakeClock 測情境 A / B）：冷門房 `viewers` 在 0↔1 之間跳，每次都送 SUBSCRIBE / UNSUBSCRIBE；20,000 間房 × 10 台 server 會超過單台 Redis。做法：延遲 UNSUBSCRIBE（例如 30 秒，SUBSCRIBE 不延遲）；timer 觸發時要重新上鎖再檢查 `viewers == 0`（`timer.Stop()` 回 `false` 時取消不了）；有 timer 在等的 entry 不能刪；test 要能注入時間
  - [x] `join_ok` 等 Redis 確認 SUBSCRIBE 才回（`ChannelWithSubscriptions` 的 `*redis.Subscription` → entry 的 `ready` channel，鎖外等）：補「join_ok 之後補撈歷史」的洞（JoinRoom 原本只寫出指令就回傳，緊接著的訊息可能兩邊都漏）；順便修好 `TestRoomPubSub` 的 flaky（30 次 fail 5 次 → 50/50）
  - [x] W4a + Room 概念 Judge 審查（2026-10-30，3 個 Judge：W4a、Room、時序洞；無 high、無 977b0e6 造成的退步）後的修正
    - [x] Refresh token：duplicate use 撤銷全部之後，15s grace 內剛 rotate 的 token 仍能換出新的有效 token（撤銷全部沒有立即生效；攻擊者每 14 秒 rotate 一次就能穩定繞過）
      - 做法：新表 `user_credential_state(user_id, valid_after)`（migration 000012）；撤銷全部 = 寫 `valid_after`（`clock_timestamp()`），`created_at <= valid_after` 的 token 一律無效、**不再觸發撤銷**（攻擊者拿舊 token 不能一直把使用者登出），也不再 UPDATE `refresh_tokens`（不用列舉狀態就不會漏列）。`RotateRefreshToken`：查 user_id → `lockUser`（users 列當同一個 user 的排隊點，`lockOwner` 通用化）→ 鎖之後才檢查（TOCTOU）。舊的 `duplicate_use_detected` 資料 backfill 成 `valid_after`。被撤銷的 token 再出現記 Warn（`RefreshTokenRevokedError`）
      - 3 輪 Judge 通過（mutation 都有 test 擋）。設計過程見 go-notes 3.31
      - Known issue（接受）：部署期間舊版 server 不讀新表；撤銷進行中開始的登入 / rotate，新 token 可能一發出就失效（誤殺、不是繞過）；(a) 查 user_id 與 (b) 拿鎖之間 user 被刪 → invalid 那條沒 test；handler log test 的 fake `rotateUserID` 跟 error 的 UserID 都是 7，分不出 log 用錯變數（改成 0 即可）
      - 之後：`lockUser` 用 `FOR UPDATE` 會擋住這個 user 的 FK INSERT（登入、發彈幕）幾 ms，可改 `FOR NO KEY UPDATE`；token family（RFC 9700：只撤銷同一次登入衍生的那串，不踢掉其他裝置）
    - [x] 補 mutation 沒擋住的 test：WS 過期 timer 拿鎖後重查 exp（ws.go）、`handleLeave` 清 `c.room`（leave 後不再收到廣播）、未知帳號的 dummy bcrypt（timing 防列舉；`AuthHandler.checkPassword` 可替換成 spy）
    - [x] `Publish` 改用 `context.WithoutCancel(r.Context())` + 短 timeout：INSERT 成功後 client 斷線 → 已存 DB 但沒廣播。只改 `broadcast()`（`publishTimeout` 500ms），INSERT 維持 request ctx（INSERT 前 / 中取消 = 沒存也沒廣播，一致）
      - [x] 同類：login 的 `CreateRefreshToken` commit 之後，`limiter.Reset` / `Refund` 還用 `r.Context()` → client 中途斷線時失敗計數沒 reset、IP 沒退還（✅ 2026-11-24，Q641 A：改用 `context.WithoutCancel` + 200 ms；密碼打對不會因為回應沒送到就變成假的，[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md) Fix 4）
      - Known issue：D1 test 靠 100ms token + 250ms sleep 的時序（沿用既有 race test），CI 很慢時可能誤報失敗（不會假通過）；真的 flaky 再放寬
    - [x] Redis 出狀況時不要拖垮整台 server（2026-11-02，`roomSubscriptions` 改成 reconciliation loop，見 go-notes 3.32）
      - 做法：事件端（Join / Leave / expire / confirmSubscribed）在 `mu` 底下只改記憶體、標 dirty；整台 server 一個 worker goroutine 比對 desired（`viewers > 0 || timer != nil`）/ actual（`state`），在鎖外送 SUB / UNSUB。`room_subscriptions.go`（事件端）+ `room_subscriptions_worker.go`（worker）
      - [x] `rooms.mu` 底下呼叫 go-redis `Subscribe`：Redis 黑洞時整台 Join / Leave 卡 5–15 秒 → I/O 移到 worker、鎖外做；`TestRoomSubscriptionsStuckSubscribeDoesNotBlockJoinLeave` 鎖住
      - [x] 排隊等鎖時 ctx 已過期 → 寫入 timeout → 整條 PubSub 重連 → worker 送指令當下才建 ctx（`redisCommandTimeout` 500ms），排隊時間不吃 timeout
      - [x] 確認遺失後這間房永遠 `ws_join_unavailable` → SUB 送出 500ms（`confirmResendDelay`）沒確認就改 `subRetry`、worker 重送（SUBSCRIBE 冪等）；SUB 寫入失敗 backoff 重試（100ms 起、翻倍、上限 5s）
      - SUB 失敗 / 確認逾時用 `subRetry`，不退回 `subIdle`：go-redis 寫入失敗也會記住 channel、重連時自己重訂 → 「可能有訂」，沒人要時必須 UNSUB，不能直接刪 entry
    - [x] 慢 client 卡住廣播（B3，2026-11-03，見 go-notes 3.33）：原本 consumer goroutine 在全域鎖底下同步寫每個 client（最多 `writeWait` 10s）→ 其他房間的廣播、SUB 確認、所有回覆一起卡，「第一個進房」的 join timeout
      - 做法：每條連線一個 `writeLoop`（唯一寫 conn 的 goroutine）+ outbox `send chan []byte`（`wsSendBuffer` 256）。廣播和回覆都只在鎖底下非阻塞排進 outbox（`enqueueLocked`），滿了就 `Close` 踢掉、讓 client 重連補撈；全域鎖底下不再寫 conn
      - 清理 owner 仍是讀取迴圈：writeLoop 寫失敗 / outbox 滿 / ping 失敗都只 Close；outbox 不 close（多個 sender），writeLoop 跟 pingLoop 共用 `done` 結束
      - test：`TestWebsocketSlowClientKickedWithoutBlockingBroadcast`、`TestWebsocketWriteFailureClosesConnection`；mutation 6 個全抓到
      - Known（無害）：被踢 / 正常斷線時可能多一行 `write frame failed` warn（見 `writeLoop` 註解）；突發超過 256 則的爆量，正常 client 也會被踢（設計如此，靠重連補撈）
    - Known limitation（接受）：只有一個 worker，一個 SUB / UNSUB 卡住（最多 `redisCommandTimeout`）時其他房間的指令排在後面（head-of-line blocking）。已有觀眾的房間不受影響，只影響「第一個進房」；go-redis 一條 PubSub 本來就一次處理一個指令，多 worker 換不到平行度
    - [x] 前端 `ws_room_not_found` 只有 `console.warn`，畫面沒顯示（2026-11-03：`realtime/room.ts` store + `useRoomStatus`，not_found 時只顯示「房間不存在」、隱藏列表和 Composer；只看 WS，GET 404 不算；重連不重設狀態避免閃爍）
    - [x] join frame 剛好是 1 秒內第 6 個 frame 會被 WS 限流靜默丟掉，client 也沒有 join 回應的 timeout（2026-11-03：後端不改，限流靜默丟是刻意的（回應也要拿 Hub 鎖）；前端 `JOIN_TIMEOUT_MS` 5 秒逾時 → 走既有 `scheduleJoinRetry` 退避；重送後晚到的 `ws_already_in_room` 不當 client bug。auth 不做 timeout：WS 唯讀，auth 只影響觀眾數統計。Known：舊版 backend 回 `ws_write_forbidden` 時每 ≤30 秒重送一次 join，只在部署空窗）
    - Known issue（低優先）：`CreateMessage` 的 `deleted_at IS NULL` 是自己寫的（為了單一 statement 的 atomicity），沒走共用 method，soft delete 條件改的時候要一起改
  - [x] 列出房間的 API（M1 後端，2026-11-04）：`GET /rooms`（公開）、`GET /me/rooms`（要登入，`no-store`）
    - Cursor pagination（keyset）：`ORDER BY created_at DESC, public_id DESC`，`public_id` 當 tiebreaker；撈 `limit+1` 判斷有沒有下一頁，cursor = 最後一筆回傳的；migration 000013 partial index `rooms(created_at, public_id) WHERE deleted_at IS NULL`（見 go-notes 3.37）
    - Page token：base64url 的 JSON `{v, created_at, public_id}`，對 client opaque；decode 嚴格（不認識的欄位、後面多接資料、版本、零值時間、public_id 格式 → `400 invalid cursor`）。`limit` 預設 20、最多 50（`model.MaxRoomListLimit`）
    - `GET /me/rooms` 也走同一套分頁（雖然未刪除的最多 3 筆）：之後列出已刪除房間（恢復功能）時不用改格式
    - [x] Viewer 數排序 → M8（2026-11-04 從 M2 移過來；2026-11-16 完成，只排前 N 名，見 [ADR 0015](docs/design/0015-popular-rooms-ranking.md)）。當初要先解決的：目前人數只推給房內觀眾，`GET /rooms` 拿不到；沒有觀眾的 server 不會算那間房，要有人清掉過期的數字；人數一直變，現在的 `(created_at, public_id)` cursor 不能直接沿用
    - Known issue（先不處理，2026-11-04）：`/me/rooms` 沒有 `(owner_id, created_at, public_id)` index。`danmaku_test` 強制關掉 seq scan 跑 `EXPLAIN`：planner 沿著 `rooms_created_at_public_id_idx` 倒著走、逐筆 `Filter: owner_id`，資料多、自己的房間又很舊時要掃過大部分的表；另一條路 `rooms_owner_id_idx` 只照 owner_id 排，還要 Sort。未刪除的最多 3 間，但被刪除的會一直累積（見下方 soft delete 的 known issue）。等有資料量能用 `EXPLAIN ANALYZE` 量出差別再加；加的時候要考慮：partial `WHERE deleted_at IS NULL` 與否、`rooms_owner_id_idx` 能不能 drop（`ON DELETE RESTRICT` 的 FK 檢查也會用到它，而且包含已刪除的房間）
  - [x] 選房間的 UI（M1 前端，2026-11-04）：「所有房間」+ 登入後的「我的房間」，每個房間是 `?room=<public_id>` 連結（整頁重載，沿用原本換房方式）；「載入更多」用 `next_page_token`；房名用 `<bdi>` + overflow 隔離
    - 建立房間的 UI 還沒有（只能打 `POST /rooms`）→ 之後需要時再做
    - 彈幕分頁不在 A：`after` → W6 replay，`before` → Backlog（Q167）
  - schema（見 go-notes 3.28）：`rooms(id, public_id, owner_id → users ON DELETE RESTRICT, room_name, created_at, deleted_at)` + `owner_id` index；名稱可重複，空白 / 長度由程式檢查
  - 每人房間數上限：transaction 內 `SELECT ... FROM users WHERE id = $1 FOR UPDATE` → 數 → INSERT，只能透過共用 method（恢復房間也走同一條）；超過回 403
  - 彈幕綁房間：`messages.room_id BIGINT NOT NULL REFERENCES rooms(id)`；舊彈幕歸進 legacy room（`public_id = 'legacy00000'`、名稱 `Legacy`，owner 是 migration 建的系統帳號 `admin`，`password_hash = '!'` 不能登入）。**部署前確認 prod 沒人註冊 `admin`**
  - 部署分兩次（expand / contract）：第一次 migration 加 `room_id` 時帶 `DEFAULT 1`，讓新舊版同時在線時舊版 INSERT 不會撞 NOT NULL；全部換成新版後，下一次部署再 `DROP DEFAULT`
    - ✅ 000010（expand）、000011 `DROP DEFAULT`（contract，34ab09f）都已上線。退版注意：後端要退回 `2c17ac8` 之前的版本，得先手動跑 000011 的 down
  - 房間 soft delete（`deleted_at`）：已刪除的不算上限、連結回 404、所有讀取只走會過濾 `deleted_at IS NULL` 的共用 method。Known issue：可無限「建立 → 刪除」累積資料，靠 rate limit
    - 之後再做：房主看自己已刪除的房間要能分辨「已刪除」（例如之後的恢復功能），觀眾一律只看到 404
  - Backlog：不公開但知道連結就能進的房間（YouTube 不公開影片、Google Docs「知道連結的任何人」= capability URL）。目前沒需求；要做時新增 `visibility` 欄位（`public` / `unlisted`）即可，`public_id` 已經猜不到，id 設計不用動
  - [x] 房間人數（M2，2026-11-04，[ADR 0010](docs/design/0010-room-presence.md)、go-notes 3.27）：每個房間一個 Redis Sorted Set `room:<public_id>:members`，member = `conn_id:user_id`（綁連線不綁 user；匿名 user_id = 0，依 conn_id 算），score = 最後續期時間（Redis `TIME`）。每台 server 一個 worker：Hub 有變動只寫 diff，每 10 秒全部續期 + `EXPIRE 30`，每 5 秒算人數推給自己的觀眾；算不到就不推，client 沿用上一次的數字
- [x] HTTP 錯誤格式統一（M5，2026-11-06）：所有 endpoint 回 `{"error": {"code", "message"}}`，`code` 是 client 的翻譯 key、發布後不能改名，`message` 是後備文字。status 不變；錯誤一律 `Cache-Control: no-store`、`nosniff`。不做 RFC 9457、i18n 套件、攔截 mux 內建的 404 / 405（client 碰到非 JSON 只看 status，不顯示 body）。刻意不分細：`invalid_credentials`、`unauthorized`、`room_not_found`、`invalid_refresh_token`
- [x] Authorization（RBAC，M5，2026-11-06，[ADR 0012](docs/design/0012-room-moderation.md)）
  - role **不放進 JWT**：角色是每個房間各自的（塞不進一個 claim），而且降級需要立刻生效（不能等 access token 過期）
  - `room_roles(room_id, user_id, role, assigned_by, created_at, PRIMARY KEY (room_id, user_id))`，`role` 是 `moderator` / `banned`；房主看 `rooms.owner_id`，沒有列就是一般觀眾。一人一房一列，不會同時是房管又被 ban
  - 階級：房主 > 房管 > 一般觀眾，只能上對下；只有房主能指派 / 撤銷房管。房主 ban 房管 = 那一列改成 `banned`，解除後是一般觀眾；指派被 ban 的人回 409
  - 查 DB，不做記憶體 role cache：頻率低，也不用同步
  - API：`PUT` / `DELETE /rooms/{public_id}/roles/{user_id}`（`{"role": "moderator" | "banned"}`，冪等，回 204）；`GET /rooms/{public_id}/roles`（房主和房管看全部，含 `assigned_by`）；`GET /rooms/{public_id}/me`（要登入、`no-store`，回 `owner` / `moderator` / `viewer`，被 ban 的人也回 `viewer`，shadow ban 才藏得住）
  - 檢查順序：先看操作者，再看對象是否存在，最後比層級，否則一般觀眾能拿來探測 user 和房管。新增 code：`room_forbidden`、`room_target_forbidden`、`room_role_conflict`、`user_not_found`、`invalid_role`
  - 用 `user_id` 指定對象，從彈幕上點：不做「依帳號查 user」的 API，所以要指派的人得先發過一則彈幕（接受）
  - 前端最小版：彈幕旁的按鈕 + 可展開的名單；按鈕只是 UX，收到 403 就重抓角色，真正的防線是 server 每次查 DB
- [x] 彈幕內容過濾（C1，2026-11-03）：輸入層用 PRECIS Freeform（`golang.org/x/text/secure/precis`，RFC 8264）擋控制字元、零寬字元、雙向控制字元（RLO 等）；**只檢查不改寫**（拿 precis 的 error、丟掉輸出，存原樣）。profile 另外設定：檢查前先移除 VS15 / VS16（U+FE0E / U+FE0F，手機鍵盤送的 ❤️ 帶 U+FE0F，PRECIS 預設會拒絕）+ `DisallowEmpty`（只有選擇符的字串變空 → 拒絕），都是 PRECIS 自己的擴充點（AdditionalMapping），不在 validator 裡加特例。房名比彈幕嚴：頭尾空白直接拒絕（不再 trim）、不可連續空白、combining mark（Mn + Me）最多連續 2 個。驗證集中在 `handler/text_validation.go`，回傳的 sentinel 文字直接給 client。輸出層：前端 `<bdi>` 隔離 + `overflow: hidden` 擋 Zalgo（見 go-notes 3.36）
  - Known：ZWJ emoji 序列（👨‍👩‍👧、👩‍💻）會被拒（PRECIS 的 contextual rule）；PRECIS 拒絕未指派碼位 → Unicode 新增的 emoji 要等 `x/text` 升級才收；舊資料沒有回頭清理；「看起來是空白、但不是 Unicode 空白」的字元擋不到：U+2800（點字空白）、U+1D159、`"\uFE0F "`（選擇符 + 空白，彈幕會通過）；VS15 / VS16 是**任何位置**都移除後才檢查，不限 emoji 後面 → 彈幕可以夾帶最多約 99 個看不見的 U+FE0F（房名受 mark 上限擋，最多連 2 個），選擇符也能插在 PRECIS contextual rule 檢查的兩個字之間讓檢查看不到它（Judge 全掃 U+0000–U+2FFFF：不含選擇符的輸入 0 個行為改變）→ 之後跟內容審核一起處理（要一份「視覺空白」清單）
  - 之後：關鍵字過濾 / 內容審核要「先正規化再比對」（防零寬字元或全形字繞過），正規化只用在比對，不改存的資料
- [ ] 刪除帳號時區分「匿名舊彈幕」和「已刪除的使用者」：`messages.user_id = NULL` 目前有兩種來源（000009 之前的匿名彈幕、`ON DELETE SET NULL`），前端一律顯示「匿名」。做刪帳號功能時決定要不要區分（例如 migration 標記 legacy 列，或刪帳號時改寫 username 快照）
- [x] Room ban（M5，2026-11-06，[ADR 0012](docs/design/0012-room-moderation.md)）：房間級 shadow ban，只擋別人看到他的彈幕，不撤銷登入、不碰 JWT
  - 發彈幕：照常存，`CreateMessage` 同一條 SQL 查是否被 ban，回 201，被 ban 就不 PUBLISH。不存在 `room_banned` 這種 code
  - 拿彈幕：`NOT EXISTS` 在讀取時過濾，不標記彈幕本身；解除後全部回來，包括被 ban 期間發的（接受，只有還在最新 100 則內的看得到）
  - ban 當下：廣播 `user_hidden {user_id}`，client 移除畫面上他的彈幕；server 不發給本人；掉了不補（退回 F5 或被新彈幕擠掉才消失）
  - 解除：房主全部都能解；房管能解房主 ban 的以外（看 `assigned_by`）。房管重複 ban 不覆蓋房主那一列，房主重複 ban 要覆蓋
  - Known：作者本人 F5、換房或開無痕就會發現（`GET` 是 `public, s-maxage=1`，不能依使用者回不同內容）；刪帳號後 `user_id` 變 NULL，隱藏會失效（現在沒有刪帳號功能）
  - Known：本人的第二個分頁看不到第一個分頁發的新彈幕（不廣播），也可能因此發現
  - Known：ban 當下可能多留一則：ban 之前送出的 `GET` 比 `user_hidden` 晚回來，或 `POST` 剛好在 ban 前查過、`PUBLISH` 比較晚到；reload 就消失（只讀 code 推得，未重現）
  - Known：被 ban 的人狂發時，`GET` 要跳過他的彈幕才湊得滿 100 則，成本隨數量線性增加：跳過 3,000 則多約 0.7ms，50,000 則單次約 12～16ms（`EXPLAIN ANALYZE`），以限流上限算約 7 小時累積到 50,000 則。目前可接受，沒有上限也沒有保留期限
  - Known：滾動部署時，舊版 server 會把 `user_hidden` 原樣發給本人。部署時先上 server、全部換完再上 client，新 client 上線前不會有人按 ban
  - 之後：`PUT` / `DELETE roles` 沒有 rate limit，房管反覆 ban / 解除可以刷 `user_hidden` 廣播，跟 W6 的 Rate limiting 一起處理
  - 小瑕疵（Judge 2026-11-06，低優先）：管理名單 reload 失敗後按「重試」走的是載入更多，已移除的人可能留在名單上，下次異動或重新展開就恢復；`usePagedList` 的 `enabled` 參數目前沒有真實用途；同房新連線 F5 時仍是 join → auth，這段空窗內被 ban 只會讓本人提早看不到自己的彈幕
  - 不做：記憶體 ban set + Pub/Sub 同步（原本是為全站封鎖、每個 request 都要查設計的，現在只有 `POST` 要查，而它本來就會碰 DB）。**M7 如果改成非同步寫入，`POST` 不再經過 DB，到時要加快取，表和讀取過濾不用改**（2026-11-16：M7 決定不做，見 ADR 0014）
  - 驗收：重測 `GET` 延遲，尤其是被 ban 的人還在狂發的情況
  - 全站封鎖（site ban）不在 M5：要做時才考慮 `revokeAllCredentials`、`iat <= valid_after` 和記憶體 ban set

## W5 — 已拆分（2026-11-03）

> 錯誤格式統一、Pagination → W4b（RBAC 前、房間列表內）；Rate limiting、Trusted proxy、IPv6 /64 → W6；其餘 → Backlog

- [x] Metrics path cardinality：`path` label 直接用 `r.URL.Path`，被亂掃 URL 時每個 path 都會產生新的時間序列；改用 route pattern（如 Go 1.23+ 的 `r.Pattern`，mux 路由後才有值）或把未知路徑歸成 `other`
  - **優先度提高**（2026-10-30 Judge）：prod 的 server 公開，任何人掃隨機 URL 就能讓時間序列無限增加 → 記憶體持續成長、可能 OOM，不只是監控難看；`/metrics` 本身也公開可讀
  - ✅ 2026-11-03：`path` = `r.Pattern` 去掉 method（沒比對到 → `unmatched`，404 / 405 / preflight 靠 `status_code` 區分）；Judge 另外抓到 `method` 也是 client 決定的（`FOOBAR123` 一樣能撐爆）→ 白名單：HTTP 標準九個照原樣，其他 `other`。middleware chain 抽成 `serviceHandler`，`main_test` 走同一條 chain 守住「HttpMetrics 和 mux 中間不能複製 request」
  - Known（info）：stdlib 在 CONNECT + 結尾 `/` 的 route 遇到 redirect 時會把 `r.Pattern` 設成 client 的路徑；目前沒有這種 route，新增 subtree route 時要重看
  - `/metrics` 本身仍公開可讀 → 2026-12-23 搬到另一個 port（`METRICS_PORT`，預設 9091），公開的 API port 回 404

## W6 — CI/CD + 進階穩定性

> 順序（2026-11-04 重排，以上方 Milestones 為準）：跨 server 人數（M2）→ 補撈 + half-open watchdog（M4）→ 壓測基準（M6）→ ~~非同步保存（M7）~~（M6 決定不做，見 ADR 0014）→ 依人數排序（M8）→ 最小 CI + multi-stage（M9）→ 故障情境 + 壓測驗收（M10）；其餘 W6 項目為選做（見上方 Milestones）

- [x] CI/CD（GitHub Actions）：範圍見 M9（2026-11-04 定）。自己一個人開發，不走 PR，部署也不等 CI；要改成擋部署時再調整
  - ✅ 2026-11-16 M9：只有 CI（[ADR 0016](docs/design/0016-minimal-ci.md)）。之後：擋部署（Railway 回來時）、actionlint 沒跑過
- [x] Dockerfile 改 multi-stage build（✅ 2026-11-16 M9：實際舊 image 1.87 GB、新 39.8 MB，distroless/static nonroot，入口從 `./main` 改成 `/server`，Railway 重新啟用時要檢查 start command）：目前單一 stage（`FROM golang`），最終 image 帶著整套 Go toolchain，約 400 MB（實際只需要 `main` 執行檔，約 20 MB）。改成 build stage 編譯、runtime stage 用小 base image 只複製執行檔 → push / 啟動更快、攻擊面更小。注意 runtime image 要有 CA 憑證（連外部 TLS）和時區資料（若有用到）
- [x] 訊息補撈（M4 定案，2026-11-05）：重連 `GET` 最新 100 則，不做 `after`、不做 Redis List，理由見 [ADR 0011](docs/design/0011-message-delivery-recovery.md)。以下是當時的候選，留作紀錄
  - 補漏的 API 候選：`GET /rooms/{public_id}/messages?after=<id>`（2026-11-03 從 W5 Pagination 移來）跟 Redis List replay 二選一或並用，這裡一起決定
    - store 加方向參數：`WHERE id > $1 ORDER BY id ASC`；方向不能用 `$1` 傳（placeholder 只能放值），用 typed enum + switch 對應到寫死的 `ASC` / `DESC`
    - 「選哪 N 則」（store，ORDER BY + LIMIT）跟「回傳順序」（API 契約，handler）是兩件事，不要用一個 order 參數同時控制
  - 「server 自己的 PubSub 重連、WS 沒斷」（本機 kill pubsub 連線實驗每次漏 1–2 則）：M4 決定接受、不解（Q296）。之後要解的話，重用 M4 的 `resync` frame：已 ready 的房間又收到 subscribe 確認 = 剛重連過
- [x] PubSub 連線 half-open 偵測（M4，2026-11-05）：每 15 秒 PUBLISH 給自己的心跳 channel，連續 2 次沒收到就重建 PubSub，訂閱確認後送 `resync`；用「不斷線但不轉發」的 proxy 實測 35～44 秒恢復，見 [ADR 0011](docs/design/0011-message-delivery-recovery.md)
- [x] kernel 擋住 socket 寫入時 server 會 crash（✅ 2026-11-17 M10a 在 Linux 容器（Docker Desktop VM、單次）驗證：3,000 條不讀資料的連線，3,000 行 outbox full log、41 秒內全踢（推論 outbox 滿、寫入被擋），`go_threads` 最多 22、沒 crash → macOS 的 crash 這次沒重現；沒驗：goroutine 實際卡在哪（沒拿 dump）、3,000 條以上、Linux 跑 M6 的 5,000 × 100，見 [ADR 0017](docs/design/0017-stuck-clients-fault-env.md)）（2026-11-16 M6 發現，[ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)）：卡在 `write()` 裡的 goroutine 各佔一個 OS thread，唯一的上限 `WS_MAX_CLIENTS`（這次 6,000）高於 thread 上限，macOS 到 2048 條時 `pthread_create` 失敗、SIGABRT；`writeWait` 擋不住（`write()` 本身沒回來）。目前只在壓測機自己塞爆時看到，先記錄不修。正式環境預設 `WS_MAX_CLIENTS=100` 且跑 Linux（Go 在 macOS / Linux 都用 non-blocking + netpoller，理論上應回 `EAGAIN`、park goroutine；M6 在 macOS 上 `write()` 沒返回的原因未查）→ M10 在 Linux 容器驗證（Q415 A）
- [x] Redis 不回應時 `POST` 可能卡約 5 秒（2026-11-05 M4 驗收時發現，既有行為；2026-11-24 已解決：[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md) Fix 1 開了 `ContextTimeoutEnabled`，500ms 會套到 socket）：`publishTimeout` 的 500ms 擋不住 socket I/O，因為沒開 go-redis 的 `ContextTimeoutEnabled`；要開的話影響所有 Redis 呼叫，先確認 pool 和 PubSub 的行為再做
- [ ] 接 CDN（要先有自訂網域；有流量再做）：`GET .../messages` 已帶 `s-maxage=1`，application 不用改。**要另外確認 CDN 有類似 `proxy_cache_use_stale updating` 的設定**，實測只開 `proxy_cache_lock` 時，快取到期的 1,000 個併發全部回源。錯誤回應已是 `no-store`，但也要確認 CDN 對 404 這類錯誤的預設行為
- [x] **→ M15** `maxClients` 每台 100、被拒的連線還是會先 upgrade：M6 用 `WS_MAX_CLIENTS=6000` 跑，上限還沒決定（本機 2 台共 2,500 人，每台約 1,250 人，100 則／秒仍有效）；要決定上限，以及要不要在 upgrade 前就拒絕（在 upgrade 前拒絕的話，`onopen` 不會觸發，滿房的人就看不到歷史，要一起想）。✅ 2026-12-23：維持先 upgrade，改成送 `1013` 並等 client 回應（總共最多 2 秒）再關。不在 upgrade 前拒絕：瀏覽器對握手失敗一律只給 `1006`，web 反而分不出原因，也看不到歷史。上限維持每台 100，要調用 `WS_MAX_CLIENTS`
- [ ] Store integration test 不能同時跑兩份：共用 `danmaku_test` / Redis db 15，3 個 Judge 同時跑時每次 fail 的 test 都不一樣（單獨跑都過）。CI 平行化時要每個 runner 各自的 DB / Redis db
- [ ] ~~彈幕非同步保存（量大時）~~（2026-11-16 M6 量過不做，見 [ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)，以下留作紀錄）：目前 `POST /rooms/{public_id}/messages` 同步 INSERT 成功才廣播，每則彈幕最貴的是寫入（WAL + fsync），不是查 username。改成送達路徑（pub/sub）不等 DB、保存路徑走 queue 批次寫入；要處理 queue 掛掉、已廣播但沒存到的情況
- [ ] Hub 抽象（分離分發邏輯與 transport），新增 SSE endpoint 與 WS 並存（SSE `Last-Event-ID` 可搭配 replay）
  - 順便拆 `ws.go`（W4b 已先把長函式拆小，檔案沒拆）：照 Hub 之後的邊界拆（例如 `hub.go` 管連線 / 廣播、`client.go` 管單條連線讀寫），不要先照 auth / room 拆一次再重拆；純搬家和改 code 分兩個 commit，diff 才 review 得了
    - 2026-11-03：決定 B3 之後**先做這個拆分**（提前，不等 W6 其他項；SSE 仍留在 W6）。B3 寫完時觀察到的亂：`WebsocketHandler` 一個 struct 裡擠了四層職責 —— 連線傳輸（`conn` / `send` / `writeLoop` / `writeRaw` / `enqueueLocked`）、協定編碼（`writeEnvelopeLocked` / `reply`）、路由與成員（`clients` / `broadcastToRoomLocked`）、身分（`userID` / `exp` / `timer` / `handleAuth`）；而且函式有的吃 `conn`、有的吃 `*wsClient`，中間靠 `this.clients[conn]` 轉換。方向：gorilla chat 的 Hub / Client，函式一律傳 `*Client`
    - 之後可考慮：Hub / outbox 的 frame 從 `[]byte` 改成 `string`（`chan string`，寫入前才轉）—— 型別本身保證不可變，廣播共用同一份不用靠「只讀不寫」的約定；代價是 `json.Marshal` 結果要多轉一次。拆分時決定先維持 `[]byte`（只搬不改行為）
    - ✅ 2026-11-03 拆分完成：`internal/ws`（`Client` 傳輸層、`Hub` 註冊表，只處理 `[]byte`、鎖底下不做 I/O / 不呼叫外部程式碼）+ `handler/ws.go`（HTTP 入口、Redis / DB / envelope）+ `handler/ws_session.go`（每條連線的業務）+ `handler/ws_protocol.go`；`Client.Close` 用 `sync.Once` 變成冪等（先 close(done) 再關 conn），刪掉 `Shutdown`。Hub 抽象的另一半（SSE endpoint）仍留在 W6
    - 已知、接受：PingLoop「寫入失敗先看 done」沒有 test（要 ticker 剛好在 Close 那瞬間觸發，寫不穩）
  - 每條連線自己的寫入 goroutine 已在 B3 做好；WS 連線的身分（user、exp、timer）之後可改用每條連線各自的 mutex：目前仍用全站那把鎖（B3 之後鎖底下已不做 I/O，拿著的時間很短，拆鎖省不到多少）；要拆時上鎖順序固定「全站 → 單條連線」
- [ ] 跨 server 的「不同會員數」：Step 9 的 gauge 只有單台 server 的數字，同一個 user 連到 server-1、server-2 加總會算 2。要共用的地方（Redis）合併，server 被 kill -9 時沒機會清 → 靠 TTL + heartbeat（活著的 server 定期續命，死掉的自然過期），不能靠 server 自己起的 timer。待討論：TTL / heartbeat 間隔（server 死掉後數字錯多久 vs Redis 寫入量）、資料結構、誰來加總、要不要改成獨立的 health checker service（它本身也要被監控，Redis TTL 等於免費的 checker）；要「每個直播間」統計的話等 W4b Room
  - 2026-10-29：TTL / 續期間隔 / 資料結構 / 誰來加總已在 W4b presence 定案（見上方 W4b「Room 概念」）。剩下的 known issue：去重要讀出整個房間的 member，成本 ∝ 房間人數，超大房間（5 萬人）時改用 per-user Sorted Set / HyperLogLog / 分片等（比較見 go-notes 3.27）
  - lock 內不做 I/O：每個 client 一個 struct（帶 per-client logger + send channel），由自己的 goroutine 寫入；目前的 write deadline 只是減輕，不是根治
  - SSE 要 flush：用 `http.NewResponseController(w).Flush()`（StatusCodeRecorder 沒實作 `http.Flusher`，靠 `Unwrap` 轉到內層）
- [x] **→ M16** Alerts（2026-12-24）
  - goroutine 洩漏：`go_goroutines` 和 `websocket_connections_active` 一起看，每條 WS 帶 2 個 goroutine（net/http 的 + `pingLoop`），手動驗過 17 → 開 10 條 37 → 關掉回 17。連線數回落但 goroutine 呈階梯狀上升 = 洩漏
- [x] **→ M16**（2026-12-24：production 改成每台自己推，見 M16）多 replica 時 `/metrics` 只收得到其中一台：從外部打 `/metrics` 會經過 load balancer，每次只落在某一台 replica，看到的是半套數字（2026-12-23 起 `/metrics` 在 `METRICS_PORT`，不經過對外的 load balancer；Render 免費方案不收內網流量，所以 production 目前讀不到，要一起解決）。Prometheus 要能個別找到每台 replica（內網位址 / service discovery）再加總；連線數這類可相加的數字在監控層 `sum` 即可，不需要另寫 aggregate service（不重複會員數不能相加，見上方「不同會員數」）
- [x] **→ M18**（2026-12-29：實測沒有洩漏，不加自動檢查）Goroutine 洩漏的自動化檢查（WS keepalive 的 `pingLoop` 有沒有在 `done` 後結束）：目前只有手動驗證，test 沒涵蓋
  - test：`go.uber.org/goleak`（新套件，引入前先討論）在 test 結束時檢查多出來的 goroutine；`runtime.NumGoroutine` 前後比對太不準
  - production 定位：`net/http/pprof` 的 `/debug/pprof/goroutine?debug=1` 依 stack 分組計數，一眼看出卡在哪一行；**不能對外**，開在只有內網能連的 port
  - 同樣沒測的：`pingLoop` 寫 ping 失敗時的 `Close`（難穩定製造寫入失敗）→ 靠 log 追：同一個 `request_id` 的 `write ping failed` 到 `client disconnected` 應該只差幾 ms，差 ~75s 代表 Close 沒生效
- [x] Graceful shutdown 時對 WS client 送 close frame（`1001 Going Away`）：`server.Shutdown` 不會關已 hijack 的 WS 連線，現在重新部署時 client 只會看到 `1006` 異常斷線。前端判斷要不要重連看的是「是不是 client 自己關的」，不看 `code` / `wasClean`，所以補上後前端不用改（等 close handshake，期限內等不到才強制關，ADR 0024）
- [x] Migration 成功時 log 目前的 schema version（`m.Version()`）：現在成功時完全沒有 log，只能從 `server listening` 間接推斷，要確認版本得去開 DB（2026-11-25 完成：`migration done` 帶 version / dirty / applied）
- [x] **→ M11** 大表加 index 改用 `CREATE INDEX CONCURRENTLY`（2026-12-22，ADR 0040）：一般的 `CREATE INDEX`（如 000009 的 `messages_user_id_idx`）建立期間會擋住該表的寫入，表小時一瞬間，量大時彈幕會卡住。`CONCURRENTLY` 不能放在 transaction 裡 → 獨立一份 migration、不包 `BEGIN` / `COMMIT`；失敗會留下 `INVALID` 的 index，要先 `DROP INDEX` 再重跑
- [x] `LOG_LEVEL` 環境變數控制 log level（`slog.HandlerOptions.Level`），debug 時不用改 code（2026-11-25 完成：寫錯值啟動失敗，見 README.zh-TW env 表）
- [ ] Chaos testing
- [x] **→ M15** Rate limiting（middleware）（✅ 2026-12-23：每個 IP 每秒 20 個、最多連續 100 個，token bucket，放在每台 server 的記憶體；`API_RATE_PER_IP`、`API_BURST_PER_IP`；只有 `/healthcheck` 不限；web 和 Android 抓歷史、web 查角色遇到 `429` 會照 `Retry-After` 重試）。以下是原本的筆記：
  - `/login`、`/register` 的部分提前到 W4-3（部署前就要擋撞庫 / 暴力猜密碼），這裡處理其餘 endpoint
  - Limiter 呼叫加短 timeout（例如 `context.WithTimeout` 100ms）：Redis 網路黑洞時 go-redis 預設 dial timeout 5 秒，一次 login 呼叫 limiter 4 次，fail open 最慢要等約 20 秒
  - 全域基本限制（每 IP 每秒 N 個 request，nginx `limit_req` 或 middleware）：目前只有個別 endpoint 的嚴格限制。依「被濫用的代價」決定而不是 HTTP method：`GET /rooms/{public_id}/messages?limit=10000` 一樣貴
  - ✅ 2026-12-23 每個 IP 在每台 server 最多 10 條 WS（`WS_MAX_CLIENTS_PER_IP`，IPv6 按 /64），超過回 `1008`；記在 Hub 的記憶體、不放 Redis：要保護的是這台自己的名額，crash 也不會留下幽靈計數；代價是 N 台就是 N 倍。以下是原本的問題：
  - WS 連線數限制：WS 不用登入就能連，現在只有每條連線 5 frame/秒（`listenConnection`），擋不住「開很多條」
    - 開 100 條閒置連線就佔滿 `maxClients`，正常使用者連不上；keepalive 之後閒置連線會回 pong，不會被 read deadline 踢掉
    - 開 100 條、每條每秒送 5 個 → 合計每秒 500 次搶全域鎖回應，廣播變慢
    - 方向：每 IP 最多 N 條 WS（nginx `limit_conn` 或 upgrade 前在 middleware 擋），多台 server 時要跨 instance 計數（Redis）
- [x] **→ M14** Trusted proxy 收尾（client IP 不可偽造的前提）（2026-12-22）
  - 本機 server-1/2 直接開 port（5388/5389）可繞過 nginx 偽造 `X-Real-IP`：改成只綁 `127.0.0.1`（D12 A），區網連不到，自己仍可直接 curl 單台 server；代價是自己的電腦上仍繞得過 nginx。不選整個拿掉 `ports:`
  - Defense in depth：只有 `RemoteAddr` 是 trusted proxy 的 IP / CIDR 時才信任 header，其他來源退回 `RemoteAddr`（概念同 Gin `SetTrustedProxies`）→ 不做（D13 A）：Render 不知道 proxy 的 IP 範圍所以用不了，本機綁 `127.0.0.1` 後外部的洞已關；以後自己架 proxy 時再加
- [x] **→ M14** IPv6 限流 key 改用 /64 前綴（2026-12-22，`usecase/auth.go` 的 `ipRateLimitKey`）：以前用完整位址，持有一個 /64 就能每次換 IP 繞過 IP 限流。IPv4 不變，`::ffff:x.x.x.x` 先還原成 IPv4；`rate limited` 的 log 仍記完整 IP。已知限制：持有 /56 的人仍有 256 份額度；prod（Render）目前收不收得到 IPv6 還沒確認

## Android client

> 目的：練 modern Android（Compose、Flow、Coroutines、Hilt），核心 code 自己寫（2026-12-01 決定）。用現有的 API，server 不為 Android 改。架構：`:app`（啟動、DI 接線）、`:ui`（Compose UI、ViewModel、Navigation 3；2026-12-28 從 `:app` 拆出）依賴 `:domain`（純 Kotlin：use case、repository 介面、model）；`:data`（Retrofit / OkHttp、DataStore、WebSocket、repository 實作）實作 `:domain` 的介面，由 Hilt 接起來；ViewModel 只透過 use case

- [x] 1a–1f 登入與 session（2026-12-02 完成，[ADR 0025](docs/design/0025-android-auth-refresh-and-session-navigation.md)）：專案骨架 + Hilt → Retrofit / `ApiResult` 錯誤模型 → login + DataStore 存 token → type-safe navigation → 兩層 interceptor 做 proactive / 401 refresh（`TokenSessionManager` 單一 Mutex）→ `/logout` → 存的 token 決定 Login / Home（單一 NavHost + `AuthGraph` nested graph）；`@ApiClient` 自己的 `Dispatcher` 修掉 refresh 卡死；模擬器 E2E 7 項
- [x] C 清理（2026-12-02）：IME 送出、重複送出防護、DataStore 測試
- [x] A 房間列表（2026-12-06 完成）：`GET /rooms` cursor 分頁 + `LazyColumn`、熱門區塊 30 秒輪詢、點進房間（帶參數的 route）、建立房間（`POST /rooms`，成功後 Home 列表自動重載）；Navigation 3 + 導航 reducer（[ADR 0027](docs/design/0027-android-navigation3-and-nav-reducer.md)）。第二個 feature 時評估拆 feature module（Q775）
- MVP 範圍（2026-12-06 定，無期限，依序做）：
  - [x] B0-1 WS 連線的 owner（2026-12-06，[ADR 0028](docs/design/0028-android-realtime-manager.md)）：`@Singleton` realtime manager，`shareIn` + `WhileSubscribed`（有人訂閱才連），身分跟著目前 token；B0-2（2026-12-07，ADR 0028 Amendment）帳號相關 state 也跟著 session 走、不用自訂 `UserComponent`：身分跟 token（換帳號 = token 換了 → 送 `auth`）、房間不算帳號 state；server 同一連線換 user 已查證（`Hub.Authenticate`）
  - [x] G 訪客模式（2026-12-07，[ADR 0029](docs/design/0029-android-guest-mode-and-current-user.md)）：一律從 Home 開始，Login 是 push 的一般頁、帶 `redirectTo`；登出只移除需登入的頁面；目前使用者由 `@Singleton UserRepository` 從登入狀態推出（`flatMapLatest` + `shareIn(Lazily)`）；模擬器 E2E 9 項
  - [x] B1 房間頁（2026-12-08）：歷史訊息（`GET /rooms/{id}/messages`）＋發彈幕（`POST`），先不接 WS；訪客按發送導去登入。房間＋歷史 `async` 平行載入；訊息 list 暫放 RoomViewModel（`mergeMessages` 純函式：id 去重、排序、上限 500）；內容按 code point 算 100；`LazyColumn(reverseLayout = true)`；順手修全 app 的 insets 重複套用（外層 Scaffold 沒 `consumeWindowInsets`）。另修 G 的 bug：在 Home 登出後按鈕仍讀到舊 session（Nav3 只在 back stack 變時重建 entry → `rememberUpdatedState`）。模擬器 E2E 通過
  - [x] B2 WebSocket 即時接收（✅ 2026-12-09）：`join`、連線內 auth frame（身分跟著目前 token、level-triggered，U 才能不改 manager 就加切換）、收 `message`、和自己 POST 的回應依 id 去重、`user_hidden` 移除被 ban 者的彈幕；訊息 list（排序、去重、累加，B1 暫放 RoomViewModel）先決定搬到 data 層（repository 回傳跟著訂閱走的 Flow，use case 不能持有可變資料）；`RoomUiState` 的 input / 送出狀態從 `Loaded` 拆出來、跟載入狀態互不影響（現在回到 Loading 會丟掉草稿）
    - [x] B2a 搬家（✅ 2026-12-08，Q842–Q845，無 WS、行為不變）：`MessageRepository.roomMessages(publicId)` 是 cold Flow（每個 collector 一份 list，離開房間 VM 清掉就停）；自己送出成功走 repository 內的 `SharedFlow`，管線用 `onSubscription` 先訂閱再抓歷史（抓歷史期間的送出不會漏）；純函式 reducer `applyMessageEvent`（歷史是快照可建立 list、送出是增量只能延伸、失敗不蓋掉已顯示的 list）；RoomViewModel 改 `retry.flatMapLatest { combine(房間, roomMessages).onStart(Loading) }.stateIn(Lazily)`，消掉 `init { load() }`；`RoomUiState` 拆成 `content` 和輸入框狀態（目前 UI 上草稿只會在 Loaded 出現，拆開的價值是表單和內容互不牽動）。E2E 6 項通過
    - [x] B2b realtime manager（2026-12-08，Q846–Q851）：OkHttp WebSocket 包 `callbackFlow`（`trySendBlocking`：背壓不丟訊息）；`@Singleton` manager `shareIn(WhileSubscribed)`；身分與房間用純函式 `reconcile`（level-triggered：token 消失 → 關掉重連成訪客、token 換 → 先 auth 再 join、換房 → leave 再 join）；`message` 沒帶房間 → 依 server 的 `join_ok` / `leave_ok` 標記（`nextConfirmedRoom`）；`roomEvents(publicId)` 以訂閱者清單決定要哪間房；auth 被拒 → 在 app scope 呼叫 refresh（不跟著 socket 被取消）。無 E2E（還沒有 collector），併到 B2c
    - [x] B2c 接事件（✅ 2026-12-09，Q852；E2E 6 項通過：即時收到、自己的只一則、ban 後移除且之後看不到、換房不混、房間內登出成訪客仍即時、離開房間 socket 關閉）：`roomMessages` collect `roomEvents`（經 internal `RoomEventSource`，test 用 fake）；`message` → `Received`（與自己送出的 `Sent` 分開，UI 之後可做區別）、`user_hidden` → 移除該使用者的訊息（忽略自己的 id，server 認不出降成訪客的連線時也會發給本人）、`JoinOk` → 同一條流依序補抓歷史（第二個同房 collector 收不到 `JoinOk`，所以訂閱時仍先抓一次）；自己的 id 由 `ObserveRoomMessagesUseCase` 從目前使用者換算後傳進 `roomMessages(publicId, selfId)`（use case 組合兩個 repository，不讓 repo 依賴 repo），`flatMapLatest` 讓房間內換身分時重新訂閱 → 一併修掉 B2a「房間內換帳號不重新訂閱」；`resync` 移到 B3
  - [x] B3 重連與補撈（2026-12-10 完成；[ADR 0031](docs/design/0031-android-realtime-connection-lifetime.md) 連線壽命、[ADR 0032](docs/design/0032-android-room-message-catch-up.md) 訊息補齊，部分取代 0030）：socket 只在前景開、斷線退避重連、OkHttp ping；join 逾時重送；`resync` 合併後補撈；抓歷史失敗重試；換房時 socket 留 5 秒；重抓時修復漏收的 `user_hidden`
    - [x] B3a 連線壽命（✅ 2026-12-09；E2E：背景不到 5 秒不斷線、超過約 6～7 秒斷線（5 秒寬限＋`ProcessLifecycleOwner` 約 0.7 秒）且背景期間不重連、回前景補抓背景期間的訊息、server 重啟後自動重連、離開房間不重連）：`ProcessLifecycleOwner` 前景訊號（`AppForegroundSource`）`debounce`（只延後轉背景）→ `distinctUntilChanged` → `flatMapLatest` 開關 socket，VM 維持 `Lazily`、回前景靠 `JoinOk` 補抓；失敗與 server 關閉（`ServerClosed`）都 `retryWhen` 退避重連（equal jitter 1 秒起、32 秒上限、不放棄），`JoinOk` 才歸零、登出重連不算失敗；heartbeat 用 OkHttp `pingInterval(25s)`
    - [x] B3b 補撈（2026-12-09 方案）：
      - [x] B3b-1（2026-12-09，Judge 跟 B3b-2 一起在 B3b 結束時跑）訊息 list 與事件順序無關：reducer 記住被隱藏的 user（加進來的訊息一律先過名單；server 沒有 unban frame，名單留到離開房間）、暫存還沒有 list 時收到的訊息；抓歷史改平行（推翻 ADR 0030 的 `JoinOk` 同流依序）；`resync` 延遲 2.5 秒＋隨機 0–2 秒並合併。順便修 B2c 兩個 known issue
      - [x] B3b-2（2026-12-09）join 重送：5 秒沒 `join_ok` 或 `ws_join_unavailable` → 同一條連線退避重送；失敗時 `requestedRoom` 改回 server 確認的房間（補 leave 被限流丟掉的情況）；`ws_room_not_found` 不重試；同步迴圈為 `collectLatest` 內明寫的 `while` 重試，等 server 回答（`JoinOk` / `room_not_found`）或逾時，失敗次數每輪從 0 開始
    - [x] B3c 收尾（2026-12-09 ～ 12-10，Judge 都通過）：#1 抓歷史失敗重試（每個 collector 一條管線，進房／`JoinOk`／`resync` 只送請求、`collectLatest` 統一處理，新請求取消等待中或進行中的舊抓取；`resync` 從最後一個起算；`NetworkError` / 503 第一次之後最多重試 3 次，web 是含第一次共 3 次，刻意多一次）；#2 `WhileSubscribed` 寬限（最後一個房間 collector 離開後連線再留 `roomSwitchGraceMillis` 5 秒，期間進別間走同一條 socket 的 leave / join；E2E 5 項）；Builder：auth 迴圈上限（同一條連線收到 `AuthOk` 前最多 refresh 1 次，refresh 失敗時還回額度）、`retryWhen` 非預期例外記 log 後照常重試（不 crash）、開頭 `ensureActive()`；#6b 漏收 `user_hidden`：重抓的歷史在它的 id 範圍內為準，範圍內缺席的訊息移除、自己的保留（[ADR 0032](docs/design/0032-android-room-message-catch-up.md) amendment）
  - [ ] D demo：release build 連部署的 server、冷啟動先打 `/ping`（同 web `WakeGate`）、README 補 APK 或 GIF
    - [x] D1（2026-12-10，Builder）server 改部署在 Render 免費方案（web 仍在 GitHub Pages，secret 改指 Render）。Android 啟動閘門照 web `WakeGate`：每 2 秒 `/ping`、前 1 秒不顯示、90 秒逾時＋重試，包在 `when (session)` 外層；`/ping` 走沒有 interceptor 的 client（走 `@ApiClient` 會在 token 快過期時對冷啟動中的 server 打 `/refresh`），`@TokenClient` 改名 `@UnauthClient`。release 沒設 keystore 時用 debug key 簽（只供本機測試，不可上傳）；R8 先不開。E2E（release 連 Render）：房間列表、進房、web 發的訊息即時收到、重進房歷史帶回，無 crash；WakeGate 在 Android 上沒看到冷啟動（兩次 server 都醒著），使用者在 web 驗過，決定不另測
    - ~~Known issue（2026-12-10）：WakeGate 只在啟動時檢查一次~~（2026-12-16 修：背景 ≥ 10 分鐘回前景重檢，見「清 known issues 第二輪」；web 仍只檢查一次）
    - [x] D2（2026-12-12，PO，全交 agent）：GIF 用 CDP screencast（web）＋ `adb emu screenrecord`（Android）合成，不錄主機螢幕；APK `android-v1.0`（tag 指 `62a48ac`）；Pages 驗證、prod 多帳號 E2E 6 項過。原本範圍：錄影（GIF，Android＋web 同畫面）、正式 keystore（`~/keystores/release.jks` 所有 app 共用，上傳 APK 前建）、APK 放 GitHub Release；Backlog「Render 部署收尾」剩下的部分（2026-12-11 併進來）：在 GitHub Pages 跑完整驗證（閒置 15 分鐘後的喚醒畫面、註冊 / 登入 / 進房 / 送彈幕、兩個分頁的人數、F5 後仍登入）、zh-TW 的 Local Dev vs Production / Deployment 表 / 開關 replicas 改成 Render、遷移清單補 Render 用 `True-Client-IP`、`config/nginx.conf:57` 過時的 Railway 註解；~~README 的 Live demo 改回 GitHub Pages 連結~~（2026-12-11 已放回，註明冷啟動 30–60 秒）；~~Render 的 `CLIENT_IP_HEADER` 要確認~~（2026-12-01 部署時已驗證：`True-Client-IP`，偽造測試與換網路測試都過）
  - [x] U 多帳號切換（2026-12-11，Coder：`AccountList` 四個函式、`refresh`、導航 reducer 由使用者寫，其餘 subagent）：帳號清單（`StoredAccount(user, token)`，最近用過的在前、第一個是目前帳號）存 JSON DataStore，記憶體為準、磁碟只是備份（讀不到檔＝訪客、寫檔失敗不影響登入）；request 帶 `AccountTag`、`refresh(userId, failedAccessToken)` 以帳號為單位；不再打 `/me`，`CurrentUser` 只剩 `Guest` / `Loaded`；離開 Login 改成 `LoginSucceeded` 命令、Home 帳號選單（切換 / 新增 / 登出目前帳號）。見 ADR 0033、0029 amendment。E2E 7 項通過（記憶體為準的改動之前跑的；之後只有 unit test＋突變驗證）；Judge 需修正 → 修完以突變驗證收尾
  - [x] B4（Coder）飛的彈幕：Compose 軌道動畫，規則照 web 彈幕層
    - [x] B4a（2026-12-14，Judge 第二輪通過，[ADR 0034](docs/design/0034-android-flying-danmaku.md)）每則一個 `Text`，`key(id)`＋`Animatable`＋`graphicsLayer`；reducer 回傳 `MessageUpdate(state, effects)`（`DanmakuEffect.Launch` / `RemoveUser`，effects 不存進 state）；ViewModel 在 `combine` 前把 effects 收進單一 `DanmakuQueue`（原子 `update`）＋`onLaunched(id)`；軌道數 = 0.3 × 可用高度 ÷ 32dp（2–6，`imePadding` 之前量）；長訊息完整繪製（`wrapContentWidth(unbounded)`）；佇列超過 3 秒丟掉（注入 `Clock`）。使用者寫：reducer 的 `Launch` / `RemoveUser`、ViewModel 的 effects 處理與 `onLaunched`、`FlyingItem`（參考寫法後自己寫）。E2E：別人 / 自己各飛一次、歷史不飛、15 則同時送無重疊、隱藏 1 秒內移除、轉向 / 背景不 crash、78 字完整、從 Login 回來不補飛
    - [x] B4b（2026-12-15，Judge 通過，[ADR 0035](docs/design/0035-android-canvas-danmaku-renderer.md)）單一 `Canvas`＋`withFrameMillis` 時鐘＋`drawText`，`USE_CANVAS_DANMAKU` 切換（預設 `false` = B4a）；發射邏輯抽成兩版共用的 `DanmakuLauncher`（`laneTimeMillis`：B4a 用 `uptimeMillis`、B4b 用 frame time）；frame loop 只在有彈幕時跑（`derivedStateOf` 當 `LaunchedEffect` key）。使用者寫：`isDanmakuFinished`、frame loop（移除放在 `withFrameMillis` 裡）；subagent 寫 `danmakuX`、Canvas 繪製（使用者要求）、改成有彈幕才跑（使用者選定寫法）。沒有效能比較（本機量不準）。E2E：Canvas 版 10 項過，閒置 5 秒 0 幀
  - [x] 房間頁 MVI（2026-12-15，Judge 通過，[ADR 0036](docs/design/0036-android-room-mvi-reducer.md)）：評估後只改 Room（官方 recommendations：UI 透過 method 呼叫送 action，所以保留 method）；單一 `MutableStateFlow<RoomUiState>`（扁平）＋純函式 `reduceRoom(state, msg) → RoomUpdate(state, commands)`，`dispatch` 在 `update {}` 裡 reduce、之後才執行 commands；`channelFlow`＋`stateIn(Lazily)` 接外部來源。先把 `RoomRoute.kt` 拆成列表／輸入區／彈幕帶三個檔（行為不變）。使用者寫：大部分 reducer 分支、`onDanmakuEffects`、`dispatch`；subagent 寫型別／接線、`onSendFinished`／`onRetryRequested`／`applyEffect`（使用者中途調整分工）。41 個 `RoomViewModelTest` 沒改全綠；E2E 9 項過
- Backlog（MVP 後，學習用）：回到看過的房間不閃 Loading（B2 第一題沒選的 (C)，2026-12-08）：`@Singleton` 裡每間房一份 `MutableStateFlow<List<Message>>`、LRU 留 5 間、`perUser { }` 跟著目前使用者重建、送出寫回「呼叫開始時的那一份」；要處理離開期間超過 100 則造成的中間空洞（歷史最舊 id > cache 最新 id 時整份取代，但會丟掉被 ban 本人的訊息）、多個 coroutine 同時寫（`Mutex` 或 `update {}`）
- [x] 清 known issues 第一輪（2026-12-15，Builder，Judge 通過）：WakeGate 改成第一次 collect 才檢查（`onStart`＋`stateIn(Lazily)`）；帳號檔損毀的例外不帶 cause 與原訊息（可能含 token 片段）、舊檔清理含 `.tmp`；彈幕軌道高度 = max(32dp, 實測一行字高＋上下框線)，字體 1.0 不變、1.5／2.0 不切字；`localSends` 加 `extraBufferCapacity = 16`。下一輪逐項討論：refresh 失敗沒有「登入已過期」提示、WakeGate 回前景重檢、抓歷史全失敗自動重試、POST idempotency key（server＋client）
- [x] 清 known issues 第二輪（2026-12-16，Judge 第三輪通過）：
  - B1 登入過期提示（Coder；使用者寫 `dismissExpiredLogin`，Unauthorized 分支與 Snackbar 由主 agent 給）：server 拒絕**目前帳號**的 refresh 時移除帳號並存 `ExpiredLogin` 狀態，`MainActivity` 用 app 層級 Snackbar 顯示一次後 `dismiss(userId)`（比對再清）；非目前帳號靜默移除；同帳號重新登入會清掉提示；一次性事件存成 state＋確認（同 ADR 0034）。E2E（`danmaku_test` 撤銷 refresh token＋換 `JWT_SECRET`）：提示一次、帳號移除、重新登入無殘留；顯示中轉螢幕會再顯示一次、結束後不再出現（at-least-once，接受，Q892 實測）；非目前帳號被拒 E2E 觸發不到（app 只 refresh 目前帳號），只有 unit test
  - B2 WakeGate 回前景重檢（Builder）：背景 ≥ 10 分鐘且曾 Ready 才重檢；第一次 Ready 後 NavHost 留在組合裡（房間、草稿不丟），只在 Failed 或顯示文字時蓋不透明 overlay；overlay 用空的 `pointerInput(Unit) {}` 成為 hit test 目標擋住下層（Judge 抓到只有 background 會穿透；consume 迴圈會取消 Retry 的點擊）
  - 抓歷史全失敗維持接受；POST idempotency key 另開任務
- [x] POST idempotency key（2026-12-16，Coder，Judge 第二輪通過）：
  - server：`Idempotency-Key`（只收 UUID）；另開 `idempotency_keys` 表（`(user_id, key)` PK），和訊息同一個 transaction 寫入、`ON CONFLICT DO NOTHING`，衝突就 rollback 回原本那則（不廣播）；查 key 在限流前；每台 server 每小時刪超過 24 小時的；WS `message` 帶 `idempotency_key`。使用者寫 `CreateMessageWithKey` 核心。curl E2E：同 key 三次一則、同 key 不吃 429、不同 key 照常限流
  - Android：data 層 outbox（`PendingSendLocalDataSource` 介面照離線優先設計、先做記憶體版）；按送出就建 `PendingSend`（key＝紀錄 id）、輸入框清空，失敗的留在列表可重送（沿用 key）／刪除；送出在 `@ApplicationScope` 跑（離開房間不中斷）；一次一則傳送中；重送用 compare-and-set（`markSendingIfFailed`）；紀錄綁作者（`AccountTag`，換帳號看不到也不會用別人的 token 重送，Judge 抓到）；WS 帶回的 key 收掉對應的待送列。使用者寫 `send`／`retry`／`deliver`、`pendingSendsOfCurrentUser`。E2E 5 情境過（斷網重送、刪除、傳送中離開房間、一次一則）
- [x] 命名 refactor（2026-12-16，PO，Judge 通過；[ADR 0038](docs/design/0038-android-naming-conventions.md)）：定下 Android 命名規則（狀態 `State`/`Status`、結果 `Result`＋`Failure`／`Other`、只有失敗 `XxxError`、一個動作一個字、一個字一個意思），分 4 批純改名（`CurrentUser`→`AccountState`、`SendMessageResult`→`SendError`、`RoomMessagesResult`→`RoomMessagesState`、reload／resend 分開等），每批 test 數不變。SSOT 後續（同日，Judge 通過）：刪 `AuthRepository.isLoggedIn`／`ObserveLoggedInUseCase`，`SessionState` 由 `AccountState` 推出（`LoggedOut`→`Guest`）；`AccountState.userId` 取代三處手寫轉換；`LoginUiState.isLoggedIn`→`loginSucceeded`
- 不進 MVP：註冊頁（用 web 註冊；學習價值低，做法同 Login）、房管介面（角色 / ban）、錯誤回報服務（新套件）；MVP 後用 Builder 一次清 known issues
- Known issues（open 的才列；已修的見 git log 與各 ADR）：
  - 登入與 session（2026-12-02）：`/logout` 可能因 Home 被 pop 而取消（接受，best-effort）；refresh 成功但存檔失敗會遺失 token（接受）；沒有 Compose UI 測試（要新依賴；導航接線層因此沒有自動化測試，例如 2026-12-08 修的「登出後 Home 按鈕讀到舊 session」只靠 E2E + 突變驗證）；compileSdk 37 未升（要下載 SDK）；`ExpiredLoginSnackbar`（顯示完才 `onShown`、被取消不呼叫）同樣只靠 E2E；同一帳號 refresh 被拒的同時重新登入（mutex 外），剛登入的帳號可能被刪並跳出過期提示（帳號被刪是原本就有的競態，機率極低，2026-12-16 記）
  - WakeGate overlay（2026-12-16）：只擋觸控；鍵盤（已開的 IME）、TalkBack、D-pad 焦點與返回鍵仍作用在底下的 NavHost
  - 發送（2026-12-16，idempotency key／outbox，接受）：按送出到 pending 紀錄出現之間有幾毫秒 `sendEnabled` 仍為 true（輸入框已清空，要在這段時間打字再送才會同時送兩則）；WS 先到但 POST 回應失敗時，那筆 Failed 紀錄因同 key 被藏起來、看不到也刪不掉，留在記憶體直到 process 結束，之後 resync 重抓歷史（不帶 key）會再出現成重複的一列（Judge N5，量極小）；`@ApplicationScope` 沒有 `CoroutineExceptionHandler`，`deliver` 目前不會 throw（`ApiResultCall` 全部轉成 Failure），換 Room 後若 DAO 丟出未預期例外會 crash 且紀錄卡在 Sending → 換 Room 時在 `deliver` 外層 try/catch（排除 `CancellationException`）標成 Failed（Judge O1）；帳號被移除後它名下的 Failed 紀錄留在記憶體、UI 看不到也清不掉（換 Room 時決定登出是否一併清，Judge 第二輪 O-1）
  - 房間頁換身分（2026-12-16，backlog）：房間裡登入成功或目前帳號過期被換掉時，`selfId`／送出鈕／待送列馬上換成新身分，訊息列表要等新身分的歷史 GET 回來才換（一趟網路來回）；這段時間顯示的是舊身分看到的列表，差別只在 shadow-ban 的訊息。目前不清空（清空會閃 Loading、掉捲動位置，主要情況兩份列表一樣）。若之後有依身分不同的內容（私人房間等）或多人共用裝置，改成換身分時清空列表顯示 Loading（`RoomMessagesState` 要加 Loading）
  - 連線與補撈（2026-12-09 ～ 12-10，B3）：抓歷史重試全部失敗時仍停在 Failure，要等下次 `JoinOk` / `resync` 或手動重試；`resync` 每來一個就重新計時、沒有最長等待，Redis 反覆斷線讓間隔一直短於 2.5 秒時抓歷史會一直延後（kotlinx 沒有帶 maxWait 的 debounce，`sample` 會破壞合併）；`resync` 會取消還在等或重試中的進房抓取，進房剛好遇到 Redis 恢復時首次 list 晚 2.5–4.5 秒（接受）；`onSubscription` 換成 `onStart` 的退化在單執行緒 test 上抓不到；`ws_room_not_found` 不帶房間名，晚到時會記到下一間房、那間房在這條連線上不再重送 join（要重連，機率低，接受）；leave 被限流丟掉＋新房間 not_found 時 server 仍把連線算在舊房間觀眾數（極低，接受）；join 退避 1 s / 32 s 且 `join_unavailable` 等 5 秒逾時才退避（web 1 s / 30 s、立即退避；刻意的差異）
  - 多帳號（2026-12-11，U）：同一個帳號 refresh 進行中又重新登入，server 留一個孤兒 session；切到 B 的瞬間收到 A 晚到的 auth 拒絕會用掉這條連線唯一一次 refresh，緊接著 B 的 token 過期要等下次重連才換；refresh 換到新 token 但寫檔前 process 被殺，下次啟動用舊 refresh token 會被當成重複使用、全部登出（同 ADR 0025 已接受的風險）
  - 彈幕（2026-12-14，B4a E2E）：轉螢幕時飛行中的彈幕消失、不續飛（`flying` 用 `remember`，Activity 重建就清空；不會重飛，接受）；進房那一刻的空窗：歷史載入前到的訊息不飛（同「pending 合併時不飛」的決定），切房時晚到的 effect 跟著舊 ViewModel 消失（接受）；模擬器在鍵盤動畫時掉幀，effect 到起飛可延遲 1.5–3 秒（只在模擬器看到）
  - 彈幕（2026-12-14，B4a Judge 候選，接受）：系統「動畫速度」設定會改變飛行時長，軌道計算固定 8 秒；摺疊機 / 多視窗調整大小且不重建 Activity 時軌道紀錄重設；進房卡頓時軌道模型的起飛時間早於實際，同軌下一則進場可能短暫重疊（web 同）；固定時長模型下長訊息飛很快（100 字約 1.6 秒 / 字，web 同；要改就加速度上限，`canPlace` 跟著改）；過期判斷用牆鐘時間（非單調，手動改時間時可能誤判，影響可忽略）
  - 房間頁 MVI（2026-12-15，Judge，接受）：重試時 reducer 先設 Loading，`flatMapLatest` 下一個回合才取消舊的載入，舊的訊息 Flow 剛好在這一回合 emit 會出現 Loading → Error → Loading 一閃（最終狀態正確）
  - 彈幕 Canvas 版（2026-12-15，B4b Judge，接受；預設仍是 B4a）：舞台寬度在飛行中改變且不重建 Activity（多視窗、摺疊機）時，飛行中的彈幕跟著新寬度跳位、變速（B4a 照原路徑飛完；要修就發射時把寬度存進那一則）；軌道數改變時 `DanmakuLauncher` 跟著重建、`handledIds` 重設，還在佇列裡的已處理項目可能被重判、`onLaunched` 叫兩次（要不重建又改軌道數才會發生）；兩版的發射 effect 重複約 25 行（Canvas 版長期保留才抽共用）；Stroke 框線比 `border()` 外凸約 0.5dp
  - 往上捲載入舊訊息（2026-12-23，Judge，接受）：
    - 換帳號或登入過期重新訂閱後，歷史還沒回來就捲到頂，那次要求會被忽略；新 list 剛好和舊的一樣長時畫面不會再要一次，停在頂端不載入，往下捲一點再捲回來就好（D59 A 不修；要修的話：reducer 記下「有人要過」，歷史回來就去拿，並想清楚何時清掉）
    - 整頁都被濾掉、而且回應快到畫面沒看到「載入中」時，要再捲一下才拿下一頁；畫面上一則訊息都沒有時不會自動拿
    - 在底部附近捲動中收到的那則不補捲，等下一則才跟上（D57 A，常見聊天 app 也這樣）

## Backlog

> 知道、刻意先不做（2026-11-03 從 W5 移入）

- [x] web 送訊息帶 `Idempotency-Key`（2026-12-16，POST idempotency key 任務只做 server＋Android；✅ 2026-12-18，[ADR 0037](docs/design/0037-post-idempotency-key-and-android-outbox.md)「Web client」）：Composer 記住上一次沒成功的 `{content, key}`，內容沒改就沿用 key、成功才清掉；不自動重送；`crypto.randomUUID`，非 secure context 用 `getRandomValues` 組 v4。E2E：兩次成功不同 key；回應被丟掉後再按送出 → 同 key、同 id、重新整理後只有一則。已知：離開房間或重新整理後 key 就忘了，這時重送可能重複
- [ ] 歷史 cursor 檢查不看 shadow ban（2026-12-22，M12 Judge 觀察，D9）：`MessageInRoom` 只查訊息在不在這間房；訪客拿被 ban 作者的訊息 id 當 cursor 會拿到 200 而不是 400，因此知道這個 id 存在。內容不外洩，要先知道 id，風險低（[ADR 0041](docs/design/0041-history-id-cursor.md) Consequences）
- [ ] web 往上捲載入更舊的訊息（2026-12-22，M12 T2 A；Android ✅ 2026-12-23）：用 `?before=<id>` 和 `Has-More`，往上插入時固定捲動位置。Android 的規則可照搬：從哪一則往前拿由 list 自己記（過濾前的最小 id）、拿的時候就放寬上限、結果要核對是不是在等的那一頁
- [ ] 斷線重連後也用 `?after=<id>` 補（2026-12-22，M13 D3）：重連收到 `join_ok` 時現在只抓最新 100 則，斷線那段超過 100 則就缺；當初 M13 只改 resync，因為斷線可能長達幾分鐘、翻頁成本難估（M13 後來評估後不做）。跟 resync 不同，重連時 cursor 可能是準的：斷的是 client 自己的連線，斷線前最後收到的那則之後全部收不到，新連線在 `join_ok` 前也收不到這間房的訊息（推論，做之前先驗證）
- [x] Android：其他 5 個 ViewModel 也改成單一 `onIntent` 入口（2026-12-28，D108 A、D120 A）
- [ ] Android：深色模式下，登入的驗證框仍是淺色（2026-12-28，CAPTCHA Judge）：App 的 theme 固定繼承 `Material.Light`，WebView 因此回報淺色；看得清楚也能操作。修法是加 `values-night`，改完要確認框旁邊沒有出現白底
- [ ] Android：登入驗證的時限（目前寫死 30 秒）改成可遠端調整（2026-12-28，D109）
- [ ] Android 多則同時傳送（2026-12-16，D8 B）：目前一次只能有一則「傳送中」，UX 較好但要處理送出順序與多則同時逾時
- [ ] Android 持久 outbox（2026-12-16，D5 B）：`PendingSendLocalDataSource` 換成 Room、用 WorkManager 自動重試，被系統殺掉後還在（官方 offline-first 指南的 queued writes 做法）
- [x] 過期的 refresh token 沒有清理 job（2026-12-16，做 idempotency key 清理 worker 時發現；✅ 2026-12-18，見上方 Refresh token 延後的項目）

- [x] 彈幕層（✅ 2026-11-24，Q598–Q610；2026-11-17，Q494 / Q500 A）：列表上方加 320px 舞台、10 條軌道。只有即時訊息會飛（WS `message` frame、自己 POST 的回應，依 id 去重）；開房、`join_ok`、`resync` 撈的歷史只進列表。固定時間模型（每則 8 秒，越長越快），照 bilibili DanmakuFlameMaster 檢查進場（前一則尾巴已進場 + 16px）和離場（追不上前一則）兩個條件，每條軌道只需比最後一則。軌道全滿就丟掉（只進列表，盡力而為，同 [ADR 0018](docs/design/0018-redis-restart-best-effort-resync.md)）；自己的訊息一定飛（硬塞進最早開始的那條，可能重疊）；分頁隱藏時不飛；ban 時舞台上的也移除。DOM + Web Animations API，不進 React state，`textContent` 放 `<bdi>`。瀏覽器實測：12 則同時送出 → 10 則飛、2 則丟、列表 12 則，50 ms 取樣 1138 次重疊 0；重新整理撈回 21 則歷史不飛；自己的飛一次且有外框；ban 後 1 秒內舞台清空
- [ ] 彈幕層後續（2026-11-24，Judge 觀察）：視窗 resize 時飛行中的彈幕沿用舊寬度，同軌道可能短暫重疊（要修就在軌道記錄起飛時的 W）；自己的訊息硬塞後該軌道的「只比最後一則」不再保證；每則 `offsetWidth` 會強制 layout，高頻時沒量過成本；`canPlace` / `pickLane` 是純函式，加 vitest 時先測它們（見下方 client 測試框架）

- [x] 延後補發 resync（✅ 2026-11-23，Q543–Q549，[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md) Fix 2；2026-11-17，Q503 / Q504，[ADR 0018](docs/design/0018-redis-restart-best-effort-resync.md)）：publish 失敗的 server 記「房間 X 從 T 開始有訊息沒送出去」，下次對這間房 publish 成功時補發一則 `resync`（經 Redis，所有 server 的 viewer 都收到）。補的是：Redis 恢復後發送比接收晚恢復（M10b 3 次分別落後約 0.06～0.63 秒，client 的 0～2 秒 jitter 只降低機率：落後約 0.5～0.6 秒那次 6/10 個 viewer 缺最後 1～3 則；落後只有 0.05～0.18 秒那次全補）；以及 Redis 沒斷、單次 publish 失敗。限制：冷清的房間要等下一則才補發；server 死掉就忘了。不選重送訊息本身（要有上限的佇列、server 死掉一樣丟）

- [ ] client 測試框架（2026-11-18，Q520 A，[ADR 0019](docs/design/0019-server-kill-fast-connect-failover.md)）：client 沒有 test runner，撈歷史重試（最多 3 次、只重試網路錯誤 / 5xx、新的取代舊的、`stop()` 取消）只有 `tsc` / `eslint`。加 vitest 要先問；加了之後補這幾個 case，並考慮讓 nginx 暫時回 503 實際觸發一次
- [x] client `apiFetch` 沒有 timeout（✅ 2026-11-25，Q707–Q711：每次嘗試 10 秒、只計到收到 headers；手動串接呼叫端 signal（不用 `AbortSignal.any`，舊 Safari）；逾時丟 `ApiTimeoutError`（不是 `ApiError`，撈歷史照樣重試）；發彈幕逾時提示「訊息可能已送出，請確認後再重送」，不自動重送；`usePopularRooms` 自己的 10 秒逾時拿掉；Judge 2 輪 + Node 實測；2026-11-18，ADR 0019 Judge 觀察）：現在靠 nginx 2 秒 connect timeout 快速失敗；前面沒有 nginx 時，連到死掉的 server 會卡到瀏覽器自己放棄
- [ ] client 讀 response body 沒有期限（2026-11-25，apiFetch timeout 的 Judge 觀察，Q713 A）：`apiFetch` 的 10 秒只計到收到 headers；headers 之後 body 卡住的話，`Composer` 的 `res.json()` 會一直等（送出按鈕一直鎖住），撈歷史（`connection.ts` `fetchMessages`）不會結束也不會重試。熱門列表沒事（下一個 tick 會 abort）。要做的話由呼叫端用 signal 設總期限，或讓 apiFetch 提供「含 body」的版本；既有問題，不是這次改出來的
- [ ] client `/login`、`/register`、`/logout` 沒有 timeout（2026-11-25，Q709 A，apiFetch timeout 時決定分開做）：這三個在 `session.ts` 直接 `fetch`，不經過 `apiFetch` 也不經過 `withDeadline`。login / register 會跑 bcrypt，timeout 的值要另外想；logout 失敗不影響本機登出
- [x] 限流的 Redis 呼叫要有短的時間預算（✅ 2026-11-20，Q531 A / Q532 A，[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md)）：`ContextTimeoutEnabled` + `ratelimit.Check` 200 ms。重跑：128 個 POST 失敗 → 0，最慢約 0.92 秒；代價是存了但沒廣播的從 13 → 154、server-2 觀眾永久缺 65 → 770
- [x] 黑洞期間 server-1 不送 presence、也沒有 log（✅ 2026-11-20，Q535 A，ADR 0020）：presence worker 用 `context.Background()`、呼叫沒期限，第一個呼叫卡約 55 秒擋住後面全部 → 每次呼叫 1 s。重跑：2.6 秒內記錯誤、每 5 秒一次；沒 Redis 算不出跨 server 人數，畫面仍停在最後的值（維持現狀）
- [x] 延後補發 resync（✅ 2026-11-23，ADR 0020 Fix 2）：server-2 觀眾永久缺 770 → 530、每人補回 46，5 人都收到 resync
- [ ] `user_hidden` 漏送時，已顯示的彈幕不會被移除（Android 已修 2026-12-10，[0032](docs/design/0032-android-room-message-catch-up.md) amendment；**web 還沒**：`client/src/realtime/messages.ts` 的 `merge` 只加不刪，照 Android 的規則改成「重抓在 id 範圍內為準、自己的保留」，web 沒有 reducer 測試架構要先補）（2026-11-23，Q552 A，延後補發 resync 的 Judge 觀察）：`user_hidden` publish 失敗時，延後補發的 resync 會讓 client 重撈歷史，但 client 合併歷史只加不刪 → 被 ban 者已經在畫面上的彈幕留著。既有 resync 語意本來就這樣、不是退步；ban 很少、又要剛好碰上 Redis 失敗。要修的話：client 重撈後以歷史為準取代（不是合併），或 resync 時另外帶被隱藏的 user
- [x] 被 shadow ban 的人重新進房（或第一次載入）時看不到自己以前的訊息（✅ 2026-12-18，[ADR 0039](docs/design/0039-history-get-optional-auth.md)：`GET` 可選帶 token、本人的訊息不濾、帶 token 的回應 `private, no-store`；web 在 `auth_ok` 身分變了時重撈。剩下：web 登出或同分頁換帳號後，被 ban 者自己的訊息留在列表到重新整理為止，和上一項同一個 `merge` 只加不刪的根因）（2026-12-10，#6b 發現）：歷史 `GET`（`pgstore/message.go` `QueryMessage`）濾掉被 ban 作者時沒有「看的人是本人」的例外，而這支 API 是公開的、不知道誰在看 → 本人一進房就發現自己的彈幕全不見。web 與 Android 都一樣；client 端只能在已顯示的 list 上保留（Android 重抓時已保留自己的），無法補回。修法在 server：`GET` 可選帶 token 認出看的人，查詢時本人的訊息不濾；注意快取與公開性
- [x] 其他沒設期限的 Redis 呼叫（✅ 2026-11-24，Q630–Q645，[ADR 0020](docs/design/0020-redis-blackhole-gray-failure.md) Fix 4；2026-11-20，Q536 A）：`TopRooms`、login 的 `Refund` / `Reset` 用 request ctx，黑洞時會卡約 55 秒。55 秒的來源：go-redis 預設每次撥號內建重撥 5 次（`DialerRetries`），一次撥號就 25 秒；沒期限的呼叫卡多久看連線池狀態，探針實測 20 / 56 / 81 / 100+ 秒。修法：(1) 改 client 預設（URL 沒指定時 `ReadTimeout` 1 s、`DialTimeout` 1 s、`DialerRetries` 1）→ 沒期限的呼叫最壞約 4 秒，探針實測 3.1～4.1 秒；(2) `TopRooms` 500 ms、`ratelimit.Reset` / `Refund` 200 ms + `WithoutCancel`。end-to-end：黑洞時 `GET /rooms?sort=viewers` 81 秒 / 超過 100 秒 → 0.51 秒 503。副作用：`PoolTimeout` 6 → 2 秒；啟動時等 Redis 的緩衝變短（見下一項）

- [x] `resync` 的 GET 尖峰（✅ 2026-11-24，[ADR 0021](docs/design/0021-resync-get-spike-and-pool-size.md)：不加快取 / singleflight，改成合併 resync；2026-11-17，Q501 A）：Redis 回來後，所有房間的所有 viewer 在 2 秒內各打一次 GET（client 有 0～2 秒 jitter）。目前 server 內沒有 singleflight / 快取，前面也沒有 CDN / nginx（`s-maxage=1` 沒作用）。M10d 用 1,000 viewer 量：沒有快取 / nginx 快取（`proxy_cache_lock` + `proxy_cache_use_stale updating`）/ server 內 singleflight（`golang.org/x/sync` 已是間接依賴，改直接依賴要先問）。注意 micro-cache 會給舊最多 1 秒的快照，跟 resync 要最新的衝突

- [ ] 熱門排行分頁（2026-11-16，M8 只做前 N 名）：每分鐘一份排行快照，cursor = 快照版本 + 名次。要處理：快照放 Redis 讓所有 server 看得到（翻頁可能換台）；翻到一半快照換新（舊快照多留一陣子，或回錯誤從頭翻）；誰產生快照（`SET NX` 搶，或結果跟誰做無關）；0 人的房間接在後面照建立時間排，cursor 要分兩段；列表人數最舊 1 分鐘、房內 5 秒，會對不上。等第 50 名之後真的有人在翻再做

- [ ] prod 主機上重跑 `resync-spike`，決定 `pool_max_conns`（2026-11-24，Q584 A，ADR 0021）：這次的數字來自 MacBook Air M1（4 顆效能核心、loadtest 和 server 同一台），只能比較前後；上線檢查清單：`DATABASE_URL` 加 `pool_max_conns`，從 CPU 數 × 2 開始實測
- [x] 限流在 server 過載時 fail open（✅ 2026-11-24，Q618–Q628，[ADR 0022](docs/design/0022-auth-limiter-fails-closed.md)：login / register 的規則 fail closed、回 503 `auth_unavailable` 不送 Retry-After；refresh、發彈幕維持 fail open（發彈幕過載時仍會放行，Q624 接受：後果是洗版、不跑 bcrypt）；新 metric `rate_limiter_errors_total{rule}`；只跑單元測試）。原本記的：Redis 沒壞、只是 server 太忙時，限流呼叫超過 200 ms 也會放行，等於最需要限流的時候限流自動關掉。方向：分辨「Redis 連不到」和「server 太忙」、過載時 fail closed，或加 server 本機的限流
- [ ] 流量突然拉高當觸發點（2026-11-24，ADR 0021）：壓測工具的發文速率從 0 直接跳到全速，還沒測過慢慢爬升會不會讓故障前的偶發過載消失
- [x] 測試用的 env 改放 repo 內、被 gitignore 的 `server/.env.test`，加一個自動載入它的測試指令（2026-11-24，Q582 A）：現在放在 session 的暫存目錄（`/private/tmp` 底下），會被系統清掉，每次要重建；內容只有本機 compose 的帳密和 `danmaku_test` / Redis db 15。不選測試程式碼內建預設值：帳密會寫死進公開的程式碼，而且沒設 env 就 skip 的保護機制會消失。✅ 2026-11-24：`server/.env.test.example`（commit）→ 本機 `cp` 成 `.env.test`；`server/test.sh` 載入後跑 `go test -race -p 1`（參數原樣傳下去），找不到 `.env.test` 直接報錯不 fallback；pre-push 改呼叫 `test.sh`，原本寫死在 hook 的兩行刪掉，設定只剩一個來源（Q594–Q596 A）。補充：本機帳密早就在 `docker-compose.yml` 和 pre-push 裡，所以這項真正解決的是「單一來源」和「手動跑不會靜默 skip」
- [x] 背景 goroutine 沒有 recover（✅ 2026-11-25，三層都處理完；W4-1 時記的 known issue，2026-11-25 從舊 memory 搬過來）：`recover()` 只在 HTTP 的 `RecoverPanic` middleware 裡；server 自己開的 goroutine（`StartBroadcast`、`StartPresence`、Redis 訂閱的 `rooms.run`、health check、每條 WS 連線的 `WriteLoop` / `PingLoop`）panic 時整個 process 會掛掉，所有連線一起斷。要修的話：長駐的 worker 包一層 recover + log + metric，再決定是重啟那個 goroutine 還是讓 process 退出交給平台重啟（只 recover 不處理可能留下壞掉的狀態）
  - [x] 每條連線 / 每個 request 的部分（2026-11-25，Q677–Q688）：`WriteLoop` / `PingLoop` 改成 `HandleWriteLoop` / `HandlePingLoop`，panic 時記 log + Close（跟寫入失敗同一條路，清理 owner 仍是讀取迴圈）；讀取迴圈 panic 時清理改用 defer（原本 `Unregister` / `LeaveRoom` 會被跳過，連線變成 Hub 裡的幽靈）；`RecoverPanic` 在 response 已送出（含 WS Hijack）時只記 log、不再寫 500
  - [x] 全站共用的 worker（2026-11-25，Q689–Q704，[ADR 0023](docs/design/0023-goroutine-panic-policy.md)）：可以安全重啟的（`StartPresence`、watchdog、`loadtiming`）用 `supervise.Restart`：panic 時記 log + metric `worker_panics_total{worker}`、原地重啟，時間窗從第一次 panic 算，1 分鐘內第 3 次就重新 panic 讓 process 掛掉；有狀態存在 goroutine 裡的（`StartBroadcast`、`rooms.run`）用 `supervise.Escalate`：第一次 panic 就記 log + metric 後讓 process 掛掉（只接住會變成「活著但不轉發」，`/health` 還是 200）。原本 5 個都原地重啟，Judge 抓到 `rooms.run`（dirty 取到區域變數）和 consumer（重建 PubSub 時重啟會跳過 `resetAfterRebuild`）不能重啟。alert 規則等部署平台（Q612）
  - [x] health check 每個 request 開的兩個 goroutine（2026-11-25，Q693 A）：`checkSafely` 把 panic 轉成 error（具名回傳值 + defer），`/health` 回 500 標出哪一邊壞；同步函式，`go` / `wg.Done()` 留在呼叫端
- [x] 啟動時沒有 Ping Postgres（W4-2 時記的 known issue，2026-11-25 從舊 memory 搬過來）：`pgxpool` 建立時不連線，DB 連不到要等第一個 query 才知道；現在靠 `RunMigration` 在前面先跑擋住。哪天 migration 改成獨立步驟（例如部署平台的 release command）就會漏掉，到時在建立連線池後加一次 `Ping`（Redis 已經有）（2026-11-25 完成：`NewDBStore` 建好連線池後 Ping，5 秒 timeout）
- [ ] ~~Render 部署收尾~~（2026-12-11 剩下的部分併進 Android D2；Live demo、進度已在 2026-12-11 更新）（2026-12-01，使用者決定先放 backlog）：確認 GitHub Secrets 的 `VITE_API_URL` / `VITE_WS_URL` 已改成 Render，重跑 Deploy Frontend；在 GitHub Pages 跑驗證（閒置 15 分鐘後的喚醒畫面、註冊 / 登入 / 進房 / 送彈幕、兩個分頁的人數、F5 後仍登入）；過了再更新兩份 README（Live demo、進度、部署表）、zh-TW 遷移清單（Render 用 `True-Client-IP`）、`config/nginx.conf:57` 過時的 Railway 註解，關掉 Q614
- [ ] Android 錯誤回報服務（2026-12-01，Q772 B）：`AuthRepositoryImpl.login` 的保底 `catch (Exception)` 只寫 `Log.e`，只存在使用者手機的 logcat，開發者看不到；要真的發現 bug，需要 Crashlytics / Sentry 之類把 non-fatal 送上去（新套件，app 能跑之後再決定）
- [x] `time.AfterFunc` 的 callback 沒有 panic 保護（2026-11-25，ADR 0023 Judge 觀察）：token 到期 timer（`ws/hub.go`）、`room_subscriptions` 的 debounce / 重試 / 確認 timer 都跑在 runtime 開的 goroutine 上，panic 會讓 process 掛掉。callback 都很短（拿鎖、標 dirty、改狀態），風險低；要修就比照 [ADR 0023](docs/design/0023-goroutine-panic-policy.md) 選一種策略（2026-11-25 完成：包 `supervise.Escalate`，ADR 0023 表格補一列）
- [x] 公開 repo 的 code 註解引用 gitignored 的 go-notes 段落編號（2026-11-25，ADR 0023 Judge 觀察）：例如 `room_subscriptions.go` 的「go-notes 3.29」，外人看不到。既有慣例，要統一就改成直接寫理由或指向 ADR（2026-11-25 完成：3 處改成直接寫理由）
- [ ] 用 k6 寫壓測情境（2026-11-06，M6 決定先用 Go 自己寫）：業界常見，之後想學工具或壓 HTTP API 時再試

- [ ] 房主 / 房管透過 WS 直送彈幕（2026-11-06 從 RBAC 移出，不一定會做）：好處只有少一次 HTTP，要多一條寫入路徑、自己做 ack 和去重、降級時處理已連上的連線。等 M6 顯示 `POST` 真的太慢再談

- [ ] CORS origin canonical 檢查的剩餘缺口（低優先）：port 前導 0（`:08443`）、非 ASCII 的 IDN host（應寫 punycode）目前仍會通過
- [x] 小修（2026-10-30 Judge，低優先）：`dummyHash` 產生失敗的 error 被吞掉（應 fail fast，否則 timing 防護無聲失效）；`ContextHandler.WithGroup` 之後 `request_id` 會被放進 group 裡（目前沒人呼叫）；`UserIDFromContext` 多餘的 `if !ok`；receiver 命名 `this` 不符 Go 慣例（staticcheck ST1006，要改就一次機械性 rename）
  - 2026-11-25：`dummyHash` 改成 init 時 panic、`WithGroup` 照 slog handler 指南重寫（`request_id` 留在最上層）、`UserIDFromContext` 簡化，都已完成；`this` receiver 改成短名稱（每個型別一個，AST 檢查沒有遮蔽）也完成；`ContextHandler` 沒開 group 時不重建 record
  - `ContextHandler` 已知限制（Judge 觀察，low）：group 裡只有 key 為空字串的 attr 時，stdlib JSONHandler 會輸出少逗號的 JSON（stdlib 本身的 bug，原本轉給 inner 的路徑不會觸發）；repo 目前沒用 group，要修就在包 group 前濾掉空 key 的 attr
- [ ] API versioning
- [ ] 評估引入 OpenTelemetry（W4 結束後決定）：接入時確認 bridge 有沒有呼叫 `WithGroup`，對照 `ContextHandler` 的已知限制
  - metrics 改走 vendor-neutral API，backend 可替換
  - 評估 tracing 的 trace ID 是否取代 W4a 的 request ID
