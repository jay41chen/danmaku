package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.scan
import javax.inject.Inject

internal class MessageRepositoryImpl @Inject constructor(
    private val remoteSource: MessageApi,
) : MessageRepository {

    // 從 send() 到所有正在 collect roomMessages 的人的管道（單純 pub/sub）；只會 emit Sent 事件。
    // 沒有訂閱者時事件直接丟掉，所以 roomMessages 要先訂閱再抓歷史；
    // 這也要求 repository 是 singleton，send 與 roomMessages 才會共用同一條管道
    private val localSends = MutableSharedFlow<MessageEvent>()

    /**
     * 房間頁的訊息 list：collect 後先拿到歷史，之後自己每送出成功一則，就再拿到一次更新後的完整 list。
     * 每個 collector 各自有一份 list（cold flow）；ViewModel 停止 collect（離開房間）時這份 list 就丟掉，不用手動清。
     *
     * @param publicId 房間的 public id；只收這間房的送出事件。
     * @return Success(依 id 由小到大的完整 list，每次變動 emit 一次) / NotFound（房間不存在）/ Failure（抓歷史失敗）。
     * @see MessageRepositoryImplTest roomMessages_* 的情境
     */
    override fun roomMessages(publicId: String): Flow<RoomMessagesResult> {
        // 源頭：自己送出成功的事件（整個 app 共用一條）
        return localSends
            // 訂閱 localSends 生效之後才抓歷史，結果插在最前面；用 onSubscription 不用 onStart：onStart 在訂閱之前跑，抓歷史期間 send() 的事件沒有訂閱者會直接丟掉（Q842）
            .onSubscription {
                when (val result = history(publicId = publicId)) {
                    is RoomMessagesResult.Failure,
                    RoomMessagesResult.NotFound -> emit(MessageEvent.HistoryFailed(result))

                    is RoomMessagesResult.Success -> emit(MessageEvent.HistoryLoaded(result.messages))
                }
            }
            // localSends 是整個 app 共用的，別間房的 Sent 也會流過來（例如在別間房送出、POST 還沒回來就換到這間房），只留這間房的；新增事件種類時要加進這裡，沒加會被擋掉
            .filter { event -> event is MessageEvent.HistoryLoaded || event is MessageEvent.HistoryFailed || (event is MessageEvent.Sent && event.publicId == publicId) }
            // 每個事件依 applyMessageEvent 算出新的 list；初始值 null = 歷史還沒回來、沒有東西可顯示（不能先 emit 空的 Success）；型別要寫明，否則從 null 會推成 Nothing?
            .scan<MessageEvent, RoomMessagesResult?>(null) { prev, event ->
                applyMessageEvent(
                    prev,
                    event,
                )
            }
            // 丟掉 scan 先發出的初始值 null；用 filterNotNull 不用 filter { it != null }：後者不會把型別變成非 null
            .filterNotNull()
    }

    // 歷史訊息（只給 roomMessages 與測試用，不是 domain 介面的一部分）：保留 server 的順序（新的在前）；404 room_not_found 轉成 NotFound，其他失敗原樣帶上去
    internal suspend fun history(publicId: String): RoomMessagesResult {
        return when (val result = remoteSource.history(publicId)) {
            is ApiResult.Success -> RoomMessagesResult.Success(result.value.map { it.toMessage() })
            is ApiResult.Failure -> {
                val error = result.error
                if (error is ApiError.Other && error.code == "room_not_found") {
                    RoomMessagesResult.NotFound
                } else {
                    RoomMessagesResult.Failure(error)
                }
            }
        }
    }

    // 發送訊息：content 原樣送出（不 trim）；規則見 MessageRepositoryImplTest 開頭的表格
    override suspend fun send(publicId: String, content: String): SendMessageResult {
        return when (val result = remoteSource.send(publicId, SendMessageRequest(content))) {
            is ApiResult.Success -> {
                val msg = result.value.toMessage()
                // 讓正在看這間房的 roomMessages 加上這則；用 emit 不用 tryEmit：沒有 buffer 時有訂閱者 tryEmit 會回 false、事件丟掉（Q843 追加題）
                localSends.emit(MessageEvent.Sent(publicId, msg))
                SendMessageResult.Success(msg)
            }

            is ApiResult.Failure -> result.error.toSendMessageResult()
        }
    }

    // 共用錯誤轉成 send 的結果；特有的是 content_* 開頭與 room_not_found 的 code，以及 RateLimited
    private fun ApiError.toSendMessageResult(): SendMessageResult.Error = when (this) {
        is ApiError.Other -> {
            val code = code
            if (code?.startsWith("content_") == true) {
                SendMessageResult.InvalidContent(code)
            } else if (code == "room_not_found") {
                SendMessageResult.RoomNotFound
            } else {
                SendMessageResult.Failure(this)
            }
        }

        is ApiError.RateLimited -> SendMessageResult.RateLimited(retryAfterSeconds)
        else -> SendMessageResult.Failure(this)
    }
}
