package com.dvplayer.ui.tv

import android.os.Build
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.dvplayer.core.DvCore
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.ApkUpdater
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.TvKeyboardMode
import com.dvplayer.data.TvKeyboardPrefs
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.data.UpdateChecker
import com.dvplayer.data.UpdatePrefs
import com.dvplayer.data.discover.DiscoverApi
import com.dvplayer.data.notesLines
import com.dvplayer.data.sourceState
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.design.DvAccentPreset
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToasts
import com.dvplayer.design.SourceIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV 设置页：对齐手机侧 SettingsScreen 的内容口径，选 TV 适用子集——
 *
 * - 媒体源：源列表 + 当前源切换 + 添加 / 编辑 / 重连 / 删除（弹层组与
 *   表单共用 [TvSourceManager] / [TvSourceFormDialog]）。首页源胶囊、抽屉
 *   「源管理」都跳本页并把焦点送进媒体源区块首行「当前源」；
 *   源管理不再做首页弹出层；
 * - 发现：豆瓣 / TMDB 发现页的外部服务配置（TMDB Key / 代理、
 *   MoviePilot 地址 / Token，同手机侧 DiscoverSettingsCard 的字段），
 *   输入走 [TvKeyboard] 弹层（[TvInputDialog]）；
 * - 播放：默认内核（只读）、缓存时长、播放缓冲、HDR10+ 切 Media3、HDR 直出、
 *   音频直通、播完自动下一集；
 * - 输入：键盘模式（屏幕键盘（默认，[TvKeyboard] 屏上拼音键盘）/ 系统键盘
 *   （设备输入法 IME）），改动即时生效；设备没有可用 IME 时系统键盘档
 *   选不上（提示后留在屏幕键盘，见 [tvHasUsableIme]）；
 * - 外观：主题色（TV 恒深色，没有主题深浅；自定义色只给「恢复默认」，
 *   RGB 滑块编辑器是手机侧的）；
 * - 关于：版本 / 核心 / 下载加速（GitHub 代理前缀，缺省与手机 / 桌面端一致）/
 *   检查更新（TV 版本线，Target.Tv；弹层只有「下载」「取消」两钮）。
 *
 * 弹幕（TV 精简会话没有弹幕）、字幕样式（编辑器在 ui-phone）、同步
 * （WebDAV，偏好类在 ui-phone）不进 TV 子集。行为语义与手机一致：
 * 改动落同一份 SharedPreferences，播放设置在下次播放会话生效。
 */
