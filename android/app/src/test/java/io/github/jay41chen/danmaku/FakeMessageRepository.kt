package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

// ViewModel 測試共用：roomMessages(publicId) 回傳測試手動 emit 的 flow（emitMessages），
// send(publicId, content) 會卡在 deferred 上，等測試用 completeSend 手動完成；calls 記錄每次收到的參數
class FakeMessageRepository : MessageRepository {
    // 每次 roomMessages 收到的 publicId
    val roomMessagesCalls = mutableListOf<String>()

    // 最近一次 roomMessages 回傳的 flow；每次 call 都建新的（replay = 1），重試時才不會重播上一次的 Failure；
    // extraBufferCapacity：collector 還沒讀之前連續 emit 多次也不會丟（tryEmit 不會回 false）
    private var latestFlow = MutableSharedFlow<RoomMessagesResult>(replay = 1, extraBufferCapacity = 16)

    // 記錄 publicId，回傳這次 call 專屬的 flow（和真的一樣不會結束）
    override fun roomMessages(publicId: String, selfId: Long?): Flow<RoomMessagesResult> {
        roomMessagesCalls += publicId
        latestFlow = MutableSharedFlow(replay = 1, extraBufferCapacity = 16)
        return latestFlow
    }

    // 對最近一次 roomMessages 的 flow emit 一個結果；emit 的 list 要自己先排好（排序是 repository 的工作）
    fun emitMessages(result: RoomMessagesResult) {
        latestFlow.tryEmit(result)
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
}
