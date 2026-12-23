package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.ApiError

// 抓房間資料與抓歷史共用的重試規則；放成 top-level 是因為兩個 repository 不互相注入

// GET 失敗時，第一次之後最多再重試幾次（總共最多 4 次）。進房的兩個 GET 用同一個上限：畫面要兩邊都成功才顯示，一邊先放棄整頁就是錯誤畫面
internal const val GET_MAX_RETRIES = 3

/**
 * 收到 429 後要等多久才重打。照 server 的 Retry-After 等（比它早打只會再被擋）；
 * 秒數是無條件進位的整數，同一個 IP 後面的人會同時到期，所以再加隨機值錯開。
 *
 * @param error server 回的 429。
 * @param jitterMillis 額外多等的毫秒數。
 * @return 要等的毫秒數。
 */
internal fun rateLimitWaitMillis(error: ApiError.RateLimited, jitterMillis: Long): Long =
    error.retryAfterSeconds * 1_000L + jitterMillis
