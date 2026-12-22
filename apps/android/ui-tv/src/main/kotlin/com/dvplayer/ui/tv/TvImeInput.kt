package com.dvplayer.ui.tv

import android.content.Context
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodSubtype
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import com.dvplayer.data.TvKeyboardMode
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvToastDuration

/**
 * 当前生效的键盘模式：TvApp 按 TvKeyboardPrefs 提供，设置页切换即时生效。
 * 未提供时缺省屏幕键盘（与偏好默认档一致；Robolectric 直组屏幕的测试
 * 不必提供 provider）。
 */
val LocalTvKeyboardMode = compositionLocalOf { TvKeyboardMode.Screen }

/** 「键盘」设置行 / 弹层的两值展示标签。 */
internal fun tvKeyboardModeLabel(mode: TvKeyboardMode): String = when (mode) {
    TvKeyboardMode.Screen -> "屏幕键盘"
    TvKeyboardMode.System -> "系统键盘"
}

/**
 * 输入处「用系统键盘」的口径：用户选了系统键盘、且设备有可用 IME。
 * 选了系统键盘但没有可用 IME 时回退屏幕键盘（调用方照常渲染 [TvKeyboard]，
 * 并经 [TvImeFallbackNotice] 提示），不留「选了却弹不出来且无提示」的死路。
 * 有单测钉住。
 */
internal fun tvUseSystemKeyboard(mode: TvKeyboardMode, imeAvailable: Boolean): Boolean =
    mode == TvKeyboardMode.System && imeAvailable

/**
 * 设备是否有可用输入法 IME：启用的 IME 里至少有一个不是本应用、且可能
 * 弹出键盘的（见 [tvImeMayShowKeyboard]）。
 *
 * 排除两类「看着有、实际弹不出键盘」的情况：本应用自身（不内置 IME，
 * 双保险）与仅语音 / passthrough 的 IME（聚焦文本框弹不出键盘，只有
 * voice 子类型——tv4k 模拟器上启用的 VoiceInputMethodService 就是实例）。
 * 没有可用 IME 时系统键盘选项仍可见，但选不上（提示后留在屏幕键盘）、
 * 输入处回退屏幕键盘并提示，不留「选了却弹不出来且无提示」的死路。
 * 查询异常一律按不可用处理。
 */
internal fun tvHasUsableIme(context: Context): Boolean = runCatching {
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        ?: return@runCatching false
    imm.enabledInputMethodList
        .filter { it.packageName != context.packageName }
        .any { tvImeMayShowKeyboard(imm, it) }
}.getOrDefault(false)

/**
 * IME 是否可能弹出键盘：按启用的子类型里有没有 keyboard 模式判定
 * （voice 等其它模式不算）。子类型查询异常时按「可能」处理——宁可放过
 * 一台仅有语音 IME 的设备（输入框仍可聚焦、BACK 可用，不致死锁），也
 * 不误杀有键盘的设备。keyboard 模式值用字面量（公开 SDK 的
 * [InputMethodSubtype] 没有暴露 MODE_KEYBOARD 常量）。
 */
private fun tvImeMayShowKeyboard(imm: InputMethodManager, info: InputMethodInfo): Boolean =
    runCatching {
        // 带参数的 getter 没有短名合成属性，用全名调用。
        imm.getEnabledInputMethodSubtypeList(info, true)
            .any { it.mode == "keyboard" }
    }.getOrDefault(true)

/**
 * 选了系统键盘但设备没有可用 IME 时提示一次（输入处回退屏幕键盘的伴随
 * 说明）。各输入处在回退分支旁调用；屏幕键盘档是空操作。
 */
@Composable
internal fun TvImeFallbackNotice() {
    val context = LocalContext.current
    val mode = LocalTvKeyboardMode.current
    androidx.compose.runtime.LaunchedEffect(mode) {
        if (mode == TvKeyboardMode.System && !tvHasUsableIme(context)) {
            DvToasts.show("未检测到可用输入法，已使用屏幕键盘", DvToastDuration.LONG_MS)
        }
    }
}

/**
 * 系统键盘输入区：BasicTextField + 「完成」按钮（[TvImeInput] 的调用方
 * 都在弹层 / 输入态里，屏幕键盘的「完成」键在这里由按钮承担）。
 *
 * TV 语义：初始焦点落输入框、焦点落定后拉起系统 IME（TV 上聚焦不一定
 * 自动弹键盘，显式请求一次；没有可用 IME 时调用方已先回退屏幕键盘，
 * 不会走到这里）。IME 弹出期间 DPAD 导航交给 IME、BACK 先收键盘（系统
 * 语义），键盘收起后弹层自己的 BackHandler 再接；焦点环 2dp 主色照旧，
 * 不被键盘抢乱。键盘样式 / 候选由系统 IME 决定，应用不干预。
 *
 * [secret] 走 PasswordVisualTransformation 脱敏（眼睛切换是屏幕键盘弹层
 * 的专属件，系统键盘档没有它，脱敏由输入法侧完成）。[placeholder] 空值
 * 占位；[doneLabel] 完成按钮文案（搜索页传「搜索」，与屏幕键盘主键同文案）。
 */
@Composable
internal fun TvImeInput(
    value: String,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    secret: Boolean = false,
    placeholder: String = "在这里输入…",
    doneLabel: String = "完成",
) {
    val palette = DvTheme.palette
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    var hasFocus by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(
                color = palette.text,
                fontSize = 16.sp,
                fontWeight = FontWeight.Normal,
            ),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(palette.accent),
            visualTransformation = if (secret) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester)
                .onFocusChanged { hasFocus = it.isFocused }
                .background(palette.surfaceAlt, shape)
                .tvFocusRing(hasFocus, shape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            decorationBox = { innerTextField ->
                Box {
                    if (value.isEmpty()) {
                        Text(placeholder, color = palette.faint, fontSize = 16.sp)
                    }
                    innerTextField()
                }
            },
        )
        Spacer(Modifier.width(10.dp))
        TvDialogButton(text = doneLabel, onClick = onDone)
    }
    // 初始焦点落输入框；焦点落定后再拉 IME（requestFocus 下一帧才落定，
    // 分开两个 effect 保证顺序）。
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    androidx.compose.runtime.LaunchedEffect(hasFocus) {
        if (hasFocus) keyboardController?.show()
    }
}