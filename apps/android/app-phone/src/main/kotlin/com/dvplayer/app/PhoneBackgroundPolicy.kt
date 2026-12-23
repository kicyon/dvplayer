package com.dvplayer.app

/**
 * 前后台切换的暂停 / 恢复判据（纯函数，单测钉住；口径与 TV 端
 * `TvBackgroundPolicy` 一致）。
 *
 * 手机壳有前台服务保活，进后台本可继续播，但按需求后台要静下来：
 * 按 HOME / 息屏 / 锁屏进后台即暂停（保留进度），回前台只自动恢复
 * 「进后台时替用户暂停的」播放；用户自己按的暂停不记，回前台保持
 * 暂停，不夺回控制权。画中画是例外：小窗还在用户眼前，不算退场。
 */

/** 进后台时要不要暂停内核：正在播（没暂停、没播完）才停。 */
internal fun pauseForBackgroundDue(paused: Boolean, ended: Boolean): Boolean =
    !paused && !ended

/** 回前台时要不要自动恢复播放：只有进后台时记了「后台暂停」才恢复。 */
internal fun resumeFromBackgroundDue(pausedByBackground: Boolean, closed: Boolean): Boolean =
    pausedByBackground && !closed