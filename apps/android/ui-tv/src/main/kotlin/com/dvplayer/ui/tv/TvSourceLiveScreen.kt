package com.dvplayer.ui.tv

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaItem
import com.dvplayer.data.DvRepository
import com.dvplayer.data.SourceLiveGuide
import com.dvplayer.data.friendlyError
import com.dvplayer.data.liveBadgeColorIndex
import com.dvplayer.data.liveBadgeLabel
import com.dvplayer.data.liveDisplayTitle
import com.dvplayer.data.liveDurationMinutes
import com.dvplayer.data.liveElapsedMinutes
import com.dvplayer.data.liveNowProgrammes
import com.dvplayer.data.liveProgress
import com.dvplayer.data.liveRemainingMinutes
import com.dvplayer.data.liveResolutionBadge
import com.dvplayer.data.liveUsefulPoster
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val TvLiveBadgePalette = listOf(
    Color(0xFF2D7BE4),
    Color(0xFFF26B38),
    Color(0xFFD43C4C),
    Color(0xFFA653D6),
    Color(0xFF1FA096),
    Color(0xFFCC8223),
    Color(0xFF5174E8),
    Color(0xFF1297A5),
)

/**
 * TV 端直播库页（library.category == "live"）：左频道列表、右当前直播与接下来的节目。
 *
 * 频道行焦点切台加载节目单、OK 用现有直播播放器播当前流（不写进度）；
 * 右栏当前节目卡片唯一主按钮观看直播，未来节目只读。
 */
@Composable
fun TvSourceLiveScreen(
    sourceId: String,
    libraryId: String,
    title: String,
    onClose: () -> Unit,
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit =
        { _, _, _, _ -> },
    onPlayItem: (String) -> Unit = {},
) {
    val repo = LocalDvRepo.current
    val libraries = remember(repo.libraries, sourceId) { repo.libraryOf(sourceId).filter { it.category == "live" } }
    var chosen by remember(sourceId, libraryId) { mutableStateOf(libraryId) }
    var picking by remember(sourceId, libraryId) { mutableStateOf(false) }
    val active = libraries.firstOrNull { it.id == chosen } ?: libraries.firstOrNull { it.id == libraryId }
    val activeId = active?.id ?: libraryId
    BackHandler { onClose() }
    key(sourceId, activeId) {
        val guide = remember { SourceLiveGuide(repo, activeId) }
        LaunchedEffect(guide) { guide.load() }
        LaunchedEffect(guide.channel?.id, guide.refreshing) {
            if (guide.programmeLoading && !guide.refreshing) delay(180)
            guide.loadProgrammes()
        }
        TvLiveContent(
            guide, active?.title?.ifBlank { title } ?: title,
            if (libraries.size > 1) ({ picking = true }) else null,
            onClose, onPlayLive, onPlayItem,
        )
    }
    if (picking && libraries.size > 1) {
        TvPickerDialog(
            title = "直播库", subtitle = null, options = libraries.map { it.title },
            selected = libraries.indexOfFirst { it.id == activeId },
            onPick = { chosen = libraries[it].id; picking = false },
            onDismiss = { picking = false },
        )
    }
}

