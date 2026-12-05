package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.dto.CreateRoomRequest
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomDto
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomListResponse
import io.github.jay41chen.danmaku.data.remote.dto.RoomDetailDto
import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.domain.model.map
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.RoomResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

// createRoom 的規格（使用者實作 RoomRepositoryImpl.createRoom，測試照這張表）：
//   | ApiResult                                                | → CreateRoomResult                                               |
//   | Success(dto)                                             | Success(Room(dto.publicId, dto.roomName))，並讓 paging source factory 失效 |
//   | Failure(Other(code)) 且 code 以 "room_name_" 開頭         | InvalidName(code)                                                |
//   | Failure(Other("room_limit_reached"))                     | LimitReached                                                     |
//   | 其他（Other(null)、Other("invalid_json")、NetworkError、Unavailable、RateLimited、Unauthorized） | Failure(error) |
//   失敗一律不 invalidate。request body 的 room_name 是傳入的 name。
@OptIn(ExperimentalCoroutinesApi::class)
class RoomRepositoryImplTest {

    // 每次呼叫依序取一個腳本：回 Success(list) 或 Failure；同時記錄收到的參數與呼叫次數
    private class FakeRoomApi(private val script: List<() -> ApiResult<List<PopularRoomDto>>>) : RoomApi {
        var calls = 0
            private set
        var lastSort: String? = null
        var lastLimit: Int? = null

        override suspend fun listRooms(limit: Int, pageToken: String?): ApiResult<RoomListResponse> =
            error("not used")

        override suspend fun listPopularRooms(sort: String, limit: Int): ApiResult<PopularRoomListResponse> {
            lastSort = sort
            lastLimit = limit
            val step = script[minOf(calls, script.lastIndex)]
            calls++
            return step().map { PopularRoomListResponse(it) }
        }

        override suspend fun getRoom(publicId: String): ApiResult<RoomDetailDto> = error("not used")

        override suspend fun createRoom(body: CreateRoomRequest): ApiResult<RoomDetailDto> = error("not used")
    }

    // getRoom 專用的 fake：固定回傳指定結果，並記錄收到的 publicId
    private class FakeDetailApi(private val result: ApiResult<RoomDetailDto>) : RoomApi {
        var lastPublicId: String? = null

        override suspend fun listRooms(limit: Int, pageToken: String?): ApiResult<RoomListResponse> =
            error("not used")

        override suspend fun listPopularRooms(sort: String, limit: Int): ApiResult<PopularRoomListResponse> =
            error("not used")

        override suspend fun getRoom(publicId: String): ApiResult<RoomDetailDto> {
            lastPublicId = publicId
            return result
        }

        override suspend fun createRoom(body: CreateRoomRequest): ApiResult<RoomDetailDto> = error("not used")
    }

    // createRoom 專用的 fake：固定回傳指定結果，並記錄收到的 request body
    private class FakeCreateApi(private val result: ApiResult<RoomDetailDto>) : RoomApi {
        var lastBody: CreateRoomRequest? = null

        override suspend fun listRooms(limit: Int, pageToken: String?): ApiResult<RoomListResponse> =
            error("not used")

        override suspend fun listPopularRooms(sort: String, limit: Int): ApiResult<PopularRoomListResponse> =
            error("not used")

        override suspend fun getRoom(publicId: String): ApiResult<RoomDetailDto> = error("not used")

        override suspend fun createRoom(body: CreateRoomRequest): ApiResult<RoomDetailDto> {
            lastBody = body
            return result
        }
    }

    private fun detailDto(createdAt: String, publicId: String = "p1") = RoomDetailDto(
        publicId = publicId,
        roomName = "Room One",
        ownerUsername = "jay",
        createdAt = createdAt,
    )

    private val dto = PopularRoomDto(roomName = "Room One", publicId = "p1", viewerCount = 7)
    private val ok: () -> ApiResult<List<PopularRoomDto>> = { ApiResult.Success(listOf(dto)) }
    private val fail: () -> ApiResult<List<PopularRoomDto>> = { ApiResult.Failure(ApiError.NetworkError) }

    private fun repo(api: RoomApi) =
        RoomRepositoryImpl(remoteSource = api)

    // 訂閱就立刻打一次，帶 sort=viewers、limit=10，並把 DTO 轉成 domain
    @Test
    fun popularRooms_fetchesImmediatelyOnSubscribe() = runTest {
        val api = FakeRoomApi(listOf(ok))
        val results = mutableListOf<ApiResult<List<PopularRoom>>>()
        backgroundScope.launch { repo(api).popularRooms().collect { results += it } }

        runCurrent()

        assertEquals(1, api.calls)
        assertEquals("viewers", api.lastSort)
        assertEquals(10, api.lastLimit)
        assertEquals(
            listOf<ApiResult<List<PopularRoom>>>(
                ApiResult.Success(listOf(PopularRoom(Room("p1", "Room One"), 7)))
            ),
            results,
        )
    }

