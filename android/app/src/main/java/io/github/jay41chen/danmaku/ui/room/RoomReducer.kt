package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.userId

// 房間頁收到的所有事件：使用者操作、資料來源更新、送出結果、舞台回報
internal sealed interface RoomMsg {
    // 輸入框文字改變
    data class InputChanged(val text: String) : RoomMsg

    // 按送出
    data object SendRequested : RoomMsg

    // 這間房的待送紀錄有變動（整份 list）
    data class PendingChanged(val pendingSends: List<PendingSend>) : RoomMsg

    // 在失敗的待送列按重送
    data class ResendRequested(val key: String) : RoomMsg

    // 在待送列按刪除
    data class DiscardRequested(val key: String) : RoomMsg

    // 要抓更舊的一頁（捲到最舊那端附近，或在失敗列按重試）
    data object LoadOlderRequested : RoomMsg

    // 使用者離開過最新一則附近之後又回來了
    data object ReturnToNewestRequested : RoomMsg

    // 在錯誤畫面按重新載入
    data object ReloadRequested : RoomMsg

    // 房間內容（載入狀態）更新
    data class ContentChanged(val content: RoomContent) : RoomMsg

    // 目前帳號狀態更新（已登入或訪客）
    data class AccountChanged(val accountState: AccountState) : RoomMsg

    // 這一次 emission 的彈幕 effects；atMillis 是收到當下的時間，Launch 進佇列時蓋上去
    data class DanmakuEffects(val effects: List<DanmakuEffect>, val atMillis: Long) : RoomMsg

    // 舞台處理完一則等著飛的訊息（飛出去或被丟掉）
    data class Launched(val id: Long) : RoomMsg
}

// reducer 要求外面去做的事（副作用）；reducer 本身不執行
internal sealed interface RoomCommand {
    // 把這段內容送到 server；ownerUserId = 按送出當下的使用者 id（重送時也用這個帳號）
    data class SendMessage(val content: String, val ownerUserId: Long) : RoomCommand

    // 重送一筆失敗的待送紀錄
    data class ResendPending(val key: String) : RoomCommand

    // 刪掉一筆待送紀錄
    data class DiscardPending(val key: String) : RoomCommand

    // 請訊息 list 抓更舊的一頁
    data object LoadOlder : RoomCommand

    // 告訴訊息 list 使用者回到最新一則了
    data object ReturnToNewest : RoomCommand

    // 重新載入房間內容
    data object Reload : RoomCommand
}

// reducer 的結果：新狀態，加上要執行的命令
internal data class RoomUpdate(
    val state: RoomUiState,
    val commands: List<RoomCommand> = emptyList()
)

/**
 * 房間頁的 reducer：依收到的事件算出新狀態，以及要外面去執行的命令。純函式，不做 IO。
 *
 * @param state 目前的畫面狀態。
 * @param msg 收到的事件。
 * @return 新狀態與要執行的命令；不需要動就回傳原狀態與空 list。
 */
internal fun reduceRoom(state: RoomUiState, msg: RoomMsg): RoomUpdate {
    return when (msg) {
        is RoomMsg.InputChanged -> state.onInputChanged(msg.text)
        RoomMsg.SendRequested -> state.onSendRequested()
        is RoomMsg.PendingChanged -> RoomUpdate(state.copy(pendingSends = msg.pendingSends))
        is RoomMsg.ResendRequested -> state.onResendRequested(msg.key)
        is RoomMsg.DiscardRequested -> RoomUpdate(state, listOf(RoomCommand.DiscardPending(msg.key)))
        RoomMsg.LoadOlderRequested -> RoomUpdate(state, listOf(RoomCommand.LoadOlder))
        RoomMsg.ReturnToNewestRequested -> RoomUpdate(state, listOf(RoomCommand.ReturnToNewest))
        RoomMsg.ReloadRequested -> state.onReloadRequested()
        is RoomMsg.ContentChanged -> state.onContentChanged(msg.content)
        is RoomMsg.AccountChanged -> state.onAccountChanged(msg.accountState)
        is RoomMsg.DanmakuEffects -> state.onDanmakuEffects(msg.effects, msg.atMillis)
        is RoomMsg.Launched -> state.onLaunched(msg.id)
    }
}

/**
 * 輸入框文字改變。
 *
 * @param text 輸入框最新的文字。
 */
private fun RoomUiState.onInputChanged(text: String): RoomUpdate {
    return RoomUpdate(
        state = this.copy(input = text),
        commands = emptyList(),
    )
}

