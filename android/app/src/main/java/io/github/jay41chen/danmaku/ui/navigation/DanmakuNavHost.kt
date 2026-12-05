package io.github.jay41chen.danmaku.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
    // state：冷啟動時依 session 決定第一頁（[Home] 或 [Login]）；之後的變化都經過 onEvent
    val backStack = rememberAppBackStack(session.destination())

    // 唯一寫入口：所有導航事件交給 reduce 算新的 stack，null 就不動（規則見 NavReducer.kt）
    fun onEvent(event: NavEvent) {
        reduce(backStack, event)?.let {
            backStack.clear()
            backStack.addAll(it)
        }
    }

    // session 改變或畫面重建（旋轉、process death）時送 SessionChanged，檢查 stack 所在的區域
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
    // 登出區
    entry<AppKey.Login> { LoginRoute() }
    // 登入區
    entry<AppKey.Home> {
        HomeRoute(
            onRoomClick = { id -> onEvent(NavEvent.OpenRoom(id)) },
            onCreateRoomClick = { onEvent(NavEvent.OpenCreateRoom) },
        )
    }
    entry<AppKey.Room> { key -> RoomRoute(key.publicId, onBack = { onEvent(NavEvent.Back) }) }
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

private fun SessionState.destination(): AppKey = when (this) {
    SessionState.LoggedIn -> AppKey.Home
    SessionState.Loading,
    SessionState.LoggedOut -> AppKey.Login
}
