package io.github.jay41chen.danmaku.data.remote.realtime

import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException

// 真的 socket、真的 thread：虛擬時間沒用，全部用 runBlocking + 真實時間的 withTimeout，紅燈時才不會卡住
class WebSocketEventsTest {

    private companion object {
        const val TIMEOUT_MS = 3_000L
    }

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    // server 端 listener 收到的東西，丟進 channel 讓測試等
    private val serverTexts = Channel<String>(Channel.UNLIMITED)
    private val serverClosed = CompletableDeferred<Int>()
    private val serverSocket = CompletableDeferred<WebSocket>()

    private val serverListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            serverSocket.complete(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            serverTexts.trySend(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            serverClosed.complete(code)
            webSocket.close(code, null)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun upgradeRequest() = Request.Builder().url(server.url("/ws")).build()

    private fun enqueueUpgrade() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(serverListener).build())
    }

    // 在背景 collect，事件丟進 channel 讓測試用 withTimeout 等；flow 的結局（正常結束 / 失敗）放進 outcome
    private class Collection(
        val events: Channel<SocketEvent>,
        val outcome: CompletableDeferred<Throwable?>,
        val job: Job,
    )

    private fun CoroutineScope.collectInBackground(request: Request): Collection {
        val events = Channel<SocketEvent>(Channel.UNLIMITED)
        val outcome = CompletableDeferred<Throwable?>()
        val job = launch {
            try {
                client.webSocketEvents(request).collect { events.send(it) }
                outcome.complete(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 讓還在 events.receive() 的測試立刻看到原因，不用等 timeout
                events.close(e)
                outcome.complete(e)
            }
        }
        return Collection(events, outcome, job)
    }

    // 驗證 collect 後第一個事件是 Opened，且 socket.send 的文字送得到 server
    @Test
    fun webSocketEvents_collect_emitsOpenedAndSendReachesServer() = runBlocking(Dispatchers.IO) {
        enqueueUpgrade()
        val collection = collectInBackground(upgradeRequest())
        try {
            withTimeout(TIMEOUT_MS) {
                val opened = collection.events.receive()
                assertTrue(opened is SocketEvent.Opened)
                (opened as SocketEvent.Opened).socket.send("hi")
                assertEquals("hi", serverTexts.receive())
            }
        } finally {
            collection.job.cancelAndJoin()
        }
    }

    // 驗證 server 連送兩則文字，依序收到兩個 TextReceived（Opened 之後）
    @Test
    fun webSocketEvents_serverSendsTwoTexts_emitsTextReceivedInOrder() = runBlocking(Dispatchers.IO) {
        enqueueUpgrade()
        val collection = collectInBackground(upgradeRequest())
        try {
            withTimeout(TIMEOUT_MS) {
                assertTrue(collection.events.receive() is SocketEvent.Opened)
                val ws = serverSocket.await()
                ws.send("one")
                ws.send("two")
                assertEquals(SocketEvent.TextReceived("one"), collection.events.receive())
                assertEquals(SocketEvent.TextReceived("two"), collection.events.receive())
            }
        } finally {
            collection.job.cancelAndJoin()
        }
    }

    // 驗證 server 以 1000 關閉連線時 flow 正常結束（outcome 是 null）
    @Test
    fun webSocketEvents_serverCloses_completesNormally() = runBlocking(Dispatchers.IO) {
        enqueueUpgrade()
        val collection = collectInBackground(upgradeRequest())
        try {
            withTimeout(TIMEOUT_MS) {
                assertTrue(collection.events.receive() is SocketEvent.Opened)
                serverSocket.await().close(1000, null)
                assertNull(collection.outcome.await())
            }
        } finally {
            collection.job.cancelAndJoin()
        }
    }

    // 驗證 server 以 1013 關閉時，最後一個事件是帶 1013 的 Closed，之後 flow 正常結束
    @Test
    fun webSocketEvents_serverClosesWith1013_emitsClosedLastAndCompletesNormally() = runBlocking(Dispatchers.IO) {
        enqueueUpgrade()
        val collection = collectInBackground(upgradeRequest())
        try {
            withTimeout(TIMEOUT_MS) {
                assertTrue(collection.events.receive() is SocketEvent.Opened)
                serverSocket.await().close(1013, null)
                assertNull(collection.outcome.await())
                assertEquals(SocketEvent.Closed(1013), collection.events.tryReceive().getOrNull())
                assertNull(collection.events.tryReceive().getOrNull())
            }
        } finally {
            collection.job.cancelAndJoin()
        }
    }

    // 驗證 server 回 500 而不是升級時，flow 以 IOException 失敗
    @Test
    fun webSocketEvents_upgradeRefused_failsWithIOException() = runBlocking(Dispatchers.IO) {
        server.enqueue(MockResponse.Builder().code(500).build())
        val collection = collectInBackground(upgradeRequest())
        try {
            withTimeout(TIMEOUT_MS) {
                val failure = collection.outcome.await()
                assertTrue("expected IOException but was $failure", failure is IOException)
            }
        } finally {
            collection.job.cancelAndJoin()
        }
    }

    // 驗證 collector 取消時，server 端看到 close code 1000
    @Test
    fun webSocketEvents_collectorCancels_serverSeesClose1000() = runBlocking(Dispatchers.IO) {
        enqueueUpgrade()
        val collection = collectInBackground(upgradeRequest())
        try {
            withTimeout(TIMEOUT_MS) {
                assertTrue(collection.events.receive() is SocketEvent.Opened)
                collection.job.cancelAndJoin()
                assertEquals(1000, serverClosed.await())
            }
        } finally {
            collection.job.cancelAndJoin()
        }
    }
}
