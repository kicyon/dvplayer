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

    /**
     * 对账：按核心当前的已看状态重置该条目的计数状态，**不回报翻转**。
     *
     * 计数状态只记得「本进程最近一次进度保存时的已看状态」。核心状态被不经过
     * 进度保存的手段改掉时——详情页「取消已看」（setWatched）、回归测试外部
     * 种子进度文件——陈旧状态会把下一次「未看完 → ≥95%」的翻转吃掉，首页
     * 不重拉、角标陈旧（T6 真机回归观察 O1）。起播 / setWatched 成功后用它
     * 把状态拨回核心真值：已看置「已看完」（再跨阈不再 bump），未看置
     * 「未看完」（跨阈正常 bump）。
     *
     * 本方法永不产生计数：翻转计数只由 [note] 在进度保存真正跨阈时回报；
     * 对账只置状态，因此不可能造成多计，也不依赖翻转的回报时序。
     */
    fun reconcile(itemId: String, coreFinished: Boolean) {
        finished.put(itemId, coreFinished)
    }

    companion object {

        /** 与核心 `finished_entry` 相同：position / duration ≥ 0.95。 */
        const val FINISHED_RATIO = 0.95

        /** 单条进度是否算看完：时长已知且比例 ≥ 95%（恰好 95% 算）。 */
        fun isFinishedRatio(positionSeconds: Long, durationSeconds: Long): Boolean =
            durationSeconds > 0 && positionSeconds.toDouble() / durationSeconds >= FINISHED_RATIO
    }
}