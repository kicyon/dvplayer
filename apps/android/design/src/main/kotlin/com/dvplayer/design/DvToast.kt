package com.dvplayer.design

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
import androidx.compose.runtime.mutableIntStateOf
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 应用内通知的时长口径：统一替代系统 Toast（白底卡片与应用的暗色主题
 * 不协调），对齐系统 Toast 的两档时长语义。
 */
object DvToastDuration {

    /** 对齐系统 Toast.LENGTH_SHORT：约 2 秒。 */
    const val SHORT_MS = 2_000L

    /** 对齐系统 Toast.LENGTH_LONG：约 3.5 秒。 */
    const val LONG_MS = 3_500L
}

/**
 * 统一的暗色应用内通知（系统 Toast 的替代件）：黑 78% 半透明圆角卡 +
 * 白字，淡入淡出。节点不参与焦点、不拦截点击与按键，不打断按键与焦点
 * 系统。TV / 手机共用（DvSkeleton 同款共享位置）。
 *
 * [tick] 是通知的触发计数：调用方每次想弹时递增，组件据此显示 [durationMs]
 * 后自动消失（显示中再递增会刷新文案并重新起算）。命令式调用点（替代
 * `Toast.makeText(...).show()`）走 [DvToasts.show] + [DvToastHost]；
 * 触发计数自管的声明式场景直接用本组件（TV 的退出提示 TvExitHint 如此）。
 *
 * 位置由调用方经 [modifier] 定（底部居中是通知惯例，如
 * `Modifier.align(Alignment.BottomCenter).padding(...)`）。
 */
@Composable
fun DvToast(
    text: String,
    tick: Int,
    durationMs: Long = DvToastDuration.SHORT_MS,
    modifier: Modifier = Modifier,
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(tick, durationMs) {
        if (tick <= 0) return@LaunchedEffect
        visible = true
        delay(durationMs)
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

/**
 * 应用内通知的触发中枢（系统 Toast 调用习惯的平替）：各调用点在回调 /
 * 协程里 [show]，由屏幕根放置的 [DvToastHost] 负责显示——调用点与显示
 * 端之间不传状态，40 处调用点的替换因此是单行平替。
 *
 * 通知是过路提示：host 尚未组合（或已退场）时触发即弃，不排队补弹。
 * 多个 host（主屏 / 播放页各在一个窗口）独立渲染，只有最上层可见。
 */
object DvToasts {

    internal data class Request(val text: String, val durationMs: Long)

    private val _requests = MutableSharedFlow<Request>(extraBufferCapacity = 4)

    internal val requests: SharedFlow<Request> = _requests.asSharedFlow()

    /** 弹一条应用内通知；[durationMs] 缺省 SHORT_MS 档（见 [DvToastDuration]）。 */
    fun show(text: String, durationMs: Long = DvToastDuration.SHORT_MS) {
        _requests.tryEmit(Request(text, durationMs))
    }
}

/**
 * 应用内通知的宿主：屏幕根放一处（Box 的末位子节点，盖在全部内容之上），
 * 自动显示经 [DvToasts.show] 触发的全部通知。位置由 [modifier] 定（惯例
 * 底部居中，如 `Modifier.align(Alignment.BottomCenter).padding(...)`）。
 *
 * 不参与焦点、不拦截按键；host 退场组合时显示状态自然丢弃，换屏无残留。
 */
@Composable
fun DvToastHost(modifier: Modifier = Modifier) {
    var text by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    var durationMs by remember { mutableStateOf(DvToastDuration.SHORT_MS) }
    LaunchedEffect(Unit) {
        DvToasts.requests.collect { request ->
            text = request.text
            durationMs = request.durationMs
            tick++
        }
    }
    DvToast(text = text, tick = tick, durationMs = durationMs, modifier = modifier)
}