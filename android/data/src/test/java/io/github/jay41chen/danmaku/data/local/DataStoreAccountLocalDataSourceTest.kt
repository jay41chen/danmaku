package io.github.jay41chen.danmaku.data.local

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

// 真的 DataStore + 暫存檔（JVM 上就能跑），驗證 JSON 存檔格式、讀寫、壞檔 → 空清單，
// 以及「記憶體是唯一真相、磁碟只是備份」的行為：載入失敗 / 寫檔失敗都不丟例外、update 會等載入完、併發 update 不丟資料
@OptIn(ExperimentalCoroutinesApi::class)
class DataStoreAccountLocalDataSourceTest {
    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val file get() = File(tmpFolder.root, "accounts.json")

    // 包一層真的 DataStore，讓測試能在讀 / 寫的時候注入失敗，或把讀 / 寫卡住
    private class FlakyDataStore(private val delegate: DataStore<List<StoredAccount>>) :
        DataStore<List<StoredAccount>> {
        @Volatile
        var readError: IOException? = null

        @Volatile
        var writeError: IOException? = null

        // 不是 null 時，讀會等到它完成才開始（模擬磁碟還沒讀完）
        @Volatile
        var readGate: CompletableDeferred<Unit>? = null

        // 不是 null 時，寫會等到它完成才開始（模擬磁碟很慢）
        @Volatile
        var writeGate: CompletableDeferred<Unit>? = null

        override val data: Flow<List<StoredAccount>> = flow {
            readGate?.await()
            readError?.let { throw it }
            emitAll(delegate.data)
        }

        override suspend fun updateData(transform: suspend (List<StoredAccount>) -> List<StoredAccount>): List<StoredAccount> {
            writeGate?.await()
            writeError?.let { throw it }
            return delegate.updateData(transform)
        }
    }

    // 一個「app 行程」：自己的 DataStore scope，關掉之後同一個檔案才能再開第二個 DataStore（模擬重開 app）
    private inner class Env(scope: TestScope) {
        private val storeJob = Job(scope.backgroundScope.coroutineContext[Job])
        val store = FlakyDataStore(
            DataStoreFactory.create(
                serializer = AccountListSerializer,
                corruptionHandler = ReplaceFileCorruptionHandler { emptyList() },
                scope = CoroutineScope(scope.backgroundScope.coroutineContext + storeJob),
                produceFile = { file },
            )
        )

        // load 跑在 StandardTestDispatcher 上：沒推進之前不會載入，才能測「載入完成前」
        val source = DataStoreAccountLocalDataSource(
            dataStore = store,
            scope = scope.backgroundScope,
            ioDispatcher = StandardTestDispatcher(scope.testScheduler),
        )

        suspend fun close() = storeJob.cancelAndJoin()
    }

    @Test
    fun empty_currentIsNull() = runTest {
        val source = Env(this).source
        assertNull(source.current())
        assertEquals(emptyList<String>(), source.accounts.first().summary())
    }

    @Test
    fun update_thenRead_roundTripsUserAndToken() = runTest {
        val source = Env(this).source

        source.update { listOf(account(1, expiresAtMillis = 123L), account(2)) }

        assertEquals(listOf("1:a1", "2:a2"), source.accounts.first().summary())
        val current = source.current()!!
        assertEquals("user1", current.user.username)
        assertEquals("r1", current.token.refreshToken)
        assertEquals(123L, current.token.expiresAtMillis)
        assertEquals(2L, source.get(2)!!.user.id)
        assertNull(source.get(99))
    }

    @Test
    fun corruptedFile_readsAsEmptyList() = runTest {
        file.apply { parentFile.mkdirs(); writeText("not json {{{") }
        val source = Env(this).source
        assertNull(source.current())
    }

    // 壞檔的 CorruptionException 不能帶 token：kotlinx 的錯誤訊息會引用一段輸入 JSON
    @Test
    fun corruptedFile_exceptionDoesNotLeakTokenFragments() = runTest {
        // 缺 expiresAtMillis（必填）→ MissingFieldException，它的訊息不引用輸入，所以這個測試真正守住的是 cause 那行：
        // 若 CorruptionException 掛上原例外（cause），這裡就會紅；message 那行在這個輸入下本來就不會含 SECRET，只是順便檢查
        val corrupted = """{"accounts":[{"userId":1,"username":"a","accessToken":"SECRET-ACCESS-xyz","refreshToken":"SECRET-REFRESH-xyz"}]}"""
        try {
            AccountListSerializer.readFrom(corrupted.byteInputStream())
            fail("應該丟 CorruptionException")
        } catch (e: CorruptionException) {
            assertNull(e.cause)
            assertFalse(e.message!!.contains("SECRET"))
        }
    }

