package io.github.jay41chen.danmaku.data.local

import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.SendError
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

// 待送紀錄只放記憶體：app 被殺掉就沒了（之後換成 Room 才會留下來）。
// 必須 @Singleton：MessageOutbox 寫入、MessageDeliverer 讀取，兩邊要是同一份，不然紀錄找不到、訊息不會送
@Singleton
internal class InMemoryPendingSendLocalDataSource @Inject constructor() : PendingSendLocalDataSource {
    private val state = MutableStateFlow<List<PendingSend>>(emptyList())

    override fun observe(publicId: String): Flow<List<PendingSend>> =
        state.map { list -> list.filter { it.publicId == publicId } }

    override suspend fun add(p: PendingSend) {
        state.update { it + p }
    }

    override suspend fun get(key: String): PendingSend? = state.value.firstOrNull { it.key == key }

    override suspend fun markFailed(key: String, error: SendError) {
        val status = PendingSendStatus.Failed(error)
        state.update { list -> list.map { if (it.key == key) it.copy(status = status) else it } }
    }

    override suspend fun markSendingIfFailed(key: String): Boolean {
        var changed = false
        // 檢查和修改都在同一個 update 的 lambda 裡，所以是原子的
        state.update { list ->
            // update 在跟別人搶的時候會重跑 lambda，每次重跑先歸零，只算最後成功的那一次（同 RoomViewModel.dispatch 的 commandsToRun 用 = 不用 +=）
            changed = false
            list.map {
                if (it.key == key && it.status is PendingSendStatus.Failed) {
                    changed = true
                    it.copy(status = PendingSendStatus.Sending)
                } else it
            }
        }
        return changed
    }

    override suspend fun remove(key: String) {
        state.update { list -> list.filterNot { it.key == key } }
    }
}
