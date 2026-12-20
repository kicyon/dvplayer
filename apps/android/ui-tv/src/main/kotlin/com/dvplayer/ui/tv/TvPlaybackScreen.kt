package com.dvplayer.ui.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay

/** 设计稿 DarkNeutral 的缓冲 / 未缓冲两档灰。 */
private val BufferedColor = Color(0xFFDADBE1)
private val UnbufferedColor = Color(0xFF4A4B50)

/** 面板玻璃底（飞牛播放器口径：标签行下方的半透明深色面板）。 */
private val PanelScrim = Color(0xE60D0E12)

/** 选中标签（白底深字「原画」胶囊，同飞牛截图）。 */
private val TabSelectedBg = Color(0xFFF2F3F5)
private val TabSelectedInk = Color(0xFF14151A)

/**
 * TV 播放屏：整屏视频 + 顶部标题 + 底部控制条 + 标签行面板（飞牛播放器口径，2026-12 改）。
 *
 * 键位（[com.dvplayer.app.tv.routeTvKey] 分发，屏幕只管画）：
 * - 初始控制层隐藏；按上不唤出、任意键也不唤出；
 * - ↓（唤出控制条并聚焦第一颗胶囊「播放」）进入 [TvPlaybackUi.barFocused]；再按 ↓
 *   进入控制条面板（[TvPlaybackUi.panelOpen]，默认选中第一个标签页「原画」）；
 * - 控制条内 ←→ 移焦、OK 激活（播放/暂停、后退/前进、选集/原画/字幕/音轨/倍速/设置、
 *   信息）；↑ 不隐藏；BACK 隐藏控制条；
 * - 面板内标签行 ←→ 切标签、↓ / OK 进内容第一项，内容区 ↑ 回标签行、←→ 选值、OK 确认；
 *   BACK 隐藏控制条；选集标签 = 底部剧集抽屉（季胶囊 + 剧集卡横滑，↑ 收起回标签行）；
 * - 非控制态：OK 播放/暂停（出错重试）、←/→ seek ±10s 长按阶梯加速（直播禁用）、
 *   物理媒体键照旧；↑ 不唤出，其它键也不唤出。
 */
