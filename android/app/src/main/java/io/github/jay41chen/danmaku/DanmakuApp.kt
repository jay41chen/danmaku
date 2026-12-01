package io.github.jay41chen.danmaku

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/**
 * Application 類別：process 啟動時最先建立，Hilt 的 DI 根元件從這裡產生。
 * 生命週期與 process 相同，App 級的 singleton 都掛在它底下。
 */
@HiltAndroidApp
class DanmakuApp : Application()
