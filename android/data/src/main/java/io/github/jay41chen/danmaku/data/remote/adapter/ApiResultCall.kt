package io.github.jay41chen.danmaku.data.remote.adapter

import io.github.jay41chen.danmaku.data.remote.dto.ErrorResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Timeout
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Converter
import retrofit2.Response
import java.lang.reflect.Type

// 把 Call<T> 包成 Call<ApiResult<V>>（V 是 T，或要保留 header 時的 Response<T>）：結果（成功或各種失敗）一律放進 ApiResult，不讓 suspend 呼叫 throw。
// 除了 enqueue 的轉換邏輯，其他方法都只是轉給 delegate
// 流程：await() → enqueue(callback) → delegate 發請求 → 結果翻成 ApiResult → callback.onResponse(this, Response.success(result)) 叫醒 await
internal class ApiResultCall<T, V>(
    private val delegate: Call<T>,
    private val bodyType: Type,
    private val errorConverter: Converter<ResponseBody, ErrorResponse>,
    // 成功時放進 ApiResult.Success 的值
    private val successValue: (response: Response<T?>, body: T) -> V,
) : Call<ApiResult<V>> {

    // 把 delegate 的結果一律轉成 ApiResult，再用「成功的 Response」交給 callback：
    // 下游是 Retrofit 的 await()，只有 onResponse + 2xx 才不會 throw；成功或失敗寫在 ApiResult 裡
    override fun enqueue(callback: Callback<ApiResult<V>>) {
        delegate.enqueue(object : Callback<T> {
            override fun onResponse(call: Call<T?>, response: Response<T?>) {
                val body = response.body()
                val result: ApiResult<V> = try {
                    when {
                        !response.isSuccessful -> ApiResult.Failure(
                            response.toApiError(
                                errorConverter
                            )
                        )

                        body != null -> ApiResult.Success(successValue(response, body))

                        bodyType == Unit::class.java -> {
                            @Suppress("UNCHECKED_CAST")
                            ApiResult.Success(successValue(response, Unit as T))
                        }

                        else -> ApiResult.Failure(ApiError.Other(null))
                    }
                } catch (e: Exception) {
                    // 走到這裡代表「翻成 ApiResult」這段自己出錯，不是 HTTP 失敗：
                    // 例如非 2xx 時 errorConverter 解析錯誤 body，丟出 SerializationException / IOException 以外的例外。
                    // 不能讓例外往外丟：OkHttpCall 只會 printStackTrace 吞掉、不會改呼叫 onFailure，
                    // callback 永遠沒被呼叫，await() 就永遠卡住。toApiError() 會記 log 並給 Other(null)
                    ApiResult.Failure(e.toApiError())
                }
                callback.onResponse(this@ApiResultCall, Response.success(result))
            }

            override fun onFailure(call: Call<T?>, t: Throwable) {
                val result: ApiResult<V> = ApiResult.Failure(t.toApiError())
                callback.onResponse(this@ApiResultCall, Response.success(result))
            }
        })
    }

    // 只支援 suspend（走 enqueue）；同步 execute 沒有使用情境，明確拒絕比默默回傳錯的結果好
    override fun execute(): Response<ApiResult<V>> =
        throw UnsupportedOperationException("只支援 suspend（enqueue）")

    // clone 也要包同一層，否則 retry 時會拿到沒轉換的 Call
    override fun clone(): Call<ApiResult<V>> =
        ApiResultCall(delegate.clone(), bodyType, errorConverter, successValue)

    override fun isExecuted(): Boolean = delegate.isExecuted

    override fun cancel() = delegate.cancel()

    override fun isCanceled(): Boolean = delegate.isCanceled

    override fun request(): Request = delegate.request()

    override fun timeout(): Timeout = delegate.timeout()
}
