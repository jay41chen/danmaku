package io.github.jay41chen.danmaku.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.serialization.NavBackStackSerializer
import androidx.navigation3.ui.NavDisplay
import io.github.jay41chen.danmaku.ui.createroom.CreateRoomRoute
import io.github.jay41chen.danmaku.ui.home.HomeRoute
import io.github.jay41chen.danmaku.ui.login.LoginRoute
import io.github.jay41chen.danmaku.ui.room.RoomRoute
import io.github.jay41chen.danmaku.ui.session.SessionState

@Composable
fun DanmakuNavHost(
    session: SessionState,
    modifier: Modifier = Modifier,
) {
    // state：永遠從 Home 開始（訪客可瀏覽）；之後的變化都經過 onEvent
    val backStack = rememberAppBackStack(AppKey.Home)
    // entry 只在 back stack 變時重建；Home 的按鈕 lambda 會活過 session 變化，所以 reduce 要在呼叫時讀最新的 session
    val currentSession by rememberUpdatedState(session)

    // 唯一寫入口：所有導航事件交給 reduce 算新的 stack，null 就不動（規則見 NavReducer.kt）
    fun onEvent(event: NavEvent) {
        reduce(backStack, currentSession, event)?.let {
            backStack.clear()
            backStack.addAll(it)
        }
    }

    // session 改變或畫面重建（旋轉、process death）時送 SessionChanged，檢查 stack 和登入狀態是否一致
    LaunchedEffect(session) { onEvent(NavEvent.SessionChanged(session)) }

    // render：NavDisplay 依 backStack 畫畫面；每種 key 畫成什麼見 appEntries
    NavDisplay(
        backStack = backStack,
        modifier = modifier,
        // 系統返回；只剩一頁時 NavDisplay 不攔截（previousEntries 為空），交給 Activity 結束
        onBack = { onEvent(NavEvent.Back) },
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider { appEntries(::onEvent) },
    )
}

// render：每種 key 畫成什麼畫面。刻意只拿得到 onEvent、拿不到 backStack，畫面只能送事件，不能繞過 reduce 直接改 stack
private fun EntryProviderScope<AppKey>.appEntries(onEvent: (NavEvent) -> Unit) {
    // 登入頁：登入成功時送 LoginSucceeded，去向（redirectTo）由 reducer 決定，這裡不需要
    entry<AppKey.Login> {
        LoginRoute(
            onBack = { onEvent(NavEvent.Back) },
            onLoginSucceeded = { onEvent(NavEvent.LoginSucceeded) },
        )
    }
    entry<AppKey.Home> {
        HomeRoute(
            onRoomClick = { id -> onEvent(NavEvent.OpenRoom(id)) },
            onCreateRoomClick = { onEvent(NavEvent.OpenCreateRoom) },
            onLoginClick = { onEvent(NavEvent.OpenLogin) },
            onAddAccount = { onEvent(NavEvent.OpenLogin) },
        )
    }
    entry<AppKey.Room> { key ->
        RoomRoute(
            key.publicId,
            onBack = { onEvent(NavEvent.Back) },
            onLoginClick = { onEvent(NavEvent.OpenLogin) },
        )
    }
    entry<AppKey.CreateRoom> {
        CreateRoomRoute(
            onBack = { onEvent(NavEvent.Back) },
            onCreated = { id -> onEvent(NavEvent.RoomCreated(id)) },
        )
    }
}

@Composable
private fun rememberAppBackStack(initial: AppKey): NavBackStack<AppKey> =
    rememberSerializable(serializer = NavBackStackSerializer(AppKey.serializer())) {
        NavBackStack(initial)
    }
