package io.github.jay41chen.danmaku.data.local

import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.SendError
import kotlinx.coroutines.flow.Flow

// 待送紀錄（outbox）的儲存；寫入都是 suspend、讀取是 Flow，之後換成 Room DAO 時介面不用改
internal interface PendingSendLocalDataSource {
    // 這間房的待送紀錄（依加入順序，舊的在前）；每次變動 emit 一次完整的 list
    fun observe(publicId: String): Flow<List<PendingSend>>

    suspend fun add(p: PendingSend)

    // 找不到回 null
    suspend fun get(key: String): PendingSend?

    // 把這筆紀錄的狀態改成 Failed(error)；找不到 key 就什麼都不做
    suspend fun markFailed(key: String, error: SendError)

    /**
     * 只有這筆紀錄目前是 Failed 時，才把它改成 Sending；回傳這次有沒有真的改到。
     *
     * 為什麼要合成一個操作：「先查狀態再改」分兩步的話，兩個呼叫（例如連點兩下重送）可能都在對方改之前查到 Failed，
     * 兩邊都以為該送 → 同一個 key 發兩個 POST。檢查和修改在同一個原子步驟裡，就只有一個會拿到 true
     * （compare-and-set，同 AtomicBoolean.compareAndSet）。
     * 目前 app 的 resend 跑在 main thread、記憶體版的 store 也不會真的 suspend，所以這個競爭今天不會發生；
     * 換成會 suspend 的 store（Room 會切 thread）之後才會是真的。
     *
     * 給之後換 Room 的人：用一行 `UPDATE ... SET status = 'sending' WHERE key = :key AND status = 'failed'`，
     * 影響列數 == 1 就是 true；不要寫成先 SELECT 再 UPDATE。
     *
     * @param key 待送紀錄的 key。
     * @return true = 改到了，呼叫端可以開始送；false = 紀錄不存在、或已經是 Sending（不是 Failed），什麼都不做。
     */
    suspend fun markSendingIfFailed(key: String): Boolean

    // 找不到 key 就什麼都不做
    suspend fun remove(key: String)
}
