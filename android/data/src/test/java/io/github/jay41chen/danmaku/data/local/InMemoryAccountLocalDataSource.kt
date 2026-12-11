package io.github.jay41chen.danmaku.data.local

import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map

// 測試用的 fake：帳號清單只放記憶體、不碰磁碟，不走 DI；update 跟真的一樣原子地套用呼叫端傳進來的 transform（MutableStateFlow.update），不含任何規則
internal class InMemoryAccountLocalDataSource : AccountLocalDataSource {
    private val _accounts = MutableStateFlow<List<StoredAccount>>(emptyList())

    override val accounts: Flow<List<StoredAccount>> = _accounts

    override val current: Flow<StoredAccount?> = accounts.map { it.firstOrNull() }

    override suspend fun current(): StoredAccount? = current.first()

    override suspend fun get(userId: Long): StoredAccount? =
        accounts.first().firstOrNull { it.user.id == userId }

    override suspend fun update(transform: (List<StoredAccount>) -> List<StoredAccount>) {
        _accounts.update(transform)
    }

    // 測試設定初始狀態用
    fun set(vararg accounts: StoredAccount) {
        _accounts.value = accounts.toList()
    }

    // 目前清單
    val snapshot: List<StoredAccount> get() = _accounts.value
}

// 測試用：快速組出一個帳號；預設 access = "a$id"、refresh = "r$id"
internal fun account(
    id: Long,
    access: String = "a$id",
    refresh: String = "r$id",
    expiresAtMillis: Long = 0L,
) = StoredAccount(User(id, "user$id"), AuthToken(access, refresh, expiresAtMillis))

// 測試用：把清單縮成 "id:accessToken"，StoredAccount / AuthToken 不是 data class，不能直接比
internal fun List<StoredAccount>.summary(): List<String> = map { "${it.user.id}:${it.token.accessToken}" }
