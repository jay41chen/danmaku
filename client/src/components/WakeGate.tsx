import { useEffect, useState, type ReactNode } from "react";
import { API_URL } from "../config";

// 首次連線狀態畫面（first-connection gate）：確認 server 連得到之後才 render App。
// 為什麼 App 要等：App 一掛載就會跑 bootstrap / 開 WS，server 沒醒時各自吃 10 秒 timeout，
//   畫面上會出現零散的錯誤；改成這裡統一顯示「一個」狀態 / 錯誤畫面。
// 這是通用的：server 真的掛了（付費主機也一樣）會顯示「伺服器沒有回應」。
// 只有下面標 [免費方案] 的部分跟免費主機冷啟動綁在一起，之後要移除就找這個標記。

const PING_INTERVAL_MS = 2_000; // 失敗後等 2 秒再試
const QUIET_MS = 1_000; // 前 1 秒不顯示任何東西，server 是醒的就不會閃一下
// [免費方案] 閒置 15 分鐘後休眠，冷啟動要 30–60 秒，所以整輪 deadline 抓 90 秒
const DEADLINE_MS = 90_000;

type Status = "checking" | "failed" | "ready";

// 等 ms 毫秒；signal abort 時立刻結束（不丟錯，由呼叫端檢查 signal.aborted）
function sleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    if (signal.aborted) return resolve();
    const onAbort = () => {
      clearTimeout(t);
      resolve();
    };
    const t = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

export default function WakeGate({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<Status>("checking");
  const [showText, setShowText] = useState(false);
  // 重試 = attempt +1，重跑 effect（新的 controller、新的 deadline）
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    // 不用 AbortSignal.timeout / any（舊 Safari 不支援，同 api/client.ts），手動 setTimeout + abort
    const deadlineTimer = setTimeout(() => controller.abort(), DEADLINE_MS);
    const quietTimer = setTimeout(() => setShowText(true), attempt === 0 ? QUIET_MS : 0);

    // 取代 effect 內同步 setState，也避免 aborted 後還寫 state
    const run = async () => {
      while (!signal.aborted) {
        try {
          const res = await fetch(`${API_URL}/ping`, { cache: "no-store", signal });
          // 用 res.ok 而不是「有回應就算」：主機的 proxy 在 instance 開機中可能回 5xx
          if (res.ok) {
            clearTimeout(deadlineTimer);
            clearTimeout(quietTimer);
            setStatus("ready");
            return;
          }
        } catch {
          // 網路錯誤（含 proxy 的 5xx 沒帶 CORS header 時 fetch 丟 TypeError）→ 當作還沒好
        }
        await sleep(PING_INTERVAL_MS, signal);
      }
      // 走到這裡是被 abort：cleanup 觸發的不能 set state；deadline 觸發的才算失敗
      if (!cleanedUp) setStatus("failed");
    };
    let cleanedUp = false;
    void run();

    return () => {
      cleanedUp = true;
      controller.abort();
      clearTimeout(deadlineTimer);
      clearTimeout(quietTimer);
    };
  }, [attempt]);

  if (status === "ready") return <>{children}</>;

  const retry = () => {
    setStatus("checking");
    setAttempt((n) => n + 1);
  };

  const box = {
    minHeight: "100vh",
    display: "flex",
    flexDirection: "column",
    alignItems: "center",
    justifyContent: "center",
    gap: 8,
    textAlign: "center",
    color: "var(--text-h)",
  } as const;

  if (status === "failed") {
    return (
      <div style={box}>
        <div style={{ fontSize: 18 }}>伺服器沒有回應</div>
        <button type="button" onClick={retry}>
          重試
        </button>
      </div>
    );
  }

  if (!showText) return null;
  return (
    <div style={box}>
      <div style={{ fontSize: 18 }}>伺服器喚醒中…</div>
      {/* [免費方案] 冷啟動說明文案 */}
      <div style={{ fontSize: 13, opacity: 0.7 }}>
        （免費方案閒置後第一次開啟約需 30–60 秒）
      </div>
    </div>
  );
}
