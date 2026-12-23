package com.dvplayer.ui.phone.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.delay

/**
 * 输入框聚焦时把它滚进最近可滚动容器的可视区。
 *
 * 键盘弹出时窗口会让出空间（manifest 的 adjustResize / 容器的 imePadding），
 * 但内容自己不会把聚焦的那一行挪进可视区：页面停在中下部时输入框连同已输入
 * 的内容会一起留在键盘后面。聚焦时 bringIntoView 一次；窗口缩让和键盘动画
 * 不同步，所以键盘显隐变化与一段延时后再各补一次，避免按旧视口算位置。
 * 键盘收起后没有任何额外 padding 残留。
 *
 * 与 TV 端表单聚焦滚动的口径一致（BringIntoViewRequester + onFocusChanged）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Modifier.imeBringIntoView(): Modifier {
    val bringIntoView = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        bringIntoView.bringIntoViewSafely()
        // 窗口缩让/键盘动画晚于聚焦事件完成，动画结束后按新视口再补一次；
        // 输入框本来就可滚动容器里时这第二次是空操作。
        delay(KEYBOARD_SETTLE_MS)
        bringIntoView.bringIntoViewSafely()
    }
    LaunchedEffect(imeVisible) {
        if (focused) bringIntoView.bringIntoViewSafely()
    }
    return this
        .bringIntoViewRequester(bringIntoView)
        .onFocusChanged { focused = it.isFocused }
}

/** bringIntoView 在没有可滚动祖先等情况下会抛异常，输入框不该因此崩。 */
private suspend fun BringIntoViewRequester.bringIntoViewSafely() {
    runCatching { bringIntoView() }
}

private const val KEYBOARD_SETTLE_MS = 450L