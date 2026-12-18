import { useRef, useState } from "react";
import { ApiError, ApiTimeoutError, apiFetch } from "../api/client";
import { ROOM_MESSAGES_PATH } from "../config";
import { useSession } from "../hooks/useSession";
import * as danmaku from "../realtime/danmaku";
import * as messages from "../realtime/messages";

const MAX_LEN = 100;

// crypto.randomUUID 只存在於 secure context（HTTPS 或 localhost）；
// 開發時用區網 IP 走純 HTTP 會是 undefined，所以退回用 getRandomValues 組 RFC 4122 v4 UUID
function newIdempotencyKey(): string {
  if (typeof crypto.randomUUID === "function") return crypto.randomUUID();
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40; // version 4
  b[8] = (b[8] & 0x3f) | 0x80; // variant 10xx
  const h = Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export function Composer() {
  const { status, user } = useSession();
  const [input, setInput] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  // 最近一次沒成功的送出：內容沒變就沿用同一個 key，讓手動重送不會重複
  const lastFailedAttempt = useRef<{ content: string; key: string } | null>(null);
  const canSend = status !== "anonymous" && user !== null;

  const send = async () => {
    const content = input.trim();
    if (!content) return;
    // 以 Unicode code point 計；只是 UX，server 才是權威
    if ([...content].length > MAX_LEN) {
      setError(`內容最多 ${MAX_LEN} 個字元`);
      return;
    }
    let attempt = lastFailedAttempt.current;
    if (attempt === null || attempt.content !== content) {
      attempt = { content, key: newIdempotencyKey() };
      lastFailedAttempt.current = attempt;
    }
    setBusy(true);
    setError("");
    try {
      const res = await apiFetch(
        ROOM_MESSAGES_PATH,
        {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "Idempotency-Key": attempt.key,
          },
          body: JSON.stringify({ content }),
        },
        { auth: true },
      );
      const msg: unknown = await res.json();
      // WS 廣播也會送到，這裡先加是為了 WS 斷線時自己的訊息也看得到（也會飛）；merge 與 danmaku 都依 id 去重
      if (messages.isMessage(msg)) {
        messages.merge([msg]);
        danmaku.launch(msg);
      }
      lastFailedAttempt.current = null;
      setInput("");
    } catch (e) {
      // 逾時不代表 server 沒收到（訊息可能已寫入並廣播）；
      // 輸入沒改時重送會沿用同一個 Idempotency-Key，所以手動再按一次送出，
      // server 會回傳原本那則而不是重複新增；仍不自動重送（和 Android 一致）
      // 改過內容就當作新的一則（換新 key），原本那則若其實已寫入，就會出現兩則
      if (e instanceof ApiTimeoutError) {
        setError("連線逾時，不改內容再按一次送出不會重複發送");
      } else if (e instanceof ApiError) {
        if (e.status === 401) setError("登入已過期，請重新登入");
        else if (e.status === 404) setError("房間不存在");
        else if (e.status === 429)
          setError(
            e.retryAfter !== null
              ? `發送太頻繁，請 ${e.retryAfter} 秒後再試`
              : "發送太頻繁，請稍後再試",
          );
        else setError(e.message);
      } else {
        setError("網路錯誤，不改內容再按一次送出不會重複發送");
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <div>
      <input
        value={input}
        disabled={!canSend}
        onChange={(e) => setInput(e.target.value)}
        onKeyDown={(e) => {
          // 組字中（IME）按 Enter 是選字，不送出；keyCode 229 是給 Safari（它的 isComposing 在 keydown 已是 false）
          if (e.nativeEvent.isComposing || e.keyCode === 229) return;
          if (e.key === "Enter" && !busy) void send();
        }}
        placeholder={canSend ? "type a message..." : "登入後才能發言"}
      />
      <button disabled={!canSend || busy} onClick={() => void send()}>
        Send
      </button>
      {!canSend && <small> 登入後才能發言</small>}
      {error && <span style={{ color: "crimson" }}> {error}</span>}
    </div>
  );
}