    // 截斷的 JSON → JsonDecodingException，訊息會引用一段輸入（含 token）；這裡確認包成 CorruptionException 後 cause 與 message 都不帶 token
    @Test
    fun truncatedFile_exceptionDoesNotLeakTokenFragments() = runTest {
        val truncated = """{"accounts":[{"accessToken":"SECRET-ACCESS-xyz","""
        try {
            AccountListSerializer.readFrom(truncated.byteInputStream())
            fail("應該丟 CorruptionException")
        } catch (e: CorruptionException) {
            assertNull(e.cause)
            assertFalse(e.message!!.contains("SECRET"))
        }
    }

    @Test
    fun deleteLegacyAuthFile_alsoDeletesTmpFile() {
        val dir = File(tmpFolder.root, "datastore").apply { mkdirs() }
        val main = File(dir, "auth.preferences_pb").apply { writeText("x") }
        val tmp = File(dir, "auth.preferences_pb.tmp").apply { writeText("x") }

        deleteLegacyAuthFile(tmpFolder.root)

        assertFalse(main.exists())
        assertFalse(tmp.exists())
    }

    // 載入失敗（IOException）：當成空清單，不丟例外；之後 update 照常運作
    @Test
    fun loadFails_startsEmpty_doesNotThrow() = runTest {
        val env = Env(this)
        env.store.readError = IOException("disk read")

        assertNull(env.source.current())
        assertEquals(emptyList<String>(), env.source.accounts.first().summary())

        env.source.update { listOf(account(1)) }
        assertEquals(listOf("1:a1"), env.source.accounts.first().summary())
    }

    // 寫檔失敗：記憶體照樣更新、不丟例外；磁碟沒變；之後寫檔恢復，下一次 update 會把最新的狀態寫進去
    @Test
    fun persistFails_memoryUpdated_doesNotThrow() = runTest {
        val env = Env(this)
        env.store.writeError = IOException("disk full")

        env.source.update { listOf(account(1)) }

        assertEquals(listOf("1:a1"), env.source.accounts.first().summary())
        assertFalse(file.exists() && file.readText().contains("user1"))

        env.store.writeError = null
        env.source.update { it + account(2) }
        env.close()
        val reopened = Env(this).source
        assertEquals(listOf("1:a1", "2:a2"), reopened.accounts.first().summary())
    }

    // 載入完成前呼叫 update：要等載入完再套用 transform，不能套在空清單上、也不能被之後載入的結果蓋掉
    @Test
    fun updateBeforeLoadCompletes_waitsAndIsNotLost() = runTest {
        val first = Env(this)
        first.source.update { listOf(account(1)) }
        first.close()

        val env = Env(this)
        val gate = CompletableDeferred<Unit>()
        env.store.readGate = gate
        val updateJob = launch { env.source.update { listOf(account(2)) + it } }
        runCurrent()
        assertTrue("update 應該還在等載入", updateJob.isActive)

        gate.complete(Unit)
        updateJob.join()

        assertEquals(listOf("2:a2", "1:a1"), env.source.accounts.first().summary())
        env.close()
        assertEquals(listOf("2:a2", "1:a1"), Env(this).source.accounts.first().summary())
    }

    // 兩個併發的 update 都套用到記憶體，磁碟最後是最終狀態（後寫的一定是最新的快照）
    @Test
    fun concurrentUpdates_bothApplied_diskEndsWithFinalState() = runTest {
        val env = Env(this)
        env.source.update { emptyList() } // 先等載入完成
        val writeGate = CompletableDeferred<Unit>()
        env.store.writeGate = writeGate

        val a = launch { env.source.update { it + account(1) } }
        runCurrent() // A 已套用到記憶體，卡在寫檔
        val b = launch { env.source.update { it + account(2) } }
        runCurrent() // B 已套用到記憶體，在等寫檔的鎖

        assertEquals(listOf("1:a1", "2:a2"), env.source.accounts.first().summary())

        env.store.writeGate = null
        writeGate.complete(Unit)
        a.join()
        b.join()

        env.close()
        assertEquals(listOf("1:a1", "2:a2"), Env(this).source.accounts.first().summary())
    }

    // 重開 app：從磁碟讀回之前存的帳號與 token
    @Test
    fun reload_returnsWhatWasPersisted() = runTest {
        val first = Env(this)
        first.source.update { listOf(account(1, expiresAtMillis = 123L), account(2)) }
        first.source.update { it.filter { a -> a.user.id != 2L } + account(3) }
        first.close()

        val reopened = Env(this).source

        assertEquals(listOf("1:a1", "3:a3"), reopened.accounts.first().summary())
        assertEquals(123L, reopened.current()!!.token.expiresAtMillis)
    }
}