@Composable
fun TvSettingsScreen(
    repo: DvRepository,
    playback: PlaybackPrefs,
    appearance: AppearancePrefs,
    discoverPrefs: DiscoverPrefs,
    sourcePrefs: TvSourcePrefs,
    /** 键盘模式偏好（设置页「输入」组写它；TvApp 经 LocalTvKeyboardMode 广播）。 */
    keyboard: TvKeyboardPrefs,
    /** 源入口跳本页时递增：变化即把焦点送进媒体源区块首行「当前源」。 */
    sourceFocusTick: Int = 0,
    onOpenDetail: (String) -> Unit = {},
    onPlayItem: (String) -> Unit = {},
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit =
        { _, _, _, _ -> },
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 媒体源区块首行「当前源」的焦点请求器：源入口跳本页时环落它。
    val currentSourceFocus = remember { FocusRequester() }
    // 环是否真上了当前源行：落上去就停重试，不再抢用户后续的焦点操作。
    var currentSourceFocused by remember { mutableStateOf(false) }
    // 手动切源弹层开关（原源列表页标题行的能力，搬进媒体源区块）。
    var switchingSource by remember { mutableStateOf(false) }
    // 档位选择弹层（解码方式 / 缓存时长 / 播放缓冲）：弹层和页面同树（DialogShell
    // 只是 Box），选完移除子树后 Compose 会把焦点重落到页面第一个可聚焦控件。
    // 这里记住「是哪个选择器打开的」，关闭时把焦点还给对应行。
    val pickerFocus = remember { TvPickerFocus() }
    androidx.compose.runtime.LaunchedEffect(sourceFocusTick) {
        if (sourceFocusTick > 0) {
            // 区块行可能晚一两帧才进布局，重试几次把环送进去（成功与否
            // 都不再抢用户后续的焦点操作）。
            var tries = 0
            while (tries < 10 && !currentSourceFocused) {
                runCatching { currentSourceFocus.requestFocus() }
                tries++
                delay(100)
            }
        }
    }
    val version = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.1.0"
    }
    val coreVersion = remember { DvCore.version }

    // ------------------------------------------------------------ 更新检查
    // 「下载加速」代理：本页编辑即存，检查 / 下载时读现值（与手机 / 桌面端同一份语义）。
    val updatePrefs = remember { UpdatePrefs(context) }
    var flow by remember { mutableStateOf<TvUpdateFlow>(TvUpdateFlow.Idle) }
    var updateDialog by remember { mutableStateOf<UpdateChecker.Release?>(null) }
    // 「下载加速」输入弹层开关。
    var editProxyField by remember { mutableStateOf(false) }

    fun checkUpdate(force: Boolean) {
        if (flow is TvUpdateFlow.Checking || flow is TvUpdateFlow.Downloading) return
        flow = TvUpdateFlow.Checking
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                // 拆包后同一版有多个 APK：传设备 ABI + TV target 让检查挑能装的包。
                UpdateChecker.check(
                    currentVersion = version,
                    abis = Build.SUPPORTED_ABIS.toList(),
                    target = UpdateChecker.Target.Tv,
                    force = force,
                    proxy = updatePrefs.githubProxy,
                )
            }
            flow = when (result) {
                is UpdateChecker.Result.UpToDate -> TvUpdateFlow.UpToDate(result.current)
                is UpdateChecker.Result.Available -> TvUpdateFlow.Available(result.release)
                UpdateChecker.Result.NoRelease -> TvUpdateFlow.NoRelease
                is UpdateChecker.Result.Failed -> TvUpdateFlow.Failed(result.message)
            }
            // 手动检查才发现新版就弹窗；自动检查只把状态写在行里（同手机侧）。
            if (force && flow is TvUpdateFlow.Available) {
                updateDialog = (flow as TvUpdateFlow.Available).release
            }
        }
    }

    fun downloadAndInstall(release: UpdateChecker.Release) {
        if (flow is TvUpdateFlow.Downloading) return
        // Android 8+ 装 APK 要用户单独授权；没授权先跳授权页，回来再点一次。
        if (!ApkUpdater.canInstall(context)) {
            DvToasts.show("请先允许 DVPlayer 安装未知应用", DvToastDuration.LONG_MS)
            ApkUpdater.openInstallPermission(context)
            return
        }
        flow = TvUpdateFlow.Downloading(release, 0, release.sizeBytes)
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    ApkUpdater.prune(context, release)
                    ApkUpdater.download(context, release, proxy = updatePrefs.githubProxy) { done, total ->
                        flow = TvUpdateFlow.Downloading(release, done, total)
                    }
                }
                flow = TvUpdateFlow.Available(release)
                updateDialog = null
                ApkUpdater.install(context, apk)
            } catch (err: CancellationException) {
                // 页面销毁 / 重建时协程被取消：下载已停，别弹一个假的「下载失败」。
                throw err
            } catch (err: Exception) {
                flow = TvUpdateFlow.Available(release)
                DvToasts.show(err.message ?: "下载失败", DvToastDuration.LONG_MS)
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) { checkUpdate(force = false) }

    // ------------------------------------------------------------ 弹层状态
    var picker by remember { mutableStateOf<TvPickerState?>(null) }
    // 「键盘」模式选择弹层（输入组）。
    var keyboardPicker by remember { mutableStateOf(false) }
    // 设备有无可用 IME：定「键盘」行的提示文案与「系统键盘」能不能选上。
    // 模式变化时重算（设置页停留期间 IME 安装 / 卸载少见，不逐帧查）。
    val imeAvailable = remember(keyboard.mode) { tvHasUsableIme(context) }
    // 源管理弹层组（类型 / 表单 / 动作 / 删除确认），本体由 TvSourceManagerDialogs 渲染。
    val sourceManager = remember { TvSourceManager() }
    // 「发现」组的输入弹层：当前在编辑哪个字段（null = 没开）。
    var discoverField by remember { mutableStateOf<TvDiscoverField?>(null) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            Text(
                "设置",
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
            )

            // ---------------------------------------------------------- 媒体源
            TvGroupLabel("媒体源")
            TvCardBox {
                // 手动切源入口（原源列表页标题行的能力）：OK 开切换弹层。
                val activeId = sourcePrefs.activeSourceId
                    .takeIf { id -> repo.configs.any { it.id == id } }
                TvSettingRow(
                    DvGlyph.Refresh,
                    "当前源",
                    value = repo.configs.firstOrNull { it.id == activeId }?.name ?: "全部源",
                    hint = "首页与观看页只显示当前源的内容",
                    focusRequester = currentSourceFocus,
                    onFocusedChange = { currentSourceFocused = it },
                    onClick = { switchingSource = true },
                )
                // 添加入口：源管理弹层组（类型 / 表单 / 动作 / 删除确认）。
                TvSettingRow(
                    DvGlyph.Plus,
                    "添加源",
                    hint = "Emby / Jellyfin / 飞牛 / Plex / 115 / 夸克 / 本地目录 / 自定义源",
                    onClick = { sourceManager.openAdd() },
                )
                val sources = remember(repo.configs) { repo.configs.sortedBy { it.name } }
                sources.forEach { cfg ->
                    TvSourceRow(
                        repo = repo,
                        cfg = cfg,
                        onManage = { sourceManager.openActions(cfg) },
                    )
                }
                if (sources.isEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        Text("还没有源", color = palette.faint, fontSize = 13.sp)
                    }
                }
                // 开关类统一胶囊开关（三端口径一致）：行本身不进焦点序，
                // 焦点落右侧 TvSwitch，OK 切换——和播放组开关行同形态。
                TvSettingRow(
                    DvGlyph.Search,
                    "跨源搜索聚合",
                    hint = "关闭后全局搜索只查当前源，自定义聚合暂不可用",
                    trailing = {
                        TvSwitch(!repo.searchScopePrefs.disableCrossSource) { next ->
                            repo.searchScopePrefs.chooseDisableCrossSource(!next)
                        }
                    },
                )
            }

            // ---------------------------------------------------------- 发现
            // 发现页（豆瓣 / TMDB）的外部服务配置，字段同手机侧
            // DiscoverSettingsCard；TMDB Key 留空就只显示豆瓣。
            TvGroupLabel("发现")
            TvCardBox {
                TvSettingRow(
                    DvGlyph.Star,
                    "TMDB API Key",
                    value = if (discoverPrefs.tmdbConfigured) "已填" else "未填",
                    hint = "留空就只显示豆瓣热门",
                    onClick = { discoverField = TvDiscoverField.TmdbKey },
                )
                TvSettingRow(
                    DvGlyph.Link,
                    "TMDB 代理",
                    value = discoverPrefs.tmdbProxy.ifBlank { "直连" },
                    hint = "只给 TMDB 用；国内网络连不上 TMDB 时填",
                    onClick = { discoverField = TvDiscoverField.TmdbProxy },
                )
                TvSettingRow(
                    DvGlyph.Play,
                    "MoviePilot 地址",
                    value = discoverPrefs.moviePilotUrl.ifBlank { "未填" },
                    hint = "发现页「添加订阅」推给它",
                    onClick = { discoverField = TvDiscoverField.PilotUrl },
                )
                TvSettingRow(
                    DvGlyph.Check,
                    "MoviePilot API Token",
                    value = if (discoverPrefs.pilotConfigured) "已填" else "未填",
                    hint = "订阅接口 apikey，与地址成对保存",
                    onClick = { discoverField = TvDiscoverField.PilotToken },
                )
                TvSettingRow(
                    DvGlyph.Refresh,
                    "测试 MoviePilot",
                    hint = "只读探活，验证地址和 Token",
                    onClick = {
                        scope.launch {
                            val error = DiscoverApi.checkPilot(discoverPrefs)
                            DvToasts.show(error ?: "连接正常")
                        }
                    },
                )
            }

            // ---------------------------------------------------------- 播放
            TvGroupLabel("播放")
            TvCardBox {
                TvSettingRow(DvGlyph.Media, "默认内核", value = "自动")
                TvSettingRow(
                    DvGlyph.Media,
                    "解码方式",
                    value = decodePreferenceLabel(playback.decodePreference),
                    hint = "自动：MKV → mpv 硬解，其余硬解 → Media3，没硬解 → mpv 软解",
                    focusRequester = pickerFocus.requesterFor(TvPickerFocus.DECODE),
                    onFocusedChange = { pickerFocus.onFocused(TvPickerFocus.DECODE, it) },
                    onClick = {
                        val options = PlaybackPrefs.DecodePreferences
                        pickerFocus.remember(TvPickerFocus.DECODE)
                        picker = TvPickerState(
                            title = "解码方式",
                            subtitle = "自动按设备能力与片源容器选引擎；手动选项覆盖自动判断，改完下一次播放生效。",
                            options = options.map { decodePreferenceLabel(it) },
                            selected = options.indexOf(playback.decodePreference),
                            onPick = { picker = null; playback.chooseDecodePreference(options[it]) },
                        )
                    },
                )
                TvSettingRow(
                    DvGlyph.Clock,
                    "缓存时长",
                    value = PlaybackPrefs.cacheLabel(playback.cacheMinutes),
                    hint = "只预读这些分钟，小片不拉满",
                    focusRequester = pickerFocus.requesterFor(TvPickerFocus.CACHE),
                    onFocusedChange = { pickerFocus.onFocused(TvPickerFocus.CACHE, it) },
                    onClick = {
                        val minutes = PlaybackPrefs.CacheMinuteOptions
                        pickerFocus.remember(TvPickerFocus.CACHE)
                        picker = TvPickerState(
                            title = "缓存时长",
                            subtitle = "只预读这些分钟，小片不拉满；改完下一次播放生效。",
                            options = minutes.map { PlaybackPrefs.cacheLabel(it) },
                            selected = minutes.indexOf(playback.cacheMinutes),
                            onPick = { picker = null; playback.chooseCacheMinutes(minutes[it]) },
                        )
                    },
                )
                TvSettingRow(
                    DvGlyph.Refresh,
                    "播放缓冲",
                    value = PlaybackPrefs.label(playback.bufferSizeMb),
                    hint = "单文件缓存上限，原盘调大",
                    focusRequester = pickerFocus.requesterFor(TvPickerFocus.BUFFER),
                    onFocusedChange = { pickerFocus.onFocused(TvPickerFocus.BUFFER, it) },
                    onClick = {
                        val options = PlaybackPrefs.BufferOptions
                        pickerFocus.remember(TvPickerFocus.BUFFER)
                        picker = TvPickerState(
                            title = "播放缓冲",
                            subtitle = "单文件缓存上限，原盘调大；改完下一次播放生效。",
                            options = options.map { PlaybackPrefs.label(it) },
                            selected = options.indexOf(playback.bufferSizeMb),
                            onPick = { picker = null; playback.chooseBuffer(options[it]) },
                        )
                    },
                )
                TvSettingRow(
                    DvGlyph.CheckCircle,
                    "HDR10+ 切 Media3",
                    hint = "关掉后探测到 HDR10+ 也留在 mpv",
                    trailing = { TvSwitch(playback.hdr10PlusToMedia3) { playback.chooseHdr10PlusToMedia3(it) } },
                )
                TvSettingRow(
                    DvGlyph.Media,
                    "HDR 直出",
                    hint = "显示端支持 HDR10 / HLG 就直出；关掉一律 SDR",
                    trailing = { TvSwitch(playback.hdrPassthrough) { playback.chooseHdrPassthrough(it) } },
                )
                TvSettingRow(
                    DvGlyph.Audio,
                    "音频直通",
                    hint = "AC3 / EAC3 / DTS-HD / TrueHD 原样送功放；不支持时自动解码",
                    trailing = { TvSwitch(playback.audioPassthrough) { playback.chooseAudioPassthrough(it) } },
                )
                TvSettingRow(
                    DvGlyph.Play,
                    "播完自动下一集",
                    hint = "一集播完自动切到选集里的下一集",
                    trailing = { TvSwitch(playback.autoNext) { playback.chooseAutoNext(it) } },
                )
            }

            // ---------------------------------------------------------- 输入
            // 键盘模式：即时生效——全部文本输入处（搜索页 / 源表单 / 直播
            // 表单 / 各输入弹层）经 LocalTvKeyboardMode 读当前值。设备没有
            // 可用 IME 时「系统键盘」选不上（提示后留在屏幕键盘）。
            TvGroupLabel("输入")
            TvCardBox {
                TvSettingRow(
                    DvGlyph.ListRows,
                    "键盘",
                    value = tvKeyboardModeLabel(keyboard.mode),
                    hint = if (imeAvailable) {
                        "屏幕键盘：应用内拼音键盘；系统键盘：设备输入法。改动即时生效。"
                    } else {
                        "未检测到可用输入法，系统键盘暂不可用；改动即时生效。"
                    },
                    onClick = { keyboardPicker = true },
                )
            }

            // ---------------------------------------------------------- 外观
            TvGroupLabel("外观")
            TvCardBox {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "主题色",
                            color = palette.text,
                            fontSize = 15.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = appearance.preset?.label
                                ?: if (appearance.isCustom) "自定义" else DvAccentPreset.Blue.label,
                            color = palette.faint,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DvAccentPreset.entries.forEach { preset ->
                            TvSwatch(
                                fill = Color(preset.argb),
                                selected = !appearance.isCustom && appearance.preset == preset,
                                onClick = { appearance.choosePreset(preset) },
                            )
                        }
                    }
                    if (appearance.isCustom) {
                        Spacer(Modifier.height(12.dp))
                        TvSettingRow(
                            DvGlyph.Settings,
                            "恢复默认主题色",
                            onClick = { appearance.resetAccent() },
                        )
                    }
                }
            }

            // ---------------------------------------------------------- 关于
            TvGroupLabel("关于")
            TvCardBox {
                TvSettingRow(DvGlyph.Star, "版本", value = version)
                TvSettingRow(DvGlyph.Grid, "核心", value = coreVersion)
                TvSettingRow(
                    DvGlyph.Link,
                    "下载加速",
                    value = updatePrefs.githubProxy.ifBlank { "直连" },
                    hint = "更新包下载走这个 GitHub 加速代理；留空直连。",
                    onClick = { editProxyField = true },
                )
                TvSettingRow(
                    DvGlyph.Refresh,
                    "检查更新",
                    value = flow.rowLabel(),
                    onClick = {
                        when (flow) {
                            is TvUpdateFlow.Available -> updateDialog = (flow as TvUpdateFlow.Available).release
                            is TvUpdateFlow.Checking, is TvUpdateFlow.Downloading -> Unit
                            else -> checkUpdate(force = true)
                        }
                    },
                )
            }
        }
    }

    // ------------------------------------------------------------ 弹层
    picker?.let { state ->
        TvPickerDialog(
            title = state.title,
            subtitle = state.subtitle,
            options = state.options,
            selected = state.selected,
            onPick = state.onPick,
            onDismiss = { picker = null },
        )
    }
    // 弹层关闭后把焦点还给触发它的那行（选完 / 取消都还）：弹层子树移除时
    // Compose 会把焦点重落到页面第一个可聚焦控件，等弹层退出组合后再
    // requestFocus（在组合协程里重试，页面离开时自动取消）。只在「有弹层 →
    // 无弹层」转换时恢复，首帧（picker 本来为 null）不抢焦点。
    var pickerWasOpen by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(picker != null) {
        if (picker != null) {
            pickerWasOpen = true
        } else if (pickerWasOpen) {
            pickerWasOpen = false
            pickerFocus.restore()
        }
    }
    // 「键盘」模式选择：选「系统键盘」先查可用 IME——没有就提示并留在
    // 屏幕键盘（选项仍可见，不留死路）；选「屏幕键盘」无条件落盘。
    if (keyboardPicker) {
        TvPickerDialog(
            title = "键盘",
            subtitle = "屏幕键盘是应用内拼音键盘；系统键盘使用设备输入法。改动即时生效。",
            options = TvKeyboardMode.entries.map { tvKeyboardModeLabel(it) },
            selected = TvKeyboardMode.entries.indexOf(keyboard.mode),
            onPick = { index ->
                val picked = TvKeyboardMode.entries[index]
                if (picked == TvKeyboardMode.System && !tvHasUsableIme(context)) {
                    DvToasts.show("未检测到可用输入法，保持屏幕键盘", DvToastDuration.LONG_MS)
                } else {
                    keyboard.chooseMode(picked)
                }
                keyboardPicker = false
            },
            onDismiss = { keyboardPicker = false },
        )
    }
    // 源管理：类型弹层 / 添加编辑表单 / 动作菜单 / 删除确认。
    TvSourceManagerDialogs(sourceManager, scope, onPlayItem = onPlayItem, onPlayLive = onPlayLive)
    // 切源弹层：第一项「全部源」恢复跨源聚合，其余按名称选源；初始焦点落
    // 当前档（TvPickerDialog 自带），选中即落盘并关弹层，首页跟着重拉。
    if (switchingSource) {
        val activeId = sourcePrefs.activeSourceId
            .takeIf { id -> repo.configs.any { it.id == id } }
        TvPickerDialog(
            title = "切换源",
            subtitle = "首页与观看页只显示当前源的内容；选「全部源」恢复跨源聚合。",
            options = listOf("全部源") + repo.configs.map { it.name },
            selected = if (activeId == null) 0 else repo.configs.indexOfFirst { it.id == activeId } + 1,
            onPick = { index ->
                if (index == 0) {
                    sourcePrefs.setActive("")
                } else {
                    repo.configs.getOrNull(index - 1)?.let { sourcePrefs.setActive(it.id) }
                }
                switchingSource = false
            },
            onDismiss = { switchingSource = false },
        )
    }
    // 「发现」组字段输入：键盘弹层（与源表单同一套惯例，不拉 IME）。
    // 保存语义同手机侧：TMDB 两项一起存、MoviePilot 两项一起存。
    discoverField?.let { field ->
        TvInputDialog(
            title = field.title,
            initial = discoverInitial(field, discoverPrefs),
            symbols = field.symbols,
            secret = field.secret,
            onConfirm = { draft ->
                val saved = when (field) {
                    TvDiscoverField.TmdbKey -> discoverPrefs.saveTmdb(draft, discoverPrefs.tmdbProxy)
                    TvDiscoverField.TmdbProxy -> discoverPrefs.saveTmdb(discoverPrefs.tmdbApiKey, draft)
                    TvDiscoverField.PilotUrl -> discoverPrefs.savePilot(draft, discoverPrefs.moviePilotToken)
                    TvDiscoverField.PilotToken -> discoverPrefs.savePilot(discoverPrefs.moviePilotUrl, draft)
                }
                DvToasts.show(if (saved) "已保存" else "保存失败，请检查系统安全存储")
                if (saved) discoverField = null
            },
            onDismiss = { discoverField = null },
        )
    }
    // 「下载加速」字段输入：键盘弹层（与「发现」组同一套惯例），编辑即存，
    // 语义同手机 / 桌面端：缺省 gh-proxy 前缀，留空 = 直连。
    if (editProxyField) {
        TvInputDialog(
            title = "下载加速",
            initial = updatePrefs.githubProxy,
            symbols = true,
            onConfirm = { draft ->
                updatePrefs.saveGithubProxy(draft)
                DvToasts.show("已保存")
                editProxyField = false
            },
            onDismiss = { editProxyField = false },
        )
    }
    (updateDialog)?.let { release ->
        TvUpdateDialog(
            version = version,
            release = release,
            downloading = flow as? TvUpdateFlow.Downloading,
            onDismiss = { if (flow !is TvUpdateFlow.Downloading) updateDialog = null },
            onDownload = { downloadAndInstall(release) },
        )
    }
    // 网盘工作台：账号资料 / 快捷入口 / 媒体库 / 目录浏览 / 建库 / 扫描刮削。
    sourceManager.cloudSource?.let { cfg ->
        TvCloudHost(
            repo = repo,
            sourceId = cfg.id,
            onClose = { sourceManager.cloudSource = null },
            onOpenDetail = { id ->
                sourceManager.cloudSource = null
                onOpenDetail(id)
            },
        )
    }
}

