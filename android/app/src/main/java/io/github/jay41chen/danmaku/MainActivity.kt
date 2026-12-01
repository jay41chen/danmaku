package io.github.jay41chen.danmaku

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import dagger.hilt.android.AndroidEntryPoint
import io.github.jay41chen.danmaku.ui.login.LoginRoute
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme

/**
 * 唯一的 Activity，App 的進入點。
 * 需要 @AndroidEntryPoint：Hilt 才會替它產生注入用的父類別，之後這個 Activity 裡的 ViewModel 才能由 Hilt 注入。
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DanmakuTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    LoginRoute(modifier = Modifier.padding(innerPadding))
                }
            }
        }
    }
}

/** 暫時的佔位畫面，之後換成真正的首頁。 */
@Composable
private fun Placeholder(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text = "Danmaku")
    }
}

@Preview(showBackground = true)
@Composable
private fun PlaceholderPreview() {
    DanmakuTheme {
        Placeholder()
    }
}
