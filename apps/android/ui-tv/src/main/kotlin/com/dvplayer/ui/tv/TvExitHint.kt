package com.dvplayer.ui.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * 双击 BACK 退出的暗色提示（应用内通知）：系统 Toast 的白底卡片与应用暗色
 * 主题不协调，改为应用内覆盖提示——暗色半透明圆角卡 + 白字。显示时长对齐
 * 双击确认窗口 [TvBackExitGate.WINDOW_MS]：提示覆盖整个窗口期，用户按第二
 * 下时提示还在屏上；到期自动消失。
 *
 * [tick] 是提示触发计数：调用方每次 SHOW_HINT 递增，组件据此重新起算显示 +
 * 自动消失（超窗重算后再按第一下会重新弹出）。节点不参与焦点、不拦截点击，
 * 不打断按键与焦点系统。
 */
@Composable
fun TvExitHint(
    text: String,
    tick: Int,
    modifier: Modifier = Modifier,
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(tick) {
        if (tick <= 0) return@LaunchedEffect
        visible = true
        delay(TvBackExitGate.WINDOW_MS)
        visible = false
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(180)),
        modifier = modifier,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(999.dp))
                .padding(horizontal = 28.dp, vertical = 14.dp),
        ) {
            Text(
                text,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}