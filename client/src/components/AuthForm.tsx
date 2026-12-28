import { useEffect, useState } from "react";
import * as session from "../auth/session";
import { loadTurnstile } from "../lib/turnstile";
import { TurnstileWidget } from "./TurnstileWidget";

// 等人機驗證的那次送出：帳密記的是送出當下的值
interface PendingVerification {
  username: string;
  password: string;
  siteKey: string;
}

export function AuthForm() {
  const [mode, setMode] = useState<"login" | "register">("login");
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [pendingVerification, setPendingVerification] =
    useState<PendingVerification | null>(null);
  const verifying = pendingVerification !== null;

  useEffect(() => {
    // 先載入，真的要驗證時少等一下；失敗不影響一般登入，需要時 widget 會再載一次
    loadTurnstile().catch(() => {});
  }, []);

  // 第一次送出與驗證後的重送共用；要不要因 captcha 再驗證由呼叫端決定
  const send = async (
    request: () => Promise<void>,
    onCaptchaRequired: (siteKey: string) => void,
  ) => {
    setBusy(true);
    setError("");
    try {
      await request();
    } catch (e) {
      if (e instanceof session.CaptchaRequiredError) onCaptchaRequired(e.siteKey);
      else setError(e instanceof Error ? e.message : "發生錯誤");
    } finally {
      setBusy(false);
    }
  };

  const submit = async () => {
    if (mode === "register") {
      // 只是 UX 提示，server 才是權威
      if (!/^\w{3,32}$/.test(username)) {
        setError("帳號需為 3–32 個英數字或底線");
        return;
      }
      const bytes = new TextEncoder().encode(password).length;
      if (bytes < 8 || bytes > 72) {
        setError("密碼需為 8–72 bytes");
        return;
      }
    }
    await send(
      () =>
        mode === "login"
          ? session.login(username, password)
          : session.register(username, password),
      (siteKey) => {
        // 註冊流程走到這裡時帳號已經建好：再按送出要登入，不能重新註冊
        setMode("login");
        setPendingVerification({ username, password, siteKey });
      },
    );
  };

  const resendWithToken = (pending: PendingVerification, token: string) => {
    setPendingVerification(null);
    // 一律只呼叫 login：註冊流程走到這裡時帳號已經建好了
    void send(
      () => session.login(pending.username, pending.password, token),
      () => setError("驗證失敗，請再試一次"), // 一次送出只重送一次
    );
  };

  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        void submit();
      }}
      style={{ display: "flex", gap: 8, flexWrap: "wrap", alignItems: "center" }}
    >
      <input
        value={username}
        onChange={(e) => setUsername(e.target.value)}
        placeholder="帳號"
        autoComplete="username"
        disabled={verifying}
      />
      <input
        type="password"
        value={password}
        onChange={(e) => setPassword(e.target.value)}
        placeholder="密碼"
        autoComplete={mode === "login" ? "current-password" : "new-password"}
        disabled={verifying}
      />
      <button type="submit" disabled={busy || verifying}>
        {mode === "login" ? "登入" : "註冊"}
      </button>
      <button
        type="button"
        disabled={verifying}
        onClick={() => {
          setMode(mode === "login" ? "register" : "login");
          setError("");
        }}
      >
        切換為{mode === "login" ? "註冊" : "登入"}
      </button>
      {mode === "register" && (
        <small>帳號 3–32 個英數字或底線；密碼 8–72 bytes</small>
      )}
      {pendingVerification && (
        <div style={{ flexBasis: "100%" }}>
          <TurnstileWidget
            siteKey={pendingVerification.siteKey}
            onToken={(token) => resendWithToken(pendingVerification, token)}
            onFail={() => {
              setPendingVerification(null);
              setError("無法完成驗證，請稍後再試");
            }}
          />
          <button type="button" onClick={() => setPendingVerification(null)}>
            取消
          </button>
        </div>
      )}
      {error && <span role="alert" style={{ color: "crimson" }}>{error}</span>}
    </form>
  );
}
