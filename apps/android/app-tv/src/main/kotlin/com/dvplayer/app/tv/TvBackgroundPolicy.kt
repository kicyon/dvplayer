package com.dvplayer.app.tv

/**
 * 前后台切换的暂停 / 恢复判据（纯函数，单测钉住）。
 *
 * TV 端没有前台服务保活：按 HOME / 息屏进后台后系统会销毁 Surface（embed 直出
 * 链路随即拆 VO），播放必须停——不停的话声音漏在后台，重进应用时后台期的
 * 拆 / 建 VO 命令还会在核心锁上排成超时长龙，叠出黑屏「正在起播」。
 * 回前台（onStart）只在「是我们替用户暂停的」时自动恢复；用户自己按的暂停
 * 不记，回前台保持暂停（不夺回控制权）。
 */

/** 进后台时要不要暂停内核：正在播（没暂停、没播完）才停。 */
internal fun pauseForBackgroundDue(paused: Boolean, ended: Boolean): Boolean =
    !paused && !ended

/** 回前台时要不要自动恢复播放：只有进后台时记了「后台暂停」才恢复。 */
internal fun resumeFromBackgroundDue(pausedByBackground: Boolean, closed: Boolean): Boolean =
    pausedByBackground && !closed
