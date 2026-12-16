package io.github.jay41chen.danmaku

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.jay41chen.danmaku.ui.navigation.DanmakuNavHost
import io.github.jay41chen.danmaku.ui.session.ExpiredLoginSnackbar
import io.github.jay41chen.danmaku.ui.session.SessionState
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme
import io.github.jay41chen.danmaku.ui.wake.WakeGateScreen
import io.github.jay41chen.danmaku.ui.wake.WakeGateState
import io.github.jay41chen.danmaku.ui.wake.WakeGateViewModel

/**
 * 唯一的 Activity，App 的進入點。
 * 需要 @AndroidEntryPoint：Hilt 才會替它產生注入用的父類別，之後這個 Activity 裡的 ViewModel 才能由 Hilt 注入。
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val wakeGateViewModel: WakeGateViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DanmakuTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                val expiredLogin by viewModel.expiredLogin.collectAsStateWithLifecycle()
                // 放在 Scaffold 外、閘門和 NavHost 切換之外，任何畫面都會顯示；整個 app 只用這一處
                ExpiredLoginSnackbar(
                    notice = expiredLogin,
                    snackbarHostState = snackbarHostState,
                    onShown = viewModel::onExpiredLoginShown,
                )
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                ) { innerPadding ->
                    val session by viewModel.session.collectAsStateWithLifecycle()
                    val wakeState by wakeGateViewModel.state.collectAsStateWithLifecycle()
                    val hasBeenReady by wakeGateViewModel.hasBeenReady.collectAsStateWithLifecycle()
                    Box(modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding)) {
                        // 閘門放最外層：server 還沒醒時，Home、房間列表、WebSocket 各自吃自己的 timeout，
                        // 畫面會出現零散的錯誤；改成這裡統一顯示一個狀態，Ready 之後才走原本的流程
                        // 第一次 Ready 之前：閘門「取代」內容，NavHost 不會被組合
                        if (!hasBeenReady && wakeState != WakeGateState.Ready) {
                            WakeGateScreen(state = wakeState, onRetry = wakeGateViewModel::retry)
                        } else {
                            // 曾經 Ready 之後內容一直留在組合裡：背景重檢時閘門只是蓋上去，back stack 和房間不會被拆掉
                            when (session) {
                                SessionState.Loading -> Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator()
                                }

                                else -> DanmakuNavHost(session = session)
                            }
                            // 靜默期（Checking 且沒文字）不蓋，server 醒著就完全無感；要蓋時：background 負責視覺上蓋住；有 pointer input 的最上層 sibling 會獨占 hit test，下層收不到觸控；不 consume，避免取消 overlay 裡 Retry 的點擊
                            val gate = wakeState
                            val showOverlay = gate == WakeGateState.Failed ||
                                (gate is WakeGateState.Checking && gate.showText)
                            if (showOverlay) {
                                WakeGateScreen(
                                    state = wakeState,
                                    onRetry = wakeGateViewModel::retry,
                                    modifier = Modifier
                                        .background(MaterialTheme.colorScheme.background)
                                        .pointerInput(Unit) {},
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
