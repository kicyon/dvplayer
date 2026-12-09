package com.dvplayer.ui.phone.data

import java.util.concurrent.ConcurrentHashMap

/**
 * 「播放完成」翻转计数器（T5 回归补充：播放看完后首页行角标自动刷新）。
 *
 * 进度每 10 秒保存一次，越过 95% 之后每次保存都满足「看完」；不去重的话
 * `PhoneRepository.watchedRevision` 会被反复加一，首页每次返回都白白重拉
 * 一遍首屏。这里按条目记住最近一次的「看完」状态，只在「未看完 → 看完」
 * 的翻转那一次回报 true；取消标记后重新看到 ≥95% 会再次翻转，能再计。
 *
 * 口径与核心 `finished_entry`（core/media/src/sources/local.rs）一致：
 * 比例 ≥ 95% 且时长已知；时长为 0 不猜。
 */
internal class PlaybackFinishCounter {

    private val finished = ConcurrentHashMap<String, Boolean>()

    /**
     * 记一次成功的进度保存。仅当这次保存让条目从「未看完」翻成「看完」
     * （含首次记录就 ≥95%）时返回 true；≥95% 的重复保存、<95% 的保存
     * 都返回 false。
     *
     * 周期保存与退出时的停止上报可能并发落在 IO 线程的不同线程上，
     * 用 [ConcurrentHashMap.put] 的原子返回值读写旧状态，一次翻转至多
     * 回报一次 true。
     */
    fun note(itemId: String, positionSeconds: Long, durationSeconds: Long): Boolean {
        val isFinished = isFinishedRatio(positionSeconds, durationSeconds)
        val previous = finished.put(itemId, isFinished)
        return isFinished && previous != true
    }

    companion object {

        /** 与核心 `finished_entry` 相同：position / duration ≥ 0.95。 */
        const val FINISHED_RATIO = 0.95

        /** 单条进度是否算看完：时长已知且比例 ≥ 95%（恰好 95% 算）。 */
        fun isFinishedRatio(positionSeconds: Long, durationSeconds: Long): Boolean =
            durationSeconds > 0 && positionSeconds.toDouble() / durationSeconds >= FINISHED_RATIO
    }
}