@Composable
fun TvPlaybackScreen(
    ui: TvPlaybackUi,
    title: String,
    sourceId: String,
    state: TvPlaybackState,
    error: String?,
    onRetry: () -> Unit,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    seasons: List<TvSeason>,
    activeSeason: Int,
    episodes: List<TvEpisode>,
    onSeasonSelect: (Int) -> Unit,
    onPlayEpisode: (String) -> Unit,
    spec: TvSpec?,
    onSelectTrack: (TvTrackPanelKind, String?) -> Unit,
    /** 倍速选择回调（1.0× / 1.25× / 1.5× / 2.0× / 0.5×）。 */
    onSetSpeed: (Float) -> Unit = {},
    /** 画面比例选择回调（「原画」标签页）：空串 = 适应（默认）。 */
    onSetAspect: (String) -> Unit = {},
    /** 当前画面比例（显示在「原画」标签页里）。 */
    aspectMode: String = "",
    /** 设置标签页的开关键值（HDR 直出 / 音频直通 / 自动连播 / 解码方式）。 */
    settings: TvPlaybackSettings = TvPlaybackSettings.Default,
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    onToggleDecodeMode: (Boolean) -> Unit = {},
    video: @Composable () -> Unit,
) {
    val palette = DvTheme.palette
    // 打开阶段：内核还没起播（started=false）且时长未知。直播 / 无时长流时长恒为 0，
    // 用 started 判定起播完成，起播后照常淡出。失败重试时 started 清回 false、
    // buffering 置 true：旧时长还在也要重新显示加载层。
    val loadingNow = error == null && !state.started &&
        (state.durationMs == 0L || state.buffering)
    // 播放中等缓存：暂停时内核可能仍报 paused-for-cache / STATE_BUFFERING，不算缓冲；
    // 延迟 260ms 再浮小胶囊，避开拖动 / 切轨的短闪，也等起播大胶囊 240ms 退场。
    val bufferingSignal = !loadingNow && state.buffering && !state.paused && error == null
    var showBuffering by remember { mutableStateOf(false) }
    LaunchedEffect(bufferingSignal) {
        if (bufferingSignal) {
            delay(260)
            showBuffering = true
        } else {
            showBuffering = false
        }
    }
    // 控制层可见性只由 Activity 键路由翻（↓ / MENU 置真、BACK 置假）；这里只在
    // 已可见时做 4.5s 无操作淡出。焦点在控制条 / 面板 / 抽屉里、起播加载期间不淡出。
    // 任意键只重置计时（controlsTick），不再唤出控制层。
    LaunchedEffect(
        ui.controlsTick,
        ui.controlsVisible,
        loadingNow,
        ui.drawerOpen,
        ui.panelOpen,
        ui.barFocused,
        ui.focusBarRequested,
    ) {
        if (!ui.controlsVisible || error != null) return@LaunchedEffect
        if (ui.barFocused || ui.panelOpen || ui.drawerOpen || loadingNow) return@LaunchedEffect
        // 正在把焦点送进控制条的过渡帧（选完轨 / 换集 / 面板收起后回控制条）也不淡出；
        // focusBarRequested 在 keys 里：请求被消费（成功或失败）后计时重新从 0 起算。
        if (ui.focusBarRequested) return@LaunchedEffect
        delay(4500)
        if (!ui.barFocused && !ui.panelOpen && !ui.drawerOpen && !loadingNow) {
            ui.closeControls()
        }
    }
    // Activity 请求把焦点送进控制条第一颗胶囊：等组合完再要焦点。
    LaunchedEffect(ui.focusBarRequested, ui.controlsVisible, loadingNow) {
        if (!ui.focusBarRequested) return@LaunchedEffect
        // 加载期间按 ↓ 只是唤出壳，请求不带进真正起播后的控制条（否则一进播放页
        // 焦点已经落在胶囊上，第一次 OK 变成激活胶囊而不是暂停 / 面板）。
        if (loadingNow || !ui.controlsVisible) {
            ui.focusBarRequested = false
            return@LaunchedEffect
        }
        // 面板 / 抽屉已开就别抢焦点。
        if (ui.drawerOpen || ui.panelOpen) {
            ui.focusBarRequested = false
            return@LaunchedEffect
        }
        withFrameNanos { }
        // 请求标记不能在 withFrameNanos 之前消费：它同时是本 effect 的 key，提前置假
        // 会触发重组合把本协程在挂起处取消，requestFocus 永远执行不到。
        // 等帧期间 controlsVisible / loadingNow 变了的话，本 effect 已按新 key 重启；
        // drawerOpen / panelOpen 变了则在这里兜底。
        if (!ui.focusBarRequested || !ui.controlsVisible || loadingNow || ui.drawerOpen || ui.panelOpen) {
            ui.focusBarRequested = false
            return@LaunchedEffect
        }
        ui.focusBarRequested = false
        runCatching {
            ui.barFocusRequester.requestFocus()
            ui.barFocused = true
        }.onFailure { ui.barFocused = false }
    }
    // 面板打开 / 切标签 / 面板 ↑ 回标签行：把焦点落进对应位置。
    // - 选集标签 = 剧集抽屉，由 TvEpisodeDrawer 自己落焦点（当前集 / 季胶囊）；
    // - tagRowFocused = true 时落当前标签胶囊（面板内容 ↑ 回标签行）；
    // - 否则落活动标签内容的第一项（默认第一个标签页「原画」）。
    // 标签行内 ←→ 只切 activeTab（selectTab，不增 tick），焦点留在标签行。
    LaunchedEffect(ui.panelFocusTick) {
        if (!ui.panelOpen || ui.drawerOpen || loadingNow) return@LaunchedEffect
        if (!ui.controlsVisible) return@LaunchedEffect
        // 等标签行和内容区组合完再拿焦点（首帧前 requestFocus 会落空）。
        withFrameNanos { }
        withFrameNanos { }
        val toTabRow = ui.panelOnTabRowRequest
        ui.panelOnTabRowRequest = false
        val requester = if (toTabRow) {
            ui.tabRequesters[ui.activeTab]
        } else {
            ui.panelFirstRequesters[ui.activeTab]
        } ?: return@LaunchedEffect
        runCatching {
            requester.requestFocus()
            ui.barFocused = true
            // 真实焦点标记由目标节点的 onFocusChanged 回调置位；请求阶段先按去向标，保证连续按键不误判。
            if (toTabRow) {
                ui.tagRowFocused = true
                ui.panelContentFocused = false
            } else {
                ui.panelContentFocused = true
                ui.tagRowFocused = false
            }
            ui.panelFocused = !toTabRow
        }.onFailure {
            ui.barFocused = false
            ui.panelFocused = false
            ui.tagRowFocused = false
            ui.panelContentFocused = false
        }
    }
    // 面板关闭时清掉面板焦点标记（↑ 回控制条 / BACK 隐藏）。
    LaunchedEffect(ui.panelOpen) {
        if (!ui.panelOpen) ui.panelFocused = false
    }
    // seek 提示 0.9s 后自清。
    LaunchedEffect(ui.seekHint) {
        val hint = ui.seekHint ?: return@LaunchedEffect
        delay(900)
        if (ui.seekHint == hint) ui.seekHint = null
    }

    Box(Modifier.fillMaxSize()) {
        video()

        // 顶部标题层：和控制层一起显示、无操作淡出（全屏看片不挡画面）。
        AnimatedVisibility(
            visible = ui.controlsVisible && error == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Box(Modifier.fillMaxWidth()) {
                // 压暗：亮画面下标题也读得清。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(96.dp)
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent))),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TvSafeEdgePadding, vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(10.dp))
                    SourceBadge(sourceId)
                }
            }
        }

        // seek 浮动提示。
        ui.seekHint?.let { hint ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(hint, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }

        // 飞牛播放器口径的控制层：上面是标签行 + 面板 / 剧集抽屉，下面是胶囊行 +
        // 进度条 + 提示行。选集标签激活时上面显示标签行 + 剧集抽屉。
        val chromeVisible = ui.controlsVisible && error == null
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f)))),
            ) {
                if (ui.panelOpen && ui.activeTab == TvPlaybackTab.EPISODES && ui.drawerOpen) {
                    // 选集标签：标签行 + 剧集抽屉（季胶囊 + 剧集卡横滑）。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PanelScrim),
                    ) {
                        Box(Modifier.padding(horizontal = TvSafeEdgePadding, vertical = 12.dp)) {
                            TvTabRow(
                                ui = ui,
                                onSelect = { tab ->
                                    // 选集标签：正在看抽屉时再点「选集」= 收起抽屉回标签行；
                                    // 其它标签 = 切到该标签内容。
                                    if (tab == TvPlaybackTab.EPISODES && ui.drawerOpen) {
                                        ui.foldDrawerToTabRow()
                                    } else {
                                        ui.selectTab(tab)
                                    }
                                },
                            )
                        }
                        TvEpisodeDrawer(
                            seasons = seasons,
                            activeSeason = activeSeason,
                            episodes = episodes,
                            focusTick = ui.panelFocusTick,
                            onSeason = onSeasonSelect,
                            onPlayEpisode = onPlayEpisode,
                        )
                    }
                } else if (ui.panelOpen) {
                    // 面板展开：顶部标签行 + 下方内容区（飞牛截图的上半部分）。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PanelScrim)
                            .padding(horizontal = TvSafeEdgePadding, vertical = 12.dp),
                    ) {
                        TvTabRow(ui = ui, onSelect = { tab -> ui.selectTab(tab) })
                        Spacer(Modifier.height(12.dp))
                        TvControlPanel(
                            ui = ui,
                            state = state,
                            spec = spec,
                            settings = settings,
                            aspectMode = aspectMode,
                            onSelectTrack = onSelectTrack,
                            onSetSpeed = onSetSpeed,
                            onSetAspect = onSetAspect,
                            onToggleHdrPassthrough = onToggleHdrPassthrough,
                            onToggleAudioPassthrough = onToggleAudioPassthrough,
                            onToggleAutoNext = onToggleAutoNext,
                            onToggleDecodeMode = onToggleDecodeMode,
                        )
                    }
                }
                // 底部胶囊行 + 进度条 + 提示行（控制条本体）。
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TvSafeEdgePadding, vertical = 14.dp),
                ) {
                    if (!ui.panelOpen) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 直播直链没有时长语义：seek 胶囊不出（键路由同禁 ←→）。
                            if (!ui.live) {
                                TvBarChip("后退 10s", focusRequester = null) { onSeek(-10_000) }
                                Spacer(Modifier.width(8.dp))
                            }
                            TvBarChip(
                                label = if (state.paused) "播放" else "暂停",
                                focusRequester = ui.barFocusRequester,
                            ) { onTogglePause() }
                            if (!ui.live) {
                                Spacer(Modifier.width(8.dp))
                                TvBarChip("前进 10s") { onSeek(10_000) }
                            }
                            Spacer(Modifier.weight(1f))
                            // 选集胶囊：有选集才出（直播 / 电影没有，别摆个死胶囊）。
                            if (!ui.live && ui.episodesAvailable) {
                                TvBarChip("选集") { ui.openPanel(TvPlaybackTab.EPISODES) }
                                Spacer(Modifier.width(8.dp))
                            }
                            TvBarChip("原画") { ui.openPanel(TvPlaybackTab.ORIGINAL) }
                            Spacer(Modifier.width(8.dp))
                            TvBarChip("字幕") { ui.openPanel(TvPlaybackTab.SUBTITLE) }
                            Spacer(Modifier.width(8.dp))
                            TvBarChip("音轨") { ui.openPanel(TvPlaybackTab.AUDIO) }
                            Spacer(Modifier.width(8.dp))
                            if (!ui.live) {
                                TvBarChip(formatSpeed(ui.speed)) { ui.openPanel(TvPlaybackTab.SPEED) }
                                Spacer(Modifier.width(8.dp))
                            }
                            TvBarChip("设置") { ui.openPanel(TvPlaybackTab.SETTINGS) }
                            Spacer(Modifier.width(8.dp))
                            TvBarChip("信息") { ui.infoOpen = !ui.infoOpen }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            clockLabel(state.positionMs),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.width(10.dp))
                        TvProgressBar(
                            positionMs = state.positionMs,
                            durationMs = state.durationMs,
                            bufferedMs = state.bufferedMs,
                            accent = palette.accent,
                            knob = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            // 直播时长恒为 0：时长位显「直播」，别摆一个 00:00。
                            if (ui.live) "直播" else clockLabel(state.durationMs),
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            // 屏上按键提示随键位走（任意键不唤出、↑ 不唤出；↓ / MENU 唤出）。
                            when {
                                ui.panelOpen && ui.drawerOpen -> "OK 换集 · ←→ 移焦 · ↑ 收抽屉回标签行 · BACK 隐藏控制条"
                                ui.panelOpen && ui.tagRowFocused -> "OK 切标签 · ←→ 移焦 · ↓ 进内容 · ↑ 回控制条 · BACK 隐藏控制条"
                                ui.panelOpen -> "OK 确认 · ←→ 选值 · ↑ 回标签行 · BACK 隐藏控制条"
                                ui.barFocused -> "OK 确认 · ←→ 移焦 · ↑ 不隐藏 · BACK 隐藏控制条"
                                ui.live -> "OK 播放/暂停 · ↓/MENU 控制条 · 媒体键 播放/停止"
                                else -> "OK 播放/暂停 · ←/→ 快进/快退（长按加速）· ↓/MENU 控制条"
                            },
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        // 实际输出规格 chips：内核 / 实际编码 / 分辨率帧率 /
                        // 动态范围 / 降级原因，拿不到的不占位。
                        if (spec != null || state.videoCodec != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                spec?.let { SpecPill(it.kernel) }
                                state.videoCodec?.let { SpecPill(it) }
                                spec?.resolution?.let { SpecPill(it) }
                                spec?.dynamicRange?.let { SpecPill(it) }
                                spec?.degradation?.let { SpecPill(it) }
                                spec?.note?.let { SpecPill(it) }
                            }
                        }
                    }
                }
            }
        }

        // 黑屏看门狗命中：解释原因，别让用户对着黑屏猜。文案按真实片源信息
        // 组织（口径见 [noVideoExplanation]），不硬编码片种、不断言没证实的原因。
        // 控制层开着时让位，别压在控制条上。
        if (state.noVideo && error == null && !ui.drawerOpen) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 108.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    noVideoExplanation(spec, state.videoCodec),
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        // 起播加载层：等内核报 started（或时长已知）才收。直播 / 无时长流
        // 时长恒为 0，不能只看 durationMs（否则起播连接期没有任何加载提示）。
        val startupLoading = loadingNow
        if (error == null) {
            AnimatedVisibility(
                visible = startupLoading,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(240)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TvBufferingPill("正在起播…", large = true)
                }
            }
            // 播放中等缓存：只在已经起播后浮小胶囊，不盖画面 / 控制层。
            AnimatedVisibility(
                visible = !startupLoading && showBuffering,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(240)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TvBufferingPill("正在缓冲…", large = false)
                }
            }
        }

        // 错误层：原因 + 重试（OK 键也会触发重试）。
        if (error != null) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                Column(
                    Modifier
                        .background(palette.surface, RoundedCornerShape(14.dp))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("播放失败", color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(error, color = palette.muted, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(14.dp))
                    Text("按 OK 重试 · BACK 退出", color = palette.accentInk, fontSize = 12.sp)
                }
            }
        }

        // 信息层（「信息」胶囊：并入控制层，随控制层淡出）。
        AnimatedVisibility(
            visible = ui.infoOpen && error == null && ui.controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = TvSafeEdgePadding, bottom = 150.dp),
        ) {
            Column(
                Modifier
                    .widthIn(min = 240.dp, max = 300.dp)
                    .background(palette.surface.copy(alpha = 0.92f), RoundedCornerShape(12.dp))
                    .padding(14.dp),
            ) {
                Text(title, color = palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                spec?.let { infoRow("内核", it.kernel) }
                infoRow(
                    "视频",
                    listOfNotNull(state.videoCodec, spec?.resolution, spec?.dynamicRange)
                        .joinToString(" · ")
                        .ifBlank { "—" },
                )
                infoRow("音轨", state.audios.firstOrNull { it.selected }?.title ?: "—")
                spec?.audioOutput?.let { infoRow("音频输出", it) }
                infoRow("字幕", state.subtitles.count { it.selected }.let { if (it > 0) "开" else "关" } +
                    " / ${state.subtitles.size} 条")
                spec?.degradation?.let { infoRow("降级", it) }
                spec?.note?.let { infoRow("说明", it) }
            }
        }
    }
}

