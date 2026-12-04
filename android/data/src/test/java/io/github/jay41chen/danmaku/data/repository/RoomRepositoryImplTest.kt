package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomDto
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomListResponse
import io.github.jay41chen.danmaku.data.remote.dto.RoomDetailDto
import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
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
import org.junit.Test
import java.time.Instant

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
}
