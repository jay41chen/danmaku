// Session state machine：純 TS，不依賴 React。
// 外部只送事件（bootstrap / login / logout / reportRejected ...），狀態由這裡自己決定。
// 注意：這裡所有 log / error 都不可以帶 access token / refresh token。
import { API_URL } from "../config";
import { readError } from "../api/errors";
import { retryAfterWait } from "../lib/backoff";

export type SessionStatus = "anonymous" | "authenticated" | "refreshing";
export interface User {
  id: number;
  username: string;
}
export interface SessionSnapshot {
  status: SessionStatus;
  user: User | null;
}

const REFRESH_KEY = "danmaku.refreshToken";
// 不是憑證，只用來通知其他分頁「最後登入的是誰」；只有 logout() 會刪，殘留值下次登入覆蓋
const USER_ID_KEY = "danmaku.userId";
const REFRESH_LEEWAY_SEC = 300; // 到期前 5 分鐘主動 refresh
const REFRESH_DEADLINE_MS = 10_000; // 總重試期限，見 withDeadline
// 429 後剩餘期限不到這麼久就不再送：被自己的期限 abort 會當成非 429 失敗而登出，server 也可能已 rotate
const MIN_ATTEMPT_MS = 3000;
// refresh 整輪都被 429 擋掉（token 沒用到、保留著）後，隔多久再試一輪：太短只會繼續撞限流
const REFRESH_RATE_LIMITED_RETRY_MS = 30_000;

// ---- localStorage（隱私模式可能 throw，失敗一律當作沒有）----
function readRefreshToken(): string | null {
  try {
    return localStorage.getItem(REFRESH_KEY);
  } catch {
    return null;
  }
}
function writeRefreshToken(token: string) {
  try {
    localStorage.setItem(REFRESH_KEY, token);
  } catch {
    /* 寫不進去就沒有 refresh token：access token 過期後會被登出（App 會提示使用者） */
  }
}
// 偵測 localStorage 是否可寫（被封鎖時 throw）；模組載入時算一次，App 用來提示使用者
function detectStorage(): boolean {
  try {
    const k = "danmaku.storageTest";
    localStorage.setItem(k, "1");
    localStorage.removeItem(k);
    return true;
  } catch {
    return false;
  }
}
export const isStorageAvailable: boolean = detectStorage();

function removeRefreshToken() {
  try {
    localStorage.removeItem(REFRESH_KEY);
  } catch {
    /* ignore */
  }
}
function readUserId(): string | null {
  try {
    return localStorage.getItem(USER_ID_KEY);
  } catch {
    return null;
  }
}
function writeUserId(id: number) {
  try {
    localStorage.setItem(USER_ID_KEY, String(id));
  } catch {
    /* 寫不進去：其他分頁收不到通知 */
  }
}
function removeUserId() {
  try {
    localStorage.removeItem(USER_ID_KEY);
  } catch {
    /* ignore */
  }
}
// 連讀 window.localStorage 都可能 throw（網站資料被封鎖）
function isLocalStorage(area: Storage | null): boolean {
  try {
    return area === localStorage;
  } catch {
    return false;
  }
}

// ---- state ----
let accessToken: string | null = null;
// 已被 REST 2xx / WS auth_ok 確認可用過的 token；不等於 accessToken 代表「剛拿到、未確認」
let acceptedToken: string | null = null;
let snapshot: SessionSnapshot = {
  // 有 refresh token 就從 refreshing 開始，避免啟動瞬間閃一下登入表單
  status: readRefreshToken() ? "refreshing" : "anonymous",
  user: null,
};
const listeners = new Set<() => void>();
let timer: ReturnType<typeof setTimeout> | null = null;
// 因 429 而暫時換不了、只好繼續留著的 access token；它被 401 時不能登出（refresh token 還是好的）
let refreshDeferredToken: string | null = null;
// inflight 記住所屬 epoch：清除 session（epoch +1）後，舊的 inflight 不再被共用
let inflight: { epoch: number; promise: Promise<boolean> } | null = null;
let bootstrapPromise: Promise<void> | null = null;
// 每次清除 session 就 +1，讓進行中的 refresh / me 發現「期間已經登出」而丟棄結果，
// 否則它們會把剛清掉的 token 又寫回來
let epoch = 0;

