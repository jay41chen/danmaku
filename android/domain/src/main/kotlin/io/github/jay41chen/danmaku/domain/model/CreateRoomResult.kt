package io.github.jay41chen.danmaku.domain.model

sealed interface CreateRoomResult {
    // 建立成功（201）：帶回新房間
    data class Success(val room: Room) : CreateRoomResult

    // 所有「沒建立成功」的結果；UI 的 error 欄位只收這一類
    sealed interface Failure : CreateRoomResult

    // 400 room_name_*：名稱不合規定；code 給 UI 選字串
    data class InvalidName(val code: String) : Failure

    // 403 room_limit_reached：已達每人房間數上限
    data object LimitReached : Failure

    // 其他失敗（網路、5xx、429、401、invalid_json 等），共用的 ApiError 原樣帶上去
    data class Other(val error: ApiError) : Failure
}
