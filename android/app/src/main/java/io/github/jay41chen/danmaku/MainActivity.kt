package io.github.jay41chen.danmaku

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.jay41chen.danmaku.ui.navigation.DanmakuNavHost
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
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    val session by viewModel.session.collectAsStateWithLifecycle()
                    val wakeState by wakeGateViewModel.state.collectAsStateWithLifecycle()
                    Box(modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding)) {
                        // 閘門放最外層：server 還沒醒時，Home、房間列表、WebSocket 各自吃自己的 timeout，
                        // 畫面會出現零散的錯誤；改成這裡統一顯示一個狀態，Ready 之後才走原本的流程
                        if (wakeState != WakeGateState.Ready) {
                            WakeGateScreen(state = wakeState, onRetry = wakeGateViewModel::retry)
                        } else {
                            when (session) {
                                SessionState.Loading -> Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator()
                                }

                                else -> DanmakuNavHost(session = session)
                            }
                        }
                    }
                }
            }
        }
    }
}
