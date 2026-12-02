package io.github.jay41chen.danmaku

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.jay41chen.danmaku.ui.login.LoginRoute
import io.github.jay41chen.danmaku.ui.navigation.DanmakuNavHost
import io.github.jay41chen.danmaku.ui.session.SessionState
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme

/**
 * 唯一的 Activity，App 的進入點。
 * 需要 @AndroidEntryPoint：Hilt 才會替它產生注入用的父類別，之後這個 Activity 裡的 ViewModel 才能由 Hilt 注入。
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DanmakuTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    val session by viewModel.session.collectAsStateWithLifecycle()
                    Box(modifier = Modifier.padding(innerPadding)) {
                        when (session) {
                            SessionState.Loading -> Box(
                                modifier = Modifier
                                   
                                    .fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }

                            SessionState.LoggedOut -> LoginRoute()
                            SessionState.LoggedIn -> DanmakuNavHost()
                        }
                    }
                }
            }
        }
    }
}
