package com.dvplayer.player

/**
 * DV profile 补判的放弃窗口（纯逻辑，可单测）。
 *
 * 背景：网络源起播前不读码流，DV profile 靠 mpv 打开文件后从容器头报
 * `current-tracks/video/dolby-vision-profile`。旧实现从 `load()` 起算 5 秒
 * 放弃窗，但 loadfile 要等 GL 就绪 / 暂存释放 / HTTP open，mpv 真正打开文件
 * 可以晚好几秒——实测余量只剩 0.47s，慢机 / 差线路必然越窗；越过就永久放弃，
 * DV P5 留在硬解上整片发绿紫（IPTPQc2 少了 RPU）。
 *
 * 现在两条规则：
 * 1. 窗口改锚：5 秒从「mpv 真正打开文件」（FILE_LOADED 事件，[fileOpenAtMs]）
 *    起算。容器头的 DV 标记随轨道解析一起报出，打开后 5 秒余量充足。
 * 2. 放弃不得早于首帧：切软解只有首帧前才来得及，所以只有「首帧已渲染出
 *    （[firstFrameCount] > 0）且窗口已过期」才放弃。
 *
 * 两条兜底：无视频轨时补判无意义，立即放弃；首帧一直不来（病态源解码器始终
 * 不初始化、embed 直出模式没有帧计数）时按 [ABSOLUTE_TIMEOUT_MS] 绝对超时放弃，
 * 免得无限轮询属性。放弃原因进日志，现场能分清「真不是 DV」还是「窗口被慢
 * 起播吃掉了」。
 */
object DvProfileWindow {

    /** 文件打开后的判定窗：DV 标记随容器头解析报出，5 秒足够。 */
    const val WINDOW_MS = 5_000L

    /** 绝对兜底：load 后这么久仍没等到首帧（病态源 / embed 无帧计数）就放弃。 */
    const val ABSOLUTE_TIMEOUT_MS = 30_000L

    /** 放弃原因。[label] 进日志，方便现场区分兜底路径。 */
    enum class GiveUpReason(val label: String) {
        /** 文件没有视频轨：DV 补判无意义。 */
        NO_VIDEO_TRACK("无视频轨"),

        /** 首帧已渲染且判定窗（打开后 5 秒）过期：容器没给 DV 标记。 */
        WINDOW_EXPIRED("首帧已出且判定窗过期"),

        /** 首帧始终没来，load 后绝对超时（病态源 / embed 模式无帧计数）。 */
        TIMEOUT("首帧未出且超时兜底"),
    }

    /**
     * 判断是否该放弃补判。返回 null = 继续等；否则给出放弃原因。
     *
     * @param nowMs 当前 elapsedRealtime
     * @param loadAtMs [load] 调用时刻（绝对超时的锚）
     * @param fileOpenAtMs mpv 真正打开文件的时刻；0 = 还没打开（窗口不起算）
     * @param firstFrameCount mpv 实际渲染出的视频帧数
     * @param tracksKnown 轨道列表是否已拿到（false = 文件还没打开）
     * @param hasVideoTrack 轨道里有没有视频轨
     */
    fun decideGiveUp(
        nowMs: Long,
        loadAtMs: Long,
        fileOpenAtMs: Long,
        firstFrameCount: Long,
        tracksKnown: Boolean,
        hasVideoTrack: Boolean,
    ): GiveUpReason? {
        if (tracksKnown && !hasVideoTrack) return GiveUpReason.NO_VIDEO_TRACK
        val windowExpired = fileOpenAtMs > 0 && nowMs - fileOpenAtMs > WINDOW_MS
        // 首帧前不放弃：切换只有首帧前才来得及，早弃 = 整片硬解 DV。
        if (windowExpired && firstFrameCount > 0) return GiveUpReason.WINDOW_EXPIRED
        if (nowMs - loadAtMs > ABSOLUTE_TIMEOUT_MS) return GiveUpReason.TIMEOUT
        return null
    }
}