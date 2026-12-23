package io.github.jay41chen.danmaku.data.remote.realtime

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

// 一條 WebSocket 連線上發生的事
internal sealed interface SocketEvent {
    // 連線建好了；之後 manager 用 socket.send(text) 送 frame
    data class Opened(val socket: WebSocket) : SocketEvent

    data class TextReceived(val text: String) : SocketEvent

    // server 關閉連線；code 是 close frame 帶的狀態碼（沒帶時是 1005）
    data class Closed(val code: Int) : SocketEvent
}

/**
 * 把一條 WebSocket 連線包成 Flow。realtime manager 會 collect 它；每 collect 一次就開一條新的連線。
 *
 * @param request 連線用的 request（URL 指向 server 的 /ws）。
 * @return 先 emit [SocketEvent.Opened]，之後每收到一則文字訊息 emit 一個 [SocketEvent.TextReceived]（依到達順序）。
 *   server 主動關閉連線時，最後 emit 一個 [SocketEvent.Closed]（帶 close code）後正常結束；連線失敗或中斷時以該 Throwable 結束；collector 取消時以 1000 關閉連線。
 */
internal fun OkHttpClient.webSocketEvents(request: Request): Flow<SocketEvent> {
    val callbackFlow = callbackFlow {
        val webSocketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // OkHttp 在自己的 reader thread 呼叫 listener；buffer 滿時 trySendBlocking 會卡住這條 thread（backpressure），不像 trySend 把事件丟掉：訊息 list 漏一則不會有人補，卡住則會讓 server 踢掉慢 client、斷線看得到
                trySendBlocking(SocketEvent.Opened(webSocket))
            }

            // server 送的是文字 frame，要 override String 版本（ByteString 版是二進位 frame）
            override fun onMessage(webSocket: WebSocket, text: String) {
                trySendBlocking(SocketEvent.TextReceived(text))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // server 要關：回應關閉握手；flow 等 onClosed 才結束
                // 固定回 1000 不回 code：對方沒帶狀態碼時 code 是 1005，close(1005) 會丟 IllegalArgumentException
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // 先送出 code 再關 channel，順序反過來這個事件會送不出去
                trySendBlocking(SocketEvent.Closed(code))
                // 關掉 channel = flow 正常結束；寫 this@callbackFlow 是為了跟 WebSocket.close 分清楚
                this@callbackFlow.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // 以 t 結束 flow：collector 會收到這個例外（之後重連可用 retryWhen 接）
                this@callbackFlow.close(t)
            }
        }
        val socket = newWebSocket(request, webSocketListener)
        // 沒有 awaitClose，block 跑完 channel 還開著會丟 IllegalStateException；collector 取消或上面 close() 時才執行，用 1000（正常關閉）關掉 socket
        awaitClose { socket.close(1000, null) }
    }
    return callbackFlow
}
