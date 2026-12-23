package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

// ViewModel 測試共用：roomMessages(publicId) 回傳測試手動 emit 的 flow（emitMessages），
// send / resend / discard 只記錄參數；pendingSends 是測試用 setPending 控制的 flow
class FakeMessageRepository : MessageRepository {
    // 每次 roomMessages 收到的 publicId
    val roomMessagesCalls = mutableListOf<String>()

    // 最近一次 roomMessages 回傳的 flow；每次 call 都建新的（replay = 1），重試時才不會重播上一次的 Failed；
    // extraBufferCapacity：collector 還沒讀之前連續 emit 多次也不會丟（tryEmit 不會回 false）
    private var latestFlow = MutableSharedFlow<RoomMessagesState>(replay = 1, extraBufferCapacity = 16)

    // 記錄 publicId，回傳這次 call 專屬的 flow（和真的一樣不會結束）
    override fun roomMessages(
        publicId: String,
        selfId: Long?,
        commands: Flow<RoomMessagesCommand>,
    ): Flow<RoomMessagesState> {
        roomMessagesCalls += publicId
        latestFlow = MutableSharedFlow(replay = 1, extraBufferCapacity = 16)
        val messageStates = latestFlow
        // 和真的一樣：被 collect 時才開始收 commands，訂閱取消時一起停
        return channelFlow {
            val call = roomMessagesCalls.size
            launch { commands.collect { receivedCommands += call to it } }
            messageStates.collect { send(it) }
        }
    }

    // (第幾次 roomMessages 呼叫，從 1 開始；那次訂閱收到的指令)
    val receivedCommands = mutableListOf<Pair<Int, RoomMessagesCommand>>()

    // 對最近一次 roomMessages 的 flow emit 一個結果；emit 的 list 要自己先排好（排序是 repository 的工作）
    fun emitMessages(result: RoomMessagesState) {
        latestFlow.tryEmit(result)
    }

    // (publicId, content)，content 要和使用者輸入的一模一樣
    val sendCalls = mutableListOf<Pair<String, String>>()

    // 記錄參數後馬上返回（和真的 repository 一樣不等 POST）
    override suspend fun send(publicId: String, content: String, ownerUserId: Long) {
        sendCalls += publicId to content
        sendOwners += ownerUserId
    }

    // 每次 send 收到的 ownerUserId（依呼叫順序）
    val sendOwners = mutableListOf<Long>()

    val resendCalls = mutableListOf<String>()

    override suspend fun resend(key: String) {
        resendCalls += key
    }

    val discardCalls = mutableListOf<String>()

    override suspend fun discard(key: String) {
        discardCalls += key
    }

    // 測試用 setPending 改它，等於 repository 的待送紀錄有變動
    private val pending = MutableStateFlow<List<PendingSend>>(emptyList())

    // 每次 pendingSends 收到的 publicId 與 userId
    val pendingSendsCalls = mutableListOf<String>()
    val pendingSendsUserIds = mutableListOf<Long?>()

    // 和真的 repository 一樣只回傳 ownerUserId == userId 的紀錄（null = 空）
    override fun pendingSends(publicId: String, userId: Long?): Flow<List<PendingSend>> {
        pendingSendsCalls += publicId
        pendingSendsUserIds += userId
        return pending
            .map { list -> list.filter { it.ownerUserId == userId } }
            .onStart { activePendingSendsUserIds += userId }
            .onCompletion { activePendingSendsUserIds -= userId }
    }

    // 目前還活著（已開始 collect、尚未被取消）的 pendingSends 訂閱的 userId；用來確認換人時舊訂閱有被取消
    val activePendingSendsUserIds = mutableListOf<Long?>()

    fun setPending(list: List<PendingSend>) {
        pending.value = list
    }
}
