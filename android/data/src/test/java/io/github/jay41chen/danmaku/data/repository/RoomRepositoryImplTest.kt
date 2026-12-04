package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomDto
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomListResponse
import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.map
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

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
    }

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
}
