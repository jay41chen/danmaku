package io.github.jay41chen.danmaku.ui.room

// 使用者和畫面送給 RoomViewModel 的事件。它是 RoomMsg 的子型別，直接進 reducer，不用再轉一次；
// 資料來源的事件只放在 RoomMsg，畫面送不進來
sealed interface RoomIntent : RoomMsg {
    // 輸入框文字改變；text 是輸入框目前的完整文字
    data class InputChanged(val text: String) : RoomIntent

    // 按送出（或鍵盤的送出鍵）；條件不符就什麼都不做
    data object SendClicked : RoomIntent

    // 在失敗的待送列按重送
    data class ResendClicked(val key: String) : RoomIntent

    // 在待送列按刪除
    data class DiscardClicked(val key: String) : RoomIntent

    // 在錯誤畫面按重新載入
    data object ReloadClicked : RoomIntent

    // 要抓更舊的一頁（捲到最舊那端附近，或在失敗列按重試）
    data object LoadOlderRequested : RoomIntent

    // 使用者離開過最新一則附近之後又回來了（捲動觸發，不是點擊）
    data object ReturnToNewestRequested : RoomIntent

    // 舞台處理完一則等著飛的訊息（飛出去或被丟掉）；佇列裡沒有這個 id 就什麼都不做。
    // 狀態佇列＋回報是官方「events 轉成 UI state」做法，轉螢幕時沒發射的還在佇列裡
    data class Launched(val id: Long) : RoomIntent
}
