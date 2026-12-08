package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.Message

// 畫面最多保留的訊息數；超過就丟掉最舊的（id 最小的）
internal const val MAX_MESSAGES = 500

// 合併兩份訊息：依 id 去重（同 id 以 incoming 為準）、依 id 由小到大排序、只留最新 MAX_MESSAGES 則
internal fun mergeMessages(current: List<Message>, incoming: List<Message>): List<Message> {
    val mergedMessages =
        (current.associateBy { msg -> msg.id } + incoming.associateBy { msg -> msg.id })
            .values
            .sortedBy { msg -> msg.id }
            .takeLast(MAX_MESSAGES)
    return mergedMessages
}
