package io.github.jay41chen.danmaku.domain.repository

interface ServerRepository {
    /**
     * 問 server 醒了沒（GET /ping）。
     *
     * @return 只有 server 回 2xx 才是 true；任何失敗（網路錯誤、主機 proxy 在 instance 開機中回的 5xx 等）都是 false，不 throw。
     */
    suspend fun ping(): Boolean
}
