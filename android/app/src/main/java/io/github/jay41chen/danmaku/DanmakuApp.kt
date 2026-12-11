package io.github.jay41chen.danmaku

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.data.local.deleteLegacyAuthFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Application 類別：process 啟動時最先建立，Hilt 的 DI 根元件從這裡產生。
 * 生命週期與 process 相同，App 級的 singleton 都掛在它底下。
 */
@HiltAndroidApp
class DanmakuApp : Application() {
    @Inject
    @field:ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        // 清掉舊版單帳號的 token 檔（不遷移，使用者需重新登入）；背景執行，不擋啟動
        appScope.launch(Dispatchers.IO) { deleteLegacyAuthFile(filesDir) }
    }
}