export function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}
export function getSnapshot(): SessionSnapshot {
  return snapshot;
}
export function getAccessToken(): string | null {
  return accessToken;
}
export function isRefreshDeferred(token: string): boolean {
  return token === refreshDeferredToken;
}

function setSnapshot(status: SessionStatus, user: User | null) {
  if (snapshot.status === status && snapshot.user === user) return;
  snapshot = { status, user }; // immutable：每次換新物件給 useSyncExternalStore
  listeners.forEach((l) => l());
}

// 只回傳「屬於目前 epoch」的進行中 refresh
function currentInflight(): Promise<boolean> | null {
  return inflight && inflight.epoch === epoch ? inflight.promise : null;
}

function clearTimer() {
  if (timer !== null) {
    clearTimeout(timer);
    timer = null;
  }
}

// 只丟掉 memory 裡的 session、顯示未登入；localStorage 的 refresh token 留著，重新整理會再試
function dropMemorySession() {
  epoch++;
  accessToken = null;
  acceptedToken = null;
  refreshDeferredToken = null;
  clearTimer();
  setSnapshot("anonymous", null);
}

function clearAll() {
  removeRefreshToken(); // 先刪：dropMemorySession 會通知 listeners
  dropMemorySession();
}

// 共用的 session 是否已換成別的帳號：睡眠 / bfcache 醒來時，timer 可能比排隊中的 storage 事件先跑
function isSessionTakenOver(): boolean {
  const id = readUserId();
  return snapshot.user !== null && id !== null && id !== String(snapshot.user.id);
}

interface TokenPair {
  access_token: string;
  refresh_token: string;
  expires_in: number;
}

// 唯一的 timer：重設成 delayMs 後 refresh
function scheduleRefresh(delayMs: number) {
  clearTimer();
  timer = setTimeout(() => {
    timer = null;
    void refresh();
  }, delayMs);
}

// 拿到新 token：存起來並重設唯一的 timer
function applyTokens(t: TokenPair) {
  accessToken = t.access_token;
  acceptedToken = null;
  refreshDeferredToken = null;
  writeRefreshToken(t.refresh_token);
  scheduleRefresh(Math.max(0, t.expires_in - REFRESH_LEEWAY_SEC) * 1000);
}

function sleep(ms: number) {
  return new Promise<void>((r) => setTimeout(r, ms));
}

// 這次嘗試收到 429：request 在進 handler 前就被擋掉，token 一定沒被用到
class RateLimited {
  readonly retryAfterSec: number | null; // Retry-After；沒給為 null
  constructor(retryAfterSec: number | null) {
    this.retryAfterSec = retryAfterSec;
  }
}

async function toRateLimited(res: Response): Promise<RateLimited> {
  return new RateLimited((await readError(res)).retryAfter);
}

// 在總 deadline 內重試 fn。fn 回傳 undefined、RateLimited 或 throw 代表「可重試的失敗」，
// 回傳其他值代表定案。每次 fetch 的 AbortController 不會超過剩餘 deadline。
// 失敗時：每一次嘗試都是 429 才回 "rate_limited"；只要有一次不是（server 可能收到並處理了）就回 undefined。
async function withDeadline<T>(
  fn: (signal: AbortSignal) => Promise<T | RateLimited | undefined>,
): Promise<T | "rate_limited" | undefined> {
  const deadline = Date.now() + REFRESH_DEADLINE_MS;
  let onlyRateLimited = true;
  const failure = () => (onlyRateLimited ? "rate_limited" : undefined);
  for (let attempt = 0; ; attempt++) {
    const remaining = deadline - Date.now();
    if (remaining <= 0) return failure();
    const ac = new AbortController();
    const t = setTimeout(() => ac.abort(), remaining);
    let retryAfterSec: number | null = null;
    try {
      const r = await fn(ac.signal);
      if (r instanceof RateLimited) {
        retryAfterSec = r.retryAfterSec;
      } else if (r !== undefined) {
        return r;
      } else {
        onlyRateLimited = false;
      }
    } catch {
      /* 網路錯誤 / abort / JSON 壞掉：當作可重試 */
      onlyRateLimited = false;
    } finally {
      clearTimeout(t);
    }
    const left = deadline - Date.now();
    let wait: number;
    if (retryAfterSec !== null) {
      // server 說了多久後才收：期限內等不到就不要再送，送了也是被擋
      wait = retryAfterWait(retryAfterSec);
      if (wait + MIN_ATTEMPT_MS > left) return failure();
    } else {
      wait = Math.min(1000 * 2 ** attempt, left);
      if (wait <= 0) return failure();
    }
    await sleep(wait);
  }
}

