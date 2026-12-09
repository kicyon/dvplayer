package com.dvplayer.ui.phone.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.ui.phone.data.LibraryPrefs
import com.dvplayer.ui.phone.data.LibrarySort
import com.dvplayer.ui.phone.data.LibraryView
import com.dvplayer.ui.phone.data.PhoneRepository
import com.dvplayer.ui.phone.data.SourceAddress
import com.dvplayer.ui.phone.data.SourceMetrics
import com.dvplayer.ui.phone.data.SourceState
import com.dvplayer.ui.phone.data.friendlyError
import com.dvplayer.ui.phone.data.relativeTime
import com.dvplayer.ui.phone.data.sourceBrandColor
import com.dvplayer.ui.phone.data.sourceMetrics
import com.dvplayer.ui.phone.data.sourceSubtitle
import com.dvplayer.ui.phone.data.sourceState
import com.dvplayer.ui.phone.ui.PrimaryButton
import com.dvplayer.ui.phone.ui.SourceIcon

/**
 * 媒体库首页 = 源列表。
 *
 * 源卡片而不是源内容：一个 App 挂三四个源时，先让用户选「去哪」，比把所有源的
 * 内容混在一条流里清楚。统计数字按服务器原样显示（Emby 的库名叫什么就显示什么）。
 *
 * 两种版式（网格 / 列表）共用同一张卡的数据：品牌图标、名称、类型、上次打开、
 * 库名 + 条目数、状态点、⋯ 菜单。版式只决定排法，不换信息。
 */
@Composable
fun SourceListScreen(
    repo: PhoneRepository,
    prefs: LibraryPrefs,
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    /** 手动切换某条源的线路。null 表示不支持（设置页里的旧列表）。 */
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val trouble = repo.connections.count { !it.value.ok } +
        (repo.configs.size - repo.connections.size).coerceAtLeast(0)

    // 线路上下文：卡片上的线路胶囊和 ⋯ 菜单都打开同一个弹层。
    var lineSheetConfig by remember { mutableStateOf<SourceConfig?>(null) }

    // 排序只在「连接状态 / 打开记录 / 配置」变了之后重算，滚动不重排。
    val ordered = remember(repo.configs, prefs.sort, prefs.openedRevision) {
        when (prefs.sort) {
            LibrarySort.Name -> repo.configs.sortedBy { it.name.lowercase() }
            LibrarySort.Recent -> repo.configs.sortedWith(
                compareByDescending<SourceConfig> { repo.connections[it.id]?.ok == true }
                    .thenByDescending { prefs.lastOpened(it.id) }
                    .thenBy { it.name.lowercase() },
            )
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        LibraryHeader(
            total = repo.configs.size,
            connected = repo.connections.count { it.value.ok },
            trouble = trouble,
            connecting = repo.connecting,
            view = prefs.view,
            sort = prefs.sort,
            onAdd = onAddSource,
            onRefresh = { repo.configs.forEach { onReconnect(it.id) } },
            onToggleView = { prefs.toggleView() },
            onSort = { prefs.chooseSort(it) },
        )

        when {
            repo.configs.isEmpty() && repo.ready -> {
                EmptySourceHint(onAddSource, Modifier.weight(1f))
            }

            prefs.view == LibraryView.Grid -> LibraryGrid(
                configs = ordered,
                repo = repo,
                prefs = prefs,
                onOpenSource = onOpenSource,
                onReconnect = onReconnect,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                onSwitchLine = onSwitchLine,
                onOpenLines = { lineSheetConfig = it },
                modifier = Modifier.weight(1f),
            )

            else -> LibraryList(
                configs = ordered,
                repo = repo,
                prefs = prefs,
                onOpenSource = onOpenSource,
                onReconnect = onReconnect,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                onSwitchLine = onSwitchLine,
                onOpenLines = { lineSheetConfig = it },
                modifier = Modifier.weight(1f),
            )
        }
    }

    lineSheetConfig?.let { config ->
        LineSheet(
            config = config,
            onDismiss = { lineSheetConfig = null },
            onSwitch = { url ->
                onSwitchLine?.invoke(config, url)
                lineSheetConfig = null
            },
        )
    }
}

// ------------------------------------------------------------------ 头部

@Composable
private fun LibraryHeader(
    total: Int,
    connected: Int,
    trouble: Int,
    connecting: Boolean,
    view: LibraryView,
    sort: LibrarySort,
    onAdd: () -> Unit,
    onRefresh: () -> Unit,
    onToggleView: () -> Unit,
    onSort: (LibrarySort) -> Unit,
) {
    val p = DvTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = DvPageInset, end = DvPageInset, top = 10.dp),
    ) {
        // 标题 + 数量在左，工具条在右，同一行。标题不再垂直居中于胶囊——
        // 那样它的顶边会被压低 6dp，和设置 / 观看页的标题对不齐。用 Top 对齐，
        // 左列自己排「标题 + 数量」，下面的正文从行底（胶囊高度）开始。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "媒体库",
                    style = DvType.PageTitle,
                    color = p.text,
                )
                Text(
                    text = buildString {
                        append("$total 个源")
                        if (total > 0) append(" · $connected 个已连接")
                        if (connecting) append(" · 正在连接")
                        else if (trouble > 0) append(" · $trouble 个需要处理")
                    },
                    style = DvType.Micro,
                    color = if (trouble > 0 && !connecting) p.warning else p.faint,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            LibraryToolbar(
                view = view,
                sort = sort,
                connecting = connecting,
                onAdd = onAdd,
                onRefresh = onRefresh,
                onToggleView = onToggleView,
                onSort = onSort,
            )
        }
        // 胶囊底部到正文之间的呼吸；比原来的 12dp 少一点，因为数量行已经在线内。
        Box(Modifier.height(10.dp))
    }
}