// ------------------------------------------------------------------ 解码方式标签

/** 「解码方式」行右侧 / 弹层的展示标签（与 `TvRoutePolicy.DecodePreference` 对齐）。 */
private fun decodePreferenceLabel(name: String): String = when (name) {
    "MPV_EMBED" -> "mpv 硬解（embed）"
    "MEDIA3" -> "Media3 硬解"
    "MPV_GL" -> "mpv 硬解（GL）"
    "MPV_SOFT" -> "mpv 软解"
    else -> "自动"
}

// ------------------------------------------------------------------ 更新状态

/**
 * 更新检查的界面状态：UpdateChecker.Result 的映射 + 下载进度。
 * `internal`：[TvUpdateDialog] 的 downloading 参数类型要跟着可见。
 */
internal sealed interface TvUpdateFlow {
    data object Idle : TvUpdateFlow
    data object Checking : TvUpdateFlow
    data class UpToDate(val current: String) : TvUpdateFlow
    data object NoRelease : TvUpdateFlow
    data class Failed(val message: String) : TvUpdateFlow
    data class Available(val release: UpdateChecker.Release) : TvUpdateFlow
    data class Downloading(val release: UpdateChecker.Release, val done: Long, val total: Long) : TvUpdateFlow

    /** 「检查更新」行右侧的状态文字。 */
    fun rowLabel(): String = when (this) {
        is Idle -> "检查"
        is Checking -> "正在检查…"
        is UpToDate -> "已是最新 $current"
        NoRelease -> "暂无版本"
        is Failed -> "检查失败"
        is Available -> "发现新版本 ${release.version}"
        is Downloading -> "下载中…"
    }
}