async function tryRefresh(
  rt: string,
  signal: AbortSignal,
): Promise<TokenPair | "rejected" | RateLimited | undefined> {
  const res = await fetch(`${API_URL}/refresh`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ refresh_token: rt }),
    signal,
  });
  if (res.status === 401) return "rejected"; // token 無效 / 已撤銷：重試沒有意義
  if (res.status === 429) return toRateLimited(res);
  if (!res.ok) return undefined; // 5xx / 其他：重試
  return (await res.json()) as TokenPair;
}

// single-flight：同時只有一個 /refresh，其他呼叫共用同一個 Promise。
// 成功回 true。成功時若還沒有 user（bootstrap），維持 refreshing 等 /me。
// 回 false 不一定已登出：整輪都是 429 時 refresh token 會保留。
function refresh(): Promise<boolean> {
  const existing = currentInflight();
  if (existing) return existing;
  // storage 的 token 是別的帳號的：不能拿來換
  if (isSessionTakenOver()) {
    dropMemorySession();
    return Promise.resolve(false);
  }
  const rt = readRefreshToken();
  if (!rt) {
    clearAll();
    return Promise.resolve(false);
  }
  const myEpoch = epoch;
  setSnapshot("refreshing", snapshot.user); // 保留 user，畫面不閃成未登入
  const entry: { epoch: number; promise: Promise<boolean> } = {
    epoch: myEpoch,
    promise: undefined as unknown as Promise<boolean>,
  };
  entry.promise = (async () => {
    let result: TokenPair | "rejected" | "rate_limited" | undefined;
    try {
      result = await withDeadline((s) => tryRefresh(rt, s));
    } catch (e) {
      // 理論上不會發生（withDeadline 自己會吞掉錯誤）；萬一發生，當成 refresh 失敗：
      // 走下面 undefined 的失敗分支（這個分頁登出，storage 的 token 沒被換過才刪），不要讓 promise reject（呼叫端多是 void，會變 unhandled rejection、狀態卡在 refreshing）
      // 只印 name：錯誤物件的 message / stack / cause 內容不受控，可能夾帶 token
      console.error("refresh: unexpected error", e instanceof Error ? e.name : typeof e);
      result = undefined;
    } finally {
      // 放 finally：就算 withDeadline 之後改成會 reject，也不會讓 inflight 卡住
      if (inflight === entry) inflight = null; // 比對身分，避免清掉新 epoch 的 inflight
    }
    if (myEpoch !== epoch) return false; // 期間已登出
    if (result === "rate_limited") {
      // 每次都是 429 = server 沒碰過這顆 token，清掉只會白白登出
      if (accessToken && snapshot.user) {
        refreshDeferredToken = accessToken;
        scheduleRefresh(REFRESH_RATE_LIMITED_RETRY_MS);
        setSnapshot("authenticated", snapshot.user);
      } else {
        dropMemorySession(); // 頁面剛載入，手上沒有可用的 access token
      }
      return false;
    }
    if (result === undefined || result === "rejected") {
      // 超過 deadline（且不全是 429）也清掉：server 可能已 rotate 但回應掉了，
      // 拖過 server 的 grace 再拿舊 token 會被判定 duplicate use
      // 只有 storage 裡還是送出的那顆才刪：不同代表其他分頁已換掉或刪掉，那份不歸這個分頁管
      if (readRefreshToken() === rt) clearAll();
      else dropMemorySession();
      return false;
    }
    // 送出期間其他分頁換了帳號、storage 事件還沒跑到：寫下去會蓋掉那個帳號的 token
    if (isSessionTakenOver()) {
      dropMemorySession();
      return false;
    }
    applyTokens(result);
    if (snapshot.user) setSnapshot("authenticated", snapshot.user);
    return true;
  })();
  inflight = entry;
  return entry.promise;
}