@Composable
private fun LibraryToolbar(
    view: LibraryView,
    sort: LibrarySort,
    connecting: Boolean,
    onAdd: () -> Unit,
    onRefresh: () -> Unit,
    onToggleView: () -> Unit,
    onSort: (LibrarySort) -> Unit,
) {
    val p = DvTheme.palette
    val shape = CircleShape
    var menu by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (p.isDark) p.glass else Color.White.copy(alpha = 0.72f))
            .border(
                1.dp,
                if (p.isDark) p.glassHighlight else Color.Black.copy(alpha = 0.06f),
                shape,
            )
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolbarButton(DvGlyph.Plus, "添加媒体源", onAdd)
        ToolbarButton(DvGlyph.Refresh, "重新连接", onRefresh, spinning = connecting)
        Box(
            Modifier
                .padding(horizontal = 3.dp)
                .width(1.dp)
                .height(16.dp)
                .background(p.divider),
        )
        ToolbarButton(
            glyph = if (view == LibraryView.Grid) DvGlyph.Grid else DvGlyph.ListRows,
            label = if (view == LibraryView.Grid) "切换到列表" else "切换到网格",
            onClick = onToggleView,
            active = true,
        )
        Box {
            ToolbarButton(DvGlyph.More, "更多", onClick = { menu = true })
            DropdownMenu(
                expanded = menu,
                onDismissRequest = { menu = false },
                containerColor = p.surface,
            ) {
                MenuRow("最近打开", checked = sort == LibrarySort.Recent) {
                    menu = false
                    onSort(LibrarySort.Recent)
                }
                MenuRow("名称", checked = sort == LibrarySort.Name) {
                    menu = false
                    onSort(LibrarySort.Name)
                }
            }
        }
    }
}

@Composable
private fun ToolbarButton(
    glyph: DvGlyph,
    label: String,
    onClick: () -> Unit,
    active: Boolean = false,
    spinning: Boolean = false,
) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .then(
                if (active) {
                    Modifier.background(if (p.isDark) Color.White.copy(alpha = 0.10f) else BlackTint)
                } else {
                    Modifier
                },
            )
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (spinning) {
            val transition = rememberInfiniteTransition(label = "refresh")
            val angle by transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
                label = "refreshAngle",
            )
            DvGlyph(glyph, tint = p.accentInk, sizeDp = 15, modifier = Modifier.rotate(angle))
        } else {
            DvGlyph(
                glyph,
                tint = if (active) p.text else p.muted,
                sizeDp = 15,
            )
        }
    }
}

private val BlackTint = Color.Black.copy(alpha = 0.06f)

@Composable
private fun MenuRow(
    label: String,
    checked: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    DropdownMenuItem(
        text = {
            Text(
                label,
                fontSize = 13.sp,
                color = when {
                    danger -> p.danger
                    else -> p.text
                },
            )
        },
        trailingIcon = if (checked) {
            { DvGlyph(DvGlyph.Check, tint = p.accentInk, sizeDp = 14) }
        } else {
            null
        },
        onClick = onClick,
    )
}

@Composable
private fun MenuDivider() {
    val p = DvTheme.palette
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .height(1.dp)
            .background(p.divider),
    )
}

// ------------------------------------------------------------------ 列表 / 网格