// ------------------------------------------------------------------ 行组件

/**
 * 档位选择弹层（解码方式 / 缓存时长 / 播放缓冲）的焦点归还：打开时记下是哪一行，
 * 弹层关闭后把焦点还给该行的 [FocusRequester]。
 *
 * 弹层同树（DialogShell 只是 Box），选完子树移除后 Compose 不会把焦点还给触发行，
 * 而是重新搜页面里第一个可聚焦控件（例如「发现」组的输入框）。这里显式恢复。
 */
private class TvPickerFocus {
    private val requesters = mutableMapOf<Int, FocusRequester>()
    private val focusedKeys = mutableSetOf<Int>()
    private var lastKey: Int? = null

    fun requesterFor(key: Int): FocusRequester = requesters.getOrPut(key) { FocusRequester() }

    fun remember(key: Int) {
        lastKey = key
    }

    fun onFocused(key: Int, focused: Boolean) {
        if (focused) focusedKeys += key else focusedKeys -= key
    }

    /**
     * 弹层关闭后把焦点还给触发行（选完 / 取消都还）。
     *
     * 弹层与设置页在同一棵 Compose 树里（DialogShell 只是 Box），选完 picker=null
     * 后弹层子树被移除，Compose 会把焦点落到页面里第一个可聚焦控件（发现组的输入框）。
     * 等弹层退出组合、平台布局走完一帧后再 requestFocus；没落上就重试几次直到
     * 本行真的持有焦点（真机非触摸模式下 clickable 行可聚焦；脚本用 tap 会进入
     * 触摸模式，clickable 暂时不可聚焦，属测试手法问题）。
     */
    suspend fun restore() {
        val key = lastKey ?: return
        lastKey = null
        val req = requesters[key] ?: return
        repeat(8) {
            delay(32)
            runCatching { req.requestFocus() }
            if (key in focusedKeys) return
        }
    }

