package com.dvplayer.data

/**
 * 播放器标题的规整规则，手机顶栏 / 通知栏与 TV 播放页共用。
 *
 * 约定照桌面端（Windows `PlayWindow.DisplayTitle` / macOS `PlayerSession.displayTitle`，
 * 见 `docs/UI-DESIGN.md`「单集没有标题时顶栏用『剧名 + 集号』拼，不显示『（未命名）』」）：
 * 刮削失败时服务端会写「（未命名）」这类占位标题（飞牛给全角括号，Emby / Jellyfin
 * 核心层给半角括号），这种标题不算数——展示前要过滤掉，否则顶栏就顶着它。
 */
object PlayerTitles {

    /**
     * 返回可用的标题；空白或「未命名 / 未知」占位返回 null。
     *
     * 判定与 Windows 的 `IsRealTitle` 同一口径：含「未命名」或「未知」字样即视为
     * 占位——全角「（未命名）」、半角「(未命名)」、裸「未命名」都覆盖。
     */
    fun realTitle(raw: String?): String? {
        val title = raw?.trim().orEmpty()
        if (title.isEmpty()) return null
        if (title.contains("未命名") || title.contains("未知")) return null
        return title
    }
}
