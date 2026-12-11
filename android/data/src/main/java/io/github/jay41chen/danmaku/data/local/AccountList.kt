package io.github.jay41chen.danmaku.data.local

// 帳號清單的規則：清單依「最近使用」排序，第一個就是目前使用中的帳號。
// 都是純函式（不碰 DataStore、不碰 Flow），呼叫端用 AccountLocalDataSource.update { ... } 把它們包起來。

/**
 * 登入成功：把這個帳號放到清單最前面；清單裡原本有同一個 user id 的就先拿掉，不會重複。
 *
 * @param accounts 目前的帳號清單。
 * @param account 剛登入的帳號（含新 token）。
 * @return 新的清單，[account] 在第一個。
 */
internal fun addOrMoveToFront(
    accounts: List<StoredAccount>,
    account: StoredAccount
): List<StoredAccount> {
    // 先用 removeAccount 拿掉舊的同一人，再放到最前面
    return listOf(account) + removeAccount(accounts, account.user.id)
}

/**
 * 切換帳號：把指定 user id 的帳號移到清單最前面，其他帳號的相對順序不變。
 *
 * @param accounts 目前的帳號清單。
 * @param userId 要切過去的 user id。
 * @return 新的清單；清單裡沒有這個 id 就原封不動回傳。
 */
internal fun moveToFront(accounts: List<StoredAccount>, userId: Long): List<StoredAccount> {
    // 找不到就原封不動回傳，不能在找不到時還硬塞一個帳號到最前面
    val target = accounts.firstOrNull { it.user.id == userId } ?: return accounts
    // 用 user id 比對，target 也用 id 拿掉舊位置（同一人的 User 物件不一定 == 相等）
    return listOf(target) + removeAccount(accounts, userId)
}

/**
 * 移除帳號（登出、或 refresh token 被 server 拒絕時）：只移除指定 user id 的帳號，其他帳號順序不變。
 *
 * @param accounts 目前的帳號清單。
 * @param userId 要移除的 user id。
 * @return 新的清單；清單裡沒有這個 id 就原封不動回傳。
 */
internal fun removeAccount(accounts: List<StoredAccount>, userId: Long): List<StoredAccount> {
    // 用 user id 比對，只留下 id 不同的帳號；filter 保持原本順序
    return accounts.filter { it.user.id != userId }
}

/**
 * refresh 成功後換掉某個帳號的 token；順序、user 都不變，其他帳號不動。
 *
 * @param accounts 目前的帳號清單。
 * @param userId 要換 token 的 user id。
 * @param token 新的 token。
 * @return 新的清單；清單裡沒有這個 id 就原封不動回傳（不能把已經被移除的帳號加回去）。
 */
internal fun replaceToken(
    accounts: List<StoredAccount>,
    userId: Long,
    token: AuthToken
): List<StoredAccount> {
    // 找不到就原封不動回傳，避免 refresh 晚到時把已登出的帳號加回去
    if (accounts.none { it.user.id == userId }) {
        return accounts
    }
    // 用 user id 比對，只換符合的那一筆；順序與 user 都保留
    return accounts.map {
        if (it.user.id == userId) StoredAccount(user = it.user, token = token) else it
    }
}