@Composable
private fun LibraryGrid(
    configs: List<SourceConfig>,
    repo: PhoneRepository,
    prefs: LibraryPrefs,
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    onOpenLines: (SourceConfig) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val window = LocalDvWindow.current
    val columns = when {
        window.wide -> 5
        window.expanded -> 4
        window.medium -> 3
        else -> 2
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(
            start = DvPageInset,
            end = DvPageInset,
            bottom = TabReserve,
        ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(configs, key = { it.id }) { config ->
            val conn = repo.connections[config.id]
            SourceGridCard(
                config = config,
                conn = conn,
                busy = busyOf(repo, config.id, conn),
                libraries = repo.libraryOf(config.id),
                counts = repo.counts,
                lastOpened = prefs.lastOpened(config.id),
                onClick = {
                    if (conn?.ok == true) onOpenSource(config.id) else onReconnect(config.id)
                },
                onReconnect = { onReconnect(config.id) },
                onEdit = { onEditSource(config) },
                onDelete = { onDeleteSource(config) },
                hasLines = onSwitchLine != null &&
                    SourceAddress.supportsLines(config.kind) && config.allLines.size > 1,
                onOpenLines = { onOpenLines(config) },
            )
        }
    }
}

@Composable
private fun LibraryList(
    configs: List<SourceConfig>,
    repo: PhoneRepository,
    prefs: LibraryPrefs,
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    onOpenLines: (SourceConfig) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(
            start = DvPageInset,
            end = DvPageInset,
            bottom = TabReserve,
        ),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        items(configs, key = { it.id }) { config ->
            val conn = repo.connections[config.id]
            SourceListRow(
                config = config,
                conn = conn,
                busy = busyOf(repo, config.id, conn),
                libraries = repo.libraryOf(config.id),
                counts = repo.counts,
                lastOpened = prefs.lastOpened(config.id),
                onClick = {
                    if (conn?.ok == true) onOpenSource(config.id) else onReconnect(config.id)
                },
                onReconnect = { onReconnect(config.id) },
                onEdit = { onEditSource(config) },
                onDelete = { onDeleteSource(config) },
                hasLines = onSwitchLine != null &&
                    SourceAddress.supportsLines(config.kind) && config.allLines.size > 1,
                onOpenLines = { onOpenLines(config) },
            )
        }
    }
}

internal fun busyOf(repo: PhoneRepository, id: String, conn: SourceConnection?): Boolean =
    (repo.connecting && conn == null) || id in repo.reconnecting

// ------------------------------------------------------------------ 卡片

