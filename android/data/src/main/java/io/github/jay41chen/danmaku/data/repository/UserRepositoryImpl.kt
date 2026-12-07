package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject

// 「目前登入者」的 single source of truth，所以必須是 @Singleton（綁定在 DataModule）；
// 狀態由登入狀態推導，登出再登入帳號相關狀態自動重置（ADR 0028 / U）
internal class UserRepositoryImpl @Inject constructor(
    private val authRepository: AuthRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
) : UserRepository {
    private val retryCount = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val _currentUser =
        combine(
            authRepository.isLoggedIn.distinctUntilChanged(),
            retryCount,
            // retryCount 只是為了讓 combine 再發出一次（retry 觸發器），它的值不會被使用
        ) { loggedIn, _ -> loggedIn }
            .flatMapLatest { loggedIn ->
                flow {
                    if (loggedIn) {
                        emit(CurrentUser.Loading)
                        emit(
                            when (val result = authRepository.me()) {
                                is ApiResult.Failure -> CurrentUser.Failed(result.error)
                                is ApiResult.Success -> CurrentUser.Loaded(result.value)
                            }
                        )
                    } else {
                        emit(CurrentUser.Guest)
                    }
                }
            }.shareIn(
                scope = scope,
                started = SharingStarted.Lazily,
                replay = 1,
            )

    override val currentUser: Flow<CurrentUser> = _currentUser

    // 只有 Failed 才會觸發重新抓 /me；其他狀態（Loading / Loaded / Guest）一律不做事
    override fun retry() {
        if (_currentUser.replayCache.lastOrNull() is CurrentUser.Failed) {
            retryCount.update { it + 1 }
        }
    }
}
