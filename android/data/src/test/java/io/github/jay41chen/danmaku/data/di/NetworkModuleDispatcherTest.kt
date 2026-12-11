package io.github.jay41chen.danmaku.data.di

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
import io.github.jay41chen.danmaku.data.remote.interceptor.AccessTokenInterceptor
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.data.remote.interceptor.UnauthorizedRetryInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.TimeUnit

// 回歸測試：ApiClient 必須有自己的 Dispatcher。
// 若 ApiClient 和 UnauthClient 共用同一個 Dispatcher（maxRequestsPerHost = 5），
// >= 5 個同時需要 refresh 的 API call 會用 runBlocking 佔滿 5 個 slot，
// /refresh 自己（走 UnauthClient，同 host）拿不到 slot → 永遠卡住。
//
// 觸發方式：clock 固定在 epoch 0，存的 token expiresAt = 0 → AccessTokenInterceptor 一律走「主動 refresh」，
// 所以每個 API call 都會在 interceptor 裡 runBlocking 等 refresh（第一個拿到 mutex 去打 /refresh，其餘等鎖）。
// 全程用真的 NetworkModule provider 組裝。
class NetworkModuleDispatcherTest {

    private lateinit var server: MockWebServer
    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private val clients = mutableListOf<OkHttpClient>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                seen.add(path)
                return when (path) {
                    "/refresh" -> MockResponse.Builder().code(200)
                        .body("""{"access_token":"new-access","token_type":"Bearer","expires_in":900,"refresh_token":"new-refresh"}""")
                        .bodyDelay(300, TimeUnit.MILLISECONDS)
                        .build()
                    "/me" -> if (request.headers["Authorization"] == "Bearer new-access") {
                        MockResponse.Builder().code(200).body("""{"id":1,"username":"Jay"}""").build()
                    } else {
                        MockResponse.Builder().code(401).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        // 即使 hang 住也要把 client 的執行緒收掉，不然 JVM 結束不了
        clients.forEach {
            it.dispatcher.cancelAll()
            it.dispatcher.executorService.shutdownNow()
            it.connectionPool.evictAll()
        }
        server.close()
    }

    @Test
    fun manyConcurrentCallsNeedingRefresh_doNotDeadlock_andRefreshOnce() {
        val baseUrl = server.url("/").toString()
        val json = NetworkModule.provideJson()
        val converter = NetworkModule.provideConverter(json)
        val clock = Clock.fixed(Instant.ofEpochMilli(0), ZoneOffset.UTC)
        val localSource = InMemoryAccountLocalDataSource()
        localSource.set(account(1, access = "old-access", refresh = "old-refresh"))

        val tokenClient = NetworkModule.provideTokenHttpClient().also { clients.add(it) }
        val tokenApi = NetworkModule.provideTokenApi(NetworkModule.provideTokenRetrofit(baseUrl, tokenClient, converter))
        val sessionManager = TokenSessionManager(tokenApi, localSource, clock)
        val apiClient = NetworkModule.provideApiHttpClient(
            tokenClient,
            UnauthorizedRetryInterceptor(sessionManager),
            AccessTokenInterceptor(localSource, sessionManager, clock),
        ).also { clients.add(it) }

        // 直接用 api client 打 /me（AuthApi 已經沒有 me）：走完整的 interceptor 組裝
        val codes = runBlocking {
            withTimeout(10_000) {
                (1..8).map {
                    async(Dispatchers.IO) {
                        apiClient.newCall(Request.Builder().url(server.url("/me")).build()).execute().use { it.code }
                    }
                }.awaitAll()
            }
        }

        assertEquals(List(8) { 200 }, codes)
        assertEquals(1, seen.count { it == "/refresh" })
    }
}
