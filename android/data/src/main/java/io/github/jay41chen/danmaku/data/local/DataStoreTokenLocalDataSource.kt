package io.github.jay41chen.danmaku.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import javax.inject.Inject

// token 存在磁碟上的 DataStore，重開 app 還在；檔案在 app 私有目錄，manifest 關掉備份所以不會被雲端備份帶走。
// access、refresh、expires_at 都有才算有 token：edit 是一次寫入，缺欄位只會來自檔案損壞 → 當成未登入
internal class DataStoreTokenLocalDataSource @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) : TokenLocalDataSource {

    private object Keys {
        val ACCESS = stringPreferencesKey("access_token")
        val REFRESH = stringPreferencesKey("refresh_token")
        val EXPIRES_AT = longPreferencesKey("expires_at")
    }

    override val token: Flow<AuthToken?> = dataStore.data.map { prefs ->
        val access = prefs[Keys.ACCESS]
        val refresh = prefs[Keys.REFRESH]
        val expiresAt = prefs[Keys.EXPIRES_AT]
        if (access == null || refresh == null || expiresAt == null) {
            return@map null
        }
        AuthToken(access, refresh, expiresAt)
    }

    override suspend fun save(token: AuthToken) {
        dataStore.edit {
            it[Keys.ACCESS] = token.accessToken
            it[Keys.REFRESH] = token.refreshToken
            it[Keys.EXPIRES_AT] = token.expiresAtMillis
        }
    }

    override suspend fun get(): AuthToken? {
        return token.firstOrNull()
    }

    // 登出時移除 token 的 key（不用 prefs.clear()：之後這個 DataStore 若多存別的設定不會被誤刪）
    override suspend fun clear() {
        dataStore.edit {
            it.remove(Keys.ACCESS)
            it.remove(Keys.REFRESH)
            it.remove(Keys.EXPIRES_AT)
        }
    }
}