private val TvSafeEdgePadding = 32.dp

/**
 * 打开阶段的 TV 播放器壳：黑底 + 顶部 / 底部压暗（播放页骨架），中间是带
 * 转圈的加载胶囊。不再停在独立的一行「正在连接媒体源…」提示上；媒体源 /
 * 会话就绪后交叉淡入真正的 [TvPlaybackScreen]。
 * [title] 已知时放顶栏（例如直播直链）；媒体库条目要等 load 返回才知道片名，
 * 就先只留壳和加载状态，片名随 Ready 页一起进来。
 */
@Composable
fun TvPlaybackLoadingScreen(
    title: String? = null,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(96.dp)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent))),
        )
        if (!title.isNullOrBlank()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TvSafeEdgePadding, vertical = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(140.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)))),
        )
        TvBufferingPill(
            text = "正在加载…",
            large = true,
            modifier = Modifier.align(Alignment.Center),
        )
    }
}

/** 播放页的缓冲 / 加载胶囊：深色玻璃底 + 转圈 + 文案。 */
@Composable
private fun TvBufferingPill(
    text: String,
    large: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .background(Color(0xCC101014), shape)
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(
                horizontal = if (large) 20.dp else 18.dp,
                vertical = if (large) 14.dp else 11.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvBufferingSpinner(size = if (large) 22.dp else 18.dp)
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = if (large) 14.sp else 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun TvBufferingSpinner(
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "tvBuffering")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "tvBufferingAngle",
    )
    Canvas(modifier = modifier.size(size)) {
        val stroke = 2.dp.toPx()
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
        drawArc(
            color = Color.White.copy(alpha = 0.18f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = Color.White.copy(alpha = 0.92f),
            startAngle = angle,
            sweepAngle = 105f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/**
 * 顶部横向标签行（飞牛播放器口径）：选集 / 原画 / 字幕 / 音轨 / 倍速 / 设置。
 * 活动标签是白底深字胶囊；其它是半透明底白字；焦点环 2dp 主色。
 * 「选集」标签只在有选集且非直播时出现。
 */
@Composable
private fun TvTabRow(
    ui: TvPlaybackUi,
    onSelect: (TvPlaybackTab) -> Unit,
) {
    val tabs = remember(ui.live, ui.episodesAvailable) {
        buildList {
            if (!ui.live && ui.episodesAvailable) add(TvPlaybackTab.EPISODES)
            add(TvPlaybackTab.ORIGINAL)
            add(TvPlaybackTab.SUBTITLE)
            add(TvPlaybackTab.AUDIO)
            if (!ui.live) add(TvPlaybackTab.SPEED)
            add(TvPlaybackTab.SETTINGS)
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        tabs.forEach { tab ->
            val label = if (tab == TvPlaybackTab.SPEED) "倍速 · ${formatSpeed(ui.speed)}" else tab.label
            TvTabChip(
                label = label,
                selected = ui.activeTab == tab,
                focusRequester = ui.tabRequesters[tab],
                onFocusedChange = { focused ->
                    if (focused) {
                        ui.barFocused = true
                        // 真实焦点在标签行（焦点回调维护）：↑ 据此收起面板回控制条。
                        ui.tagRowFocused = true
                        ui.panelContentFocused = false
                        ui.panelFocused = false
                    } else if (ui.tagRowFocused && ui.panelOpen) {
                        // 标签胶囊失焦（焦点去了内容区 / 控制条）：清标签行标记。
                        ui.tagRowFocused = false
                    }
                },
                onClick = { onSelect(tab) },
            )
        }
    }
}

/** 选中标签：白底深字胶囊（同飞牛截图「原画」）；未选中：半透明底白字；焦点环 2dp 主色。 */
@Composable
private fun TvTabChip(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester?,
    onFocusedChange: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged {
                focused = it.isFocused
                onFocusedChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .then(
                if (selected) Modifier.background(TabSelectedBg, shape)
                else Modifier.background(Color.White.copy(alpha = 0.08f), shape),
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) TabSelectedInk else Color.White.copy(alpha = 0.88f),
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

/**
 * 控制面板内容区：按 [TvPlaybackUi.activeTab] 渲染对应内容（选集走剧集抽屉，这里
 * 不渲染）。每个内容区的第一项挂上 [TvPlaybackUi.panelFirstRequesters] 里该标签的请求器：
 * 面板打开 / 切标签时屏幕层的 LaunchedEffect 让焦点落进第一项（默认选中第一个标签页）。
 */
@Composable
private fun TvControlPanel(
    ui: TvPlaybackUi,
    state: TvPlaybackState,
    spec: TvSpec?,
    settings: TvPlaybackSettings,
    aspectMode: String,
    onSelectTrack: (TvTrackPanelKind, String?) -> Unit,
    onSetSpeed: (Float) -> Unit,
    onSetAspect: (String) -> Unit,
    onToggleHdrPassthrough: (Boolean) -> Unit,
    onToggleAudioPassthrough: (Boolean) -> Unit,
    onToggleAutoNext: (Boolean) -> Unit,
    onToggleDecodeMode: (Boolean) -> Unit,
) {
    when (ui.activeTab) {
        TvPlaybackTab.EPISODES -> Unit
        TvPlaybackTab.ORIGINAL -> VideoQualityPanel(
            ui = ui,
            state = state,
            spec = spec,
            aspectMode = aspectMode,
            settings = settings,
            onSetAspect = onSetAspect,
        )
        TvPlaybackTab.SUBTITLE -> TrackListPanel(
            ui = ui,
            tab = TvPlaybackTab.SUBTITLE,
            tracks = state.subtitles,
            showOff = true,
            offSelected = state.subtitles.none { it.selected },
            onSelect = { id ->
                onSelectTrack(TvTrackPanelKind.SUBTITLE, id)
                ui.closePanelToBar()
            },
        )
        TvPlaybackTab.AUDIO -> TrackListPanel(
            ui = ui,
            tab = TvPlaybackTab.AUDIO,
            tracks = state.audios,
            showOff = false,
            offSelected = false,
            onSelect = { id ->
                onSelectTrack(TvTrackPanelKind.AUDIO, id)
                ui.closePanelToBar()
            },
        )
        TvPlaybackTab.SPEED -> SpeedPanel(
            ui = ui,
            current = ui.speed,
            onPick = { speed ->
                ui.speed = speed
                onSetSpeed(speed)
                ui.closePanelToBar()
            },
            onReset = {
                ui.speed = 1f
                onSetSpeed(1f)
                ui.closePanelToBar()
            },
        )
        TvPlaybackTab.SETTINGS -> SettingsPanel(
            ui = ui,
            state = state,
            spec = spec,
            settings = settings,
            onToggleHdrPassthrough = onToggleHdrPassthrough,
            onToggleAudioPassthrough = onToggleAudioPassthrough,
            onToggleAutoNext = onToggleAutoNext,
            onToggleDecodeMode = onToggleDecodeMode,
        )
    }
}

/** 面板确认后（选轨 / 选倍速）：关面板、焦点回控制条第一颗胶囊「播放」。 */
private fun TvPlaybackUi.closePanelToBar() {
    panelOpen = false
    panelFocused = false
    drawerOpen = false
    barFocused = false
    focusBarRequested = true
    controlsVisible = true
}

// ------------------------------------------------------------ 原画（画面比例 / 画质）面板

/** 画面比例档位（与手机端 PlayerAspect 口径一致）：空串 = 适应（默认）。 */
internal val TvAspectOptions = listOf("" to "适应", "16:9" to "16:9", "4:3" to "4:3", "fill" to "拉伸填满")

@Composable
private fun VideoQualityPanel(
    ui: TvPlaybackUi,
    state: TvPlaybackState,
    spec: TvSpec?,
    aspectMode: String,
    settings: TvPlaybackSettings,
    onSetAspect: (String) -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.ORIGINAL]
    PanelColumn {
        PanelHintText(
            "画质由当前片源与内核解码能力决定；TV 端不做转码。" +
                (spec?.resolution?.let { " 当前片源：$it。" } ?: ""),
        )
        PanelSectionLabel("画面比例")
        TvAspectOptions.forEachIndexed { index, (value, label) ->
            PanelOptionRow(
                label = label,
                selected = aspectMode == value,
                firstFocusRequester = first.takeIf { index == 0 },
            ) { onSetAspect(value) }
        }
        if (state.videoCodec != null) {
            PanelSectionLabel("画质")
            // 「画质」行展示实际解码方式 + 编码：硬解 / 软解 + hev1，别只露编码让人误会。
            val decodeMode = if (settings.hardwareDecode) "硬解" else "软解"
            PanelOptionRow(label = "当前解码 · $decodeMode · ${state.videoCodec}", selected = true) {}
        }
    }
}

// ------------------------------------------------------------ 字幕 / 音轨面板

@Composable
private fun TrackListPanel(
    ui: TvPlaybackUi,
    tab: TvPlaybackTab,
    tracks: List<TvTrack>,
    showOff: Boolean,
    offSelected: Boolean,
    onSelect: (String?) -> Unit,
) {
    val first = ui.panelFirstRequesters[tab]
    var pending = true
    PanelColumn {
        if (showOff) {
            PanelOptionRow(
                label = "关",
                selected = offSelected,
                firstFocusRequester = first.takeIf { pending },
            ) { onSelect(null) }
            pending = false
        }
        if (tracks.isEmpty()) {
            PanelHintText("当前片源没有可用轨道")
        } else {
            tracks.forEach { track ->
                PanelOptionRow(
                    label = track.title,
                    selected = track.selected,
                    firstFocusRequester = first.takeIf { pending },
                ) {
                    onSelect(track.id)
                }
                pending = false
            }
        }
    }
}

// ------------------------------------------------------------ 倍速面板

/** 倍速档位（与手机端循环顺序一致：1 → 1.25 → 1.5 → 2 → 0.5）。 */
internal val TvSpeedOptions = listOf(1f, 1.25f, 1.5f, 2f, 0.5f)

internal fun formatSpeed(speed: Float): String = when {
    speed % 1f == 0f -> "${speed.toInt()}.0×"
    (speed * 10f) % 1f == 0f -> "%.1f×".format(speed)
    else -> "%.2f×".format(speed)
}

@Composable
private fun SpeedPanel(
    ui: TvPlaybackUi,
    current: Float,
    onPick: (Float) -> Unit,
    onReset: () -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.SPEED]
    PanelColumn {
        TvSpeedOptions.forEachIndexed { index, speed ->
            val selected = kotlin.math.abs(current - speed) < 0.01f
            PanelOptionRow(
                label = formatSpeed(speed),
                selected = selected,
                firstFocusRequester = first.takeIf { index == 0 },
            ) { onPick(speed) }
        }
        if (kotlin.math.abs(current - 1f) >= 0.01f) {
            PanelOptionRow(label = "恢复原速", selected = false, onClick = onReset)
        }
    }
}

// ------------------------------------------------------------ 设置面板

@Composable
private fun SettingsPanel(
    ui: TvPlaybackUi,
    state: TvPlaybackState,
    spec: TvSpec?,
    settings: TvPlaybackSettings,
    onToggleHdrPassthrough: (Boolean) -> Unit,
    onToggleAudioPassthrough: (Boolean) -> Unit,
    onToggleAutoNext: (Boolean) -> Unit,
    onToggleDecodeMode: (Boolean) -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.SETTINGS]
    PanelColumn {
        // 飞牛口径：左侧菜单 + 右侧子选项；TV 端用纵向开关行，每行即时生效并落盘。
        PanelSectionLabel("播放")
        PanelToggleRow(
            label = "HDR 直出",
            value = if (settings.hdrPassthrough) "开启（显示端支持就直出）" else "关闭（一律 SDR）",
            checked = settings.hdrPassthrough,
            firstFocusRequester = first,
        ) { onToggleHdrPassthrough(!settings.hdrPassthrough) }
        PanelToggleRow(
            label = "音频直通",
            value = when {
                !settings.audioPassthrough -> "关闭（内核解码）"
                state.outputAudio != null -> state.outputAudio
                else -> "开启（设备不支持时回落解码）"
            },
            checked = settings.audioPassthrough,
        ) { onToggleAudioPassthrough(!settings.audioPassthrough) }
        PanelToggleRow(
            label = "自动连播",
            value = if (settings.autoNext) "开启" else "关闭",
            checked = settings.autoNext,
        ) { onToggleAutoNext(!settings.autoNext) }
        PanelSectionLabel("高级")
        val decodeHint = if (settings.decodeSwitchable) "OK 切换" else "当前内核不可切"
        PanelToggleRow(
            label = "解码方式",
            value = "当前：${if (settings.hardwareDecode) "硬解优先" else "软件解码"}（$decodeHint）",
            checked = settings.hardwareDecode,
            enabled = settings.decodeSwitchable,
        ) { if (settings.decodeSwitchable) onToggleDecodeMode(!settings.hardwareDecode) }
        spec?.let { s ->
            PanelHintText(
                "内核 ${s.kernel} · 视频 " +
                    listOfNotNull(state.videoCodec, s.resolution, s.dynamicRange)
                        .joinToString(" · ").ifBlank { "—" },
            )
            s.degradation?.let { PanelHintText("降级：$it") }
            s.note?.let { PanelHintText("说明：$it") }
        }
    }
}

// ------------------------------------------------------------ 面板通用控件

@Composable
private fun PanelColumn(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 300.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        content()
    }
}

@Composable
private fun PanelHintText(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.6f),
        fontSize = 12.sp,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun PanelSectionLabel(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.45f),
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * 面板选项行：左侧选中勾（强调色）+ 文字；焦点态玻璃底 + 2dp 主色环。
 * 第一项由 [firstFocusRequester] 接住「面板打开默认选中第一项」的焦点。
 */
@Composable
private fun PanelOptionRow(
    label: String,
    selected: Boolean,
    firstFocusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .then(firstFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .background(
                when {
                    focused -> Color.White.copy(alpha = 0.16f)
                    selected -> Color.White.copy(alpha = 0.10f)
                    else -> Color.White.copy(alpha = 0.06f)
                },
                shape,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Text("✓", color = palette.accentInk, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            color = if (selected) palette.accentInk else Color.White,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PanelToggleRow(
    label: String,
    value: String,
    checked: Boolean = true,
    enabled: Boolean = true,
    firstFocusRequester: FocusRequester? = null,
    onToggle: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .then(firstFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onToggle,
            )
            .tvFocusRing(focused, shape)
            .background(if (focused) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f), shape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val contentAlpha = if (enabled) 1f else 0.45f
        val valueColor = when {
            !enabled -> Color.White.copy(alpha = 0.45f)
            checked -> palette.accentInk
            else -> Color.White.copy(alpha = 0.7f)
        }
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = Color.White.copy(alpha = contentAlpha),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                value,
                color = valueColor,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 开关胶囊：开 = 强调色底深字；关 = 玻璃底白字。
        Text(
            text = if (checked) "开" else "关",
            color = if (checked) palette.onAccent else Color.White.copy(alpha = 0.75f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier
                .background(
                    if (checked) palette.accent else Color.White.copy(alpha = 0.12f),
                    RoundedCornerShape(999.dp),
                )
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

// ------------------------------------------------------------ 进度条 / 信息层 / 抽屉

@Composable
private fun TvProgressBar(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    accent: Color,
    knob: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(4.dp)
            .background(UnbufferedColor, RoundedCornerShape(99.dp)),
    ) {
        if (durationMs > 0) {
            Box(
                Modifier
                    .fillMaxWidth((bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(BufferedColor.copy(alpha = 0.55f), RoundedCornerShape(99.dp)),
            )
            Box(
                Modifier
                    .fillMaxWidth((positionMs.toFloat() / durationMs).coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(accent, RoundedCornerShape(99.dp)),
            )
            if (knob) {
                Box(
                    Modifier
                        .fillMaxWidth((positionMs.toFloat() / durationMs).coerceIn(0f, 1f)),
                ) {
                    Box(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .size(10.dp)
                            .background(Color.White, CircleShape)
                            .border(2.dp, Color.Black.copy(alpha = 0.5f), CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun infoRow(label: String, value: String) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(label, color = DvTheme.palette.muted, fontSize = 12.sp, modifier = Modifier.width(40.dp))
        Text(
            value,
            color = DvTheme.palette.text,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun clockLabel(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/**
 * 黑屏解释层文案：按真实片源信息（解码编码 / 分辨率 / 是否 Dolby Vision）组织，
 * 不硬编码片种（旧文案写死「Dolby Vision P5 4K 碟」，HDR10 片源也对不上），
 * 也不断言没证实的原因（旧文案断言「解码器显示不了画面」，实际可能只是出帧慢）。
 *
 * noVideo 的口径是「视频真的没出」（见 app-tv 的 TvPlaybackWatchdog，且画面
 * 后到会撤回），所以文案如实陈述这个事实，再给出路；信息拿不到的部分不占位。
 */
internal fun noVideoExplanation(spec: TvSpec?, videoCodec: String?): String {
    val facts = listOfNotNull(
        videoCodec?.trim()?.takeIf { it.isNotEmpty() },
        spec?.resolution?.trim()?.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")
    val desc = if (facts.isEmpty()) "" else "（$facts）"
    val range = spec?.dynamicRange.orEmpty()
    return if (range.contains("DV") || range.contains("Dolby Vision")) {
        "Dolby Vision 片源$desc：这台设备没有出画面。" +
            "可换非 Dolby Vision 片源，或换支持 Dolby Vision 的设备。"
    } else {
        "这条片源没有出画面$desc。可换一条片源，或换支持该格式的设备。"
    }
}

/**
 * 选集抽屉：季胶囊 + 剧集剧照横滑，当前集强调色标记。
 * 单季：开抽屉焦点直接落当前集，←→ 移焦、OK 换集；多季：焦点先落当前季胶囊，
 * ←→ 选季、OK 换季、↓ 进剧集行。↑ 收起回标签行 / 控制条（Activity 路由）。
 */
@Composable
private fun TvEpisodeDrawer(
    seasons: List<TvSeason>,
    activeSeason: Int,
    episodes: List<TvEpisode>,
    focusTick: Int,
    onSeason: (Int) -> Unit,
    onPlayEpisode: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    val requesters = remember(episodes) { episodes.map { FocusRequester() } }
    val seasonRequesters = remember(seasons) { seasons.map { FocusRequester() } }
    val multiSeason = seasons.size > 1
    // 抽屉内容只在打开时组合：单季滚到当前集再拿焦点；多季焦点先给季胶囊
    // （不然遥控器够不着换季），↓ 才进剧集行。换季后重落当前季胶囊。
    // focusTick：面板已开时再按 ↓ / MENU 重新把焦点落回抽屉（enterPanel 递增）。
    LaunchedEffect(multiSeason, activeSeason, episodes, focusTick) {
        withFrameNanos { }
        if (multiSeason) {
            runCatching { seasonRequesters.getOrNull(activeSeason)?.requestFocus() }
        } else {
            val current = episodes.indexOfFirst { it.current }
            if (current >= 0) {
                listState.scrollToItem(current)
                withFrameNanos { }
                runCatching { requesters.getOrNull(current)?.requestFocus() }
            }
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = TvSafeEdgePadding, vertical = 14.dp),
    ) {
        if (seasons.size > 1) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                seasons.forEachIndexed { index, season ->
                    TvBarChip(
                        label = season.title,
                        focusRequester = seasonRequesters.getOrNull(index),
                        selected = index == activeSeason,
                    ) { onSeason(index) }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (episodes.isEmpty()) {
            Text("这条没有选集", color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp)
        } else {
            LazyRow(
                state = listState,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(episodes) { index, ep ->
                    TvEpisodeCard(
                        ep = ep,
                        focusRequester = requesters.getOrNull(index),
                        onClick = { onPlayEpisode(ep.id) },
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            if (multiSeason) "OK 选季 · ↓ 剧集 · ↑ 收起抽屉"
            else "OK 换集 · ←→ 移焦 · ↑ 收起抽屉",
            color = Color.White.copy(alpha = 0.55f),
            fontSize = 11.sp,
        )
    }
}

/**
 * 选集卡进度条 / 「已看完」的阈值，和手机端选集面板（`PlayerEpisodeRecord`）、
 * 观看页继续观看卡同一条规则：不到 1% 当没看过不画；≥ 98% 算看完，
 * 不画满格条（会让人以为没看完），改标「已看完」。
 */
private const val TvEpisodeProgressMin = 0.01f
private const val TvEpisodeFinishedAt = 0.98f

/** 剧集卡：148dp 宽剧照 + 集号标签；当前集强调色描边 + 「正在播」角标。 */
@Composable
private fun TvEpisodeCard(
    ep: TvEpisode,
    focusRequester: FocusRequester?,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .width(148.dp)
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(83.dp)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = ep.image,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 320,
            )
            // 播放记录（和手机端选集面板、观看页同源）：看图底部一条细进度条；
            // 已看完不画条（阈值见 TvEpisodeProgressMin / TvEpisodeFinishedAt）。
            if (ep.progress > TvEpisodeProgressMin && ep.progress < TvEpisodeFinishedAt) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.Black.copy(alpha = 0.4f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(ep.progress.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .background(palette.accent),
                    )
                }
            }
            // 当前集或聚焦：强调色描边；当前集再压一个角标。
            if (ep.current || focused) {
                Box(Modifier.fillMaxSize().border(2.dp, palette.accent, shape))
            }
            if (ep.progress >= TvEpisodeFinishedAt) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        "已看完",
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (ep.current) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(5.dp)
                        .background(palette.accent, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        "正在播",
                        color = palette.onAccent,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            ep.title,
            color = if (ep.current) palette.accent else Color.White.copy(alpha = 0.75f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // 集名第二行：刮削出来的才显示；没刮削（title 空或就是集号串）不占位。
        val name = ep.name
        if (name != null) {
            Text(
                name,
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 控制条 / 抽屉上的胶囊：玻璃底 + 2dp 主色焦点环，OK 键激活；选中态填强调色。 */
@Composable
private fun TvBarChip(
    label: String,
    focusRequester: FocusRequester? = null,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .background(
                when {
                    selected -> palette.accent
                    focused -> palette.glassPill
                    else -> Color.White.copy(alpha = 0.10f)
                },
                shape,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) palette.onAccent else Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** 底部实际输出规格胶囊：10sp 玻璃底小圆角，拿不到的不画。 */
@Composable
private fun SpecPill(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.75f),
        fontSize = 10.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(5.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
