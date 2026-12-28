package io.github.jay41chen.danmaku.domain.model

sealed interface LoginResult {
    data class Success(val user: User) : LoginResult
    // 所有失敗的共同父型別：UI 的 error 欄位用 LoginResult.Failure?，型別上排除 Success 與 CaptchaRequired
    sealed interface Failure : LoginResult
    // 要先通過 captcha 才能繼續。刻意不是 Failure：登入還沒結束，只是多一步
    data class CaptchaRequired(val siteKey: String) : LoginResult
    data object InvalidCredentials : Failure
    // server 的 Retry-After 是相對秒數（≥ 1），原樣帶上去；要倒數的話由 ViewModel 換算
    data class RateLimited(val retryAfterSeconds: Int) : Failure
    data object Unavailable : Failure
    data object NetworkError : Failure
    // 其他錯誤：帶 server 的 error.code（穩定的機器用字串）讓 UI 用 string resource 翻譯；
    // 不帶 message（給開發者看的英文，會變動）。null = 沒有 response 或 body 解析不了
    data class Other(val code: String?) : Failure
}