    companion object {
        const val DECODE = 1
        const val CACHE = 2
        const val BUFFER = 3
    }
}

@Composable
private fun TvGroupLabel(text: String) {
    val palette = DvTheme.palette
    Text(
        text,
        color = palette.faint,
        fontSize = 12.sp,
        letterSpacing = 0.6.sp,
        modifier = Modifier.padding(top = 16.dp, bottom = 6.dp, start = 2.dp),
    )
}

@Composable
private fun TvCardBox(content: @Composable () -> Unit) {
    val palette = DvTheme.palette
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            // 不挂 clip：首 / 末行贴卡片边，行的焦点环（10dp 圆弧）角部会落在
            // 14dp 圆角裁切弧外被削掉一角（真机实测环不完整）。圆角观感由
            // background / border 自带 shape 承担，卡内无需要裁切的方角内容。
            .background(palette.surface, shape)
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape),
    ) {
        content()
    }
}

/**
 * 设置行：图标 + 标题（+ 说明）+ 右侧值 / 控件。
 * [onClick] 非空才可聚焦（DPAD OK 触发）；纯展示行不进焦点序。
 * [focusRequester] / [onFocusedChange] 给调用方挂程序化焦点：源入口跳本页时
 * 设置页按 [TvSettingsScreen] 的 sourceFocusTick 计数重试 requestFocus，
 * 环落媒体源区块首行「当前源」。
 */
