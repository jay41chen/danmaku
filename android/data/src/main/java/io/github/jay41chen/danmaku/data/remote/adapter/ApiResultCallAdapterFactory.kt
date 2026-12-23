package io.github.jay41chen.danmaku.data.remote.adapter

import io.github.jay41chen.danmaku.data.remote.dto.ErrorResponse
import io.github.jay41chen.danmaku.domain.model.ApiResult
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.CallAdapter
import retrofit2.Converter
import retrofit2.Response
import retrofit2.Retrofit
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

// Retrofit 的 CallAdapter：讓 API 宣告成 suspend fun x(): ApiResult<T>，失敗時回 Failure 而不是 throw
internal class ApiResultCallAdapterFactory : CallAdapter.Factory() {
    /**
     * 回傳型別是 `Call<ApiResult<T>>` 時接手，交給 [ApiResultCallAdapter]；其他型別回 null，交給下一個 adapter。
     *
     * 剝掉外層的 `Call` 和 `ApiResult`，把裡面的 `T` 當成 body 型別交給 converter 解析：
     * `T` 是 server JSON 的真正形狀，`ApiResult` 是 client 自己包的外殼。
     * 每個 API 方法只會被問一次（Retrofit 會快取 adapter），不是每次請求都進來。
     *
     * 例如 `suspend fun getRoom(): ApiResult<RoomDetailDto>`，Retrofit 會用 `Call<ApiResult<RoomDetailDto>>` 來問：
     * `Call<ApiResult<RoomDetailDto>>` → 剝掉 Call → `ApiResult<RoomDetailDto>` → 剝掉 ApiResult → `RoomDetailDto`
     *
     * 要讀 response header 時宣告成 `ApiResult<Response<T>>`（和 Retrofit 自己的 `suspend fun x(): Response<T>` 同一種寫法）：
     * 再剝掉 `Response`，converter 解析的仍是 `T`；非 2xx 一樣是 Failure。
     */
    override fun get(
        returnType: Type,
        annotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): CallAdapter<*, *>? {
        // 不是 Call<...> 或不是 Call<ApiResult<...>> 就不歸我們管，交給下一個 adapter
        val apiResultType = returnType.innerTypeOf(Call::class.java) ?: return null
        val valueType = apiResultType.innerTypeOf(ApiResult::class.java) ?: return null
        // 非 2xx 時解析 {"error":{"code":...}} 用；重用 Retrofit 已註冊的 converter，不另外帶 Json
        val errorConverter =
            retrofit.responseBodyConverter<ErrorResponse>(ErrorResponse::class.java, arrayOf())
        val responseBodyType = valueType.innerTypeOf(Response::class.java)
        return if (responseBodyType == null) {
            ApiResultCallAdapter<Any, Any>(valueType, errorConverter) { _, body -> body }
        } else {
            ApiResultCallAdapter<Any, Response<Any>>(responseBodyType, errorConverter) { response, body ->
                Response.success(body, response.raw())
            }
        }
    }

    // 如果這個型別是 container<X>，回傳 X；否則回 null
    private fun Type.innerTypeOf(container: Class<*>): Type? {
        if (this !is ParameterizedType || rawType != container) return null
        return getParameterUpperBound(0, this)
    }
}

// 把 Retrofit 原本的 Call<T> 包成 Call<ApiResult<V>>；responseType 告訴 converter 要把 body 解析成什麼
private class ApiResultCallAdapter<T, V>(
    private val bodyType: Type,
    private val errorConverter: Converter<ResponseBody, ErrorResponse>,
    private val successValue: (response: Response<T?>, body: T) -> V,
) : CallAdapter<T, Call<ApiResult<V>>> {
    override fun responseType(): Type = bodyType
    override fun adapt(call: Call<T>): Call<ApiResult<V>> =
        ApiResultCall(call, bodyType, errorConverter, successValue)
}
