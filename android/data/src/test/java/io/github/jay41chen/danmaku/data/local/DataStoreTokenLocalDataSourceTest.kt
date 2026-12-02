package io.github.jay41chen.danmaku.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// 真的 Preferences DataStore + 暫存檔（JVM 上就能跑），驗證 DataStoreTokenLocalDataSource 的讀寫與「三個欄位都有才算有 token」
class DataStoreTokenLocalDataSourceTest {
    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val token = AuthToken("access-1", "refresh-1", 1_700_000_000_000L)

    // 檔名必須以 .preferences_pb 結尾，DataStore 才接受
    private fun TestScope.newDataStore(): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = CoroutineScope(backgroundScope.coroutineContext),
            produceFile = { tmpFolder.newFile("auth.preferences_pb") },
        )

    // AuthToken 不是 data class，逐欄位比
    private fun assertSameToken(expected: AuthToken, actual: AuthToken?) {
        assertNotNull(actual)
        assertEquals(expected.accessToken, actual!!.accessToken)
        assertEquals(expected.refreshToken, actual.refreshToken)
        assertEquals(expected.expiresAtMillis, actual.expiresAtMillis)
    }

    // 存了之後 get 拿到同樣的三個值
    @Test
    fun save_thenGet_returnsSameToken() = runTest {
        val source = DataStoreTokenLocalDataSource(newDataStore())

        source.save(token)

        assertSameToken(token, source.get())
    }

    // 存了之後 token Flow 會發出新值
    @Test
    fun save_emitsOnTokenFlow() = runTest {
        val source = DataStoreTokenLocalDataSource(newDataStore())
        assertNull(source.token.first())

        source.save(token)

        assertSameToken(token, source.token.first())
    }

    // clear 之後 get 是 null，token Flow 也發出 null
    @Test
    fun clear_makesGetAndFlowNull() = runTest {
        val source = DataStoreTokenLocalDataSource(newDataStore())
        source.save(token)

        source.clear()

        assertNull(source.get())
        assertNull(source.token.first())
    }

    // 只有部分 key（缺 refresh token）→ 當成未登入；三個欄位缺任何一個都不算有 token
    @Test
    fun partialKeys_getReturnsNull() = runTest {
        val dataStore = newDataStore()
        val source = DataStoreTokenLocalDataSource(dataStore)

        dataStore.edit {
            it[stringPreferencesKey("access_token")] = "access-1"
            it[longPreferencesKey("expires_at")] = 1L
        }

        assertNull(source.get())
    }

    // 缺 expires_at（access + refresh 都在）→ 當成未登入，不能把缺值預設成 0
    @Test
    fun missingExpiresAt_getReturnsNull() = runTest {
        val dataStore = newDataStore()
        val source = DataStoreTokenLocalDataSource(dataStore)

        dataStore.edit {
            it[stringPreferencesKey("access_token")] = "access-1"
            it[stringPreferencesKey("refresh_token")] = "refresh-1"
        }

        assertNull(source.get())
    }

    // 只有 refresh token 也不算
    @Test
    fun onlyRefreshKey_getReturnsNull() = runTest {
        val dataStore = newDataStore()
        val source = DataStoreTokenLocalDataSource(dataStore)

        dataStore.edit { it[stringPreferencesKey("refresh_token")] = "refresh-1" }

        assertNull(source.get())
    }
}
