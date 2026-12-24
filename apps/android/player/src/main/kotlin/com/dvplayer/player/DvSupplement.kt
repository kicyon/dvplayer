package com.dvplayer.player

/**
 * DV 补判读到 profile 后的处理动作（纯逻辑，可单测）。
 *
 * 背景：网络源的 DV profile 靠 mpv 打开文件后从容器头报出
 * （`current-tracks/video/dolby-vision-profile`）。只有 P5 需要退回软解——
 * 它是 IPTPQc2，硬解少了 RPU 会发绿紫；P7 / P8 的 BL 是 HDR10 兼容层，
 * 硬解颜色正确。
 *
 * 但补判执行时可能已经是软解：P5 可能在起播前就切好（本地 / 远端探测命中），
 * 用户也可能手动切过软解。这时动作是「保持」（不用再切、不用重建视频链），
 * 日志文案必须按实际解码状态分支——对着软解说「保持硬解」与实际行为相反，
 * 误导现场排查。
 *
 * 分支（按实际解码状态）：
 * - hwdec 已是 no → 保持软解（与 profile 无关）；
 * - hwdec 是硬解且 profile ≠ 5 → 保持硬解（P7 / P8 的 BL 是 HDR10 兼容层）；
 * - hwdec 是硬解且 profile = 5 → 切软解 + 重建视频链。
 */
object DvSupplement {

    /** 补判处理动作。 */
    enum class Action {
        /** 保持硬解（P7 / P8：BL 是 HDR10 兼容层，硬解颜色正确）。 */
        KEEP_HWDEC,

        /** 保持软解（补判前已是软解：起播前探测命中或用户手切，无需重建视频链）。 */
        KEEP_SOFT,

        /** 切软解 + 重建视频链（P5：IPTPQc2 少了 RPU 会发绿紫）。 */
        SWITCH_SOFT,
    }

    /**
     * @param profile 容器报出的 DV profile（5 / 7 / 8）
     * @param hwdec mpv `hwdec` 属性当前值；null = 读不到（按硬解对待，P5 仍尝试切）
     */
    fun decide(profile: Int, hwdec: String?): Action = when {
        hwdec == "no" -> Action.KEEP_SOFT
        profile != 5 -> Action.KEEP_HWDEC
        else -> Action.SWITCH_SOFT
    }
}