package io.github.jay41chen.danmaku.domain.model

sealed interface LoginResult {
    data class Success(val user: User) : LoginResult
    data object InvalidCredentials : LoginResult
    // server 的 Retry-After 是相對秒數（≥ 1），原樣帶上去；要倒數的話由 ViewModel 換算
    data class RateLimited(val retryAfterSeconds: Int) : LoginResult
    data object Unavailable: LoginResult
    data object NetworkError: LoginResult
    // 其他錯誤：帶 server 的 error.code（穩定的機器用字串）讓 UI 用 string resource 翻譯；
    // 不帶 message（給開發者看的英文，會變動）。null = 沒有 response 或 body 解析不了
    data class Other(val code: String?) : LoginResult
}