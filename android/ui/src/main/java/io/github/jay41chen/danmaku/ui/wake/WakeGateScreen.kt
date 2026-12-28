package io.github.jay41chen.danmaku.ui.wake

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.ui.R

// 啟動閘門畫面；Ready 時由呼叫端不渲染這個 composable
@Composable
fun WakeGateScreen(
    state: WakeGateState,
    onIntent: (WakeGateIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (state) {
            // 安靜期：什麼都不畫
            is WakeGateState.Checking -> if (state.showText) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp),
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = stringResource(R.string.wake_checking),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    // [免費方案] 冷啟動說明文案
                    Text(
                        text = stringResource(R.string.wake_checking_free_tier_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            WakeGateState.Failed -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                Text(
                    text = stringResource(R.string.wake_failed),
                    style = MaterialTheme.typography.titleMedium,
                )
                Button(onClick = { onIntent(WakeGateIntent.RetryClicked) }) {
                    Text(stringResource(R.string.wake_retry))
                }
            }

            WakeGateState.Ready -> Unit
        }
    }
}
