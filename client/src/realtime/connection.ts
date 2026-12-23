// WS 連線管理（純 TS）。level-triggered：只要 WS 連著，它的身分就要和 session 目前狀態一致。
import { WS_URL, ROOM_MESSAGES_PATH, ROOM_PUBLIC_ID } from "../config";
import { apiFetch, ApiError, retryWait } from "../api/client";
import * as session from "../auth/session";
import { equalJitter } from "../lib/backoff";
import * as danmaku from "./danmaku";
import * as messages from "./messages";
import * as room from "./room";

const RECONNECT_BASE_MS = 1000;
const RECONNECT_CAP_MS = 32_000;
const AUTH_RETRY_BASE_MS = 1000;
const AUTH_RETRY_CAP_MS = 60_000;
const JOIN_RETRY_BASE_MS = 1000;
const JOIN_RETRY_CAP_MS = 30_000;
// 送出 join 後等回應的上限：server 限流會把超量的 frame 靜默丟掉（不回應），逾時就當作丟了、走 join 重試。server 最慢約 400ms（DB + Redis 各 200ms），5 秒不會誤判
const JOIN_TIMEOUT_MS = 5_000;
// 要跟 server wsPingPeriod（server/internal/handler/ws.go）一致，範圍檢查在 server/internal/handler/ws_test.go
const HEARTBEAT_INTERVAL_MS = 25_000;
const PONG_TIMEOUT_MS = 20_000;
// resync 後撈歷史前的等待時間 = RESYNC_FETCH_DELAY_MIN_MS + random[0, RESYNC_FETCH_DELAY_MAX_MS)（2.5 ~ 4.5 秒）。
// 固定的 MIN 是為了合併：Redis 恢復後，每個觀眾約在 2.5 秒內會收到 3 個左右的 resync
// （自己那台 server 重連的 resync，加上每台 server 在該房間第一次發布成功時補發的 deferred resync）。
// 等滿 MIN 再撈，這些 resync 就會合併成一次撈取（M10d resync-spike 實測：同一觀眾第一個到最後一個 resync 的間隔 p95 約 2.3 秒、最大約 2.5 秒，
// 條件是每房 1 msg/s；更安靜的房間仍可能撈兩次，可接受）。
// 隨機的 MAX 才負責把各觀眾的 GET 攤開：大家差不多同時收到第一個 resync，固定的 MIN 攤不開。
// loadtest 的 -redis-resync-delay-min / -redis-resync-delay-max（server/cmd/loadtest/main.go）分別對應這兩個值，要一起改
const RESYNC_FETCH_DELAY_MIN_MS = 2500;
const RESYNC_FETCH_DELAY_MAX_MS = 2000;
// 撈歷史失敗時的重試：最多 3 次（含第一次），退避沿用重連的參數。
// loadtest 的 kill 情境（server/cmd/loadtest/kill.go）對應 killHistoryMaxAttempts / killHistoryRetryBase，兩邊要一起改
const HISTORY_MAX_ATTEMPTS = 3;
const HISTORY_RETRY_BASE_MS = RECONNECT_BASE_MS;
const HISTORY_RETRY_CAP_MS = RECONNECT_CAP_MS;

let started = false;
let ws: WebSocket | null = null;
let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
let reconnectAttempt = 0;
// 這條 socket 上最後送出的 auth token；null 代表這條連線還是訪客
let sentToken: string | null = null;
let authRetryTimer: ReturnType<typeof setTimeout> | null = null;
let authRetryAttempt = 0;
let joinRetryTimer: ReturnType<typeof setTimeout> | null = null;
let joinRetryAttempt = 0;
let joinTimeoutTimer: ReturnType<typeof setTimeout> | null = null;
// 這條 socket 的 join 是否逾時過；是的話晚到的 ws_already_in_room 是預期中的，不是 client bug
let joinTimedOut = false;
let unsubscribeSession: (() => void) | null = null;
let heartbeatTimer: ReturnType<typeof setInterval> | null = null;
let pongTimer: ReturnType<typeof setTimeout> | null = null;
// resync 後延遲撈歷史的計時器；非 null 代表已有一次排定、還沒開始的補撈
let resyncTimer: ReturnType<typeof setTimeout> | null = null;
// 撈歷史失敗後等重試的計時器；非 null 代表有一次重試排定、還沒開始
let historyRetryTimer: ReturnType<typeof setTimeout> | null = null;
// 每次「新的」撈取（非重試）加一；重試只在自己這一輪沒被取代時才排，所以較新的撈取會取代等待中的重試，不會平行跑兩條
let historyFetchGen = 0;
// 最近一次新的撈歷史是以哪個身分發出的：user id；null = 以訪客身分撈（沒登入、或 reload 後還沒有 user / token）
let historyViewerId: number | null = null;

