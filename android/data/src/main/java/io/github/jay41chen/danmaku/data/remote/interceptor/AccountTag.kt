package io.github.jay41chen.danmaku.data.remote.interceptor

// 掛在 request 上的 tag：這個 request 是替哪個帳號送的。
// 切換帳號後，還在飛的舊 request 收到 401 時，要換的是它原本那個帳號的 token，不是現在使用中的帳號
internal class AccountTag(val userId: Long)
