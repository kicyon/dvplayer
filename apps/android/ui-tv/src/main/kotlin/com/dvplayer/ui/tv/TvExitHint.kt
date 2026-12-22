package com.dvplayer.ui.tv

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.dvplayer.design.DvToast

/**
 * 双击 BACK 退出的暗色提示（应用内通知）：视觉与显隐逻辑在共享组件
 * [DvToast]（apps/android/design，与手机端共用同一件），这里只绑定 TV
 * 的时长口径——对齐双击确认窗口 [TvBackExitGate.WINDOW_MS]：提示覆盖
 * 整个窗口期，用户按下时提示还在屏上；到期自动消失。
 *
 * [tick] 是提示触发计数：调用方每次 SHOW_HINT 递增，组件据此显示并
 * 自动消失（超窗重算后再按第一下会重新弹出）。节点不参与焦点、不拦截
 * 点击，不打断按键与焦点系统。
 */
@Composable
fun TvExitHint(
    text: String,
    tick: Int,
    modifier: Modifier = Modifier,
) {
    DvToast(
        text = text,
        tick = tick,
        durationMs = TvBackExitGate.WINDOW_MS,
        modifier = modifier,
    )
}