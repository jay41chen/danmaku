package io.github.jay41chen.danmaku.data.remote

import androidx.paging.InvalidatingPagingSourceFactory
import androidx.paging.PagingSource
import io.github.jay41chen.danmaku.domain.model.Room
import javax.inject.Inject
import javax.inject.Singleton

// 房間列表的 PagingSource 來源：產生 RoomPagingSource，並能讓已產生的全部失效。
// 必須是 @Singleton：Home 的 Pager 拿到的 factory 和建房成功後呼叫 invalidate() 的必須是同一個實例
@Singleton
internal class RoomListPagingDataSource @Inject constructor(
    private val api: RoomApi,
) {
    private val pagingSourceFactory: InvalidatingPagingSourceFactory<String, Room> by lazy {
        InvalidatingPagingSourceFactory { RoomPagingSource(api = api) }
    }

    // 給 Pager 用的 factory；每次回傳同一個實例，invalidate() 才通知得到它產生的 source
    fun pagingSourceFactory(): () -> PagingSource<String, Room> {
        return pagingSourceFactory
    }

    // 讓目前所有由這個 factory 產生的 RoomPagingSource 失效；只由 repository 在寫入成功後呼叫
    fun invalidate() {
        pagingSourceFactory.invalidate()
    }
}
