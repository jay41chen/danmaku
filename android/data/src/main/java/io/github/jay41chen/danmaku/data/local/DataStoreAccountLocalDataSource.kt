package io.github.jay41chen.danmaku.data.local

import android.util.Log
import androidx.datastore.core.DataStore
import io.github.jay41chen.danmaku.data.di.ApplicationScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AccountLocalDataSource"

// 帳號清單：記憶體是唯一的真相，磁碟（DataStore 的 accounts.json）只是 write-through 備份，重開 app 時才讀回來。
// 檔案在 app 私有目錄，manifest 關掉備份所以不會被雲端備份帶走。
// 登入 / 切換 / refresh 都只看記憶體，磁碟讀寫失敗不會影響它們，也不會丟 IOException 出去。
// 這裡只負責讀寫，不含規則（誰排第一、怎麼移除都在 AccountList.kt）
// 必須 @Singleton：記憶體狀態是全 app 唯一的一份，多個 instance 會各有各的清單
@Singleton
internal class DataStoreAccountLocalDataSource(
    private val dataStore: DataStore<List<StoredAccount>>,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) : AccountLocalDataSource {

    @Inject
    constructor(
        dataStore: DataStore<List<StoredAccount>>,
        @ApplicationScope scope: CoroutineScope,
    ) : this(dataStore, scope, Dispatchers.IO)

    // null = 還在從磁碟載入；載入完成後永遠不會再變回 null
    private val state = MutableStateFlow<List<StoredAccount>?>(null)

    // 寫檔一次一個：搭配「寫的永遠是最新的記憶體快照」，最後一次寫入一定是最新的狀態
    private val writeMutex = Mutex()

    init {
        scope.launch(ioDispatcher) {
            val loaded = try {
                dataStore.data.first()
            } catch (e: IOException) {
                // 讀不到就當成沒有帳號（使用者要重新登入），不能 crash；損毀的檔案已由 DataStore 的 corruptionHandler 換成空清單
                Log.w(TAG, "load accounts failed, start with empty list", e)
                emptyList()
            }
            state.compareAndSet(null, loaded)
        }
    }

    // 載入完成前不會發出任何值（Home / MainViewModel 會停在 Loading），不會先閃一下「沒有帳號」
    override val accounts: Flow<List<StoredAccount>> = state.filterNotNull()

    override val current: Flow<StoredAccount?> = accounts.map { it.firstOrNull() }

    override suspend fun current(): StoredAccount? = current.first()

    override suspend fun get(userId: Long): StoredAccount? =
        accounts.first().firstOrNull { it.user.id == userId }

    override suspend fun update(transform: (List<StoredAccount>) -> List<StoredAccount>) {
        // 先等載入完：否則 transform 會套在「還沒載入」的空狀態上，之後載入的結果又蓋掉它
        accounts.first()
        // 原子地套用在記憶體；這一步完成就算 update 成功，磁碟寫不寫得成都不影響
        state.update { transform(it.orEmpty()) }
        writeMutex.withLock {
            // 在鎖裡才讀記憶體：寫的是「現在最新」的快照，不是這次 update 當下的；
            // 兩個 update 併發時，後拿到鎖的那個會把兩次的結果都寫進去
            val snapshot = state.value.orEmpty()
            try {
                dataStore.updateData { snapshot }
            } catch (e: IOException) {
                // 接受的風險：寫檔失敗（或之後 process 被殺掉）時，如果這次是 refresh 輪替了 refresh token，磁碟還留著舊的，
                // 下次開 app 用它 refresh 會被 server 當成 duplicate use；跟 ADR 0025 接受的風險相同
                Log.w(TAG, "persist accounts failed, in-memory state is kept", e)
            }
        }
    }
}
