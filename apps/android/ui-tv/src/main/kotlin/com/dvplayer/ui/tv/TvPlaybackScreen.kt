package com.dvplayer.ui.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay

/** 播放页的跨组件 UI 状态：Activity 的键位分发和 Compose 共用。 */
class TvPlaybackUi {
    /** 每次有按键自增，控制层重新出现并 4.5s 后淡出。 */
    var controlsTick by mutableIntStateOf(0)

    /** 控制层当前是否可见（屏幕负责自动隐藏）。 */
    var controlsVisible by mutableStateOf(true)

    /** 焦点在控制条里：OK / ←→ 交给焦点系统，不再当播放键 / seek。 */
    var barFocused by mutableStateOf(false)

    /** Activity 请求把焦点送进控制条（屏幕收到后真正 requestFocus）。 */
    var focusBarRequested by mutableStateOf(false)

    /** ←→ seek 的浮动提示，如「快进 10s」。 */
    var seekHint by mutableStateOf<String?>(null)

    /** MENU 信息层。 */
    var infoOpen by mutableStateOf(false)

    /** 选集抽屉（B2-b 实装）。 */
    var drawerOpen by mutableStateOf(false)

    /** 当前条目有没有选集（季或集）：没有就不让抽屉开，别弹一个空壳。 */
    var episodesAvailable by mutableStateOf(false)

    /** 轨道 / 字幕面板（B2-c）：控制条音轨 / 字幕胶囊 OK 打开，null 关着。 */
    var trackPanel by mutableStateOf<TvTrackPanelKind?>(null)

    val barFocusRequester = FocusRequester()
}

/** 设计稿 DarkNeutral 的缓冲 / 未缓冲两档灰。 */
private val BufferedColor = Color(0xFFDADBE1)
private val UnbufferedColor = Color(0xFF4A4B50)

/** 界面用的一条轨道（app-tv 的会话翻好递过来）。 */
data class TvTrack(val id: String, val title: String, val selected: Boolean)

/** 轨道 / 字幕面板的种类（B2-c）。 */
enum class TvTrackPanelKind { AUDIO, SUBTITLE }

/** 播放页实际输出规格：底部 chips 和信息层同源（B2-c / §5）。 */
data class TvSpec(
    /** 当前内核（mpv / Media3）。 */
    val kernel: String,
    /** 分辨率 · 帧率，如 3840×2160 · 23.976fps；拿不到为 null。 */
    val resolution: String?,
    /** 动态范围（当前仅识别 Dolby Vision；VideoInfo 无 HDR10/HLG 标志位，
     * colorRange 是扫描范围 tv/pc 不是动态范围，不用于此）。 */
    val dynamicRange: String?,
    /** 降级原因（如 DV P5 → 只播 BL）；没降级为 null。 */
    val note: String?,
)

/** 选集抽屉里的一集：剧照 + 集号标签 + 集名（服务端刮削才有）+ 是否当前集。 */
data class TvEpisode(
    val id: String,
    val title: String,
    val name: String? = null,
    val image: String?,
    val current: Boolean,
    /**
     * 已看进度 0..1（核心 records()，与手机端选集面板、观看页同源）。
     * 0 = 没看过 / 记录没取到；卡上不画进度。
     */
    val progress: Float = 0f,
)

/** 选集抽屉里的一个季；单季 / 电影时列表为空，抽屉不显示季胶囊。 */
data class TvSeason(val id: String, val title: String)

/** 播放页观察的状态；只留 TV 控制层要用的字段。 */
data class TvPlaybackState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val paused: Boolean = true,
    val ended: Boolean = false,
    val bufferedMs: Long = 0,
    val audios: List<TvTrack> = emptyList(),
    val subtitles: List<TvTrack> = emptyList(),
    val videoCodec: String? = null,
    /** 起播 12s 后内核始终没出视频（黑屏看门狗），界面要解释原因。 */
    val noVideo: Boolean = false,
)

