package com.dvplayer.app.tv

import com.dvplayer.core.SubtitleInfo
import com.dvplayer.data.TrackLabels
import com.dvplayer.player.TrackInfo

/**
 * 没手动选过字幕时的默认选择（纯函数，单测钉住）。
 *
 * 口径照手机端 [com.dvplayer.app.PlaybackSession] 的 resolveAutoSubtitle
 * （与桌面端 applyTrackPrefsIfNeeded 同源）：
 * 1. 轨上有语言 / 标题时直接按轨判定：简体 → 繁体 → 任意中文；
 * 2. 轨上认不出（原盘 remux 只有 `HDMV PGS_SUBTITLE`、lang 为空）：借服务器
 *    字幕表算下标（外挂轨要滤掉，下标才对回内核内嵌轨序）；
 * 3. 都不行取第一条中文（保底）。
 *
 * 没有中文可挑返回 null（不硬开英文轨）。
 */
internal fun resolveAutoSubtitle(
    subtitles: List<TrackInfo>,
    serverSubtitles: List<SubtitleInfo> = emptyList(),
): TrackInfo? {
    if (subtitles.isEmpty()) return null

    val hasLanguage = subtitles.any {
        !it.language.isNullOrBlank() || !it.title.isNullOrBlank()
    }
    if (hasLanguage) {
        var simplified: TrackInfo? = null
        var traditional: TrackInfo? = null
        var chinese: TrackInfo? = null
        for (track in subtitles) {
            if (chinese == null && TrackLabels.isChinese(track.language, track.title)) chinese = track
            if (simplified == null && TrackLabels.isSimplified(track.language, track.title)) simplified = track
            if (traditional == null && TrackLabels.isTraditional(track.language, track.title)) traditional = track
        }
        val chosen = simplified ?: traditional ?: chinese
        if (chosen != null) return chosen
    }

    // 轨上认不出语言：借服务器字幕表（与手机端 / 详情页同一套规则）。外挂轨滤掉：
    // 算出的下标要回去取内核的内嵌轨序，服务器表含外挂轨时会对错位。
    val server = serverSubtitles.filter { !it.isExternal }
    if (server.isNotEmpty()) {
        val index = TrackLabels.resolveSubtitle(saved = -1, subtitles = server)
        return if (index >= 0) subtitles.getOrNull(index) else null
    }

    return subtitles.firstOrNull { TrackLabels.isChinese(it.language, it.title) }
}
