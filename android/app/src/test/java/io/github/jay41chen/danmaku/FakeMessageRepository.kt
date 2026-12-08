package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

// ViewModel 測試共用：history(publicId)、send(publicId, content) 會卡在 deferred 上，
// 等測試用 completeHistory、completeSend 手動完成；calls 記錄每次收到的參數
class FakeMessageRepository : MessageRepository {
    val historyCalls = mutableListOf<String>()
    var pendingHistory = CompletableDeferred<RoomMessagesResult>()

    // 記錄 publicId 並等測試完成這次 call
    override suspend fun history(publicId: String): RoomMessagesResult {
        historyCalls += publicId
        return pendingHistory.await()
    }

    // 完成目前這次 history call，並換一個新的 deferred 給下一次
    fun completeHistory(result: RoomMessagesResult) {
        pendingHistory.complete(result)
        pendingHistory = CompletableDeferred()
    }

    // (publicId, content)，content 要和使用者輸入的一模一樣
    val sendCalls = mutableListOf<Pair<String, String>>()
    var pendingSend = CompletableDeferred<SendMessageResult>()

    // 記錄參數並等測試完成這次 call
    override suspend fun send(publicId: String, content: String): SendMessageResult {
        sendCalls += publicId to content
        return pendingSend.await()
    }

    // 完成目前這次 send call，並換一個新的 deferred 給下一次
    fun completeSend(result: SendMessageResult) {
        pendingSend.complete(result)
        pendingSend = CompletableDeferred()
    }

    // B2a-2 再補
    override fun roomMessages(publicId: String): Flow<RoomMessagesResult> = emptyFlow()
}