/**
 * TV 播放屏：整屏视频 + 顶部标题 + 底部控制条（可聚焦操作）。
 *
 * 视频槽由调用方塞 SurfaceView（内核在 app-tv 里），这里只画层。
 * 控制条两种形态：
 * - 焦点在外面（默认）：全局键位管播放（OK 暂停、←→ seek、↑ 音轨、MENU 信息）；
 * - DOWN 把焦点送进控制条后：OK 激活胶囊、←→ 移焦，传输键 / 音轨 / 字幕 / 信息都能按。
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
    // 控制层有按键出现、4.5s 无操作淡出；焦点在条里时不淡出。
    LaunchedEffect(ui.controlsTick) {
        ui.controlsVisible = true
        delay(4500)
        if (!ui.barFocused) {
            ui.controlsVisible = false
            ui.barFocused = false
        }
    }
    // Activity 请求进控制条：等胶囊组合完再要焦点。
    LaunchedEffect(ui.focusBarRequested) {
        if (!ui.focusBarRequested) return@LaunchedEffect
        ui.focusBarRequested = false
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
                    TvBarChip("后退 10s", focusRequester = null) { onSeek(-10_000) }
                    Spacer(Modifier.width(8.dp))
                    TvBarChip(
                        label = if (state.paused) "播放" else "暂停",
                        focusRequester = ui.barFocusRequester,
                    ) { onTogglePause() }
                    Spacer(Modifier.width(8.dp))
                    TvBarChip("前进 10s") { onSeek(10_000) }
                    Spacer(Modifier.weight(1f))
                    TvBarChip("音轨 ${state.audios.firstOrNull { it.selected }?.title ?: "—"}") {
                        // B2-c：OK 开轨道面板选轨；↑ 仍是快速循环。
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
                    TvBarChip("信息") { ui.infoOpen = true }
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
                        clockLabel(state.durationMs),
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
                        if (ui.barFocused) "OK 激活 · ←→ 移焦 · ↓ 选集 · ↑ 退出控制条" else "OK 播放/暂停 · ←/→ 快进 10s · ↑ 音轨 · ↓ 控制条→选集 · MENU 信息",
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 实际输出规格 chips（B2-c / §5）：内核 / 实际编码 / 分辨率帧率 /
                    // 动态范围 / 降级原因，拿不到的不占位。
                    if (spec != null || state.videoCodec != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            spec?.let { SpecPill(it.kernel) }
                            state.videoCodec?.let { SpecPill(it) }
                            spec?.resolution?.let { SpecPill(it) }
                            spec?.dynamicRange?.let { SpecPill(it) }
                            spec?.note?.let { SpecPill(it) }
                        }
                    }
                }
            }
        }

        // 选集抽屉（B2-b）：季胶囊 + 剧集剧照横滑，当前集强调色标记。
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

        // 轨道 / 字幕面板（B2-c）：横排胶囊，选中态填强调色；↑ 收起（Activity 路由）。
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

        // 黑屏看门狗命中：解释原因，别让用户对着黑屏猜（B3 老设备降级）。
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
                    " Dolby Vision P5 4K 碟：这台设备的解码器显示不了画面，" +
                        "换 1080p 片源或换支持 DV / 4K 的设备",
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        // 起播加载层。
        if (error == null && state.durationMs == 0L) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在起播…", color = Color.White.copy(alpha = 0.8f), fontSize = 15.sp)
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
                infoRow("字幕", state.subtitles.count { it.selected }.let { if (it > 0) "开" else "关" } +
                    " / ${state.subtitles.size} 条")
                spec?.note?.let { infoRow("降级", it) }
            }
        }
    }
}

private val TvSafeEdgePadding = 32.dp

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

private fun clockLabel(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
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
 * 轨道 / 字幕面板（B2-c）：横排胶囊轨道行。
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

/** 底部实际输出规格胶囊（B2-c / §5）：10sp 玻璃底小圆角，拿不到的不画。 */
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
