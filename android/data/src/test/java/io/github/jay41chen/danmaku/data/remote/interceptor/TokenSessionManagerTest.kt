package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
import io.github.jay41chen.danmaku.data.local.summary
import io.github.jay41chen.danmaku.data.remote.createTokenApi
import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class TokenSessionManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryAccountLocalDataSource
    private lateinit var sessionManager: TokenSessionManager
    private val fixedClock: Clock =
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        localSource = InMemoryAccountLocalDataSource()
        sessionManager = TokenSessionManager(
            createTokenApi(server.url("/")),
            localSource,
            fixedClock,
        )
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun saveOldToken() {
        localSource.set(account(1, "old-access", "old-refresh"))
    }

    private fun successResponse(delayMs: Long = 0): MockResponse =
        MockResponse.Builder()
            .code(200)
            .body("""{"access_token":"new-access","token_type":"Bearer","expires_in":900,"refresh_token":"new-refresh"}""")
            .bodyDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()

    private fun unauthorizedResponse(): MockResponse =
        MockResponse.Builder().code(401)
            .body("""{"error":{"code":"invalid_refresh_token","message":"x"}}""").build()

    // ---- refresh ----

    @Test
    fun refresh_accountMissing_returnsNull_noRequest() = runTest {
        localSource.set(account(2))
        assertNull(sessionManager.refresh(1, "old-access"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun refresh_storedTokenAlreadyChanged_returnsStoredToken_noRequest() = runTest {
        saveOldToken()
        val result = sessionManager.refresh(1, "some-older-access")
        assertEquals("old-access", result!!.accessToken)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun refresh_success_returnsNewTokenAndWritesBack() = runTest {
        saveOldToken()
        server.enqueue(successResponse())
        val result = sessionManager.refresh(1, "old-access")
        assertNotNull(result)
        assertEquals("new-access", result!!.accessToken)
        assertEquals("new-refresh", result.refreshToken)
        assertEquals(fixedClock.millis() + 900_000L, result.expiresAtMillis)
        assertEquals("new-access", localSource.current()!!.token.accessToken)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/refresh", recorded.url.encodedPath)
        assertTrue(recorded.body!!.utf8().contains("old-refresh"))
    }

    // 清單 [B, A]，refresh A：只換 A 的 token，B 仍排第一、內容不變；用的是 A 自己的 refresh token
    @Test
    fun refresh_nonCurrentAccount_updatesOnlyThatAccount_orderUntouched() = runTest {
        localSource.set(account(2, "b-access", "b-refresh"), account(1, "a-access", "a-refresh"))
        server.enqueue(successResponse())

        val result = sessionManager.refresh(1, "a-access")

        assertEquals("new-access", result!!.accessToken)
        assertEquals(listOf("2:b-access", "1:new-access"), localSource.snapshot.summary())
        assertEquals("b-refresh", localSource.snapshot[0].token.refreshToken)
        assertTrue(server.takeRequest().body!!.utf8().contains("a-refresh"))
    }

    // 清單 [B, A]，refresh A 被 server 拒絕：只移除 A，B 不動
    @Test
    fun refresh_unauthorized_returnsNull_removesOnlyThatAccount() = runTest {
        localSource.set(account(2, "b-access", "b-refresh"), account(1, "a-access", "a-refresh"))
        server.enqueue(unauthorizedResponse())

        assertNull(sessionManager.refresh(1, "a-access"))

        assertEquals(listOf("2:b-access"), localSource.snapshot.summary())
    }

    @Test
    fun refresh_unauthorized_onlyAccount_listBecomesEmpty() = runTest {
        saveOldToken()
        server.enqueue(unauthorizedResponse())
        assertNull(sessionManager.refresh(1, "old-access"))
        assertNull(localSource.current())
    }

    @Test
    fun refresh_unavailable503_returnsNull_changesNothing() = runTest {
        localSource.set(account(2, "b-access", "b-refresh"), account(1, "old-access", "old-refresh"))
        server.enqueue(MockResponse.Builder().code(503).build())
        assertNull(sessionManager.refresh(1, "old-access"))
        assertEquals(listOf("2:b-access", "1:old-access"), localSource.snapshot.summary())
    }

    @Test
    fun refresh_networkError_returnsNull_changesNothing() = runTest {
        localSource.set(account(2, "b-access", "b-refresh"), account(1, "old-access", "old-refresh"))
        server.close()
        assertNull(sessionManager.refresh(1, "old-access"))
        assertEquals(listOf("2:b-access", "1:old-access"), localSource.snapshot.summary())
    }

    // response 延遲 500ms，讓第二個呼叫一定卡在 mutex 上；只 enqueue 一個 response
    @Test
    fun refresh_concurrentWithSameFailedToken_callsApiOnce_bothGetSameToken() = runTest {
        saveOldToken()
        server.enqueue(successResponse(delayMs = 500))
        val results = withContext(Dispatchers.Default) {
            listOf(
                async { sessionManager.refresh(1, "old-access") },
                async { sessionManager.refresh(1, "old-access") },
            ).awaitAll()
        }
        assertEquals(1, server.requestCount)
        assertEquals(listOf("new-access", "new-access"), results.map { it?.accessToken })
    }

    // ---- expiredLogin ----

    // 清單 [A(目前), B]，A 被 server 拒絕：提示 A，A 被移除
    @Test
    fun refresh_unauthorized_currentAccount_setsExpiredLoginAndRemoves() = runTest {
        localSource.set(account(1, "a-access", "a-refresh"), account(2, "b-access", "b-refresh"))
        server.enqueue(unauthorizedResponse())

        assertNull(sessionManager.refresh(1, "a-access"))

        assertEquals(ExpiredLogin(1, "user1"), sessionManager.expiredLogin.value)
        assertEquals(listOf("2:b-access"), localSource.snapshot.summary())
    }

    // 清單 [A(目前), B]，B 被拒絕：不是目前帳號，不提示，B 被移除
    @Test
    fun refresh_unauthorized_nonCurrentAccount_noExpiredLogin_butRemoves() = runTest {
        localSource.set(account(1, "a-access", "a-refresh"), account(2, "b-access", "b-refresh"))
        server.enqueue(unauthorizedResponse())

        assertNull(sessionManager.refresh(2, "b-access"))

        assertNull(sessionManager.expiredLogin.value)
        assertEquals(listOf("1:a-access"), localSource.snapshot.summary())
    }

    // 網路錯誤 / 5xx：不提示、帳號留著
    @Test
    fun refresh_unavailable503_noExpiredLogin_keepsAccount() = runTest {
        localSource.set(account(1, "a-access", "a-refresh"))
        server.enqueue(MockResponse.Builder().code(503).build())

        assertNull(sessionManager.refresh(1, "a-access"))

        assertNull(sessionManager.expiredLogin.value)
        assertEquals(listOf("1:a-access"), localSource.snapshot.summary())
    }

    @Test
    fun refresh_networkError_noExpiredLogin_keepsAccount() = runTest {
        localSource.set(account(1, "a-access", "a-refresh"))
        server.close()

        assertNull(sessionManager.refresh(1, "a-access"))

        assertNull(sessionManager.expiredLogin.value)
        assertEquals(listOf("1:a-access"), localSource.snapshot.summary())
    }

    @Test
    fun refresh_success_noExpiredLogin() = runTest {
        saveOldToken()
        server.enqueue(successResponse())

        sessionManager.refresh(1, "old-access")

        assertNull(sessionManager.expiredLogin.value)
    }

    // 讓 sessionManager 先有一個 A 的提示
    private suspend fun expireCurrentAccountA() {
        localSource.set(account(1, "a-access", "a-refresh"))
        server.enqueue(unauthorizedResponse())
        sessionManager.refresh(1, "a-access")
    }

    @Test
    fun dismissExpiredLogin_matchingId_clears() = runTest {
        expireCurrentAccountA()
        assertEquals(ExpiredLogin(1, "user1"), sessionManager.expiredLogin.value)

        sessionManager.dismissExpiredLogin(1)

        assertNull(sessionManager.expiredLogin.value)
    }

    @Test
    fun dismissExpiredLogin_otherId_keepsNotice() = runTest {
        expireCurrentAccountA()

        sessionManager.dismissExpiredLogin(2)

        assertEquals(ExpiredLogin(1, "user1"), sessionManager.expiredLogin.value)
    }

    @Test
    fun dismissExpiredLogin_whenNull_staysNull() = runTest {
        sessionManager.dismissExpiredLogin(1)

        assertNull(sessionManager.expiredLogin.value)
    }

    // ---- logout ----

    private fun saveToken(access: String, refresh: String) {
        localSource.set(account(1, access, refresh))
    }

    @Test
    fun logout_noLocalToken_noRequest() = runTest {
        sessionManager.logout()
        assertEquals(0, server.requestCount)
        assertNull(localSource.current())
    }

    // 只登出目前使用中的帳號（清單第一個），其他帳號留著；/logout 帶的是目前帳號的 refresh token
    @Test
    fun logout_removesOnlyCurrentAccount() = runTest {
        localSource.set(account(2, "b-access", "b-refresh"), account(1, "a-access", "a-refresh"))
        server.enqueue(MockResponse.Builder().code(204).build())
        sessionManager.logout()
        assertEquals(listOf("1:a-access"), localSource.snapshot.summary())
        assertEquals("""{"refresh_token":"b-refresh"}""", server.takeRequest().body!!.utf8())
    }

    @Test
    fun logout_204_clearsTokenAndSendsRefreshToken() = runTest {
        saveOldToken()
        server.enqueue(MockResponse.Builder().code(204).build())
        sessionManager.logout()
        assertNull(localSource.current())
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/logout", recorded.url.encodedPath)
        assertEquals("""{"refresh_token":"old-refresh"}""", recorded.body!!.utf8())
    }

    @Test
    fun logout_500_stillClearsToken() = runTest {
        saveOldToken()
        server.enqueue(MockResponse.Builder().code(500).build())
        sessionManager.logout()
        assertNull(localSource.current())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun logout_networkFailure_stillClearsToken() = runTest {
        saveOldToken()
        server.close()
        sessionManager.logout()
        assertNull(localSource.current())
    }

    // /logout 卡住時取消：本機要已經清掉（先清再打 API）
    @Test
    fun logout_cancelledWhileInFlight_localTokenStillCleared() = runBlocking {
        saveOldToken()
        server.enqueue(
            MockResponse.Builder().code(204).headersDelay(30, TimeUnit.SECONDS).build()
        )
        val job = launch(Dispatchers.Default) { sessionManager.logout() }
        // request 已到 server 才取消，確保取消發生在 API 呼叫進行中
        val received = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertNotNull(received)
        job.cancelAndJoin()
        assertNull(localSource.current())
    }

    // Q803：refresh 還在跑時 logout，要等 refresh 存完 v2 才讀，登出後本機為空且 server 收到的是 r2
    @Test
    fun logout_duringRefresh_waitsAndRevokesNewRefreshToken() = runBlocking {
        saveToken("a1", "r1")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/refresh" -> MockResponse.Builder().code(200)
                        .body("""{"access_token":"a2","token_type":"Bearer","expires_in":900,"refresh_token":"r2"}""")
                        .bodyDelay(500, TimeUnit.MILLISECONDS).build()
                    "/logout" -> MockResponse.Builder().code(204).build()
                    else -> MockResponse.Builder().code(404).build()
                }
        }
        withContext(Dispatchers.Default) {
            val refreshJob = async { sessionManager.refresh(1, "a1") }
            // refresh 的 request 已到 server = 它已拿到 mutex
            val refreshReq = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
            assertEquals("/refresh", refreshReq!!.url.encodedPath)
            val logoutJob = launch { sessionManager.logout() }
            refreshJob.await()
            logoutJob.join()
        }
        assertNull(localSource.current())
        val logoutReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/logout", logoutReq.url.encodedPath)
        assertEquals("""{"refresh_token":"r2"}""", logoutReq.body!!.utf8())
    }
}
