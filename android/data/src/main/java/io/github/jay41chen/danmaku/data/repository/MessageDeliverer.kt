package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.data.remote.interceptor.AccountTag
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.SendError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 一則送出成功的訊息。
 *
 * @param publicId 送到哪間房。
 * @param message server 回傳的訊息。
 */
internal data class SentMessage(val publicId: String, val message: Message)

/**
 * 負責把一筆待送紀錄送到 server，依結果更新紀錄，並通知哪些送成功。
 * 紀錄的狀態變化見 [MessageOutbox]。
 *
 * @param remoteSource 發 POST 的 API。
 * @param pendingStore 待送紀錄的儲存。
 * @param applicationScope 整個 app 生命週期的 CoroutineScope。
 */
// 訂閱者和暫存都在這個物件裡；有兩個的話，A 送成功了，訂閱 B 的畫面收不到
@Singleton
internal class MessageDeliverer @Inject constructor(
    private val remoteSource: MessageApi,
    private val pendingStore: PendingSendLocalDataSource,
    @ApplicationScope private val applicationScope: CoroutineScope,
) {
    private val _sentMessages = MutableSharedFlow<SentMessage>(
        // 畫面忙時留的餘裕，不是量出來的；只有自己送出的訊息會進來
        extraBufferCapacity = 16,
        // 滿了要是用等的，卡住的訂閱者會讓紀錄一直停在「送出中」；被丟掉的那則平常會由 WebSocket 補上
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 每送出成功一則就發出一次；訂閱之前送成功的不會收到。 */
    val sentMessages: SharedFlow<SentMessage>
        get() = _sentMessages

    /**
     * 在背景開始送出一筆待送紀錄，並依結果更新紀錄；呼叫後馬上返回，不等 POST 結束。
     * [MessageOutbox.send] 和 [MessageOutbox.resend] 共用，在哪個 scope 跑只在這裡決定。
     *
     * @param key 待送紀錄的 key，同時是這次 POST 的 Idempotency-Key。
     */
    fun launchDeliver(key: String) {
        // 按完送出就離開房間，畫面的 scope 會取消，這則還是要送完
        applicationScope.launch {
            // 紀錄可能在開始送之前就被刪掉
            val pending = pendingStore.get(key) ?: return@launch
            val result = remoteSource.send(
                publicId = pending.publicId,
                body = SendMessageRequest(pending.content),
                idempotencyKey = pending.key,
                // 重送時目前的帳號可能已經換人，要用當初送出的帳號；沒有這個 tag 會用現在帳號的 token 送出別人打的字
                accountTag = AccountTag(pending.ownerUserId),
            )
            when (result) {
                is ApiResult.Failure -> {
                    // 失敗時紀錄留著，畫面顯示「重送／刪除」
                    pendingStore.markFailed(key, result.error.toSendError())
                }

                is ApiResult.Success -> {
                    val msg = result.value.toMessage()
                    // 先 emit 再移除：中間那一瞬間最多重複一則；反過來訊息會短暫消失（Q913）；WS 先到時同 key 的 pending 列會被藏起來
                    _sentMessages.emit(
                        SentMessage(
                            publicId = pending.publicId,
                            message = msg,
                        )
                    )
                    pendingStore.remove(key)
                }
            }
        }
    }

    // 共用錯誤轉成 send 的結果；特有的是 content_* 開頭與 room_not_found 的 code，以及 RateLimited
    private fun ApiError.toSendError(): SendError = when (this) {
        is ApiError.Other -> {
            val code = code
            if (code?.startsWith("content_") == true) {
                SendError.InvalidContent(code)
            } else if (code == "room_not_found") {
                SendError.RoomNotFound
            } else {
                SendError.Other(this)
            }
        }

        is ApiError.RateLimited -> SendError.RateLimited(retryAfterSeconds)
        else -> SendError.Other(this)
    }
}
