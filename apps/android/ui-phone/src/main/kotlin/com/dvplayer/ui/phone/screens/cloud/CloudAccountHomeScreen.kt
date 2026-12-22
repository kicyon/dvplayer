package com.dvplayer.ui.phone.screens.cloud

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dvplayer.core.CatalogHome
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogShortcut
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.SectionHeader
import com.dvplayer.ui.phone.ui.WideCard
import kotlinx.coroutines.launch

/**
 * 网盘账号首页（115 / 夸克）：隐藏通用 Hero，只显示账号自己的
 * 资料卡、继续观看（按源过滤）、我的文件、媒体库与快捷文件夹。
 *
 * 状态全部按 sourceId 重新加载：从源胶囊切换账号后旧内容立即清空，
 * 不把上一个账号的继续观看 / 媒体库残留到新账号。
 */
@Composable
fun CloudAccountHomeScreen(
    repo: DvRepository,
    sourceId: String,
    onOpenSwitcher: () -> Unit,
    onOpenFiles: (CatalogNode) -> Unit,
    onOpenLibrary: (Long, String) -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenWatch: () -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val homePrefs = remember { HomeLibraryPrefs(context) }
    val config = repo.configs.firstOrNull { it.id == sourceId }
    val connection = repo.connections[sourceId]
    val offline = connection?.offlineIndex == true

    // 首页内容按 sourceId 寄存在组合外面：进详情 / 目录页会把本页移出组合，
    // `remember` 的东西全丢、返回时闪一屏空数据再重拉；返回时直接复用缓存
    //（CategoryState 同一套约定，见 [CloudAccountHomeState]）。
    val state = rememberCloudAccountHomeState(sourceId)
    var manageShortcuts by remember { mutableStateOf(false) }

    LaunchedEffect(sourceId, state.tick, repo.catalogRevision) {
        // 首页已取回且目录修订 / 刷新计数没变（从详情、目录页返回）：不重发
        // home，各分区原样还在。「继续观看」是播放记录，刚从播放页回来时
        // 进度可能变了，顺手刷一次（SourceHomeScreen 的 refreshWatches 同口径）。
        val homeCached = state.home != null &&
            state.loadedCatalogRevision == repo.catalogRevision &&
            state.loadedTick == state.tick
        if (homeCached) {
            state.records = runCatchingNoCancellation { repo.records() }
                .getOrDefault(emptyList())
                .filter { it.sourceId == sourceId }
                .take(12)
            return@LaunchedEffect
        }
        state.loading = true
        state.error = null
        // 修订 / 刷新计数都记发请求时的快照：响应在飞期间目录变化或用户
        // 再点刷新，这份内容不能冒充新一轮的结果（与 CloudFolderScreen
        // 的 fetchPage 同一约定）。
        val revisionAtRequest = repo.catalogRevision
        val tickAtRequest = state.tick
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess { state.home = it; state.error = null }
            .onFailure { state.error = it.message }
        state.records = runCatchingNoCancellation { repo.records() }
            .getOrDefault(emptyList())
            .filter { it.sourceId == sourceId }
            .take(12)
        state.loadedCatalogRevision = revisionAtRequest
        state.loadedTick = tickAtRequest
        state.loading = false
    }

    val rootNode = remember(config) { config?.let { CloudNodes.root(it) } }
    val libraries = remember(state.home, sourceId) {
        state.home?.libraries?.filter { lib -> lib.roots.any { it.source == sourceId } }.orEmpty()
    }
    val shortcuts = remember(state.home, sourceId) {
        state.home?.shortcuts?.filter { it.node.source == sourceId }.orEmpty()
    }
    val recordsFiltered = state.records.take(10)

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(p.background),
        // 滚动状态寄存在组合外（state.scroll）：进详情返回不回到顶部。
        state = state.scroll,
        contentPadding = PaddingValues(start = DvSpace.Gutter, end = DvSpace.Gutter, bottom = TabReserve),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header-$sourceId") {
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "网盘",
                    style = DvType.PageTitle,
                    color = p.text,
                    modifier = Modifier.weight(1f),
                )
                // 源胶囊：点开切换账号；与 SourceHomeScreen 同一份切换面板。
                Row(
                    Modifier
                        .clip(RoundedCornerShape(DvRadius.Capsule))
                        .background(p.surface)
                        .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Capsule))
                        .clickableNoRipple(onOpenSwitcher)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        config?.name ?: "选择源",
                        style = DvType.Caption,
                        color = p.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 150.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    DvGlyph(DvGlyph.ChevronDown, tint = p.muted, sizeDp = 12)
                }
            }
        }
        item(key = "offline-$sourceId") {
            if (offline) {
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control))
                        .background(p.warning.copy(alpha = 0.14f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text("网盘离线，仅可浏览本机索引；重新连接后可刷新和播放", style = DvType.Micro, color = p.warning)
                }
            }
        }
        item(key = "profile-$sourceId") {
            CloudProfileCard(repo = repo, sourceId = sourceId)
        }
        // 和桌面网盘首页同序：继续观看在媒体库 / 文件之前，首屏就能看到，
        // 不再被底部浮空 tab 挡住；没有记录时整段隐藏，减少无效占位。
        if (recordsFiltered.isNotEmpty()) {
            item(key = "watch") {
                Column {
                    SectionHeader(
                        title = "继续观看",
                        trailing = "${recordsFiltered.size} 条",
                        onTrailing = onOpenWatch,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(recordsFiltered, key = { "${it.sourceId}:${it.itemId}" }) { record ->
                            // 继续观看卡：横版剧照优先、海报兜底（WideCard 内已按此口径）。
                            WideCard(record = record, width = 220.dp, onClick = { onOpenDetail(record.itemId) })
                        }
                    }
                }
            }
        }
        if (libraries.isNotEmpty()) {
            item(key = "libs-header") {
                SectionHeader(
                    title = "媒体库",
                    trailing = "${libraries.size} 个",
                    onTrailing = { state.tick++ },
                )
            }
            item(key = "libs") {
                CloudLibraryCards(
                    repo = repo,
                    libraries = libraries,
                    sourceId = sourceId,
                    homePrefs = homePrefs,
                    refreshGeneration = state.tick + repo.catalogRevision +
                        (if (connection?.ok == true) 1 else 0),
                    onOpen = { lib ->
                        val alias = homePrefs.entries(sourceId)
                            .firstOrNull { it.id == "catalog:${lib.id}" }
                            ?.alias?.takeIf { it.isNotBlank() }
                        onOpenLibrary(lib.id, alias ?: lib.name)
                    },
                )
            }
        }
        item(key = "files") {
            Column {
                SectionHeader(title = "我的文件")
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Card))
                        .background(p.surface)
                        .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Card))
                        .clickableNoRipple { rootNode?.let(onOpenFiles) }
                        .padding(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.width(92.dp).height(58.dp).clip(RoundedCornerShape(DvRadius.Control))
                                .background(p.surfaceAlt),
                            contentAlignment = Alignment.Center,
                        ) {
                            DvGlyph(DvGlyph.Folder, tint = p.muted, sizeDp = 30)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("浏览网盘文件", style = DvType.CardTitle, color = p.text)
                            Text(
                                "按目录浏览；不自动扫全盘，播放时才取直链",
                                style = DvType.Micro,
                                color = p.faint,
                                maxLines = 2,
                            )
                        }
                        DvGlyph(DvGlyph.ChevronRight, tint = p.faint, sizeDp = 14)
                    }
                }
            }
        }
        if (shortcuts.isNotEmpty()) {
            item(key = "shortcuts-header") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionHeader(title = "快捷文件夹", modifier = Modifier.weight(1f))
                    CloudButton("管理", glyph = DvGlyph.Settings, onClick = { manageShortcuts = true })
                }
            }
            item(key = "shortcuts") {
                val visible = shortcuts.filterNot { it.hidden }
                if (visible.isEmpty()) {
                    Text("快捷文件夹都隐藏了，点「管理」可恢复显示。", style = DvType.Micro, color = p.faint)
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(visible, key = { it.id }) { shortcut ->
                            CloudShortcutCard(
                                shortcut = shortcut,
                                sourceName = config?.name.orEmpty(),
                                onClick = { onOpenFiles(shortcut.node) },
                            )
                        }
                    }
                }
            }
        }
        item(key = "state") {
            if (state.error != null) {
                CloudNotice("无法读取自建库：${state.error}", error = true)
            }
        }
    }

    if (manageShortcuts) {
        CloudShortcutManagerDialog(
            repo = repo,
            shortcuts = shortcuts,
            onDismiss = { manageShortcuts = false },
            onChanged = { state.tick++ },
        )
    }
}

