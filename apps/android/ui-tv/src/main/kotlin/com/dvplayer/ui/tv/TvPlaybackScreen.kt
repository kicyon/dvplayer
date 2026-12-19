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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.Text
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay

/** 设计稿 DarkNeutral 的缓冲 / 未缓冲两档灰。 */
private val BufferedColor = Color(0xFFDADBE1)
private val UnbufferedColor = Color(0xFF4A4B50)

/**
 * TV 播放屏：整屏视频 + 顶部标题 + 底部控制条（可聚焦操作）。
 *
 * 视频槽由调用方塞 SurfaceView（内核在 app-tv 里），这里只画层。
 * 控制条两种形态：
 * - 焦点在外面（默认）：全局键位管播放（OK 暂停、←→ seek 长按阶梯加速、
 *   ↑↓ / MENU 唤出控制栏、物理媒体键播放 / 快进快退 / 停止 / 上下集）；
 * - ↓ 把焦点送进控制条后：OK 激活胶囊（选集 / 音轨 / 字幕 / 信息）、←→ 移焦。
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
    video: @Composable () -> Unit,
) {
    val palette = DvTheme.palette
    // 打开轨道 / 字幕面板：焦点从控制条让给面板（控制条同时隐藏）。
    fun openTrackPanel(kind: TvTrackPanelKind) {
        ui.trackPanel = kind
        ui.barFocused = false
    }
    // 顶栏 / 底栏保持可见的打开阶段：内核还没起播（started=false）且时长未知。
    // 直播 / 无时长流时长恒为 0，用 started 判定起播完成，起播后照常淡出。
    // 失败重试时 started 清回 false、buffering 置 true：旧时长还在也要重新显示加载层。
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
    // 控制层有按键出现、4.5s 无操作淡出；焦点在条里时不淡出；起播加载期间
    // 也先留着（播放器壳可见），时长报出后再开始计自动淡出。
    LaunchedEffect(ui.controlsTick, loadingNow) {
        ui.controlsVisible = true
        delay(4500)
        if (!ui.barFocused && !loadingNow) {
            ui.controlsVisible = false
            ui.barFocused = false
            ui.infoOpen = false
        }
    }
    // Activity 请求进控制条：等胶囊组合完再要焦点。
    LaunchedEffect(ui.focusBarRequested, loadingNow) {
        if (!ui.focusBarRequested) return@LaunchedEffect
        ui.focusBarRequested = false
        // 加载期间按方向键 / MENU 只是唤出壳，请求不带进真正起播后的控制条：
        // 否则一进播放页焦点已经落在胶囊上，第一次 OK 变成激活胶囊而不是暂停。
        if (loadingNow) return@LaunchedEffect
        // 快速 ↓↓ 开抽屉时这条请求可能后到：抽屉 / 面板已开就别抢焦点，
        // 不然焦点从当前集卡跳回胶囊、抽屉像没开。
        if (ui.drawerOpen || ui.trackPanel != null) return@LaunchedEffect
        runCatching {
            ui.barFocusRequester.requestFocus()
            ui.barFocused = true
        }
    }
    // seek 提示 0.9s 后自清。
    LaunchedEffect(ui.seekHint) {
        val hint = ui.seekHint ?: return@LaunchedEffect
        delay(900)
        if (ui.seekHint == hint) ui.seekHint = null
    }

    Box(Modifier.fillMaxSize()) {
        video()

        // 顶部标题层：和控制层一起有按键出现、无操作淡出（全屏看片不挡画面）。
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

        // 底部控制条（选集抽屉 / 轨道面板开着时让位，别叠在一起）。
        AnimatedVisibility(
            visible = ui.controlsVisible && error == null && !ui.drawerOpen && ui.trackPanel == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                    .padding(horizontal = TvSafeEdgePadding, vertical = 14.dp),
            ) {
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
                    // OK 打开选集抽屉——原「条内再按 ↓ 开选集」的两段式已删。
                    if (!ui.live && ui.episodesAvailable) {
                        TvBarChip("选集") {
                            ui.drawerOpen = true
                            ui.infoOpen = false
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    TvBarChip("音轨 ${state.audios.firstOrNull { it.selected }?.title ?: "—"}") {
                        // OK 开轨道面板选轨（↑ 不再切音轨，键位见 TvKeyRouting）。
                        if (state.audios.isNotEmpty()) openTrackPanel(TvTrackPanelKind.AUDIO)
                        else onCycleAudio()
                    }
                    Spacer(Modifier.width(8.dp))
                    TvBarChip(if (state.subtitles.any { it.selected }) "字幕 开" else "字幕 关") {
                        // 面板里有「关」行，开关含在内。
                        if (state.subtitles.isNotEmpty()) openTrackPanel(TvTrackPanelKind.SUBTITLE)
                        else onToggleSubtitle()
                    }
                    Spacer(Modifier.width(8.dp))
                    // 信息面板并入控制层：胶囊开合，控制条淡出时一起收。
                    TvBarChip("信息") { ui.infoOpen = !ui.infoOpen }
                }
                Spacer(Modifier.height(10.dp))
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
                        // 屏上按键提示随键位走（↑↓ / MENU 唤出控制栏、媒体键常开）。
                        when {
                            ui.barFocused -> "OK 激活 · ←→ 移焦 · ↑ 退出控制条"
                            ui.live -> "OK 播放/暂停 · ↑↓/MENU 控制条 · 媒体键 播放/停止"
                            else -> "OK 播放/暂停 · ←/→ 快进/快退（长按加速）· ↑↓/MENU 控制条"
                        },
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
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

        // 选集抽屉：季胶囊 + 剧集剧照横滑，当前集强调色标记。
        AnimatedVisibility(
            visible = ui.drawerOpen && error == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            TvEpisodeDrawer(
                seasons = seasons,
                activeSeason = activeSeason,
                episodes = episodes,
                onSeason = onSeasonSelect,
                onPlayEpisode = onPlayEpisode,
            )
        }

        // 轨道 / 字幕面板：横排胶囊，选中态填强调色；↑ 收起（Activity 路由）。
        AnimatedVisibility(
            visible = ui.trackPanel != null && error == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            ui.trackPanel?.let { kind ->
                TvTrackPanel(
                    kind = kind,
                    tracks = if (kind == TvTrackPanelKind.AUDIO) state.audios else state.subtitles,
                    showOff = kind == TvTrackPanelKind.SUBTITLE,
                    subOff = state.subtitles.none { it.selected },
                    onSelect = { id -> onSelectTrack(kind, id) },
                )
            }
        }

        // 黑屏看门狗命中：解释原因，别让用户对着黑屏猜。文案按真实片源信息
        // 组织（口径见 [noVideoExplanation]），不硬编码片种、不断言没证实的原因。
        // 选集抽屉开着时让位，别压在剧集卡上。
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

        // MENU 信息层。
        AnimatedVisibility(
            visible = ui.infoOpen && error == null,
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
 * 单季：开抽屉焦点直接落当前集，←→ 移焦、OK 换集；
 * 多季：焦点先落当前季胶囊，←→ 选季、OK 换季、↓ 进剧集行。↑ 收起（Activity 路由）。
 */