// 目前的 viewer：session 有 user 就是他（refreshing 期間 user 和有效 token 都還在，請求照樣以他發出）
function currentViewerId(): number | null {
  return session.getSnapshot().user?.id ?? null;
}

function stopHeartbeat() {
  if (heartbeatTimer !== null) {
    clearInterval(heartbeatTimer);
    heartbeatTimer = null;
  }
  if (pongTimer !== null) {
    clearTimeout(pongTimer);
    pongTimer = null;
  }
}

// 每 25 秒送 ping 並等 pong；逾時視為連線掉了（不是自己關的），走原本的退避重連
function startHeartbeat(sock: WebSocket) {
  stopHeartbeat();
  heartbeatTimer = setInterval(() => {
    if (sock !== ws || sock.readyState !== WebSocket.OPEN) return;
    sock.send(JSON.stringify({ type: "ping" }));
    if (pongTimer !== null) return; // 上一個 ping 還在等
    pongTimer = setTimeout(() => {
      pongTimer = null;
      if (sock !== ws) return;
      console.warn("ws: pong timeout, reconnecting");
      // 先把 ws 設 null，舊 socket 的 onclose 才不會重複排重連；重連由這裡直接排
      ws = null;
      room.setPresence(null);
      stopHeartbeat();
      clearAuthRetry();
      clearJoinRetry();
      sock.close();
      scheduleReconnect();
    }, PONG_TIMEOUT_MS);
  }, HEARTBEAT_INTERVAL_MS);
}

function clearAuthRetry() {
  if (authRetryTimer !== null) {
    clearTimeout(authRetryTimer);
    authRetryTimer = null;
  }
}

// join 的兩個 timer（等回應的 timeout、等重送的 retry）一起清
function clearJoinRetry() {
  if (joinRetryTimer !== null) {
    clearTimeout(joinRetryTimer);
    joinRetryTimer = null;
  }
  if (joinTimeoutTimer !== null) {
    clearTimeout(joinTimeoutTimer);
    joinTimeoutTimer = null;
  }
}

// server 要求先 join 才會收到房間廣播；每條 socket（含重連、recycle）都在 onopen 送一次。
// 送出後同時啟動回應逾時計時器（逾時走 scheduleJoinRetry）
function sendJoin(sock: WebSocket) {
  sock.send(JSON.stringify({ type: "join", payload: { room: ROOM_PUBLIC_ID } }));
  if (joinTimeoutTimer !== null) clearTimeout(joinTimeoutTimer);
  joinTimeoutTimer = setTimeout(() => {
    joinTimeoutTimer = null;
    if (sock !== ws) return;
    joinTimedOut = true;
    console.warn("ws: join timeout, retrying");
    scheduleJoinRetry(sock);
  }, JOIN_TIMEOUT_MS);
}

// server 暫時無法 join（ws_join_unavailable）或 join 逾時 → 退避重送，直到 join_ok 或連線換掉
function scheduleJoinRetry(sock: WebSocket) {
  clearJoinRetry();
  const wait = equalJitter(joinRetryAttempt++, JOIN_RETRY_BASE_MS, JOIN_RETRY_CAP_MS);
  joinRetryTimer = setTimeout(() => {
    joinRetryTimer = null;
    if (sock === ws && sock.readyState === WebSocket.OPEN) sendJoin(sock);
  }, wait);
}

