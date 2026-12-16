package io.github.jay41chen.danmaku.domain.repository

import kotlinx.coroutines.flow.Flow

interface AppForegroundRepository {
    /** true = app 在前景（整個 process 至少有一個 Activity 是 STARTED）；訂閱時立刻給目前的值。 */
    val isForeground: Flow<Boolean>
}
