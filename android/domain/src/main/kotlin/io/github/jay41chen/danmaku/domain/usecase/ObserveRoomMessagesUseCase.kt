package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import io.github.jay41chen.danmaku.domain.model.userId
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import javax.inject.Inject

// 依 publicId 觀察房間的訊息 list（歷史 + 自己送出的 + WebSocket 事件），list 變動就再 emit 一次；
// 組合兩個 repository 是 use case 的工作（repository 之間不能互相依賴）
class ObserveRoomMessagesUseCase @Inject constructor(
    private val messageRepo: MessageRepository,
    private val userRepo: UserRepository,
) {
    /**
     * 依目前使用者的身分訂閱這間房的訊息 list；使用者身分改變時換成新身分的 list。
     *
     * @param publicId 房間的 public id。
     * @param commands 畫面下的指令；身分改變重新訂閱時，新的訂閱會再 collect 它一次。
     * @return [MessageRepository.roomMessages] 的結果；第一次拿到 accountState 之前不會有任何 emission。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun execute(publicId: String, commands: Flow<RoomMessagesCommand>): Flow<RoomMessagesState> {
        return userRepo.accountState
            // Guest：沒有身分，selfId = null（不會把任何 user_hidden 當成關於自己）
            .map { it.userId }
            // 只有 id 改變才重新訂閱：同一個人的 Loaded 再發一次不該重抓歷史
            .distinctUntilChanged()
            // 身分改變時取消舊的訂閱、用新身分重新訂閱：list 換成新身分看到的樣子（舊身分被 shadow-ban 時只有他看得到的訊息不會留著）
            .flatMapLatest { userId ->
                messageRepo.roomMessages(publicId = publicId, selfId = userId, commands = commands)
            }
    }
}