@Composable
private fun TvEpisodeDrawer(
    seasons: List<TvSeason>,
    activeSeason: Int,
    episodes: List<TvEpisode>,
    onSeason: (Int) -> Unit,
    onPlayEpisode: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    val requesters = remember(episodes) { episodes.map { FocusRequester() } }
    val seasonRequesters = remember(seasons) { seasons.map { FocusRequester() } }
    val multiSeason = seasons.size > 1
    // 抽屉内容只在打开时组合：单季滚到当前集再拿焦点；多季焦点先给季胶囊
    // （不然遥控器够不着换季），↓ 才进剧集行。换季后重落当前季胶囊。
    LaunchedEffect(multiSeason, activeSeason, episodes) {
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
            .background(Color.Black.copy(alpha = 0.85f))
            .padding(horizontal = TvSafeEdgePadding, vertical = 14.dp),
    ) {
        if (seasons.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

/**
 * 轨道 / 字幕面板：横排胶囊轨道行。
 * 开的时候焦点落在选中行；←→ 移焦、OK 选中（字幕面板多一行「关」）、↑ 收起
 * （Activity 路由）；选中后调用方关面板、焦点回控制条。
 */
@Composable
private fun TvTrackPanel(
    kind: TvTrackPanelKind,
    tracks: List<TvTrack>,
    showOff: Boolean,
    subOff: Boolean,
    onSelect: (String?) -> Unit,
) {
    val rowCount = tracks.size + if (showOff) 1 else 0
    val requesters = remember(rowCount) { List(rowCount) { FocusRequester() } }
    // 选中行下标：字幕面板且当前无字幕时是「关」那行；否则选中的那条。
    val selected = if (showOff && subOff) 0
    else tracks.indexOfFirst { it.selected }.takeIf { it >= 0 }?.plus(if (showOff) 1 else 0)
        ?: 0
    // 面板只在打开时组合：等一帧让胶囊组合完再拿焦点。
    LaunchedEffect(kind, selected, rowCount) {
        withFrameNanos { }
        runCatching { requesters.getOrNull(selected)?.requestFocus() }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.85f))
            .padding(horizontal = TvSafeEdgePadding, vertical = 14.dp),
    ) {
        Text(
            if (kind == TvTrackPanelKind.AUDIO) "音轨" else "字幕",
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showOff) {
                TvBarChip(
                    label = "关",
                    focusRequester = requesters.getOrNull(0),
                    selected = subOff,
                ) { onSelect(null) }
            }
            tracks.forEachIndexed { index, track ->
                TvBarChip(
                    label = track.title,
                    focusRequester = requesters.getOrNull(index + if (showOff) 1 else 0),
                    selected = track.selected,
                ) { onSelect(track.id) }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "OK 选中 · ←→ 移焦 · ↑ 收起面板",
            color = Color.White.copy(alpha = 0.55f),
            fontSize = 11.sp,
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