@Composable
private fun SourceGridCard(
    config: SourceConfig,
    conn: SourceConnection?,
    busy: Boolean,
    libraries: List<MediaLibrary>,
    counts: Map<String, Long>,
    lastOpened: Long,
    onClick: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    hasLines: Boolean = false,
    onOpenLines: () -> Unit = {},
) {
    val p = DvTheme.palette
    val state = sourceState(conn, busy)
    val tint = sourceBrandColor(config.kind, p.accent)
    val shape = RoundedCornerShape(20.dp)
    val interaction = remember { MutableInteractionSource() }
    val metrics = sourceMetrics(libraries, counts, max = 2)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(134.dp)
            .sourceCardSurface(tint, shape)
            .pressScale(interaction, pressed = 0.98f)
            .clickableNoRipple(interaction, onClick)
            .padding(11.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box {
                SourceIcon(config.kind, 27.dp)
                StateDot(
                    state = state,
                    size = 9.dp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 2.dp, y = 2.dp),
                    ring = p.background,
                )
            }
            Spacer(Modifier.width(7.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    config.name,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasLines) {
                    // 多线路：当前地址做成可点的线路胶囊，点开线路选择器。
                    LineChip(
                        base = config.base,
                        count = config.allLines.size,
                        fontSize = 9.5.sp,
                        onClick = onOpenLines,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                } else {
                    Text(
                        sourceSubtitle(config.kind, config.base, config.paths),
                        fontSize = 9.5.sp,
                        color = p.faint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            SourceMenu(
                state = state,
                hit = 32.dp,
                glyphSize = 13,
                onReconnect = onReconnect,
                onEdit = onEdit,
                onDelete = onDelete,
                hasLines = hasLines,
                onOpenLines = if (hasLines) onOpenLines else null,
            )
        }

        Spacer(Modifier.weight(1f))

        StatusLine(state = state, lastOpened = lastOpened, fontSize = 10.sp)
        if (state == SourceState.Failed) {
            // 网格卡只有 ~130dp 宽：完整的「连接被网络拦截，先在浏览器登录网络」
            // 一行放不下，取逗号前那半句，后半句是操作提示，放列表 / 点一下重试里说。
            Text(
                friendlyError(conn?.error).substringBefore('，'),
                fontSize = 10.sp,
                color = p.danger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        MetricsLine(
            metrics = metrics,
            fontSize = 9.5.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun SourceListRow(
    config: SourceConfig,
    conn: SourceConnection?,
    busy: Boolean,
    libraries: List<MediaLibrary>,
    counts: Map<String, Long>,
    lastOpened: Long,
    onClick: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    hasLines: Boolean = false,
    onOpenLines: () -> Unit = {},
) {
    val p = DvTheme.palette
    val state = sourceState(conn, busy)
    val tint = sourceBrandColor(config.kind, p.accent)
    val shape = RoundedCornerShape(20.dp)
    val interaction = remember { MutableInteractionSource() }
    val metrics = sourceMetrics(libraries, counts, max = 2)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sourceCardSurface(tint, shape)
            .pressScale(interaction, pressed = 0.98f)
            .clickableNoRipple(interaction, onClick)
            .padding(start = 12.dp, end = 8.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            SourceIcon(config.kind, 36.dp)
            StateDot(
                state = state,
                size = 10.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 2.dp, y = 2.dp),
                ring = p.background,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                config.name,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hasLines) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 3.dp),
                ) {
                    LineChip(
                        base = config.base,
                        count = config.allLines.size,
                        fontSize = 10.sp,
                        onClick = onOpenLines,
                    )
                    relativeTime(lastOpened).takeIf { it.isNotEmpty() }?.let { ago ->
                        Text(
                            " · $ago",
                            fontSize = 10.sp,
                            color = p.faint,
                        )
                    }
                }
            } else {
                Text(
                    buildString {
                        append(sourceSubtitle(config.kind, config.base, config.paths))
                        val ago = relativeTime(lastOpened)
                        if (ago.isNotEmpty()) {
                            append(" · ")
                            append(ago)
                        }
                    },
                    fontSize = 10.sp,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            if (state == SourceState.Failed) {
                Text(
                    "连接失败 · 点一下重试",
                    fontSize = 10.sp,
                    color = p.danger,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
        if (state == SourceState.Connected && metrics.shown.isNotEmpty()) {
            MetricsLine(
                metrics = metrics,
                fontSize = 9.5.sp,
                alignEnd = true,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        SourceMenu(
            state = state,
            hit = 32.dp,
            glyphSize = 15,
            onReconnect = onReconnect,
            onEdit = onEdit,
            onDelete = onDelete,
            hasLines = hasLines,
            onOpenLines = if (hasLines) onOpenLines else null,
        )
    }
}

/** 卡片底：深色是「比页面亮一档 + 左上角一团源色」，浅色是白卡 + 更淡的源色。 */
@Composable
internal fun Modifier.sourceCardSurface(tint: Color, shape: RoundedCornerShape): Modifier {
    val p = DvTheme.palette
    val tintAlpha = if (p.isDark) 0.26f else 0.12f
    val top = if (p.isDark) Color(0xFF0B0F16) else Color.White
    val bottom = if (p.isDark) Color(0xFF0A0D14) else p.surface
    val line = if (p.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f)
    return this
        .clip(shape)
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(top, bottom)))
            drawRect(
                Brush.radialGradient(
                    colors = listOf(tint.copy(alpha = tintAlpha), Color.Transparent),
                    center = Offset.Zero,
                    radius = size.maxDimension * 1.05f,
                ),
            )
            // 顶边 1dp 高光：中间亮、两头淡，像一片玻璃的棱。
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = if (p.isDark) 0.14f else 0.55f),
                        Color.Transparent,
                    ),
                ),
                size = Size(size.width, 1.dp.toPx()),
            )
        }
        .border(1.dp, line, shape)
}

@Composable
internal fun StateDot(
    state: SourceState,
    size: Dp,
    modifier: Modifier = Modifier,
    ring: Color = Color.Transparent,
) {
    val p = DvTheme.palette
    val color = when (state) {
        SourceState.Connected -> p.success
        SourceState.Connecting -> p.warning
        SourceState.Failed -> p.danger
        SourceState.Idle -> p.faint
    }
    val alpha = if (state == SourceState.Connecting) {
        val transition = rememberInfiniteTransition(label = "dot")
        val v by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "dotAlpha",
        )
        v
    } else {
        1f
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
            .border(2.dp, ring, CircleShape),
    )
}

@Composable
private fun StatusLine(
    state: SourceState,
    lastOpened: Long,
    fontSize: androidx.compose.ui.unit.TextUnit,
) {
    val p = DvTheme.palette
    val text = when (state) {
        SourceState.Connected -> {
            val ago = relativeTime(lastOpened)
            if (ago.isEmpty()) "已连接" else "已连接 · $ago"
        }

        SourceState.Connecting -> "连接中…"
        SourceState.Failed -> "连接失败 · 点一下重试"
        SourceState.Idle -> "未连接"
    }
    val color = when (state) {
        SourceState.Failed -> p.danger
        SourceState.Connecting -> p.warning
        else -> p.muted
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        StateDot(state, 5.dp)
        Spacer(Modifier.width(5.dp))
        Text(
            text,
            fontSize = fontSize,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 「影视 1926 · 剧集 2884 · +2」一行；数字走拉丁字体。 */
@Composable
private fun MetricsLine(
    metrics: SourceMetrics,
    fontSize: androidx.compose.ui.unit.TextUnit,
    alignEnd: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    if (metrics.shown.isEmpty() && metrics.more == 0) return
    val text = buildAnnotatedString {
        metrics.shown.forEachIndexed { index, metric ->
            if (index > 0) append(" · ")
            withStyle(SpanStyle(color = p.faint)) { append(metric.label) }
            append(" ")
            withStyle(
                SpanStyle(
                    color = p.muted,
                    fontWeight = FontWeight.SemiBold,
                ),
            ) {
                append(metric.count?.toString() ?: "—")
            }
        }
        if (metrics.more > 0) {
            if (metrics.shown.isNotEmpty()) append(" · ")
            append("+${metrics.more}")
        }
    }
    Text(
        text,
        fontSize = fontSize,
        color = p.faint,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = if (alignEnd) androidx.compose.ui.text.style.TextAlign.End else null,
        modifier = modifier,
    )
}

/** 卡片上的当前线路胶囊：`host:port · N 条 · ⌄`，点开线路选择器。 */
@Composable
private fun LineChip(
    base: String,
    count: Int,
    fontSize: androidx.compose.ui.unit.TextUnit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickableNoRipple(onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            shortAddress(base),
            fontSize = fontSize,
            color = p.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            " · $count 条",
            fontSize = fontSize,
            color = p.faint,
        )
        Spacer(Modifier.width(2.dp))
        DvGlyph(DvGlyph.ChevronDown, tint = p.faint, sizeDp = 8)
    }
}

/** 去掉协议，只留 host:port；卡片上不重复写 https://。 */
private fun shortAddress(raw: String): String = raw.trim()
    .removePrefix("https://")
    .removePrefix("http://")
    .trimEnd('/')

/** 卡片右上角的 ⋯：打开 / 重连 / 编辑 / 删除。 */
@Composable
private fun SourceMenu(
    state: SourceState,
    hit: Dp,
    glyphSize: Int,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    /** 多于一条线路时才显示「切换线路」。 */
    hasLines: Boolean = false,
    onOpenLines: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(hit)
                .clip(CircleShape)
                .clickableNoRipple { expanded = true },
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(DvGlyph.More, tint = p.faint, sizeDp = glyphSize)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = p.surface,
        ) {
            MenuRow(if (state == SourceState.Failed) "重试连接" else "重新连接", checked = false) {
                expanded = false
                onReconnect()
            }
            // 多线路：不再在菜单里平铺地址（主副标题会重复），直接开同一个
            // 线路选择器，类型 / 延迟 / 当前线路都在那边看清。
            if (hasLines && onOpenLines != null) {
                MenuDivider()
                MenuRow("切换线路…", checked = false) {
                    expanded = false
                    onOpenLines()
                }
            }
            MenuDivider()
            MenuRow("编辑", checked = false) {
                expanded = false
                onEdit()
            }
            MenuDivider()
            MenuRow("删除", checked = false, danger = true) {
                expanded = false
                onDelete()
            }
        }
    }
}

@Composable
private fun EmptySourceHint(onAddSource: () -> Unit, modifier: Modifier = Modifier) {
    val p = DvTheme.palette
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = DvSpace.Gutter, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        SourceIcon("local", 44.dp)
        Spacer(Modifier.height(10.dp))
        Text("还没有媒体源", style = DvType.SectionTitle, color = p.text)
        Text(
            "添加 Emby、Jellyfin、FnOS 或本地目录，\n源里的电影和剧集会按库列出来。",
            style = DvType.Caption,
            color = p.faint,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
        Spacer(Modifier.height(12.dp))
        Row {
            PrimaryButton("添加媒体源", onAddSource, glyph = DvGlyph.Plus)
        }
    }
}