function sendAuth(sock: WebSocket, token: string) {
  sock.send(JSON.stringify({ type: "auth", payload: { token } }));
  sentToken = token;
}

// 讓 WS 身分追上 session：已登入且 token 跟上次送的不同才送
function syncAuth() {
  if (!ws || ws.readyState !== WebSocket.OPEN) return; // 還沒 OPEN 的由 onopen 讀最新狀態
  if (session.getSnapshot().status !== "authenticated") return;
  const token = session.getAccessToken();
  if (token && token !== sentToken) sendAuth(ws, token);
}

function clearHistoryRetry() {
  if (historyRetryTimer !== null) {
    clearTimeout(historyRetryTimer);
    historyRetryTimer = null;
  }
}

// 只重試網路錯誤 / timeout / 5xx / 429；其他 4xx（client 端的問題，重送一樣會失敗）和回應解析失敗不重試
function isRetryableFetchError(e: unknown): boolean {
  if (e instanceof ApiError) return e.status >= 500 || e.status === 429;
  return !(e instanceof SyntaxError);
}

// 撈最新歷史並 merge。失敗時等一段時間重試，最多 HISTORY_MAX_ATTEMPTS 次（含第一次）。
// attempt 只給重試自己用；從外面呼叫（attempt = 0）代表一次新的撈取，會取消等待中的重試並讓進行中那次失敗後不再重試
async function fetchMessages(attempt = 0) {
  if (attempt === 0) {
    historyFetchGen++;
    clearHistoryRetry();
    historyViewerId = currentViewerId();
  }
  const gen = historyFetchGen;
  try {
    // 有登入就帶 token：被 shadow ban 的人重新載入後要看得到自己的訊息；沒登入照樣能讀
    const res = await apiFetch(ROOM_MESSAGES_PATH, {}, { auth: "optional" });
    const data: unknown = await res.json();
    if (Array.isArray(data)) messages.merge(data.filter(messages.isMessage));
  } catch (e) {
    console.warn(`fetch ${ROOM_MESSAGES_PATH} failed (attempt ${attempt + 1}/${HISTORY_MAX_ATTEMPTS})`, e);
    if (!started || gen !== historyFetchGen) return;
    if (!isRetryableFetchError(e) || attempt + 1 >= HISTORY_MAX_ATTEMPTS) return;
    const wait = retryWait(e, attempt, HISTORY_RETRY_BASE_MS, HISTORY_RETRY_CAP_MS);
    historyRetryTimer = setTimeout(() => {
      historyRetryTimer = null;
      void fetchMessages(attempt + 1);
    }, wait);
  }
}

// 自己關掉並換一條新的（登出時：server 沒有 logout frame，降回訪客只能斷線重連）。
// 舊 socket 的 handler 靠 `sock !== ws` 判斷成「自己關的」，不會觸發退避重連。
function recycle() {
  const old = ws;
  ws = null;
  room.setPresence(null);
  stopHeartbeat();
  old?.close();
  reconnectAttempt = 0;
  connect();
}

function scheduleReconnect() {
  if (!started || reconnectTimer !== null) return;
  const wait = equalJitter(reconnectAttempt++, RECONNECT_BASE_MS, RECONNECT_CAP_MS);
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    connect();
  }, wait);
}

async function onAuthRejected(sock: WebSocket, rejected: string) {
  await session.reportRejected(rejected);
  if (sock !== ws) return;
  if (session.getSnapshot().status !== "authenticated") return; // anonymous 由 subscription 處理
  const current = session.getAccessToken();
  if (current !== rejected) {
    syncAuth(); // token 換了；通常 subscription 已送，這裡只是保險（已送過不會重複）
    return;
  }
  // 規則 3：新 token 仍被拒（例如 server DB 慢）→ 同一個 token 退避重送，直到 auth_ok 或狀態改變
  clearAuthRetry();
  const wait = equalJitter(authRetryAttempt++, AUTH_RETRY_BASE_MS, AUTH_RETRY_CAP_MS);
  authRetryTimer = setTimeout(() => {
    authRetryTimer = null;
    if (
      sock === ws &&
      sock.readyState === WebSocket.OPEN &&
      session.getSnapshot().status === "authenticated" &&
      session.getAccessToken() === rejected
    ) {
      sendAuth(sock, rejected);
    }
  }, wait);
}

