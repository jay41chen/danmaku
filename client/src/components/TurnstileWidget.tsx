import { useEffect, useEffectEvent, useRef, useState } from "react";
import { loadTurnstile, type TurnstileApi } from "../lib/turnstile";

const VERIFY_TIMEOUT_MS = 15_000; // 含 script 載入；使用者在點選的時間不算

// 這些錯誤 Turnstile 自己重試可能會好，其他的重試也沒用
function isRetryableError(code: string): boolean {
  return (
    code.startsWith("300") ||
    code.startsWith("600") ||
    ["200500", "110600", "110620"].includes(code)
  );
}

interface Props {
  siteKey: string;
  onToken: (token: string) => void;
  onFail: () => void;
}

// 跑一次人機驗證：onToken 或 onFail 擇一、最多一次；移除元件就是取消
export function TurnstileWidget({ siteKey, onToken, onFail }: Props) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [interactive, setInteractive] = useState(false);
  // effect event：parent 重繪換了 callback 也不會讓 widget 重建
  const emitToken = useEffectEvent(onToken);
  const emitFail = useEffectEvent(onFail);

  useEffect(() => {
    let settled = false; // 已有結果或已移除：之後的 callback 一律忽略
    let timer: ReturnType<typeof setTimeout> | null = null;
    let api: TurnstileApi | null = null;
    let widgetId: string | undefined;

    const stopTimer = () => {
      if (timer !== null) clearTimeout(timer);
      timer = null;
    };
    const fail = () => {
      if (settled) return;
      settled = true;
      stopTimer();
      emitFail();
    };
    const startTimer = () => {
      stopTimer();
      if (!settled) timer = setTimeout(fail, VERIFY_TIMEOUT_MS);
    };

    startTimer();
    loadTurnstile()
      .then((loaded) => {
        // 載入完之前就被移除（含 StrictMode 的第一次 effect）：不 render
        if (settled || !containerRef.current) return;
        api = loaded;
        widgetId = api.render(containerRef.current, {
          sitekey: siteKey,
          appearance: "interaction-only",
          language: "zh-tw",
          theme: "auto", // 網站跟著系統深淺色
          action: "login",
          callback: (token) => {
            if (settled) return;
            settled = true;
            stopTimer();
            emitToken(token);
          },
          "error-callback": (code) => {
            console.warn("turnstile error", code); // 110200（網域沒設定）之類的要靠這行查
            if (!isRetryableError(code)) fail();
            // 互動階段停掉了計時：重新開始，免得重試不成時永遠卡住
            else if (timer === null) startTimer();
            return true;
          },
          "timeout-callback": fail,
          "unsupported-callback": fail,
          "before-interactive-callback": () => {
            stopTimer();
            setInteractive(true);
          },
          "after-interactive-callback": () => {
            startTimer();
            setInteractive(false);
          },
        });
        if (widgetId === undefined) fail();
      })
      .catch(fail); // script 載入失敗或 render() throw

    return () => {
      settled = true;
      stopTimer();
      if (api && widgetId !== undefined) api.remove(widgetId);
    };
  }, [siteKey]);

  return (
    <>
      <div role="status">
        {interactive ? "請完成下方的驗證" : "正在確認你是真人…"}
      </div>
      <div ref={containerRef} />
    </>
  );
}
