package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.Message

// 畫面最多保留的訊息數；超過就丟掉最舊的（id 最小的）
internal const val MAX_MESSAGES = 500

// 載入過更舊的訊息後、回到最新一則之前，最多保留的訊息數
internal const val MAX_MESSAGES_WITH_OLDER = 2000

// 合併兩份訊息：依 id 去重（同 id 以 incoming 為準）、依 id 由小到大排序、只留最新 limit 則
internal fun mergeMessages(
    current: List<Message>,
    incoming: List<Message>,
    limit: Int = MAX_MESSAGES,
): List<Message> {
    val mergedMessages =
        (current.associateBy { msg -> msg.id } + incoming.associateBy { msg -> msg.id })
            .values
            .sortedBy { msg -> msg.id }
            .takeLast(limit)
    return mergedMessages
}

/**
 * 以重抓的歷史為準重建訊息 list：重抓的全部放進來，再補上畫面上「這份歷史無法判斷」的訊息與自己的訊息。
 *
 * @param displayed 目前畫面上的訊息。
 * @param refetched 重抓回來的歷史；順序不拘（server 給的是新的在前）。
 * @param selfId 目前使用者的 user id；null = 訪客或還不知道。
 * @return 依 id 由小到大；同 id 以 [refetched] 為準。
 */
internal fun rebuildFromRefetched(
    displayed: List<Message>,
    refetched: List<Message>,
    selfId: Long?,
): List<Message> {
    val msgs = mutableListOf<Message>().also {
        // 以網路來的為主
        it.addAll(refetched)
    }.also {
        // 沒有範圍可以比，畫面上的全部留著
        if (refetched.isEmpty()) {
            it.addAll(displayed)
            return@also
        }
        val min = refetched.minOf { msg -> msg.id }
        val max = refetched.maxOf { msg -> msg.id }
        // 同 id 已經在 remote 裡，用 remote 的版本；用 id 比，不比整個 Message：本地與 server 的副本其他欄位可能不同
        val refetchedIds = refetched.map { msg -> msg.id }.toSet()
        for (msg in displayed) {
            if (
                msg.id !in refetchedIds
                && (
                    // 比 min 舊的不在這份歷史（只有最新 100 則）的範圍內、
                    // 比 max 新的是抓取之後才到的，這次的歷史無法判斷，所以補回來
                    msg.id !in min..max
                    // 如果是自己的訊息，但是 remote 沒來，可能是被 shadow ban：server GET 也會濾掉被 ban 的人自己的訊息，
                    // 不補回來會讓他發現被 ban
                    // selfId != null：訪客沒有自己的訊息，null == null 不能算自己
                    || (selfId != null && msg.userId == selfId)
                )
            ) {
                it.add(msg)
            }
        }
    }
        .sortedBy { msg -> msg.id }
    return msgs
}
