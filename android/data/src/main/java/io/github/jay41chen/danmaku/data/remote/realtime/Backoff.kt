package io.github.jay41chen.danmaku.data.remote.realtime

/**
 * 重連前要等多久（equal jitter，跟 web client 的 `client/src/lib/backoff.ts` 同一個算法）。
 *
 * @param attempt 第幾次連續失敗，從 0 起算。
 * @param baseMillis 第 0 次的等待上限基準（毫秒）。
 * @param capMillis 等待時間的上限（毫秒）；attempt 再大也不會超過。
 * @param random 亂數，範圍 [0, 1)；由呼叫端傳入，測試才能固定結果。
 * @return 等待毫秒數，落在 [base / 2, base)，其中 base = min(capMillis, baseMillis * 2^attempt)。
 */
internal fun equalJitter(attempt: Int, baseMillis: Long, capMillis: Long, random: Double): Long {
    // shl 只看位移量的低 6 bit（1000L shl 64 == 1000，負數也會繞回來），所以 attempt 一定要先夾住；
    // 30 只是保證乘法不會溢位，真正的等待上限由 capMillis 控制（若夾成剛好 5，cap 調高就會壞掉）
    val base = (baseMillis shl attempt.coerceIn(0, 30)).coerceAtMost(capMillis)
    // equal jitter：一半固定，等待時間不會隨機趨近 0（那就等於沒有 backoff）；
    // 一半隨機，server 重啟後成千上萬的 client 才不會在同一毫秒重連
    return base / 2 + (random * (base / 2)).toLong()
}