@Composable
private fun CloudLibraryCards(
    repo: DvRepository,
    libraries: List<CatalogLibrary>,
    sourceId: String,
    homePrefs: HomeLibraryPrefs,
    refreshGeneration: Int,
    onOpen: (CatalogLibrary) -> Unit,
) {
    val columns = if (LocalDvWindow.current.width.value >= 600f) 3 else 2
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        libraries.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { lib ->
                    val alias = homePrefs.entries(sourceId)
                        .firstOrNull { it.id == "catalog:${lib.id}" }
                        ?.alias?.takeIf { it.isNotBlank() }
                    CloudLibraryCard(
                        repo = repo,
                        lib = lib,
                        sourceId = sourceId,
                        alias = alias,
                        refreshGeneration = refreshGeneration,
                        modifier = Modifier.weight(1f),
                        onOpen = { onOpen(lib) },
                    )
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun CloudLibraryCard(
    repo: DvRepository,
    lib: CatalogLibrary,
    sourceId: String,
    alias: String?,
    refreshGeneration: Int,
    modifier: Modifier,
    onOpen: () -> Unit,
) {
    val p = DvTheme.palette
    val title = alias ?: lib.name
    val art = lib.artworks.firstOrNull { !it.poster.isNullOrBlank() }?.poster
        ?: lib.posters.firstOrNull()
    val posters = remember(lib.artworks, lib.posters) {
        lib.artworks.mapNotNull { it.poster?.takeIf(String::isNotBlank) }.distinct()
            .ifEmpty { lib.posters.filter(String::isNotBlank).distinct() }
    }
    val backdrops = remember(lib.artworks) {
        lib.artworks.mapNotNull { it.backdrop?.takeIf(String::isNotBlank) }.distinct()
    }
    val media = remember(lib.id, title, sourceId) {
        MediaLibrary(id = "catalog:${lib.id}", title = title, sourceId = sourceId, category = "cloud")
    }
    val request = repo.libraryCoverKey(
        library = media,
        posters = posters,
        backdrops = backdrops,
        refreshGeneration = refreshGeneration,
        displayTitle = title,
        allowOffline = true,
    )
    var cover by remember(request) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(request) {
        cover = request?.let { repo.libraryCover(it) }
    }
    Column(
        modifier.clip(RoundedCornerShape(DvRadius.Card))
            .background(p.surface)
            .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Card))
            .clickableNoRipple(onOpen)
            .padding(8.dp),
    ) {
        val generated = cover
        if (generated != null) {
            Image(
                bitmap = generated.asImageBitmap(),
                contentDescription = title,
                modifier = Modifier.fillMaxWidth().aspectRatio(2f)
                    .clip(RoundedCornerShape(DvRadius.Poster)),
                contentScale = ContentScale.Crop,
            )
        } else {
            CloudArt(art, Modifier.fillMaxWidth().aspectRatio(2f), targetWidth = 360)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            alias ?: lib.name,
            style = DvType.CardTitle,
            color = p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.alpha(if (cover == null) 1f else 0f),
        )
        val meta = buildString {
            append("${lib.count} 部")
            if (lib.mode != "auto") append(" · ${modeLabel(lib.mode)}")
            if (lib.partial) append(" · 部分目录未连接")
        }
        Text(meta, style = DvType.Micro, color = p.faint, maxLines = 1)
    }
}

