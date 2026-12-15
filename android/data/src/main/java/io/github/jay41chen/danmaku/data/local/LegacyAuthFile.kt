package io.github.jay41chen.danmaku.data.local

import java.io.File

// 舊版（單一帳號）的 token 存在 filesDir/datastore/auth.preferences_pb；改成多帳號後不再讀它，也不遷移，
// 啟動時把它刪掉，免得舊的 refresh token 一直留在磁碟上。只刪這個檔案（和它的 .tmp 暫存檔），不開成 DataStore。
// 呼叫端要放在背景執行緒；best-effort：檔案不存在就是什麼都不做，刪不掉（IO / 權限）也不影響啟動，下次啟動再試
fun deleteLegacyAuthFile(filesDir: File) {
    try {
        val dir = File(filesDir, "datastore")
        File(dir, "auth.preferences_pb").delete()
        // DataStore 寫入時先寫 .tmp 再 rename，中途被殺會留下含 token 的暫存檔
        File(dir, "auth.preferences_pb.tmp").delete()
    } catch (e: SecurityException) {
        // 刪不掉就算了
    }
}
