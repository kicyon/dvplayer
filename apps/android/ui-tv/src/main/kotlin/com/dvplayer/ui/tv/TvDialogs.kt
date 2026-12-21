package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme

// ------------------------------------------------------------------ 弹层共用件
// 源管理（TvSourceForm）与设置页共用；设置页原有的弹层
// 原样搬到这里，视觉与 BACK 语义不变。

/** 弹层外壳：全屏压暗 + 居中卡片。BACK 由各弹层自己的 BackHandler 接。 */
@Composable
fun DialogShell(content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.65f)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .background(DvTheme.palette.surface, RoundedCornerShape(16.dp))
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
                .padding(20.dp),
        ) {
            content()
        }
    }
}

/** 弹层按钮：玻璃胶囊，焦点环 2dp 主色；[enabled] = false 时置灰且不可点。 */
@Composable
fun TvDialogButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color? = null,
    focusRequester: FocusRequester? = null,
    enabled: Boolean = true,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .then(if (enabled) Modifier.onFocusChanged { focused = it.isFocused } else Modifier)
            .then(
                if (enabled) {
                    Modifier.clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .background(if (enabled && focused) palette.glassPill else palette.glass, shape)
            .tvFocusRing(enabled && focused, shape)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = (color ?: palette.text).copy(alpha = if (enabled) 1f else 0.45f),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** 档位选择弹层：居中卡片 + 可聚焦选项列表，初始焦点落当前档。 */
class TvPickerState(
    val title: String,
    val subtitle: String?,
    val options: List<String>,
    val selected: Int,
    val onPick: (Int) -> Unit,
)

@Composable
fun TvPickerDialog(
    title: String,
    subtitle: String?,
    options: List<String>,
    selected: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    val selectedFocus = remember(selected) { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { selectedFocus.requestFocus() }
    }
    DialogShell {
        Column(Modifier.widthIn(max = 420.dp)) {
            Text(title, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Spacer(Modifier.height(6.dp))
                Text(subtitle, color = palette.faint, fontSize = 12.sp)
            }
            Spacer(Modifier.height(14.dp))
            options.forEachIndexed { index, option ->
                TvPickerOption(
                    text = option,
                    selected = index == selected,
                    focusRequester = if (index == selected) selectedFocus else null,
                    onClick = { onPick(index) },
                )
            }
            Spacer(Modifier.height(14.dp))
            TvDialogButton(text = "取消", onClick = onDismiss)
        }
    }
}

@Composable
private fun TvPickerOption(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(9.dp)
    Row(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(if (focused) palette.glass else Color.Transparent, shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = if (selected) palette.accentInk else palette.text,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            DvGlyph(DvGlyph.Check, tint = palette.accentInk, sizeDp = 13)
        }
    }
}

/** 删除确认弹层：初始焦点落「取消」（破坏性操作不默认选中）。 */
@Composable
fun TvConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    val cancelFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { cancelFocus.requestFocus() }
    }
    DialogShell {
        Column(Modifier.widthIn(max = 420.dp)) {
            Text(title, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(message, color = palette.muted, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvDialogButton(
                    text = "取消",
                    focusRequester = cancelFocus,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                TvDialogButton(
                    text = confirmText,
                    onClick = onConfirm,
                    color = palette.danger,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 文本输入弹层：标题 + 草稿实时回显 + 键盘，OK 逐键输入、
 * 「完成」保存（[onSave]），BACK 不保存直接收。
 *
 * 键盘按设置页「键盘」选项分两档（[LocalTvKeyboardMode]）：
 * - 屏幕键盘（默认）：[TvKeyboard] 弹层，与源表单的键盘编辑态同一套
 *   惯例（不拉 IME、焦点自动落键盘首键）；弹层宽度按键盘三行最宽
 *   （数字行 763dp）给到 800dp，键不被裁。
 * - 系统键盘：设备 IME（[TvImeInput]），焦点落输入框拉起键盘；设备
 *   没有可用 IME 时回退屏幕键盘并提示（[TvImeFallbackNotice]）。
 *
 * [secret] 只影响回显（屏幕键盘档 • 替代字符 + 眼睛切换；系统键盘档走
 * 密码视觉变换），不影响存储；草稿有内容时回显框右侧给眼睛切换目标
 * （DPAD 可达、OK 切明文 / 脱敏），切换只改显示；
 * [symbols] 开符号层（地址 / 代理 / Token 这类要 `. : /` 的字段用）；
 * [chinese] 开屏上拼音候选层（目前调用方都是 ASCII 字段，默认关）。
 */
@Composable
fun TvInputDialog(
    title: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    symbols: Boolean = false,
    chinese: Boolean = false,
    secret: Boolean = false,
    confirmLabel: String = "完成",
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    var draft by remember { mutableStateOf(initial) }
    // 敏感草稿的明文切换态：只影响回显，不改草稿。
    var revealed by remember { mutableStateOf(false) }
    // 系统键盘档：用户选了且设备有可用 IME 才走 IME；否则回退屏幕键盘。
    val useIme = tvUseSystemKeyboard(LocalTvKeyboardMode.current, tvHasUsableIme(context))
    TvImeFallbackNotice()
    BackHandler(enabled = true) { onDismiss() }
    DialogShell {
        Column(Modifier.widthIn(max = 800.dp)) {
            Text(title, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(12.dp))
            if (useIme) {
                // 系统键盘档：输入框即回显（敏感字段密码视觉变换），
                // 「完成」按钮承担屏幕键盘主键的保存语义。
                TvImeInput(
                    value = draft,
                    onValueChange = { draft = it },
                    onDone = { onConfirm(draft) },
                    secret = secret,
                )
            } else {
                // 草稿回显：空串给占位保证输入框「在」，secret 显示 •。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(palette.surfaceAlt, RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = when {
                                draft.isEmpty() -> "在这里输入…"
                                secret -> tvSecretEcho(draft, revealed)
                                else -> draft
                            },
                            color = if (draft.isEmpty()) palette.faint else palette.text,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        // 敏感草稿有内容时给眼睛切换目标（没内容没有可切换的东西）。
                        if (secret && draft.isNotEmpty()) {
                            Spacer(Modifier.width(8.dp))
                            TvSecretEyeToggle(
                                revealed = revealed,
                                onToggle = { revealed = !revealed },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                TvKeyboard(
                    onType = { draft += it },
                    onBackspace = { draft = draft.dropLast(1) },
                    onClear = { draft = "" },
                    onSearch = { onConfirm(draft) },
                    symbols = symbols,
                    chinese = chinese,
                    confirmLabel = confirmLabel,
                )
            }
        }
    }
}