@Composable
private fun TvLiveContent(
    guide: SourceLiveGuide,
    libraryTitle: String,
    onPickLibrary: (() -> Unit)?,
    onClose: () -> Unit,
    onPlayLive: (String, String, String, String) -> Unit,
    onPlayItem: (String) -> Unit,
) {
    val palette = DvTheme.palette
    val repo = LocalDvRepo.current
    val scope = rememberCoroutineScope()
    var playingId by remember { mutableStateOf<String?>(null) }
    var playError by remember { mutableStateOf<String?>(null) }
    var searching by remember { mutableStateOf(false) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            nowMs = System.currentTimeMillis()
        }
    }

    // 频道当前节目副标题：有限并发预取，切换分组/离开页面自动取消。
    LaunchedEffect(guide.group) {
        guide.prefetchChannelMeta(guide.group?.channels.orEmpty())
    }

    fun playChannel(channel: MediaItem) {
        guide.select(channel)
        if (playingId != null) return
        playingId = channel.id
        playError = null
        scope.launch {
            val result = runCatchingNoCancellation { repo.playSource(channel.id) }
            playingId = null
            result.onSuccess { play ->
                val headers = JSONArray().apply {
                    play.headers.forEach { header ->
                        put(JSONObject().put("name", header.name).put("value", header.value))
                    }
                }.toString()
                onPlayLive(
                    play.url,
                    play.title.ifBlank { channel.title },
                    headers,
                    play.proxy,
                )
            }.onFailure { err ->
                playError = "播放失败：${friendlyError(err.message)}"
            }
        }
    }

    val channel = guide.channel
    val group = guide.group
    val liveNow = remember(guide.programmes, nowMs) { liveNowProgrammes(guide.programmes, nowMs) }
    val shape = RoundedCornerShape(10.dp)
    var showAll by remember(channel?.id, guide.refreshing) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().background(palette.background).padding(horizontal = 24.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TvDialogButton(text = "返回", onClick = onClose)
            Text("直播", color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            var focused by remember { mutableStateOf(false) }
            Row(
                Modifier.widthIn(max = 250.dp).then(
                    if (onPickLibrary != null) Modifier.onFocusChanged { focused = it.isFocused }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onPickLibrary)
                        .background(palette.surfaceAlt, shape).tvFocusRing(focused, shape)
                    else Modifier,
                ).padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    libraryTitle, color = palette.text, fontSize = 14.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (onPickLibrary != null) {
                    Spacer(Modifier.width(12.dp))
                    DvGlyph(DvGlyph.ChevronDown, tint = palette.muted, sizeDp = 12)
                }
            }
            Spacer(Modifier.weight(1f))
            if (channel != null) {
                TvDialogButton(
                    text = if (guide.refreshing) "刷新中…" else "刷新节目单",
                    onClick = guide::refresh,
                )
            }
        }
        if (guide.loading) Text("正在加载频道…", color = palette.muted, fontSize = 14.sp)
        guide.error?.let { Text("加载失败：$it", color = palette.danger, fontSize = 14.sp) }
        if (group == null) {
            if (!guide.loading && guide.error == null) Text("这个库还没有直播频道", color = palette.muted, fontSize = 14.sp)
            return@Column
        }
        if (guide.groups.size > 1) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(guide.groups, key = { it.title }) { item ->
                    TvPill(
                        text = item.title, selected = group == item,
                        onClick = { if (group != item) guide.filter(item, guide.query) },
                    )
                }
            }
        }
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(
                Modifier.weight(0.34f).fillMaxHeight().background(palette.surface, shape).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvDialogButton(
                    text = guide.query.ifBlank { "搜索频道或节目" },
                    onClick = { searching = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (channel == null) {
                    Text(
                        if (guide.query.isBlank()) "这个分组还没有频道" else "没有匹配的频道",
                        color = palette.muted, fontSize = 14.sp,
                    )
                }
                key(group.title, guide.query) {
                    val firstFocus = remember { FocusRequester() }
                    var needFocus by remember { mutableStateOf(true) }
                    val firstId = guide.channels.firstOrNull()?.id
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(guide.channels, key = { it.id }) { item ->
                            val first = item.id == firstId
                            val selected = item.id == channel?.id
                            val subtitleRaw = if (selected) liveNow.current?.title ?: guide.subtitleFor(item.id) else guide.subtitleFor(item.id)
                            val subtitle = liveDisplayTitle(subtitleRaw).takeIf { it.isNotBlank() }
                            var focused by remember { mutableStateOf(false) }
                            Row(
                                Modifier.fillMaxWidth()
                                    .then(if (first) Modifier.focusRequester(firstFocus) else Modifier)
                                    .onFocusChanged {
                                        focused = it.isFocused
                                        if (focused) {
                                            needFocus = false
                                            playError = null
                                            guide.select(item)
                                        }
                                    }
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                                        onClick = { playChannel(item) },
                                    )
                                    .background(if (selected) palette.accentSoft else Color.Transparent, shape)
                                    .tvFocusRing(focused, shape).padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TvLiveChannelAvatar(repo, item)
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        liveDisplayTitle(item.title),
                                        color = if (selected) palette.accentInk else palette.text,
                                        fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (subtitle != null) {
                                        Text(
                                            subtitle, color = palette.muted, fontSize = 11.5.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                }
                                if (playingId == item.id) {
                                    Spacer(Modifier.width(6.dp))
                                    Text("连接中…", color = palette.accentInk, fontSize = 12.sp)
                                } else if (selected) {
                                    Spacer(Modifier.width(6.dp))
                                    Box(Modifier.size(6.dp).background(palette.success, CircleShape))
                                }
                            }
                            if (first && needFocus) LaunchedEffect(firstFocus) { firstFocus.requestFocus() }
                        }
                    }
                }
            }
            if (channel != null) {
                Column(
                    Modifier.weight(0.66f).fillMaxHeight().clip(shape).background(palette.surface),
                ) {
                    val current = liveNow.current
                    TvLiveHero(
                        repo = repo,
                        channel = channel,
                        current = current,
                        clock = clock,
                        nowMs = nowMs,
                        playing = playingId != null,
                        programmeLoading = guide.programmeLoading,
                        onWatch = { playChannel(channel) },
                    )
                    playError?.let {
                        Text(
                            it, color = palette.danger, fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    val upcoming = liveNow.upcoming
                    if (guide.programmeError == null && upcoming.isNotEmpty()) {
                        val displayed = if (showAll) upcoming else upcoming.take(6)
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "接下来", color = palette.muted, fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.weight(1f))
                            if (upcoming.size > 6) {
                                TvDialogButton(
                                    text = if (showAll) "收起节目单" else "完整节目单 >",
                                    onClick = { showAll = !showAll },
                                )
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 16.dp),
                        ) {
                            itemsIndexed(displayed, key = { _, entry -> entry.id }) { index, entry ->
                                TvLiveUpcomingRow(entry, clock, showDivider = index < displayed.lastIndex)
                            }
                            item { Spacer(Modifier.height(8.dp)) }
                        }
                    }
                }
            } else {
                Spacer(Modifier.weight(0.66f))
            }
        }
        if (searching) {
            TvInputDialog(
                title = "搜索频道或节目", initial = guide.query, chinese = true, confirmLabel = "搜索",
                onConfirm = { guide.filter(group, it.trim()); searching = false },
                onDismiss = { searching = false },
            )
        }
    }
}