    // 29.999 秒還只有 1 次，滿 30 秒才打第 2 次
    @Test
    fun popularRooms_pollsEvery30Seconds() = runTest {
        val api = FakeRoomApi(listOf(ok))
        backgroundScope.launch { repo(api).popularRooms().collect { } }

        runCurrent()
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, api.calls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, api.calls)
    }

    // 失敗也會 emit Failure，迴圈不中斷，30 秒後下一次成功就 emit Success
    @Test
    fun popularRooms_failureIsEmittedAndLoopContinues() = runTest {
        val api = FakeRoomApi(listOf(fail, ok))
        val results = mutableListOf<ApiResult<List<PopularRoom>>>()
        backgroundScope.launch { repo(api).popularRooms().collect { results += it } }

        runCurrent()
        assertEquals(listOf<ApiResult<List<PopularRoom>>>(ApiResult.Failure(ApiError.NetworkError)), results)

        advanceTimeBy(30_000)
        runCurrent()

        assertEquals(2, api.calls)
        assertEquals(2, results.size)
        assertEquals(
            ApiResult.Success(listOf(PopularRoom(Room("p1", "Room One"), 7))),
            results[1],
        )
    }

    // collector 取消後輪詢停止，再久也不會多打
    @Test
    fun popularRooms_stopsAfterCancel() = runTest {
        val api = FakeRoomApi(listOf(ok))
        val job = backgroundScope.launch { repo(api).popularRooms().collect { } }

        runCurrent()
        assertEquals(1, api.calls)

        job.cancel()
        advanceTimeBy(120_000)
        runCurrent()

        assertEquals(1, api.calls)
    }

    // created_at 以 Z 結尾 → 轉成對應的 Instant
    @Test
    fun room_successWithZ_mapsToDetail() = runTest {
        val api = FakeDetailApi(ApiResult.Success(detailDto("2026-12-04T01:02:03.123456789Z")))

        val result = repo(api).room("p1")

        assertEquals(
            RoomResult.Success(
                RoomDetail(
                    Room("p1", "Room One"),
                    "jay",
                    Instant.parse("2026-12-04T01:02:03.123456789Z"),
                )
            ),
            result,
        )
    }

    // created_at 帶 +08:00 offset → Instant 要換算成 UTC（09:02 +08:00 = 01:02Z）
    @Test
    fun room_successWithOffset_convertsToInstant() = runTest {
        val api = FakeDetailApi(ApiResult.Success(detailDto("2026-12-04T09:02:03+08:00")))

        val result = repo(api).room("p1")

        assertEquals(
            Instant.parse("2026-12-04T01:02:03Z"),
            (result as RoomResult.Success).detail.createdAt,
        )
    }

    // 小數秒 + offset 同時存在 → 換算成 UTC（09:02:03.5 +08:00 = 01:02:03.5Z）
    @Test
    fun room_successWithFractionalOffset_convertsToInstant() = runTest {
        val api = FakeDetailApi(ApiResult.Success(detailDto("2026-12-04T09:02:03.5+08:00")))

        val result = repo(api).room("p1")

        assertEquals(
            Instant.parse("2026-12-04T01:02:03.500Z"),
            (result as RoomResult.Success).detail.createdAt,
        )
    }

    // Room 的 publicId 取自 response DTO，不是要求的參數（request "abc"，response "ABC"）
    @Test
    fun room_successUsesPublicIdFromResponse() = runTest {
        val api = FakeDetailApi(ApiResult.Success(detailDto("2026-12-04T01:02:03Z", publicId = "ABC")))

        val result = repo(api).room("abc")

        assertEquals("abc", api.lastPublicId)
        assertEquals("ABC", (result as RoomResult.Success).detail.room.publicId)
    }

    // 404 room_not_found → NotFound
    @Test
    fun room_roomNotFound_returnsNotFound() = runTest {
        val api = FakeDetailApi(ApiResult.Failure(ApiError.Other("room_not_found")))

        assertEquals(RoomResult.NotFound, repo(api).room("p1"))
    }

    // 其他 code 的 Other → Failure 原樣帶上去
    @Test
    fun room_otherCode_returnsFailure() = runTest {
        val api = FakeDetailApi(ApiResult.Failure(ApiError.Other("boom")))

        assertEquals(RoomResult.Failure(ApiError.Other("boom")), repo(api).room("p1"))
    }

    // 網路錯誤 → Failure(NetworkError)
    @Test
    fun room_networkError_returnsFailure() = runTest {
        val api = FakeDetailApi(ApiResult.Failure(ApiError.NetworkError))

        assertEquals(RoomResult.Failure(ApiError.NetworkError), repo(api).room("p1"))
    }

    // created_at 格式錯誤 → 不丟例外，回 Failure(Other(null))
    @Test
    fun room_malformedCreatedAt_returnsFailure() = runTest {
        val api = FakeDetailApi(ApiResult.Success(detailDto("not-a-date")))

        assertEquals(RoomResult.Failure(ApiError.Other(null)), repo(api).room("p1"))
    }

    // 要求的 publicId 會原樣傳給 API
    @Test
    fun room_passesPublicIdToApi() = runTest {
        val api = FakeDetailApi(ApiResult.Success(detailDto("2026-12-04T01:02:03Z")))

        repo(api).room("abc123")

        assertEquals("abc123", api.lastPublicId)
    }

    private fun createdDto() = detailDto("2026-12-04T01:02:03Z", publicId = "new1")

    // 失敗用：驗證 createRoom 回傳的結果，且之前取得的 paging source 沒有被 invalidate
    private suspend fun assertFailureMapping(error: ApiError, expected: CreateRoomResult) {
        val repo = repo(FakeCreateApi(ApiResult.Failure(error)))
        val source = repo.roomsPagingSourceFactory()

        val result = repo.createRoom("name")

        assertEquals(expected, result)
        assertFalse(source.invalid)
    }

    // 成功 → Success(Room(publicId, roomName))，並且呼叫前取得的 paging source 失效
    @Test
    fun createRoom_success_mapsAndInvalidates() = runTest {
        val repo = repo(FakeCreateApi(ApiResult.Success(createdDto())))
        val source = repo.roomsPagingSourceFactory()
        assertFalse(source.invalid)

        val result = repo.createRoom("Room One")

        assertEquals(CreateRoomResult.Success(Room("new1", "Room One")), result)
        assertTrue(source.invalid)
    }

    // request body 的 room_name 是傳入的名稱
    @Test
    fun createRoom_sendsRoomNameInBody() = runTest {
        val api = FakeCreateApi(ApiResult.Success(createdDto()))

        repo(api).createRoom("My Room")

        assertEquals("My Room", api.lastBody?.roomName)
    }

    // room_name_length → InvalidName
    @Test
    fun createRoom_roomNameLength_returnsInvalidName() = runTest {
        assertFailureMapping(ApiError.Other("room_name_length"), CreateRoomResult.InvalidName("room_name_length"))
    }

    // room_name_invalid → InvalidName
    @Test
    fun createRoom_roomNameInvalid_returnsInvalidName() = runTest {
        assertFailureMapping(ApiError.Other("room_name_invalid"), CreateRoomResult.InvalidName("room_name_invalid"))
    }

    // 沒見過的 room_name_* 也算 InvalidName（UI 自己決定 fallback 字串）
    @Test
    fun createRoom_unknownRoomNameCode_returnsInvalidName() = runTest {
        assertFailureMapping(ApiError.Other("room_name_future"), CreateRoomResult.InvalidName("room_name_future"))
    }

    // room_limit_reached → LimitReached
    @Test
    fun createRoom_roomLimitReached_returnsLimitReached() = runTest {
        assertFailureMapping(ApiError.Other("room_limit_reached"), CreateRoomResult.LimitReached)
    }

    // Other(null) → Failure 原樣帶上去
    @Test
    fun createRoom_otherNull_returnsFailure() = runTest {
        assertFailureMapping(ApiError.Other(null), CreateRoomResult.Failure(ApiError.Other(null)))
    }

    // invalid_json 不是 room_name_*，走 Failure
    @Test
    fun createRoom_invalidJson_returnsFailure() = runTest {
        assertFailureMapping(ApiError.Other("invalid_json"), CreateRoomResult.Failure(ApiError.Other("invalid_json")))
    }

    // 網路錯誤 → Failure(NetworkError)
    @Test
    fun createRoom_networkError_returnsFailure() = runTest {
        assertFailureMapping(ApiError.NetworkError, CreateRoomResult.Failure(ApiError.NetworkError))
    }

    // 503 → Failure(Unavailable)
    @Test
    fun createRoom_unavailable_returnsFailure() = runTest {
        assertFailureMapping(ApiError.Unavailable, CreateRoomResult.Failure(ApiError.Unavailable))
    }

    // 429 → Failure(RateLimited)
    @Test
    fun createRoom_rateLimited_returnsFailure() = runTest {
        assertFailureMapping(ApiError.RateLimited(5), CreateRoomResult.Failure(ApiError.RateLimited(5)))
    }

    // 401 → Failure(Unauthorized)
    @Test
    fun createRoom_unauthorized_returnsFailure() = runTest {
        assertFailureMapping(ApiError.Unauthorized, CreateRoomResult.Failure(ApiError.Unauthorized))
    }
}
