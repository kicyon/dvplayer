package com.dvplayer.data

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * 进程级「播放结束了」事件，对齐桌面版的 `dvPlayerPlaybackClosed`。
 *
 * 详情页在播放**之前**就把续播点算好了（`records()` 的快照）；播放中进度
 * 只写到服务端 / 本地，详情页不知道。桌面版是关窗时等最后一次上报落地再发
 * 通知，详情页收到后清缓存重取——这样「播放 第 22 集 01:30」不会还停在
 * 播放前的旧值（Windows 的 `RefreshAfterPlaybackAsync` 同理）。
 *
 * 用自增的 revision 而不是一次性事件：详情页只要把 revision 当 `LaunchedEffect`
 * 的 key，每次 +1 就重取一次，重进详情也不会漏。
 */
object PlaybackEvents {

    private val _revision = MutableStateFlow(0)

    /** 播放结束（进度已回写）之后 +1。 */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private val _lastPlayedItemId = MutableStateFlow<String?>(null)

    /**
     * 刚播完那一集的条目 id（拿不到时 null）。
     *
     * 详情页靠它把「选中集」切到刚播的那一集（item 177）：续播集挑选会跳过
     * 已看完（≥99.5%）的集，若只按续播集挑，媒体信息会停在不一致的那一集上。
     */
    val lastPlayedItemId: StateFlow<String?> = _lastPlayedItemId.asStateFlow()

    /**
     * 通知「刚才那次播放结束了」。
     *
     * 调用方必须在最后一次上报**完成之后**再调：否则详情页重取会和写续播点
     * 并发，网络慢时会读回旧的续播点（桌面版 `PlayerWindow.swift:929` 的
     * 注释写的就是这个坑）。
     *
     * [itemId] 是刚播完的条目 id：在 revision +1 **之前**落好，详情页被
     * revision 唤醒重取时读到的就是这一轮的播放条目。
     */
    fun notifyPlaybackClosed(itemId: String? = null) {
        _lastPlayedItemId.value = itemId
        val next = _revision.updateAndGet { it + 1 }
        Log.i("DvPlaybackEvents", "播放结束，通知详情页刷新 rev=$next itemId=$itemId")
    }
}
