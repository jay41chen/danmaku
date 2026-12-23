package io.github.jay41chen.danmaku.domain.model

// 畫面對 roomMessages 下的指令
sealed interface RoomMessagesCommand {
    // 再抓一頁更舊的訊息；beforeId = 目前顯示中最舊那則的 id
    data class LoadOlder(val beforeId: Long) : RoomMessagesCommand

    // 使用者回到了最新一則：還沒抓完的舊頁不要了，多留的舊訊息可以丟掉
    data object ReturnToNewest : RoomMessagesCommand
}