@Composable
private fun TvSettingRow(
    glyph: DvGlyph,
    label: String,
    value: String? = null,
    hint: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    onFocusedChange: (Boolean) -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val base = Modifier
        .fillMaxWidth()
        // focusRequester 必须在 clickable 之前：修饰符链从前到后是外层到内层，
        // requestFocus 沿子节点找焦点目标，放到 clickable 后面就落不到这一行。
        .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
        .then(
            if (onClick != null) {
                Modifier
                    .onFocusChanged {
                        focused = it.isFocused
                        onFocusedChange(it.isFocused)
                    }
                    .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                    .tvFocusRing(focused, RoundedCornerShape(10.dp))
            } else {
                Modifier
            },
        )
        .padding(horizontal = 12.dp, vertical = 11.dp)
    Row(base, verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(palette.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(glyph, tint = palette.accentInk, sizeDp = 13)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = palette.text,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            if (hint != null) {
                Text(
                    hint,
                    color = palette.faint,
                    fontSize = 11.5.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (value != null) {
            Text(value, color = if (focused) palette.text else palette.faint, fontSize = 13.sp)
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

/**
 * 源行：品牌图标 + 名称地址 + 状态点；OK 打开动作菜单（编辑 / 重连 / 删除）。
 * 行本身只报状态，动作都收进菜单，焦点序里一行只有一个目标。
 */
@Composable
private fun TvSourceRow(
    repo: DvRepository,
    cfg: SourceConfig,
    onManage: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val conn = repo.connections[cfg.id]
    val state = sourceState(conn, repo.reconnecting.contains(cfg.id))
    val dot = when (state) {
        com.dvplayer.data.SourceState.Connected -> palette.success
        com.dvplayer.data.SourceState.Connecting -> palette.warning
        com.dvplayer.data.SourceState.Failed -> palette.danger
        com.dvplayer.data.SourceState.Idle -> palette.faint
    }
    val statusLabel = when (state) {
        com.dvplayer.data.SourceState.Connected -> "已连接"
        com.dvplayer.data.SourceState.Connecting -> "连接中"
        com.dvplayer.data.SourceState.Failed -> "失败"
        com.dvplayer.data.SourceState.Idle -> "未连接"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onManage)
            .tvFocusRing(focused, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvSourceIcon(cfg, 24.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                cfg.name,
                color = palette.text,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                sourceSubtitle(cfg.kind, cfg.base, cfg.paths),
                color = palette.faint,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.size(6.dp).background(dot, RoundedCornerShape(99.dp)))
        Spacer(Modifier.width(5.dp))
        Text(statusLabel, color = palette.subtle, fontSize = 12.sp)
    }
}

/** 主题色色块：选中态内圈白环，焦点态 2dp 主色环（永不隐藏）。 */
@Composable
private fun TvSwatch(fill: Color, selected: Boolean, onClick: () -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(fill)
                .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .border(2.dp, Color.White.copy(alpha = 0.9f), CircleShape),
                )
            }
        }
        if (focused) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .border(2.dp, palette.accent, CircleShape),
            )
        }
    }
}

