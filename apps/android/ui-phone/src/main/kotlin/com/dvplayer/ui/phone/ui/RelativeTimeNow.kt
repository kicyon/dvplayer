package com.dvplayer.ui.phone.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * 相对时间文案用的「现在」（epoch 毫秒），以 Compose 状态返回。
 *
 * 「X 小时前」这类文案是在组合期算的；没有随时间推进的时间源，应用从后台
 * 回前台后文案会停在上一次组合算出的旧值（后台放几个小时回来仍显示「刚刚」）。
 * 这里在 [Lifecycle.Event.ON_START]（回前台）时把状态校正到真实「现在」，触发重组。
 *
 * 校正**延后**到 resume 过渡结束（[RESUME_SETTLE_MS]）再写：实测个别老设备
 * （Android 9）在 resume 动画期间的重组会让网格渲染层丢一帧不恢复，延后写
 * 可避开该窗口，回前台第一屏先按旧值显示、过渡结束后自动刷新为真值。
 *
 * [now] 可注入，便于单测拨动时钟验证文案确实会重算。
 */
@Composable
fun rememberRelativeTimeNow(
    now: () -> Long = systemNow,
): Long {
    var nowTick by remember { mutableLongStateOf(now()) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, now) {
        val handler = Handler(Looper.getMainLooper())
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({ nowTick = now() }, RESUME_SETTLE_MS)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            handler.removeCallbacksAndMessages(null)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    return nowTick
}

/** 回前台后延后多久再校正「现在」：盖过 resume/转场动画窗口。 */
const val RESUME_SETTLE_MS = 600L

/**
 * 默认时钟。顶层稳定引用：每次组合新建 lambda 会让 [rememberRelativeTimeNow]
 * 里以它为 key 的 effect 反复重启（观察者反复增删）。
 */
private val systemNow: () -> Long = { System.currentTimeMillis() }