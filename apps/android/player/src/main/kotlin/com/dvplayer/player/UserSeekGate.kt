package com.dvplayer.player

/**
 * 用户 seek 在「内核时长未知」时的挂起决策（纯逻辑，可单测）。
 *
 * 背景：播放页进度条的总时长按「内核时长 → 服务端时长」兜底（服务端元数据
 * 常比容器先就绪），UI 层「时长未知就不动」的守卫拦不住「服务端有、内核没有」
 * 的组合。这时把 `seek <target> absolute` 盲发给内核并不可靠：mpv 对时长未知
 * 的流做绝对 seek 行为未定义（现场报告：拖进度条直接跳到片尾），会话层必须
 * 自己拦。
 *
 * 规则：内核自己的时长就绪（> 0）才立即发 seek；否则挂起目标，等内核报出时长
 * 的那一刻再执行（会话的事件循环里落地）。时长始终报不出的流（直播 / 容器缺
 * duration）挂起永不落地——这类流上绝对 seek 本来就没有意义，停在原处好过
 * 跳到片尾。
 *
 * 挂起的目标就是用户给的原值（只夹非负）：与续播点的「片尾 5 秒内当已看完、
 * 从头播」兜底不同，用户主动 seek 的目标一律照办，不做任何改写。
 */
object UserSeekGate {

    /** [decide] 的结果：立即发，或挂起等时长。 */
    sealed interface Decision {
        /** 内核时长已就绪：立即 seek 到 [targetMs]。 */
        data class SeekNow(val targetMs: Long) : Decision

        /** 内核时长未知：挂起 [targetMs]，时长报出后再 seek。 */
        data class Hold(val targetMs: Long) : Decision
    }

    /**
     * @param kernelDurationMs 内核报出的时长（ms）；≤ 0 = 未知（mpv 的 -1、
     *   ExoPlayer 的 TIME_UNSET 都已被各内核归一成 ≤ 0）。
     * @param targetMs 用户 seek 的目标（ms），调用方已夹非负。
     */
    fun decide(kernelDurationMs: Long, targetMs: Long): Decision =
        if (kernelDurationMs > 0) Decision.SeekNow(targetMs) else Decision.Hold(targetMs)
}