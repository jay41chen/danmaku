package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.di.IdempotencyKeyGenerator
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.interceptor.AccountTag
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.map
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Headers.Companion.headersOf
import retrofit2.Response

// MessageRepositoryImplTest、MessageOutboxTest 和 MessageDelivererTest 共用的假物件

// 固定回傳指定結果，並記錄收到的 publicId 與 request body；
// historyGate 不為 null 時，history() 會先等它完成（模擬很慢的 GET）
internal class FakeMessageApi(
    private val historyResult: ApiResult<List<MessageDto>> = ApiResult.Success(emptyList()),
    private val sendResult: ApiResult<MessageDto> = ApiResult.Success(MessageDto(1, 1, "jay", "x")),
    private val historyGate: CompletableDeferred<Unit>? = null,
    // 不為 null 時，send() 會先等它完成（模擬還在飛的 POST）
    private val sendGate: CompletableDeferred<Unit>? = null,
) : MessageApi {
    var lastPublicId: String? = null

    // 每次 send() 收到的 Idempotency-Key（依呼叫順序）與 (publicId, content)
    val sendKeys = mutableListOf<String>()

    // 每次 send() 收到的 AccountTag 的 userId（依呼叫順序）
    val sendOwners = mutableListOf<Long>()
    val sendRequests = mutableListOf<Pair<String, String>>()

    // 可以在兩次 send() 之間改；send() 回傳它
    var currentSendResult: ApiResult<MessageDto> = sendResult

    // history() 被呼叫的次數；historyResult 可以在兩次呼叫之間改
    var historyCalls = 0
        private set
    var currentHistoryResult: ApiResult<List<MessageDto>> = historyResult

    // 只對下一次 history() 生效的 gate（第一次呼叫不被擋，由 historyGate 控制）；用來模擬 JoinOk 重抓時很慢的 GET
    var nextHistoryGate: CompletableDeferred<Unit>? = null

    // 第 N 次（從 1 起算）history() 專用的行為：有設就整個取代那次的 gate 與結果（lambda 可以 suspend，回傳那次的結果）
    val historyCallOverrides = mutableMapOf<Int, suspend () -> ApiResult<List<MessageDto>>>()

    // 每次 history() 收到的 beforeId（依呼叫順序）；null = 抓最新一頁
    val beforeIds = mutableListOf<Long?>()

    // 回應的 Has-More header；null = 不帶（舊版 server）
    var hasMoreHeader: String? = null

    override suspend fun history(publicId: String, beforeId: Long?): ApiResult<Response<List<MessageDto>>> {
        beforeIds += beforeId
        return historyResultOfThisCall(publicId).map { page ->
            val headers = hasMoreHeader?.let { headersOf("Has-More", it) } ?: headersOf()
            Response.success(page, headers)
        }
    }

    private suspend fun historyResultOfThisCall(publicId: String): ApiResult<List<MessageDto>> {
        historyCalls++
        historyCallOverrides[historyCalls]?.let { return it() }
        historyGate?.await()
        val gate = nextHistoryGate
        nextHistoryGate = null
        gate?.await()
        lastPublicId = publicId
        return currentHistoryResult
    }

    override suspend fun send(
        publicId: String,
        body: SendMessageRequest,
        idempotencyKey: String,
        accountTag: AccountTag,
    ): ApiResult<MessageDto> {
        sendOwners += accountTag.userId
        lastPublicId = publicId
        sendKeys += idempotencyKey
        sendRequests += publicId to body.content
        sendGate?.await()
        return currentSendResult
    }
}

// 依序給固定的 key；用完還要就丟錯，免得測試悄悄拿到沒預期的 key
internal class FixedKeys(vararg keys: String) : IdempotencyKeyGenerator {
    private val queue = ArrayDeque(keys.toList())
    override fun newKey(): String = queue.removeFirst()
}
