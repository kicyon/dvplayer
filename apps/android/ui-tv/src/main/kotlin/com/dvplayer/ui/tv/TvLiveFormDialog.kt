package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.dvplayer.core.IptvSubscription
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.launch

/**
 * 直播订阅表单：全屏弹层，照 [TvSourceFormDialog] 的模式（DialogShell +
 * 内部滚动 + OK 逐字段进键盘编辑态：屏幕键盘 [TvKeyboard] / 系统键盘
 * [TvImeInput]，按设置页「键盘」选项，没有可用 IME 时回退屏幕键盘）。
 *
 * 字段对齐手机侧 IptvEditSheet：配置链接（必填，校验非空 + http(s) 前缀）、
 * 配置名称（留空用核心默认「直播订阅」）、节目单地址、自动刷新 + 九档间隔
 * （[TvPickerDialog]）、User-Agent / Referer / 代理（多行自定义 Header 首期
 * 不做）、四个显示开关与「将以上请求头用于添加配置」。
 *
 * 动作「仅保存」/「保存并刷新」（同手机语义，仅保存保留现有频道）：
 * [onSave] 负责落盘（IptvCore.save）与可选刷新，抛错时弹层留在原处、
 * 错误内联显示；成功后收弹层回直播页。BACK 先收键盘再收弹层。
 */