private fun modeLabel(mode: String): String = when (mode) {
    "movie" -> "电影"
    "tv" -> "剧集"
    "anime" -> "动漫"
    "home" -> "家庭视频"
    else -> "自动识别"
}

@Composable
private fun CloudShortcutCard(
    shortcut: CatalogShortcut,
    sourceName: String,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    Column(
        Modifier.width(220.dp).clip(RoundedCornerShape(DvRadius.Card))
            .background(p.surface)
            .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Card))
            .clickableNoRipple(onClick)
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.width(44.dp).height(44.dp).clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(DvGlyph.Folder, tint = p.muted, sizeDp = 22)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    shortcut.name.ifBlank { shortcut.node.name },
                    style = DvType.CardTitle,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (sourceName.isNotBlank()) "$sourceName / ${shortcut.node.name}" else shortcut.node.name,
                    style = DvType.Micro,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 网盘账号首页的状态：按 sourceId 寄存在组合外面。
 *
 * 进详情 / 目录页会把本页移出组合，`remember` 的东西全丢；照 [CategoryState]
 * 的约定寄存到这里，返回时首页内容、「继续观看」、滚动位置都保住。目录修订
 * 变化（notifyCatalogChanged）照常静默重拉。开 `internal` 供单测直接构造。
 */
internal class CloudAccountHomeState {
    /** 页面滚动状态：跟内容一起寄存，返回不回到顶部。 */
    val scroll = LazyListState()
    /** 首页内容（库 / 快捷文件夹 / 分组）。 */
    var home by mutableStateOf<CatalogHome?>(null)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true)
    /** 该源的最近播放记录（「继续观看」区）。 */
    var records by mutableStateOf<List<PlayRecord>>(emptyList())
    /** 手动刷新计数：标题栏按钮 +1，触发一次强制重拉。 */
    var tick by mutableIntStateOf(0)
    /** 上次成功取回首页时的目录修订；变化 → 静默重拉。 */
    var loadedCatalogRevision: Int = -1
    /** 上次成功取回首页时的刷新计数；与当前一致 → 返回不重发。 */
    var loadedTick: Int = -1
}

/** 首页状态缓存：最多留 8 个源（最近使用的优先）。只在主线程组合里读写，无需加锁。 */
private val cloudAccountHomeStates = object : LinkedHashMap<String, CloudAccountHomeState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CloudAccountHomeState>,
    ): Boolean = size > MAX_CACHED_CLOUD_ACCOUNT_HOME_STATES
}

private const val MAX_CACHED_CLOUD_ACCOUNT_HOME_STATES = 8

@Composable
private fun rememberCloudAccountHomeState(sourceId: String): CloudAccountHomeState =
    remember(sourceId) {
        cloudAccountHomeStates.getOrPut(sourceId) { CloudAccountHomeState() }
    }