async function tryMe(
  token: string,
  signal: AbortSignal,
): Promise<User | "unauthorized" | RateLimited | undefined> {
  const res = await fetch(`${API_URL}/me`, {
    headers: { Authorization: `Bearer ${token}` },
    signal,
  });
  if (res.status === 401) return "unauthorized";
  if (res.status === 429) return toRateLimited(res);
  if (!res.ok) return undefined;
  return (await res.json()) as User;
}

export function bootstrap(): Promise<void> {
  // StrictMode 會 effect 兩次；共用同一個 promise 避免打兩次 /refresh（會 rotation 兩次）
  if (bootstrapPromise) return bootstrapPromise;
  bootstrapPromise = (async () => {
    if (!readRefreshToken()) {
      clearAll();
      return;
    }
    const myEpoch = epoch;
    if (!(await refresh())) return;
    const token = accessToken;
    if (!token) return;
    const me = await withDeadline((s) => tryMe(token, s));
    if (myEpoch !== epoch) return;
    if (me === "unauthorized") {
      clearAll();
    } else if (me === undefined || me === "rate_limited") {
      // /me 一直失敗（5xx / 網路 / 429）：不清 localStorage 的 refresh token（問題不在 token），
      // 只丟掉 memory 的 access token，這次顯示未登入，之後重新整理會再試
      dropMemorySession();
    } else {
      reportAccepted(token);
      writeUserId(me.id); // 改版前就登入的 session 還沒有 id；同值重寫不會觸發 storage 事件
      setSnapshot("authenticated", me);
    }
  })();
  return bootstrapPromise;
}

// 登入額度用完，server 要求先通過人機驗證；siteKey 給呼叫端產生 token 用
export class CaptchaRequiredError extends Error {
  readonly siteKey: string;
  constructor(siteKey: string, message: string) {
    super(message);
    this.name = "CaptchaRequiredError";
    this.siteKey = siteKey;
  }
}

export async function login(
  username: string,
  password: string,
  captchaToken?: string,
): Promise<void> {
  let res: Response;
  try {
    res = await fetch(`${API_URL}/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      // captchaToken 是 undefined 時 JSON.stringify 會省略整個欄位
      body: JSON.stringify({ username, password, captcha_token: captchaToken }),
    });
  } catch {
    throw new Error("網路錯誤，請稍後再試");
  }
  if (!res.ok) {
    const e = await readError(res);
    // 舊後端的 400 是純文字（code 為 null）：部署空窗期沿用「帳號或密碼錯誤」
    if (e.status === 400 && e.code === null) throw new Error("帳號或密碼錯誤");
    // 要在一般 429 之前：這種 429 不用等，通過驗證就能重送
    if (e.status === 429 && e.code === "captcha_required" && e.captchaSiteKey) {
      throw new CaptchaRequiredError(e.captchaSiteKey, e.text);
    }
    if (e.status === 429) throw new Error("嘗試次數過多，請稍後再試");
    throw new Error(e.text);
  }
  const data = (await res.json()) as TokenPair & { user: User };
  epoch++; // 讓任何進行中的舊 refresh 結果作廢
  applyTokens(data);
  writeUserId(data.user.id);
  setSnapshot("authenticated", data.user);
}

export async function register(
  username: string,
  password: string,
): Promise<void> {
  let res: Response;
  try {
    res = await fetch(`${API_URL}/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username, password }),
    });
  } catch {
    throw new Error("網路錯誤，請稍後再試");
  }
  if (!res.ok) {
    throw new Error((await readError(res)).text);
  }
  await login(username, password); // /register 不回 token
}

