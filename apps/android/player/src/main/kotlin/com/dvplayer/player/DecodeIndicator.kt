package com.dvplayer.player

/**
 * 播放页规格行 HW/SW 解码指示的更新规则（纯逻辑，可单测）。
 *
 * 内核报出的解码方式会中途变：网络源起播后 DV P5 补判可能把硬解切成软解并
 * 重建视频链。指示要跟着实际解码走，否则切了软解规格行还挂着 HW。规则：
 *
 * - 内核报出值且与当前指示不同 → 更新；
 * - 报出值与当前相同 → 不动（避免每个状态事件都重写状态）；
 * - 报不出（null：解码器还没起 / 视频链重建中）→ 保持上一个值，指示不闪没。
 */
object DecodeIndicator {
    /**
     * @param current 当前指示值；null = 还没报过
     * @param observed 内核当前报出的解码方式；null = 报不出
     * @return 要写入的指示值；与 [current] 相同时调用方无需更新状态
     */
    fun updated(current: Boolean?, observed: Boolean?): Boolean? = observed ?: current
}