package com.dvplayer.ui.tv

import android.os.SystemClock

/**
 * 双击 BACK 退出确认门（播放页与应用首页共用）：BACK 到达「应退出」语义时，
 * 第一下只提示（[Decision.SHOW_HINT]），约 [WINDOW_MS] 窗口内的第二下才真退出
 * （[Decision.EXIT]）；超窗重新起算（第二下视为新第一下，再提示）。
 *
 * 背景：TV 遥控器误触 BACK 直接退出播放 / 应用体验差，主流 TV 应用普遍做
 * 「再按一次退出」确认。逐层退出语义（播放页控制层可见时 BACK 先隐藏控制条；
 * 首页抽屉开着先收抽屉、非首页 tab 先回首页）不算双击：那些路径不碰本门，
 * 状态变化后由调用方 [reset]，下一次 BACK 重新从第一下起算。
 *
 * 时间源可注入（单测用假钟）；默认 [SystemClock.uptimeMillis]（单调，不受
 * 系统时间调整影响）。
 */
class TvBackExitGate(
    private val nowMs: () -> Long = { SystemClock.uptimeMillis() },
) {
    /** 双击退出的判定语义。 */
    enum class Decision {
        /** 第一下：提示「再按一次退出」，不退出。 */
        SHOW_HINT,

        /** 窗口内第二下：退出。 */
        EXIT,
    }

    /** 最近一次 BACK 的时刻；null = 没有待确认的第一下（初始 / 退出后 / [reset] 后）。 */
    private var lastBackAtMs: Long? = null

    /**
     * 记录一次 BACK：返回本次判定。窗口内的第二下给 [Decision.EXIT] 并清掉
     * 待确认（退出后不再需要）；其余情况记下本次时刻作为新的第一下。
     */
    fun onBack(): Decision {
        val now = nowMs()
        val last = lastBackAtMs
        return if (last != null && now - last <= WINDOW_MS) {
            lastBackAtMs = null
            Decision.EXIT
        } else {
            lastBackAtMs = now
            Decision.SHOW_HINT
        }
    }

    /**
     * 清掉待确认：控制层重新唤出 / 抽屉、tab、覆盖层状态变化后调用，下一次
     * BACK 重新从第一下起算（那些操作说明用户另有意图，不应累积成退出）。
     */
    fun reset() {
        lastBackAtMs = null
    }

    companion object {
        /** 双击退出确认窗口（毫秒）：两下 BACK 间隔在此之内算「连续按」，超窗重新起算。 */
        const val WINDOW_MS = 2_000L

        /** 第一下 BACK 的 toast 提示文案（播放页 / 首页同款）。 */
        const val HINT_TEXT = "再按一次退出"
    }
}