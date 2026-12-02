package io.github.jay41chen.danmaku.data.remote

import android.util.Log
import io.github.jay41chen.danmaku.data.remote.dto.ErrorResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "SafeApiCall"

internal suspend fun <T> safeApiCall(errorJson: Json, block: suspend () -> T): ApiResult<T> {
    return try {
        ApiResult.Success(block())
    } catch (e: HttpException) {
        ApiResult.Failure(e.toApiError(errorJson))
    } catch (e: IOException) {
        ApiResult.Failure(ApiError.NetworkError)
    } catch (e: SerializationException) {
        ApiResult.Failure(ApiError.Other(code = null))
    } catch (e: CancellationException) {
        // 取消要往外丟，coroutine 才會停；必須排在 catch Exception 前面
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "api call failed unexpectedly", e)
        ApiResult.Failure(ApiError.Other(code = null))
    }
}

private fun HttpException.toApiError(errorJson: Json): ApiError = when (code()) {
    401 -> ApiError.Unauthorized
    429 -> {
        // server 保證 ≥ 1；header 缺或壞時保守用 1
        val seconds =
            response()?.headers()?.get("Retry-After")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        ApiError.RateLimited(seconds)
    }

    503 -> ApiError.Unavailable
    else -> ApiError.Other(errorCode(errorJson))
}

private fun HttpException.errorCode(errorJson: Json): String? {
    val body = response()?.errorBody()?.string()
    if (body.isNullOrBlank()) return null
    return try {
        errorJson.decodeFromString<ErrorResponse>(body).error.code
    } catch (e: SerializationException) {
        null
    } catch (e: IOException) {
        null
    }
}
