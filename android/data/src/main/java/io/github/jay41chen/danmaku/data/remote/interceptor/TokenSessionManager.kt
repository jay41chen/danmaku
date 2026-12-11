package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.AccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.removeAccount
import io.github.jay41chen.danmaku.data.local.replaceToken
import io.github.jay41chen.danmaku.data.remote.TokenApi
import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.data.remote.dto.toAuthToken
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

// 換 access token 的唯一入口：UnauthorizedRetryInterceptor（收到 401）和 AccessTokenInterceptor（快過期）共用；
// @Singleton：全 app 只有一把鎖，同一時間只會有一個 /refresh（Q787：同一個 refresh token 用兩次會被 server 當成盜用、全部撤銷）
@Singleton
internal class TokenSessionManager @Inject constructor(
    private val tokenApi: TokenApi,
    private val localSource: AccountLocalDataSource,
    private val clock: Clock,
) {
    private val mutex = Mutex()

    // 登出目前使用中的帳號（只有這一個，其他帳號不動）：先從本機移除，再作廢 server 上的 refresh token
    // 跟 refresh() 拿同一把 mutex：等正在跑的 refresh 存完新 token 才讀，避免移除之後又被寫回來（Q803）
    // server 失敗（500 / 503 / 沒網路）本機照樣移除（Q802）
    suspend fun logout() {
        mutex.withLock {
            val account = localSource.current() ?: return@withLock
            // 記得先清再打API，萬一遇到API error，至少本機資料已經清除
            // update 不會丟 IOException（磁碟寫檔失敗由資料源吞掉，記憶體照樣移除），所以一定會接著作廢 server 上的 refresh token
            localSource.update { removeAccount(it, account.user.id) }
            tokenApi.logout(RefreshRequest(account.token.refreshToken))
        }
    }

    /**
     * 換某個帳號的 access token；同一時間只會有一個 /refresh（跟 [logout] 共用同一把 mutex）。
     *
     * @param userId 要換 token 的帳號（不一定是目前使用中的）。
     * @param failedAccessToken 呼叫端用來失敗（401）或快過期的那個 access token，用來判斷是不是已經有人換過了。
     * @return 這個帳號可用的 token（可能是剛換到的，也可能是別人已經換好的）；帳號不存在、被 server 拒絕、或暫時換不到時回 null。
     */
    suspend fun refresh(userId: Long, failedAccessToken: String): AuthToken? {
        // 整段都在鎖裡：同一時間只有一個 /refresh；同一個 refresh token 用兩次會被 server 當成盜用、撤銷全部
        return mutex.withLock {
            // 先確認帳號還在：等鎖的期間可能已經登出，這時不能加回去，也不用重試
            val account = localSource.get(userId) ?: return@withLock null
            // 比對 access token：等鎖的期間有人換過了就直接用，不打第二次 /refresh
            if (account.token.accessToken != failedAccessToken) return@withLock account.token

            // 要送的是這個帳號的 refresh token，不是失敗的 access token
            when (val result = tokenApi.refresh(RefreshRequest(account.token.refreshToken))) {
                is ApiResult.Success -> {
                    val newToken = result.value.toAuthToken(clock)
                    // 只更新這個 userId：它不一定是目前使用中的帳號，其他帳號不動
                    // update 不會丟 IOException；磁碟寫檔失敗時只有記憶體是新 token，資料源有註明這個接受的風險（ADR 0025）
                    localSource.update { replaceToken(it, userId, newToken) }
                    newToken
                }

                is ApiResult.Failure -> {
                    // 只有 Unauthorized（refresh token 失效）才移除這個帳號；網路 / 5xx 等暫時性錯誤不能把使用者登出
                    if (result.error == ApiError.Unauthorized) {
                        localSource.update { removeAccount(it, userId) }
                    }
                    null
                }
            }
        }
    }
}
