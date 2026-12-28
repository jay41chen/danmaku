package io.github.jay41chen.danmaku.data.remote.adapter

import android.util.Log
import io.github.jay41chen.danmaku.data.remote.dto.ErrorDetail
import io.github.jay41chen.danmaku.data.remote.dto.ErrorResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import kotlinx.serialization.SerializationException
import okhttp3.ResponseBody
import retrofit2.Converter
import retrofit2.Response
import java.io.IOException

private const val TAG = "ApiErrorMapping"

// 把非 2xx 的 retrofit2.Response 分類成 ApiError：401 → Unauthorized、
// 429 → body 的 code 是 captcha_required 且帶 site key 時是 CaptchaRequired，否則 RateLimited（讀 Retry-After）、
// 503 → Unavailable、其他 → Other（嘗試從 errorBody 解析 error code）。
// 這裡是 HTTP 回應 / 例外 → ApiError 的唯一規則來源（single source of truth）
internal fun Response<*>.toApiError(errorConverter: Converter<ResponseBody, ErrorResponse>): ApiError = when (code()) {
    401 -> ApiError.Unauthorized
    429 -> {
        // errorBody 只能讀一次
        val detail = errorDetail(errorConverter)
        val siteKey = detail?.captchaSiteKey
        if (detail?.code == "captcha_required" && !siteKey.isNullOrEmpty()) {
            ApiError.CaptchaRequired(siteKey)
        } else {
            // server 保證 ≥ 1；header 缺或壞時保守用 1
            val seconds = headers().get("Retry-After")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            ApiError.RateLimited(seconds)
        }
    }

    503 -> ApiError.Unavailable
    else -> ApiError.Other(errorDetail(errorConverter)?.code)
}

// 用 Retrofit 已註冊的 converter 解析 errorBody 取出 server 回的 error 物件；無 body、解析失敗、讀取失敗一律回 null
private fun Response<*>.errorDetail(errorConverter: Converter<ResponseBody, ErrorResponse>): ErrorDetail? {
    val body = errorBody() ?: return null
    return try {
        errorConverter.convert(body)?.error
    } catch (e: SerializationException) {
        null
    } catch (e: IOException) {
        null
    }
}

// 把例外分類成 ApiError：IOException → NetworkError、SerializationException → Other(null)、
// 其他未預期的例外 → 記 log 後 Other(null)。
// 注意：這裡「不處理」CancellationException，呼叫端絕對不能把取消丟進來，必須自己先往外丟，coroutine 才會停
internal fun Throwable.toApiError(): ApiError = when (this) {
    is IOException -> ApiError.NetworkError
    is SerializationException -> ApiError.Other(code = null)
    else -> {
        Log.e(TAG, "api call failed unexpectedly", this)
        ApiError.Other(code = null)
    }
}
