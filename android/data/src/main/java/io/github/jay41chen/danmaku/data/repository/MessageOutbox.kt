package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.di.IdempotencyKeyGenerator
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * 負責送出訊息：建立待送紀錄、送出、重送、刪除，並通知哪些訊息送出成功。
 *
 * 一筆待送紀錄的狀態變化（目前狀態 --事件→ 之後狀態）：
 * - 沒有紀錄 --send→ Sending（開始送）
 * - Failed --resend→ Sending（開始送）
 * - Sending --resend→ 不變（連點第二下不會多送）
 * - Sending --POST 成功→ 移除紀錄（先通知 [sentMessages]）（[MessageDeliverer] 執行）
 * - Sending --POST 失敗→ Failed(原因)（[MessageDeliverer] 執行）
 * - 任何狀態 --discard→ 移除紀錄（已經送出的 POST 不會取消）
 *
 * @param pendingStore 待送紀錄的儲存。
 * @param keyGenerator 產生每則訊息的 Idempotency-Key。
 * @param deliverer 實際送出紀錄的物件。
 */
internal class MessageOutbox @Inject constructor(
    private val pendingStore: PendingSendLocalDataSource,
    private val keyGenerator: IdempotencyKeyGenerator,
    private val deliverer: MessageDeliverer,
) {
    /** 每送出成功一則就發出一次；訂閱之前送成功的不會收到。 */
    val sentMessages: SharedFlow<SentMessage>
        get() = deliverer.sentMessages

    /**
     * 送一則訊息：建立一筆 Sending 的待送紀錄、開始送出，不等 POST 結束就返回。
     *
     * @param publicId 房間的 public id。
     * @param content 訊息內容，原樣送出。
     * @param ownerUserId 按送出的帳號的 user id。
     */
    suspend fun send(publicId: String, content: String, ownerUserId: Long) {
        // key 在按下送出的當下產生、跟著這筆紀錄走：之後的重送都沿用它，server 才認得出是同一則
        val key = keyGenerator.newKey()
        val pendingSend = PendingSend(
            key = key,
            status = PendingSendStatus.Sending,
            content = content,
            ownerUserId = ownerUserId,
            publicId = publicId,
        )
        pendingStore.add(pendingSend)
        deliverer.launchDeliver(key)
    }

    /**
     * 重送一筆送出失敗的訊息，沿用原本的 key；找不到、或狀態不是 Failed 就什麼都不做。
     *
     * @param key 待送紀錄的 key。
     */
    suspend fun resend(key: String) {
        // 只有 Failed 才重送：Sending 的再送一次會多一個同 key 的 POST，也破壞「一次只送一則」；
        // 檢查和修改是同一步，連點兩下只有一次拿到 true
        if (!pendingStore.markSendingIfFailed(key)) return
        deliverer.launchDeliver(key)
    }

    /**
     * 刪掉一筆待送紀錄；找不到就什麼都不做。
     *
     * @param key 待送紀錄的 key。
     */
    suspend fun discard(key: String) {
        pendingStore.remove(key)
    }

    /**
     * 某間房裡、某個帳號的待送紀錄。
     *
     * @param publicId 房間的 public id。
     * @param userId 目前使用者的 user id；null = 訪客。
     * @return 待送紀錄的 list（舊的在前），每次變動 emit 一次；訪客一律是空的。
     */
    fun pendingSends(publicId: String, userId: Long?): Flow<List<PendingSend>> {
        // 只留這個帳號送的：換帳號後看不到前一個帳號失敗的列，也就按不到重送；訪客（null）一律空
        // （之後換 Room 可改成 DAO 的 WHERE publicId = ? AND ownerUserId = ?）
        return pendingStore.observe(publicId)
            .map { pendingSends ->
                pendingSends.filter { pendingSend -> pendingSend.ownerUserId == userId }
            }
    }
}
