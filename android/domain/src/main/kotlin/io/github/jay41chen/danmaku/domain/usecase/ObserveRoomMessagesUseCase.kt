package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.transform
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
     * @return [MessageRepository.roomMessages] 的結果；第一次確定身分之前不會有任何 emission（之後 /me 重打期間仍沿用目前的訂閱）。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun run(publicId: String): Flow<RoomMessagesResult> {
        return userRepo.currentUser
            .transform { currentUser ->
                when (currentUser) {
                    // Guest / Failed：不知道自己是誰，selfId = null（不會把任何 user_hidden 當成關於自己）
                    is CurrentUser.Failed,
                    CurrentUser.Guest -> emit(null)

                    is CurrentUser.Loaded -> emit(currentUser.user.id)
                    // Loading：身分還沒確定，先不訂閱；不然冷啟動會先用 null 訂閱、/me 回來再用 id 訂閱一次（多抓一次歷史、WS 重開）
                    CurrentUser.Loading -> {}
                }
            }
            // 只有 id 改變才重新訂閱：同一個人的 Loaded 再發一次（例如 /me 重打）不該重抓歷史
            .distinctUntilChanged()
            // 身分改變時取消舊的訂閱、用新身分重新訂閱：list 換成新身分看到的樣子（舊身分被 shadow-ban 時只有他看得到的訊息不會留著）
            .flatMapLatest { userId ->
                messageRepo.roomMessages(publicId = publicId, selfId = userId)
            }
    }
}