function handleFrame(sock: WebSocket, raw: unknown) {
  let frame: { type?: unknown; payload?: unknown };
  try {
    frame = JSON.parse(String(raw));
  } catch {
    console.warn("ws: invalid JSON frame ignored");
    return;
  }
  const payload = frame.payload as Record<string, unknown> | undefined;
  switch (frame.type) {
    case "message":
      if (messages.isMessage(frame.payload)) {
        messages.merge([frame.payload]);
        danmaku.launch(frame.payload);
      }
      break;
    case "user_hidden":
      // 該使用者在本房被 ban：只在本地移除他的彈幕，不 refetch（GET 本來就會過濾）
      // 自己的 id 一律忽略：server 只在 Hub 認得出本人時才不發給他；連線還是匿名（token 過期等）時
      // 他會收到，若照做，他自己的彈幕會消失而看出被 ban
      if (typeof payload?.user_id === "number" && payload.user_id !== session.getSnapshot().user?.id) {
        messages.removeByUser(payload.user_id);
        danmaku.removeByUser(payload.user_id);
      }
      break;
    case "presence":
      // 只收目前房間的；count 不合法就忽略（保留上一個數字）
      if (payload?.room === ROOM_PUBLIC_ID && room.isPresenceCount(payload.count)) {
        room.setPresence(payload.count);
      }
      break;
    case "resync":
      // resync 發生在 server 重建 PubSub 或 go-redis 重連之後，空窗期間的訊息不會補推：重新撈歷史補洞（和已有的由 merge 去重）。
      // 先固定等 2.5 秒（合併恢復後陸續到的 resync），再加隨機 0 ~ 2 秒（把同房觀眾的請求攤開），也讓恢復後才發布失敗的訊息落進撈到的範圍。
      // 已有排定中的補撈就不再排（它會在這次 resync 之後才觸發，已涵蓋）；撈取已經開始的不算，仍要另排一次
      if (payload?.room === ROOM_PUBLIC_ID && resyncTimer === null) {
        resyncTimer = setTimeout(() => {
          resyncTimer = null;
          void fetchMessages();
        }, RESYNC_FETCH_DELAY_MIN_MS + Math.random() * RESYNC_FETCH_DELAY_MAX_MS);
      }
      break;
    case "pong":
      // 收到就代表連線還活著；不用渲染
      if (pongTimer !== null) {
        clearTimeout(pongTimer);
        pongTimer = null;
      }
      break;
    case "auth_ok":
      if (sentToken) session.reportAccepted(sentToken);
      authRetryAttempt = 0;
      clearAuthRetry();
      {
        // 第一次撈歷史可能在 /refresh 回來前就發出（訪客視角），在房間內才登入也不會重撈；
        // 身分和上次撈的不同就再撈一次，被 shadow ban 的人才看得到自己的訊息（server 依 viewer 過濾）。
        // 同一個人的 token 更新不會重撈
        const viewerId = currentViewerId();
        if (viewerId !== historyViewerId) void fetchMessages();
      }
      break;
    case "join_ok":
      room.set("joined");
      // 真的被 server 收進房間才算連線成功，退避才歸零（理由見 onopen）
      reconnectAttempt = 0;
      joinRetryAttempt = 0;
      clearJoinRetry();
      // WS open ≠ 已經在收廣播：open 到 join_ok（server SUBSCRIBE 完成）之間的訊息可能漏掉，
      // 所以 join_ok 後再 fetch 一次補洞；和 onopen 那次重疊的部分由 messages.merge 去重
      void fetchMessages();
      break;
    case "error": {
      const code = payload?.code;
      if (code === "ws_auth_failed" || code === "ws_auth_expired") {
        if (sentToken) void onAuthRejected(sock, sentToken);
      } else if (code === "ws_join_unavailable") {
        scheduleJoinRetry(sock);
      } else if (code === "ws_room_not_found") {
        clearJoinRetry();
        room.set("not_found");
        console.warn("ws: room not found, not retrying");
      } else if (code === "ws_already_in_room") {
        clearJoinRetry();
        // 逾時重送過 join 的話，這是第一個 join 晚到的結果（其實已經在房間裡），無害；沒重送過才是 client bug
        if (!joinTimedOut) console.warn("ws: join state mismatch (client bug)", code);
      } else if (code === "ws_not_in_room") {
        console.warn("ws: join state mismatch (client bug)", code);
      } else if (code === "ws_write_forbidden") {
        // 舊版 backend 不認得 join frame 時會回這個，無害
        console.warn("ws: write forbidden");
      } else {
        console.warn("ws: server error", code);
      }
      break;
    }
  }
}