@Composable
fun TvLiveFormDialog(
    initial: IptvSubscription? = null,
    onDismiss: () -> Unit,
    /** 落盘 + 可选刷新；失败抛错（弹层内联显示错误并留在原处）。 */
    onSave: suspend (subscription: IptvSubscription, refresh: Boolean) -> Unit,
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var values by remember { mutableStateOf(tvLiveFormValuesOf(initial)) }
    // 键盘编辑态：非空时弹层整体换成「字段回显 + 键盘」。
    var editingField by remember { mutableStateOf<TvLiveField?>(null) }
    var draft by remember { mutableStateOf("") }
    // 键盘收起后把焦点还给哪个字段行；弹层刚打开时是第一个字段（配置链接）。
    var pendingFocus by remember { mutableStateOf<TvLiveField?>(null) }
    val fieldFocus = remember { mutableStateMapOf<TvLiveField, FocusRequester>() }
    fun focusFor(field: TvLiveField): FocusRequester =
        fieldFocus.getOrPut(field) { FocusRequester() }

    var saving by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }
    // 刷新间隔档位选择弹层。
    var intervalOpen by remember { mutableStateOf(false) }

    // 键盘两档（设置页「键盘」选项）：系统键盘档要求设备有可用 IME，
    // 没有就回退屏幕键盘并提示；BACK 在 IME 弹出时先收键盘（系统语义）。
    val useIme = tvUseSystemKeyboard(LocalTvKeyboardMode.current, tvHasUsableIme(context))
    TvImeFallbackNotice()

    // 初始焦点落第一个字段：字段行要等这一轮组合挂完才能 requestFocus，
    // 下一轮再要（同源表单口径）。
    LaunchedEffect(Unit) {
        pendingFocus = TvLiveField.Url
    }

    fun openField(field: TvLiveField) {
        if (saving) return
        draft = when (field) {
            TvLiveField.Url -> values.url
            TvLiveField.Name -> values.name
            TvLiveField.Epg -> values.epgUrl
            TvLiveField.UserAgent -> values.userAgent
            TvLiveField.Referer -> values.referer
            TvLiveField.Proxy -> values.proxy
        }
        editingField = field
        formError = null
    }

    fun commitField() {
        val field = editingField ?: return
        values = when (field) {
            TvLiveField.Url -> values.copy(url = draft)
            TvLiveField.Name -> values.copy(name = draft)
            TvLiveField.Epg -> values.copy(epgUrl = draft)
            TvLiveField.UserAgent -> values.copy(userAgent = draft)
            TvLiveField.Referer -> values.copy(referer = draft)
            TvLiveField.Proxy -> values.copy(proxy = draft)
        }
        pendingFocus = field
        editingField = null
    }

    fun save(refresh: Boolean) {
        if (saving) return
        // 校验口径同手机侧：trim 后非空 + http(s) 前缀，错误内联显示。
        val error = tvLiveUrlError(values.url)
        if (error != null) {
            formError = error
            return
        }
        val subscription = (initial ?: IptvSubscription()).withFormValues(values)
        saving = true
        scope.launch {
            val failure = runCatching { onSave(subscription, refresh) }.exceptionOrNull()
            saving = false
            if (failure != null) {
                formError = failure.message ?: "保存失败，请重试"
            } else {
                onDismiss()
            }
        }
    }

    // BACK：键盘开着先收键盘；保存中不撤（onSave 绑在弹层 scope 上）。
    BackHandler(enabled = !saving) {
        if (editingField != null) {
            pendingFocus = editingField
            editingField = null
        } else {
            onDismiss()
        }
    }

    DialogShell {
        val field = editingField
        if (field == null) {
            // ------------------------------------------------------------ 表单
            Column(
                Modifier
                    .widthIn(max = 720.dp)
                    .heightIn(max = 470.dp),
            ) {
                Text(
                    if (initial?.id.isNullOrEmpty()) "添加订阅" else "修改配置",
                    color = palette.text,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "支持 M3U / M3U8 / TXT 订阅地址",
                    color = palette.faint,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Spacer(Modifier.height(12.dp))
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvLiveRow(
                        label = "配置链接 · 必填",
                        value = values.url,
                        placeholder = "https://example.com/live.m3u",
                        focusRequester = focusFor(TvLiveField.Url),
                        focused = pendingFocus == TvLiveField.Url && editingField == null,
                        onClick = { openField(TvLiveField.Url) },
                    )
                    TvLiveHint("支持 M3U / M3U8 / TXT。")
                    TvLiveRow(
                        label = TvLiveField.Name.label,
                        value = values.name,
                        placeholder = "留空使用「直播订阅」",
                        focusRequester = focusFor(TvLiveField.Name),
                        focused = pendingFocus == TvLiveField.Name && editingField == null,
                        onClick = { openField(TvLiveField.Name) },
                    )
                    TvLiveRow(
                        label = TvLiveField.Epg.label,
                        value = values.epgUrl,
                        placeholder = "支持 XML 和 DIYP 接口（可选）",
                        focusRequester = focusFor(TvLiveField.Epg),
                        focused = pendingFocus == TvLiveField.Epg && editingField == null,
                        onClick = { openField(TvLiveField.Epg) },
                    )
                    TvLiveHint("优先级：此处 > 源文件 url-tvg > 全局默认。")
                    TvLiveToggleRow(
                        title = "自动刷新配置",
                        on = values.autoRefresh,
                        onChange = { values = values.copy(autoRefresh = it) },
                    )
                    if (values.autoRefresh) {
                        // 间隔行：值即当前档位文案，OK 开九档选择弹层。
                        TvLiveRow(
                            label = "刷新间隔",
                            value = tvRefreshLabel(values.refreshMinutes),
                            placeholder = "",
                            focusRequester = remember { FocusRequester() },
                            focused = false,
                            onClick = { intervalOpen = true },
                        )
                    }
                    TvLiveToggleRow(
                        title = "关闭预览图",
                        on = values.hidePreview,
                        onChange = { values = values.copy(hidePreview = it) },
                    )
                    TvLiveToggleRow(
                        title = "关闭延迟检测",
                        on = values.hideLatency,
                        onChange = { values = values.copy(hideLatency = it) },
                    )
                    TvLiveToggleRow(
                        title = "关闭内置台标",
                        on = values.hideLogo,
                        onChange = { values = values.copy(hideLogo = it) },
                    )
                    TvLiveToggleRow(
                        title = "不显示分组",
                        on = values.hideGroups,
                        onChange = { values = values.copy(hideGroups = it) },
                    )
                    TvLiveRow(
                        label = TvLiveField.UserAgent.label,
                        value = values.userAgent,
                        placeholder = "例如 qqlive",
                        focusRequester = focusFor(TvLiveField.UserAgent),
                        focused = pendingFocus == TvLiveField.UserAgent && editingField == null,
                        onClick = { openField(TvLiveField.UserAgent) },
                    )
                    TvLiveRow(
                        label = TvLiveField.Referer.label,
                        value = values.referer,
                        placeholder = "https://example.com",
                        focusRequester = focusFor(TvLiveField.Referer),
                        focused = pendingFocus == TvLiveField.Referer && editingField == null,
                        onClick = { openField(TvLiveField.Referer) },
                    )
                    TvLiveRow(
                        label = TvLiveField.Proxy.label,
                        value = values.proxy,
                        placeholder = "跟随全局（留空）",
                        focusRequester = focusFor(TvLiveField.Proxy),
                        focused = pendingFocus == TvLiveField.Proxy && editingField == null,
                        onClick = { openField(TvLiveField.Proxy) },
                    )
                    TvLiveHint("用于播放、延迟检测、节目单等请求；不影响配置获取与刷新。")
                    TvLiveToggleRow(
                        title = "将以上请求头用于添加配置",
                        on = values.headersForSource,
                        onChange = { values = values.copy(headersForSource = it) },
                    )
                }
                // 报错文案放滚动区外：校验失败时恒在按钮上方可见（同源表单惯例）。
                formError?.let { error ->
                    Text(error, color = palette.danger, fontSize = 12.5.sp)
                }
                Spacer(Modifier.height(10.dp))
                // 说明独占一行：动作按钮拿整行宽（同手机侧）。
                Text("仅保存将保留现有频道列表", color = palette.faint, fontSize = 11.5.sp)
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TvFormButton(
                        text = "保存并刷新",
                        accent = !saving,
                        enabled = !saving,
                        onClick = { save(true) },
                        modifier = Modifier.weight(1f),
                    )
                    TvFormButton(
                        text = "仅保存",
                        enabled = !saving,
                        onClick = { save(false) },
                        modifier = Modifier.weight(1f),
                    )
                    TvFormButton(
                        text = "取消",
                        enabled = !saving,
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            // ------------------------------------------------------------ 键盘
            Column(Modifier.widthIn(max = 800.dp)) {
                if (useIme) {
                    // 系统键盘档：输入框即回显，「完成」按钮承担屏幕键盘
                    // 主键的回写语义（commitField）。
                    Text(
                        field.label,
                        color = palette.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(10.dp))
                    TvImeInput(
                        value = draft,
                        onValueChange = { draft = it },
                        onDone = { commitField() },
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            field.label,
                            color = palette.text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            // 打字内容实时回显：空串给占位，保证显示条始终可见。
                            if (draft.isEmpty()) "在这里输入…" else draft,
                            color = if (draft.isEmpty()) palette.faint else palette.text,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    TvKeyboard(
                        onType = { key -> draft += key },
                        onBackspace = { draft = draft.dropLast(1) },
                        onClear = { draft = "" },
                        onSearch = { commitField() },
                        symbols = field.symbols,
                        chinese = field.chinese,
                        confirmLabel = "完成",
                    )
                }
            }
        }
    }

    // 刷新间隔九档选择：初始焦点落当前档（TvPickerDialog 自带）。
    if (intervalOpen) {
        TvPickerDialog(
            title = "刷新间隔",
            subtitle = null,
            options = tvLiveIntervals.map { tvRefreshLabel(it) },
            selected = tvLiveIntervals.indexOf(values.refreshMinutes).coerceAtLeast(0),
            onPick = { index ->
                values = values.copy(refreshMinutes = tvLiveIntervals[index])
                intervalOpen = false
            },
            onDismiss = { intervalOpen = false },
        )
    }
}

// ------------------------------------------------------------------ 表单小件
// 与源表单（TvSourceFormDialog.kt 内私有小件）同一套版式；源表单那份
// 不对外开可见性，这里按同款实现一份私有的。

/**
 * 表单里的可输入行：标签 + 值框。值框是焦点目标（OK 进键盘），焦点环
 * 2dp 主色；[focused] 为真时把焦点要过来（初始焦点 / 键盘收起后还焦点）。
 * 非 Lazy 容器不会自动把聚焦项滚进可视区，这里手动 bring。
 */
@Composable
private fun TvLiveRow(
    label: String,
    value: String,
    placeholder: String,
    focusRequester: FocusRequester,
    focused: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var hasFocus by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(9.dp)
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(focused) {
        if (focused) runCatching { focusRequester.requestFocus() }
    }
    LaunchedEffect(hasFocus) {
        if (hasFocus) runCatching { bringIntoView.bringIntoView() }
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = palette.muted,
            fontSize = 13.sp,
            modifier = Modifier.width(118.dp),
        )
        Box(
            Modifier
                .weight(1f)
                .bringIntoViewRequester(bringIntoView)
                .focusRequester(focusRequester)
                .onFocusChanged { hasFocus = it.isFocused }
                .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                .background(palette.surfaceAlt, shape)
                .tvFocusRing(hasFocus, shape)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            val showPlaceholder = value.isEmpty() && placeholder.isNotEmpty()
            Text(
                if (showPlaceholder) placeholder else value,
                color = if (showPlaceholder || value.isEmpty()) palette.faint else palette.text,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 表单里的开关行：左主文案，右侧 [TvSwitch]。整行可点（同手机侧
 * IptvSwitch 的行级点击约定，TV 上目标更大）。
 */
@Composable
private fun TvLiveToggleRow(
    title: String,
    on: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val palette = DvTheme.palette
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(interactionSource = interactionSource, indication = null) { onChange(!on) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(118.dp))
        Text(title, color = palette.text, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        TvSwitch(on, onChange)
    }
}

/** 表单里的说明行：字段口径的补充说明（同手机侧表单的提示）。 */
@Composable
private fun TvLiveHint(text: String) {
    val palette = DvTheme.palette
    Text(
        text,
        color = palette.faint,
        fontSize = 11.5.sp,
        modifier = Modifier.padding(start = 118.dp, top = 1.dp),
    )
}