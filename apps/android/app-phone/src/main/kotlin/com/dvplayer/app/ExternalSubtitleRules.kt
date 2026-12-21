package com.dvplayer.app

import com.dvplayer.core.SubtitleTrack
import com.dvplayer.data.TrackLabels
import com.dvplayer.ui.phone.player.PlayerTrack

/**
 * 服务端外挂字幕的面板行合成规则（纯逻辑，可单测）。
 *
 * 外挂字幕轨不在内核 track-list 里（sub-add 之后才会出现），播放页的字幕面板
 * 要靠播放源的流表（`PlaySource.subtitleStreams`）合成出行来。这里封装三条规则：
 *
 * 1. 哪些合成：带直链的外挂轨、且内核还没报出来的——内核已经报出 sub-add
 *    进去的外挂轨时由内核行承担，不再重复合成；
 * 2. id 怎么给：`external:<subtitleStreams 下标>`，[PlaybackSession.selectTrack]
 *    凭它走 addSubtitle（sid 只能选已在 track-list 里的轨）；
 * 3. 选中态怎么显示：刚选中、内核还没报出来的直链由合成行显示选中态；
 *    内核报出对应轨后选中态改由内核行承担。
 */
internal object ExternalSubtitleRules {

    /** 外挂字幕面板行 id 前缀；[PlaybackSession.selectTrack] 凭它区分 addSubtitle 与 sid 选轨。 */
    const val ID_PREFIX = "external:"

    /** subtitleStreams 第 [streamIndex] 条的外挂字幕面板行 id。 */
    fun trackId(streamIndex: Int): String = "$ID_PREFIX$streamIndex"

    /**
     * 可合成面板行的外挂字幕轨：`isExternal`、带直链、且内核还没报出来。
     * 返回（subtitleStreams 下标, 轨），下标用于生成行 id。
     *
     * @param reportedExternalUrls 内核 track-list 已报出的直链（sub-add 进去的
     *   轨的 `external-filename`），它们由内核行承担，不再合成。
     */
    fun eligible(
        streams: List<SubtitleTrack>,
        reportedExternalUrls: Set<String>,
    ): List<Pair<Int, SubtitleTrack>> =
        streams.mapIndexedNotNull { index, track ->
            val url = track.url
            if (!track.isExternal || url.isNullOrBlank() || url in reportedExternalUrls) {
                null
            } else {
                index to track
            }
        }

    /**
     * 合成面板行。[labels] 与 [eligible] 一一对应（调用方把它们并入同名字幕的
     * 统一编号后切好传入）；缺号时退 [TrackLabels.subtitleLabel]。
     *
     * 第二行说明与工厂路径同约定（PlayerUiModelFactory.subtitleDetail）：
     * 格式 / 编码 · 图形 · 外挂。语言已在轨名里，detail 不再重复。
     */
    fun rows(
        eligible: List<Pair<Int, SubtitleTrack>>,
        labels: List<String>,
        pendingUrl: String?,
    ): List<PlayerTrack> = eligible.mapIndexed { offset, (streamIndex, track) ->
        PlayerTrack(
            title = labels.getOrNull(offset)
                ?: TrackLabels.subtitleLabel(track.language, null),
            detail = listOfNotNull(
                track.format?.ifBlank { null } ?: track.codec?.ifBlank { null },
                if (track.isBitmap) "图形" else null,
                "外挂",
            ).joinToString(" · "),
            selected = pendingUrl != null && pendingUrl == track.url,
            id = trackId(streamIndex),
        )
    }
}