@Composable
private fun TvLiveHero(
    repo: DvRepository,
    channel: MediaItem,
    current: LiveProgramme?,
    clock: SimpleDateFormat,
    nowMs: Long,
    playing: Boolean,
    programmeLoading: Boolean,
    onWatch: () -> Unit,
) {
    val palette = DvTheme.palette
    val heroPath = liveUsefulPoster(current?.posterPath) ?: liveUsefulPoster(channel.posterPath)
    val bitmap = rememberTvLiveBitmap(heroPath, repo, 1280)
    val title = liveDisplayTitle(if (current != null) current.title else channel.title)
    val subtitle = when {
        current != null -> {
            val range = liveTimeRange(current, clock)
            val name = liveDisplayTitle(channel.title)
            if (range != null) "$name · $range" else name
        }
        programmeLoading -> "正在读取节目单…"
        else -> "当前暂无节目"
    }
    Box(Modifier.fillMaxWidth().height(200.dp)) {
        Box(Modifier.matchParentSize().background(palette.surfaceAlt))
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.Crop,
            )
        }
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to Color(0x220B0B0D),
                    0.45f to Color(0x990B0B0D),
                    1f to Color(0xE60B0B0D),
                ),
            ),
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.clip(RoundedCornerShape(99.dp))
                        .background(palette.surface.copy(alpha = 0.92f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(palette.success, CircleShape))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        liveResolutionBadge(channel), color = palette.text, fontSize = 12.5.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.weight(1f))
                TvDialogButton(
                    text = if (playing) "连接中…" else "立即观看",
                    color = palette.accentInk,
                    enabled = !playing,
                    onClick = onWatch,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle, color = Color.White.copy(alpha = 0.78f), fontSize = 13.5.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            val endMs = current?.endMs
            if (current != null && endMs != null && endMs > current.startMs) {
                Box(
                    Modifier.fillMaxWidth().padding(top = 10.dp).height(3.dp)
                        .background(Color.White.copy(alpha = 0.24f), RoundedCornerShape(99.dp)),
                ) {
                    Box(
                        Modifier.fillMaxWidth(liveProgress(current, nowMs)).fillMaxHeight()
                            .background(palette.accent, RoundedCornerShape(99.dp)),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        liveElapsedMinutes(current, nowMs)?.let { "已播 $it 分钟" }.orEmpty(),
                        color = Color.White.copy(alpha = 0.72f), fontSize = 12.5.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        liveRemainingMinutes(current, nowMs)?.let { "剩余 $it 分钟" }.orEmpty(),
                        color = palette.accentInk, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvLiveChannelAvatar(repo: DvRepository, item: MediaItem) {
    val poster = liveUsefulPoster(item.posterPath)
    val bitmap = rememberTvLiveBitmap(poster, repo, 128)
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)),
            contentScale = ContentScale.Crop,
        )
    } else {
        val palette = DvTheme.palette
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(8.dp))
                .background(TvLiveBadgePalette[liveBadgeColorIndex(item.title) % TvLiveBadgePalette.size]),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                liveBadgeLabel(item.title),
                color = palette.surface,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

@Composable
private fun TvLiveUpcomingRow(
    entry: LiveProgramme,
    clock: SimpleDateFormat,
    showDivider: Boolean,
) {
    val palette = DvTheme.palette
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                clock.format(Date(entry.startMs)), color = palette.muted, fontSize = 14.sp,
                modifier = Modifier.width(54.dp),
            )
            Text(
                liveDisplayTitle(entry.title), color = palette.text, fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 12.dp),
            )
            liveDurationMinutes(entry)?.let { minutes ->
                Text("$minutes 分钟", color = palette.muted, fontSize = 12.5.sp)
            }
        }
        if (showDivider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(palette.divider))
        }
    }
}

private fun liveTimeRange(programme: LiveProgramme, clock: SimpleDateFormat): String? {
    val start = programme.startMs.takeIf { it > 0 }?.let { clock.format(Date(it)) }
    val end = programme.endMs?.takeIf { it > programme.startMs }?.let { clock.format(Date(it)) }
    return when {
        start != null && end != null -> "$start – $end"
        start != null -> start
        end != null -> "至 $end"
        else -> null
    }
}

@Composable
private fun rememberTvLiveBitmap(path: String?, repo: DvRepository, widthPx: Int): Bitmap? {
    var bitmap by remember(path, widthPx) {
        mutableStateOf(path?.let { repo.cachedBitmap(it, widthPx) })
    }
    LaunchedEffect(path, widthPx, repo.catalogRevision) {
        bitmap = if (path == null) null else repo.bitmap(path, widthPx)
    }
    return bitmap
}
