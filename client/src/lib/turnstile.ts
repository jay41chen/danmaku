// Cloudflare Turnstile script 的載入器，型別只宣告用到的部分。
export interface TurnstileOptions {
  sitekey: string;
  appearance: "interaction-only";
  language: string;
  theme: "auto" | "light" | "dark";
  action: string;
  callback: (token: string) => void;
  "error-callback": (code: string) => boolean;
  "timeout-callback": () => void;
  "unsupported-callback": () => void;
  "before-interactive-callback": () => void;
  "after-interactive-callback": () => void;
}
export interface TurnstileApi {
  render(container: HTMLElement, options: TurnstileOptions): string | undefined;
  remove(widgetId: string): void;
}

declare global {
  interface Window {
    turnstile?: TurnstileApi;
    onTurnstileLoad?: () => void;
  }
}

// 官方要求從這個網址直接載入，不可 proxy 或快取
const SCRIPT_URL =
  "https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&onload=onTurnstileLoad";

const LOAD_TIMEOUT_MS = 15_000;

let loading: Promise<TurnstileApi> | null = null;

// 全部呼叫端共用同一次載入；失敗會清掉，下次呼叫重新載
export function loadTurnstile(): Promise<TurnstileApi> {
  // 逾時後舊 script 仍可能執行完；api.js 重複載入時不會再呼叫 onload，所以直接用
  if (window.turnstile) return Promise.resolve(window.turnstile);
  if (loading) return loading;
  loading = new Promise((resolve, reject) => {
    const script = document.createElement("script");
    let settled = false; // 舊嘗試的遲到事件不能清掉新嘗試的狀態
    const fail = (reason: string) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      script.remove();
      loading = null;
      reject(new Error(reason));
    };
    const timer = setTimeout(
      () => fail("Turnstile script load timed out"),
      LOAD_TIMEOUT_MS,
    );
    // 名稱是全域共用的：移除掉的舊 script 也可能呼叫到，以 window.turnstile 為準
    window.onTurnstileLoad = () => {
      if (settled || !window.turnstile) return;
      settled = true;
      clearTimeout(timer);
      resolve(window.turnstile);
    };
    script.src = SCRIPT_URL;
    script.async = true;
    script.onerror = () => fail("Turnstile script failed to load");
    script.onload = () => {
      if (!window.turnstile) fail("Turnstile script loaded without API");
    };
    document.head.appendChild(script);
  });
  return loading;
}
