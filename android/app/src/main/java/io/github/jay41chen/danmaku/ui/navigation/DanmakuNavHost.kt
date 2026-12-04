package io.github.jay41chen.danmaku.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.serialization.NavBackStackSerializer
import androidx.navigation3.ui.NavDisplay
import io.github.jay41chen.danmaku.ui.home.HomeRoute
import io.github.jay41chen.danmaku.ui.login.LoginRoute
import io.github.jay41chen.danmaku.ui.session.SessionState

@Composable
fun DanmakuNavHost(
    session: SessionState,
    modifier: Modifier = Modifier,
) {
    // 冷啟動時依 session 決定第一頁（[Home] 或 [Login]）；之後 session 變化不會重建 stack，交給下面的 reconcile
    val backStack = rememberAppBackStack(session.destination())
    // session 改變或畫面重建（旋轉、process death）時，用 reconcile 修正 stack 所在的區域；已經正確就回 null，不動 stack
    LaunchedEffect(session) {
        reconcile(backStack, session)?.let {
            backStack.clear()
            backStack.addAll(it)
        }
    }

    NavDisplay(
        backStack = backStack,
        modifier = modifier,
        // 和 NavDisplay 預設相同；只剩一頁時 NavDisplay 不攔截返回（previousEntries 為空），onBack 不會被呼叫，交給 Activity 結束
        onBack = {
            backStack.removeLastOrNull()
        },
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<AppKey.Home> { HomeRoute() }
            entry<AppKey.Login> { LoginRoute() }
        },
    )
}

@Composable
private fun rememberAppBackStack(initial: AppKey): NavBackStack<AppKey> =
    rememberSerializable(serializer = NavBackStackSerializer(AppKey.serializer())) {
        NavBackStack(initial)
    }

private fun SessionState.destination(): AppKey = when (this) {
    SessionState.LoggedIn -> AppKey.Home
    SessionState.Loading,
    SessionState.LoggedOut -> AppKey.Login
}