function connect() {
  if (!started || ws) return;
  const sock = new WebSocket(WS_URL);
  ws = sock;
  sentToken = null;
  authRetryAttempt = 0;
  clearAuthRetry();
  joinRetryAttempt = 0;
  joinTimedOut = false;
  clearJoinRetry();
  stopHeartbeat();
  // room 狀態刻意不重設回 pending，否則「房間不存在」每次重連都會閃一下（房間不存在的話這條 socket 還是會收到 not_found）

  sock.onopen = () => {
    if (sock !== ws) return;
    // 不在這裡把 reconnectAttempt 歸零：server 先 upgrade 才檢查 maxClients，滿了的連線也會觸發 onopen，
    // 在這裡歸零會讓退避永遠不增加（實測 900 個被拒 client 約 1200 次/秒）。改在 join_ok 歸零
    startHeartbeat(sock);
    // 先 auth 再 join：server 依序處理 frame，這樣 join 完成、開始收廣播時連線已經有身分（user_hidden 才不會發給本人）
    // auth 失敗只降回訪客、不斷線，join 照常；auth 要查 DB，join_ok 最多晚約 3 秒（wsAuthDBTimeout），仍小於 JOIN_TIMEOUT_MS
    syncAuth();
    sendJoin(sock);
    // 先 WS 連上、再 GET：寧可重疊（merge 去重）也不要留空隙漏訊息。
    // 這次仍然需要：部署時前端先上線，舊 backend 永遠不會送 join_ok；
    // join_ok 後的第二次 fetch 負責補 open→subscribe 的空隙，重疊由 merge 去重
    void fetchMessages();
  };
  sock.onmessage = (e) => {
    if (sock === ws) handleFrame(sock, e.data);
  };
  sock.onerror = () => {
    /* 之後一定會有 onclose，在那邊處理 */
  };
  sock.onclose = (e) => {
    // code / wasClean 只拿來記 log，不用來判斷是不是自己關的
    console.info("ws closed", e.code, e.wasClean);
    if (sock !== ws) return; // 自己關的（stop / 登出 recycle）
    ws = null;
    room.setPresence(null);
    clearAuthRetry();
    clearJoinRetry();
    stopHeartbeat();
    scheduleReconnect();
  };
}

function onSessionChange() {
  clearAuthRetry();
  const snap = session.getSnapshot();
  if (snap.status === "anonymous") {
    // 這條連線若曾以會員身分認證過，必須斷線重連才能降回訪客
    if (ws && sentToken !== null) recycle();
  } else if (snap.status === "authenticated") {
    syncAuth();
  }
}

export function start() {
  if (started) return;
  started = true;
  reconnectAttempt = 0;
  unsubscribeSession = session.subscribe(onSessionChange);
  connect();
}

export function stop() {
  started = false;
  unsubscribeSession?.();
  unsubscribeSession = null;
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  if (resyncTimer !== null) {
    clearTimeout(resyncTimer);
    resyncTimer = null;
  }
  clearHistoryRetry();
  historyViewerId = null;
  historyFetchGen++; // 進行中的撈取之後失敗也不要再排重試
  clearAuthRetry();
  clearJoinRetry();
  stopHeartbeat();
  room.setPresence(null);
  const old = ws;
  ws = null; // 先設 null，onclose 才會認得是自己關的
  old?.close();
}
