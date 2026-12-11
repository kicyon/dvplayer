package com.dvplayer.ui.phone.player

import com.dvplayer.core.PlayRecord

/**
 * 选集面板里一集的播放进度：从核心 [PlayRecord] 换算来的展示值。
 *
 * UI 模型层不直接透传核心类型（同 [PlayerUiModel] 的约定），由
 * [withEpisodeRecords] 做一次映射。阈值与「观看」页继续观看卡同一条：
 * ≥ 98% 算「已看完」，< 1% 还没开始看（都不画进度条，满格条会让人
 * 以为没看完，和详情页选集卡的规则一致）。
 */
data class PlayerEpisodeRecord(
    val positionMs: Long,
    val durationMs: Long,
) {
    /** 已看进度 0..1；时长未知（没刮削到）算 0，不画条。 */
    val fraction: Float
        get() = if (durationMs <= 0) 0f
        else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** 已看完：和「观看」页继续观看卡的「已看完」同一阈值（≥ 0.98）。 */
    val finished: Boolean
        get() = durationMs > 0 && fraction >= FINISHED_FRACTION

    /** 画不画细进度条：没开始（≤ 1%）和已看完都不画。 */
    val showsBar: Boolean
        get() = fraction > BAR_MIN_FRACTION && !finished

    companion object {
        /** 「已看完」阈值，与观看页 `recordSub` 的 0.98 一致。 */
        const val FINISHED_FRACTION = 0.98f

        /** 进度条起画阈值，与详情页选集卡的 `progress > 0.01` 一致。 */
        const val BAR_MIN_FRACTION = 0.01f
    }
}

/**
 * 把观看记录按 itemId 映射到选集上，供选集面板画每集的播放进度。
 *
 * 数据与「观看」页的继续观看同源：核心 `records()`（跨源合并、按最近播放
 * 倒序；itemId 带源前缀，和 `children()` 返回的条目 id 一一对应——详情页
 * 的续播集匹配（`DetailScreen.pickResumeEpisode`）就是同一条规则）。
 *
 * 记录挂在**实际播放的条目**上（剧集就是那一集的 id，`PlaybackSession`
 * 每 10 秒上报的就是它）；[PlayRecord.parentId] / [PlayRecord.seriesId]
 * 是所属季 / 剧，用途是「从记录找回容器」（详情页续播、桌面端 Playlists），
 * 不属于任何一集，这里不映射到单集上。
 *
 * 同一 itemId 多条记录时取第一条——records 已按最近播放倒序，第一条最新。
 * 没有任何记录时原样返回（不复制列表）。
 */
fun withEpisodeRecords(
    episodes: List<PlayerEpisode>,
    records: List<PlayRecord>,
): List<PlayerEpisode> {
    if (episodes.isEmpty() || records.isEmpty()) return episodes
    val byId = HashMap<String, PlayRecord>()
    for (record in records) {
        if (!byId.containsKey(record.itemId)) byId[record.itemId] = record
    }
    return episodes.map { episode ->
        val id = episode.id ?: return@map episode
        val record = byId[id] ?: return@map episode
        episode.copy(
            record = PlayerEpisodeRecord(
                positionMs = record.positionSeconds.coerceAtLeast(0) * 1000,
                durationMs = record.durationSeconds.coerceAtLeast(0) * 1000,
            ),
        )
    }
}