/**
 * 在失敗的待送列按重送。
 *
 * @param key 要重送的待送紀錄 key。
 */
private fun RoomUiState.onResendRequested(key: String): RoomUpdate {
    // 一次只送一則：已有傳送中的就忽略重送（同 sendEnabled 的規則）
    return if (pendingSends.any { it.status is PendingSendStatus.Sending }) {
        RoomUpdate(this)
    } else {
        RoomUpdate(this, listOf(RoomCommand.ResendPending(key)))
    }
}

/** 按下送出。 */
private fun RoomUiState.onSendRequested(): RoomUpdate {
    // 沿用 sendEnabled（和送出鈕同一條規則）；輸入框當下就清掉，內容交給命令送出，之後的狀態由待送紀錄呈現
    // selfId 是按下當下的使用者；null（訪客或還不知道）不送，和 sendEnabled 的 Allowed 一致
    val owner = selfId
    return if (sendEnabled && owner != null) {
        RoomUpdate(
            state = this.copy(input = ""),
            commands = listOf(RoomCommand.SendMessage(this.input, owner)),
        )
    } else {
        RoomUpdate(
            state = this,
            commands = emptyList(),
        )
    }
}

/** 在錯誤畫面按重新載入。 */
private fun RoomUiState.onReloadRequested(): RoomUpdate {
    // 這裡自己把 content 設成 Loading，所以載入中再按一次會被忽略
    return if (content is RoomContent.Error) {
        RoomUpdate(copy(content = RoomContent.Loading), listOf(RoomCommand.Reload))
    } else {
        RoomUpdate(this)
    }
}

/**
 * 房間內容（載入狀態）更新。
 *
 * @param content 最新的房間內容。
 */
private fun RoomUiState.onContentChanged(content: RoomContent): RoomUpdate {
    return RoomUpdate(
        state = this.copy(content = content),
        commands = emptyList(),
    )
}

/**
 * 目前帳號狀態更新。
 *
 * @param accountState 目前的帳號狀態，已登入或訪客。
 */
private fun RoomUiState.onAccountChanged(accountState: AccountState): RoomUpdate {
    val availability = when (accountState) {
        AccountState.Guest -> SendAvailability.LoginRequired
        is AccountState.LoggedIn -> SendAvailability.Allowed
    }
    return RoomUpdate(
        state = this.copy(
            availability = availability,
            selfId = accountState.userId,
        ),
        commands = emptyList(),
    )
}

/**
 * 處理一次 emission 的彈幕 effects。
 *
 * @param effects 這次收到的 effects，依 list 順序處理。
 * @param atMillis 收到當下的時間，Launch 進佇列時蓋上去。
 */
private fun RoomUiState.onDanmakuEffects(effects: List<DanmakuEffect>, atMillis: Long): RoomUpdate {
    if (effects.isEmpty()) {
        return RoomUpdate(
            state = this,
            commands = emptyList(),
        )
    } else {
        // 每個 effect 作用在前一個的結果上，依 list 順序
        val state = effects.fold(this) { state, effect -> state.applyEffect(effect, atMillis) }
        return RoomUpdate(
            state = state,
            commands = emptyList(),
        )
    }
}

/**
 * 套用單一個 DanmakuEffect，回傳套用後的新狀態。
 *
 * @param effect 要套用的 effect。
 * @param atMillis 收到當下的時間，Launch 進佇列時蓋上去。
 */
private fun RoomUiState.applyEffect(effect: DanmakuEffect, atMillis: Long): RoomUiState {
    return when (effect) {
        is DanmakuEffect.Launch -> copy(
            launchQueue = launchQueue + QueuedDanmaku(effect.message, atMillis),
        )

        // 佇列和隱藏集合在同一次 copy 裡一起改，不會有中間狀態
        is DanmakuEffect.RemoveUser -> copy(
            launchQueue = launchQueue.filterNot { it.message.userId == effect.userId },
            danmakuHiddenUserIds = danmakuHiddenUserIds + effect.userId,
        )
    }
}

/**
 * 舞台處理完一則等著飛的訊息（飛出去或被丟掉）。
 *
 * @param id 處理完的訊息 id。
 */
private fun RoomUiState.onLaunched(id: Long): RoomUpdate {
    val list = launchQueue.toMutableList()
    val removed = list
        .removeAll { queuedDanmaku -> queuedDanmaku.message.id == id }

    return if (removed) {
        RoomUpdate(
            state = this.copy(launchQueue = list),
            commands = emptyList(),
        )
    } else {
        RoomUpdate(
            state = this,
            commands = emptyList(),
        )
    }
}
