package io.github.jay41chen.danmaku.data.local

import kotlinx.coroutines.flow.Flow

internal interface AccountLocalDataSource {
    // 所有已登入的帳號，最近使用的在最前面；登入、切換、refresh、登出時會發出新值
    val accounts: Flow<List<StoredAccount>>

    // 目前使用中的帳號 = 清單第一個；沒有帳號是 null（用它決定顯示 Login 或 Home）
    val current: Flow<StoredAccount?>

    suspend fun current(): StoredAccount?

    suspend fun get(userId: Long): StoredAccount?

    // 讀出清單、套用 transform、寫回，是一次原子的操作；這裡不含任何規則，規則由呼叫端傳 AccountList.kt 的函式進來
    suspend fun update(transform: (List<StoredAccount>) -> List<StoredAccount>)
}