export async function logout(): Promise<void> {
  const user = snapshot.user; // 要在 await 前記住：refresh 失敗會把它清掉
  // 先等進行中的 refresh 結束：否則 /refresh 與 /logout 會帶同一顆舊 token，
  // server 若先處理 /logout（撤銷原因 'logout'，不適用 rotated 的 grace），
  // 後到的 /refresh 會被判定 duplicate use，連帶登出該使用者所有裝置。
  // refresh 自帶 REFRESH_DEADLINE_MS（約 10 秒）期限，所以這裡的等待有上限。
  const pending = currentInflight();
  if (pending) {
    try {
      await pending;
    } catch {
      /* refresh 不會 reject；保險起見，無論如何都要繼續登出 */
    }
  }
  // 這個分頁已經被登出（其他分頁的通知，或上面的 refresh 失敗）：
  // storage 裡的 token 可能屬於別的帳號，繼續下去會把它刪掉並撤銷
  if (accessToken === null) {
    // 按登出時還在登入中、id 仍是自己的：照樣通知其他分頁
    // token 也要刪：同帳號的其他分頁可能已存了新的，留著的話重新整理又會登入
    if (user !== null && readUserId() === String(user.id)) {
      removeUserId();
      removeRefreshToken();
    }
    return;
  }
  // 別的帳號的 session 不歸這次登出管：只丟掉自己的 memory
  if (isSessionTakenOver()) {
    dropMemorySession();
    return;
  }
  const rt = readRefreshToken(); // refresh 成功時這已是 rotate 後的新 token
  // 整輪 429 的話 token 沒被用過、還在，照常送 /logout 沒有重複使用的問題。
  // 其他 refresh 失敗（逾時 / 被拒）時上面已經 return → 故意不送 /logout：
  // 舊 token 的 /refresh 封包可能還在路上，再送 /logout(舊 token) 會讓它被判成 duplicate use、所有裝置登出
  // 代價是舊 token 在 server 留到過期（本機已刪，外洩面不變）
  removeUserId(); // 只有 logout() 才通知其他分頁
  clearAll(); // 先清本地，不等 server
  if (!rt) return;
  try {
    await fetch(`${API_URL}/logout`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ refresh_token: rt }),
    });
  } catch {
    /* best-effort */
  }
}

// storage 事件只在「其他」分頁觸發。
// 這裡不能寫或刪 localStorage、也不打 /logout：共用的資料現在屬於那個分頁（它可能已經又登入了）
window.addEventListener("storage", (event) => {
  if (!isLocalStorage(event.storageArea)) return;
  // key 為 null 代表 localStorage.clear()
  if (event.key !== USER_ID_KEY && event.key !== null) return;
  if (snapshot.status === "anonymous") return;
  if (event.key === null || event.newValue === null) {
    dropMemorySession();
    return;
  }
  // 還沒有 user（bootstrap 中）時看舊值：一個 id 換成另一個 = 換帳號；
  // 舊值是 null 則可能只是改版前的 session 第一次補寫 id，忽略
  const switched = snapshot.user
    ? String(snapshot.user.id) !== event.newValue
    : event.oldValue !== null;
  if (switched) dropMemorySession();
});

export function reportAccepted(token: string) {
  if (token === accessToken) acceptedToken = token;
}

export async function reportRejected(token: string): Promise<void> {
  // 1. 已經有人換過 token：呼叫端改用目前的
  if (token !== accessToken) return;
  // 2. 正在 refresh：等它
  const pending = currentInflight();
  if (pending) {
    await pending;
    return;
  }
  // 因 429 暫緩中：等排定的 timer 再試，否則每個 401 都會開一輪 /refresh
  if (token === refreshDeferredToken) return;
  // 3. 剛拿到、還沒被確認過的 token 被拒：問題不在 token，再換也沒用，
  //    且會造成 retry storm，所以不 refresh
  if (acceptedToken !== token) return;
  // 4. 用過、曾經可用的 token 現在被拒：換新的
  await refresh();
}