// ------------------------------------------------------------------ 弹层
// 档位选择 / 删除确认 / 弹层外壳与按钮在 TvKit.kt（源管理共用同一套）；
// 更新弹层是设置页专属，留在这里。

/**
 * 更新弹层：版本号 + 大小 + 更新内容 + 下载 / 取消（同手机侧语义，按钮只留
 * 这两个——TV 没有浏览器，不做手机端的「下载页」手动下载入口）。
 *
 * 更新内容走 [notesLines] 与手机端同一份解析（分组标题 / 圆点条目 / 软换行
 * 并回）。初始焦点落「下载」；下载中「下载」变「下载中…」且两钮与 BACK 都
 * 不响应（别让人以为下载停了）。
 * `internal`：弹层显隐与按钮契约的 Robolectric 测试直接组它，不经设置页的
 * 更新检查管线（那条要真实网络）。
 */
@Composable
internal fun TvUpdateDialog(
    version: String,
    release: UpdateChecker.Release,
    downloading: TvUpdateFlow.Downloading?,
    onDismiss: () -> Unit,
    onDownload: () -> Unit,
) {
    val palette = DvTheme.palette
    val busy = downloading != null
    BackHandler(enabled = !busy) { onDismiss() }
    val notes = remember(release) { notesLines(release.notes) }
    val downloadFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { downloadFocus.requestFocus() }
    }
    DialogShell {
        Column(Modifier.widthIn(max = 480.dp)) {
            Text(
                if (busy) "正在下载 ${release.version}" else "发现新版本 ${release.version}",
                color = palette.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = buildString {
                    append("当前 $version")
                    if (release.sizeBytes > 0) append(" · 安装包 ${sizeLabel(release.sizeBytes)}")
                },
                color = palette.muted,
                fontSize = 13.sp,
            )
            if (busy) {
                Spacer(Modifier.height(10.dp))
                // 进度条 + 已下 / 总量；总大小未知时只给已下载量。
                val fraction = if (downloading.total > 0) {
                    (downloading.done.toFloat() / downloading.total).coerceIn(0f, 1f)
                } else {
                    0f
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.surfaceAlt),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(fraction)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.accent),
                    )
                }
                Spacer(Modifier.height(6.dp))
                val done = sizeLabel(downloading.done)
                val total = sizeLabel(downloading.total)
                Text(
                    if (total.isNotEmpty()) "$done / $total" else "已下载 $done",
                    color = palette.accentInk,
                    fontSize = 12.sp,
                )
            }
            if (notes.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 150.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    notes.forEach { line ->
                        if (line.heading) {
                            Text(
                                line.text,
                                color = palette.accentInk,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        } else {
                            Row {
                                Text(
                                    "·",
                                    color = palette.faint,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(end = 6.dp),
                                )
                                Text(line.text, color = palette.faint, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvDialogButton(
                    text = if (busy) "下载中…" else "下载",
                    onClick = onDownload,
                    enabled = !busy,
                    focusRequester = downloadFocus,
                    modifier = Modifier.weight(1f),
                )
                TvDialogButton(
                    text = "取消",
                    onClick = onDismiss,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** 更新弹层用的体积文案。 */
internal fun sizeLabel(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.0f MB".format(bytes / (1024.0 * 1024))
    else -> "${bytes / 1024} KB"
}

// ------------------------------------------------------------------ 发现设置

/** 「发现」组字段：标题、是否要符号层（地址 / 代理 / Token 要 `. : /`）、是否 secret。 */
internal enum class TvDiscoverField(val title: String, val symbols: Boolean, val secret: Boolean) {
    // TMDB Key 按敏感字段对待（同手机侧 DiscoverSettingsCard 的 isSecret 口径）：
    // 弹层里已存值脱敏回显 + 眼睛切换，不明文预填。
    TmdbKey("TMDB API Key", symbols = false, secret = true),
    TmdbProxy("TMDB 代理", symbols = true, secret = false),
    PilotUrl("MoviePilot 地址", symbols = true, secret = false),
    PilotToken("MoviePilot API Token", symbols = true, secret = true),
}

/** 字段当前值：输入弹层的初始草稿（编辑一半退出重进不丢）。 */
internal fun discoverInitial(field: TvDiscoverField, prefs: DiscoverPrefs): String = when (field) {
    TvDiscoverField.TmdbKey -> prefs.tmdbApiKey
    TvDiscoverField.TmdbProxy -> prefs.tmdbProxy
    TvDiscoverField.PilotUrl -> prefs.moviePilotUrl
    TvDiscoverField.PilotToken -> prefs.moviePilotToken
}