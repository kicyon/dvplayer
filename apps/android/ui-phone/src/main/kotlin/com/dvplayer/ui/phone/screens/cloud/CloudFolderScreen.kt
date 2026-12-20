package com.dvplayer.ui.phone.screens.cloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogShortcut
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
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.ScreenHeader
import kotlinx.coroutines.launch

private const val PAGE_LIMIT = 100

/**
 * 网盘目录浏览（115 / 夸克）：走 catalog `page`，不进旧 children、不取播放直链。
 *
 * 支持网格 / 列表、排序（名称 / 115 大小 / 修改时间）、类型筛选、本页搜索、
 * 文件夹置顶、游标分页、面包屑、多选创建 / 追加媒体库、固定 / 管理快捷文件夹、
 * 扫描 / 刮削当前目录。点击视频仍进入现有详情 / 播放流程。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CloudFolderScreen(
    repo: DvRepository,
    parentId: String,
    title: String,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    sourceId: String? = null,
    startNode: CatalogNode? = null,
    /** 为 null 时在本页内嵌打开媒体库（供旧调用方兼容）。 */
    onOpenLibrary: ((Long, String, Boolean) -> Unit)? = null,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resolvedSourceId = startNode?.source
        ?: sourceId?.takeIf { id -> repo.configs.any { it.id == id } }
        ?: parentId.substringBefore(':')
    val config = repo.configs.firstOrNull { it.id == resolvedSourceId }
    val initialNode = startNode
        ?: CloudNodes.fromItemId(parentId, title)
        ?: config?.let { CloudNodes.root(it) }
    val isP115 = config?.kind == "p115"

    val path = remember(resolvedSourceId, initialNode?.key) {
        mutableStateListOf<CatalogNode>().also { if (initialNode != null) it.add(initialNode) }
    }
    if (initialNode == null) {
        CloudNotice("媒体源不可用，请重新连接", error = true)
        return
    }

    var items by remember { mutableStateOf<List<CatalogNode>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var nextCursor by remember { mutableStateOf<Long?>(null) }
    var loadGeneration by remember { mutableIntStateOf(0) }
    val pageCursors = remember { mutableStateListOf(0L) }
    var sort by remember { mutableStateOf("name") }
    var descending by remember { mutableStateOf(false) }
    var grid by remember { mutableStateOf(true) }
    var foldersFirst by remember { mutableStateOf(true) }
    var search by remember { mutableStateOf("") }
    val hiddenTypes = remember { mutableStateListOf<String>() }
    var selecting by remember { mutableStateOf(false) }
    val selection = remember { mutableStateMapOf<String, CatalogNode>() }
    var shortcuts by remember { mutableStateOf<List<CatalogShortcut>>(emptyList()) }
    var libraries by remember { mutableStateOf<List<CatalogLibrary>>(emptyList()) }
    var menuNode by remember { mutableStateOf<CatalogNode?>(null) }
    var createRoots by remember { mutableStateOf<List<CatalogNode>?>(null) }
    var createScrape by remember { mutableStateOf(false) }
    var addToLibNodes by remember { mutableStateOf<List<CatalogNode>?>(null) }
    var scrapeLibNode by remember { mutableStateOf<Pair<CatalogLibrary, CatalogNode?>?>(null) }
    var shortcutManager by remember { mutableStateOf(false) }
    var embeddedLibrary by remember { mutableStateOf<Triple<Long, String, Boolean>?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }
    val current = path.lastOrNull() ?: initialNode
    val pinnedKeys = remember(shortcuts) {
        shortcuts.map { it.node.source to it.node.raw }.toSet()
    }
    val boundKeys = remember(libraries) {
        libraries.flatMap { lib -> lib.roots.map { it.source to it.raw } }.toSet()
    }

    fun openLibrary(id: Long, name: String, manager: Boolean = false) {
        if (onOpenLibrary != null) onOpenLibrary(id, name, manager) else embeddedLibrary = Triple(id, name, manager)
    }

    suspend fun fetchPage(cursor: Long, append: Boolean) {
        val generation = ++loadGeneration
        loading = true
        error = null
        if (!append) items = emptyList()
        val result = runCatchingNoCancellation {
            repo.catalog.page(current, cursor = cursor, limit = PAGE_LIMIT, sort = sort, descending = descending)
        }
        if (generation != loadGeneration) return
        result.onSuccess {
            items = if (append) items + it.nodes else it.nodes
            nextCursor = it.next
        }.onFailure {
            if (!append) items = emptyList()
            error = it.message
        }
        loading = false
    }

    LaunchedEffect(current.key, resolvedSourceId) {
        pageCursors.clear()
        pageCursors.add(0L)
        search = ""
        selection.clear()
        fetchPage(0, append = false)
    }
    LaunchedEffect(sort, descending) {
        pageCursors.clear(); pageCursors.add(0L)
        fetchPage(0, append = false)
    }
    LaunchedEffect(reloadTick, resolvedSourceId, repo.catalogRevision) {
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess {
                shortcuts = it.shortcuts
                libraries = it.libraries
            }
    }

    BackHandler {
        if (selecting) {
            selecting = false
            selection.clear()
        } else if (embeddedLibrary != null) {
            embeddedLibrary = null
        } else if (path.size > 1) {
            path.removeAt(path.lastIndex)
        } else {
            onBack()
        }
    }

    embeddedLibrary?.let { (id, name, manager) ->
        CloudLibraryScreen(
            repo = repo,
            libraryId = id,
            initialTitle = name,
            initialManager = manager,
            onBack = { embeddedLibrary = null },
            onOpenDetail = onOpenDetail,
            onOpenFolder = { node ->
                embeddedLibrary = null
                path.clear()
                path.add(node)
            },
        )
        return
    }

    fun enter(node: CatalogNode) {
        path.add(node)
    }

    fun toggleSelect(node: CatalogNode) {
        if (selection.containsKey(node.key)) selection.remove(node.key) else selection[node.key] = node
    }

    val visibleItems = remember(items, search, foldersFirst, hiddenTypes.toList()) {
        var list = items
        val query = search.trim()
        if (query.isNotEmpty()) list = list.filter { it.name.contains(query, ignoreCase = true) }
        list = list.filter { node ->
            node.isFolder || CloudNodes.fileCategory(node) !in hiddenTypes
        }
        if (foldersFirst) list.sortedByDescending { it.isFolder } else list
    }

    var actionNode by remember { mutableStateOf<CatalogNode?>(null) }

    fun showActions(node: CatalogNode) {
        menuNode = null
        actionNode = node
    }

    Box(Modifier.fillMaxSize().background(p.background)) {
        if (grid) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(LocalDvWindow.current.gridColumns()),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = DvSpace.Gutter,
                    end = DvSpace.Gutter,
                    bottom = TabReserve,
                ),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    FolderHeader(
                        repo = repo,
                        path = path,
                        title = current.name,
                        configKind = config?.kind.orEmpty(),
                        loading = loading,
                        error = error,
                        grid = grid,
                        sort = sort,
                        descending = descending,
                        foldersFirst = foldersFirst,
                        search = search,
                        hiddenTypes = hiddenTypes,
                        selecting = selecting,
                        selectionCount = selection.size,
                        current = current,
                        pinned = (current.source to current.raw) in pinnedKeys,
                        hasPrev = pageCursors.size > 1,
                        hasNext = nextCursor != null,
                        status = buildString {
                            val shown = visibleItems.size
                            val page = if (pageCursors.size > 1 || nextCursor != null) "第 ${pageCursors.size} 页 · " else ""
                            append("$page$shown 项")
                            append(" · 按${if (sort == "modified") "修改时间" else if (sort == "size") "大小" else "名称"}${if (descending) "降序" else "升序"}")
                        },
                        onBack = {
                            if (selecting) { selecting = false; selection.clear() }
                            else if (path.size > 1) path.removeAt(path.lastIndex) else onBack()
                        },
                        onCrumb = { index ->
                            if (index < path.lastIndex) {
                                while (path.size > index + 1) path.removeAt(path.lastIndex)
                            }
                        },
                        onToggleGrid = { grid = !grid },
                        onSort = { key ->
                            if (sort == key) descending = !descending else { sort = key; descending = false }
                        },
                        onToggleFoldersFirst = { foldersFirst = !foldersFirst },
                        onSearch = { search = it },
                        onToggleType = { key -> if (key in hiddenTypes) hiddenTypes.remove(key) else hiddenTypes.add(key) },
                        onRefresh = { reloadTick++; pageCursors.clear(); pageCursors.add(0L); scope.launch { fetchPage(0, false) } },
                        onToggleSelect = {
                            selecting = !selecting
                            selection.clear()
                            if (selecting && current.isFolder) selection[current.key] = current
                        },
                        onPrev = {
                            if (pageCursors.size > 1) {
                                pageCursors.removeAt(pageCursors.lastIndex)
                                scope.launch { fetchPage(pageCursors.last(), false) }
                            }
                        },
                        onNext = {
                            nextCursor?.let { cursor ->
                                pageCursors.add(cursor)
                                scope.launch { fetchPage(cursor, true) }
                            }
                        },
                        onCreateSelection = { createScrape = false; createRoots = selection.values.toList() },
                        onAddToLibrary = { addToLibNodes = selection.values.toList() },
                        onCancelSelection = { selecting = false; selection.clear() },
                        onActions = { showActions(current) },
                    )
                }

                if (loading && items.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { CloudNotice("正在读取目录…") }
                }
                if (error != null && items.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { CloudNotice("读取失败：$error", error = true) }
                }
                if (!loading && error == null && visibleItems.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        CloudNotice(
                            if (search.isNotBlank() || hiddenTypes.isNotEmpty()) "没有找到匹配的文件 · 试试其他关键词或清除筛选"
                            else "这个文件夹是空的",
                        )
                    }
                }
                items(visibleItems, key = { it.itemId.ifBlank { it.key } }) { node ->
                    FolderGridCard(
                        node = node,
                        pinned = node.isFolder && (node.source to node.raw) in pinnedKeys,
                        bound = node.isFolder && (node.source to node.raw) in boundKeys,
                        selected = selection.containsKey(node.key),
                        selecting = selecting,
                        onClick = {
                            if (selecting) {
                                if (node.isFolder) toggleSelect(node)
                            } else if (node.isFolder) enter(node)
                            else if (node.kind == "video" || node.kind == "audio" || node.kind == "image" || node.kind == "subtitle") {
                                // 非视频文件交给现有详情流；真正取直链只在播放时由播放器/详情触发。
                                onOpenDetail(node.itemId)
                            }
                        },
                        onManage = { showActions(node) },
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = DvSpace.Gutter,
                    end = DvSpace.Gutter,
                    bottom = TabReserve,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    FolderHeader(
                        repo = repo,
                        path = path,
                        title = current.name,
                        configKind = config?.kind.orEmpty(),
                        loading = loading,
                        error = error,
                        grid = grid,
                        sort = sort,
                        descending = descending,
                        foldersFirst = foldersFirst,
                        search = search,
                        hiddenTypes = hiddenTypes,
                        selecting = selecting,
                        selectionCount = selection.size,
                        current = current,
                        pinned = (current.source to current.raw) in pinnedKeys,
                        hasPrev = pageCursors.size > 1,
                        hasNext = nextCursor != null,
                        status = buildString {
                            val shown = visibleItems.size
                            val page = if (pageCursors.size > 1 || nextCursor != null) "第 ${pageCursors.size} 页 · " else ""
                            append("$page$shown 项")
                            append(" · 按${if (sort == "modified") "修改时间" else if (sort == "size") "大小" else "名称"}${if (descending) "降序" else "升序"}")
                        },
                        onBack = {
                            if (selecting) { selecting = false; selection.clear() }
                            else if (path.size > 1) path.removeAt(path.lastIndex) else onBack()
                        },
                        onCrumb = { index -> while (path.size > index + 1) path.removeAt(path.lastIndex) },
                        onToggleGrid = { grid = !grid },
                        onSort = { key -> if (sort == key) descending = !descending else { sort = key; descending = false } },
                        onToggleFoldersFirst = { foldersFirst = !foldersFirst },
                        onSearch = { search = it },
                        onToggleType = { key -> if (key in hiddenTypes) hiddenTypes.remove(key) else hiddenTypes.add(key) },
                        onRefresh = { reloadTick++; pageCursors.clear(); pageCursors.add(0L); scope.launch { fetchPage(0, false) } },
                        onToggleSelect = {
                            selecting = !selecting
                            selection.clear()
                            if (selecting && current.isFolder) selection[current.key] = current
                        },
                        onPrev = {
                            if (pageCursors.size > 1) {
                                pageCursors.removeAt(pageCursors.lastIndex)
                                scope.launch { fetchPage(pageCursors.last(), false) }
                            }
                        },
                        onNext = {
                            nextCursor?.let { cursor ->
                                pageCursors.add(cursor)
                                scope.launch { fetchPage(cursor, true) }
                            }
                        },
                        onCreateSelection = { createScrape = false; createRoots = selection.values.toList() },
                        onAddToLibrary = { addToLibNodes = selection.values.toList() },
                        onCancelSelection = { selecting = false; selection.clear() },
                        onActions = { showActions(current) },
                    )
                }
                if (loading && items.isEmpty()) item { CloudNotice("正在读取目录…") }
                if (error != null && items.isEmpty()) item { CloudNotice("读取失败：$error", error = true) }
                if (!loading && error == null && visibleItems.isEmpty()) {
                    item { CloudNotice(if (search.isNotBlank() || hiddenTypes.isNotEmpty()) "没有找到匹配的文件" else "这个文件夹是空的") }
                }
                items(visibleItems, key = { it.itemId.ifBlank { it.key } }) { node ->
                    FolderListRow(
                        node = node,
                        pinned = node.isFolder && (node.source to node.raw) in pinnedKeys,
                        bound = node.isFolder && (node.source to node.raw) in boundKeys,
                        selected = selection.containsKey(node.key),
                        selecting = selecting,
                        onClick = {
                            if (selecting) {
                                if (node.isFolder) toggleSelect(node)
                            } else if (node.isFolder) enter(node)
                            else if (node.kind == "video" || node.kind == "audio" || node.kind == "image" || node.kind == "subtitle") {
                                onOpenDetail(node.itemId)
                            }
                        },
                        onManage = { showActions(node) },
                    )
                }
            }
        }
    }

    // —— 当前目录 / 文件夹操作弹窗 ——
    actionNode?.let { node ->
        val pinned = shortcuts.firstOrNull { it.node.source == node.source && it.node.raw == node.raw }
        val bound = libraries.filter { lib -> lib.roots.any { it.source == node.source && it.raw == node.raw } }
        val others = libraries.filterNot { lib -> lib.roots.any { it.source == node.source && it.raw == node.raw } }
        CloudSheet(title = node.name, onDismiss = { actionNode = null }) {
            if (node != current) {
                CloudButton("打开文件夹", glyph = DvGlyph.Folder, onClick = { actionNode = null; enter(node) })
            }
            CloudButton("选择文件夹（参与建库 / 追加）", glyph = DvGlyph.CheckCircle, onClick = {
                actionNode = null
                selecting = true
                selection.clear()
                selection[node.key] = node
            })
            if (pinned == null) {
                CloudButton("固定到首页", glyph = DvGlyph.Star, onClick = {
                    actionNode = null
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.pin(node); reloadTick++ }
                            .onFailure { error = it.message }
                    }
                })
            } else {
                CloudButton("取消固定", glyph = DvGlyph.Star, onClick = {
                    actionNode = null
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.shortcut(pinned.id, "remove"); reloadTick++ }
                            .onFailure { error = it.message }
                    }
                })
            }
            CloudButton("管理快捷文件夹", glyph = DvGlyph.Settings, onClick = { actionNode = null; shortcutManager = true })
            CloudButton("创建媒体库", glyph = DvGlyph.Plus, onClick = { actionNode = null; createScrape = false; createRoots = listOf(node) })
            if (bound.isEmpty()) {
                CloudButton("刮削此目录 · 先建库", glyph = DvGlyph.Refresh, onClick = {
                    actionNode = null; createScrape = true; createRoots = listOf(node)
                })
            }
            bound.forEach { lib ->
                CloudButton("打开媒体库 · ${lib.name}", onClick = { actionNode = null; openLibrary(lib.id, lib.name, false) })
                CloudButton("扫描此目录 · ${lib.name}", glyph = DvGlyph.Refresh, onClick = {
                    actionNode = null
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.scan(lib.id, node) }
                            .onSuccess { openLibrary(lib.id, lib.name, true) }
                            .onFailure { error = it.message }
                    }
                })
                CloudButton("刮削此目录 · ${lib.name}", glyph = DvGlyph.Star, onClick = {
                    actionNode = null; scrapeLibNode = lib to node
                })
            }
            others.forEach { lib ->
                CloudButton("添加到 · ${lib.name}", glyph = DvGlyph.Plus, onClick = {
                    actionNode = null
                    scope.launch {
                        runCatchingNoCancellation {
                            repo.catalog.bind(lib.id, node)
                            repo.catalog.scan(lib.id, node)
                        }.onSuccess { openLibrary(lib.id, lib.name, true) }
                            .onFailure { error = it.message }
                    }
                })
            }
        }
    }

    createRoots?.let { roots ->
        CloudCreateLibraryDialog(
            repo = repo,
            initialRoots = roots,
            scrapeAfter = createScrape,
            onDismiss = { createRoots = null },
            onCreated = { id ->
                val rootList = libraries.toMutableList()
                createRoots = null
                reloadTick++
                openLibrary(id, roots.firstOrNull()?.name.orEmpty(), false)
                rootList.clear()
            },
        )
    }
    addToLibNodes?.let { nodes ->
        CloudAddToLibraryDialog(
            repo = repo,
            nodes = nodes,
            libraries = libraries,
            onDismiss = { addToLibNodes = null },
            onDone = { id ->
                val lib = libraries.firstOrNull { it.id == id }
                addToLibNodes = null
                selection.clear()
                selecting = false
                reloadTick++
                openLibrary(id, lib?.name.orEmpty(), true)
            },
        )
    }
    scrapeLibNode?.let { (lib, node) ->
        CloudScrapeModeDialog(
            repo = repo,
            libraryId = lib.id,
            node = node,
            onDismiss = { scrapeLibNode = null },
            onStarted = {
                scrapeLibNode = null
                reloadTick++
                openLibrary(lib.id, lib.name, true)
            },
        )
    }
    if (shortcutManager) {
        CloudShortcutManagerDialog(
            repo = repo,
            shortcuts = shortcuts,
            onDismiss = { shortcutManager = false },
            onChanged = { reloadTick++ },
        )
    }
}


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderHeader(
    repo: DvRepository,
    path: List<CatalogNode>,
    title: String,
    configKind: String,
    loading: Boolean,
    error: String?,
    grid: Boolean,
    sort: String,
    descending: Boolean,
    foldersFirst: Boolean,
    search: String,
    hiddenTypes: List<String>,
    selecting: Boolean,
    selectionCount: Int,
    current: CatalogNode,
    pinned: Boolean,
    hasPrev: Boolean,
    hasNext: Boolean,
    status: String,
    onBack: () -> Unit,
    onCrumb: (Int) -> Unit,
    onToggleGrid: () -> Unit,
    onSort: (String) -> Unit,
    onToggleFoldersFirst: () -> Unit,
    onSearch: (String) -> Unit,
    onToggleType: (String) -> Unit,
    onRefresh: () -> Unit,
    onToggleSelect: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onCreateSelection: () -> Unit,
    onAddToLibrary: () -> Unit,
    onCancelSelection: () -> Unit,
    onActions: () -> Unit,
) {
    val p = DvTheme.palette
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        ScreenHeader(
            title = title,
            subtitle = if (loading) "加载中…" else if (error != null) null else status,
            onBack = onBack,
            actions = {
                CloudButton(if (grid) "列表" else "网格", glyph = if (grid) DvGlyph.ListRows else DvGlyph.Grid, onClick = onToggleGrid)
                CloudButton("操作", glyph = DvGlyph.More, onClick = onActions)
            },
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            path.forEachIndexed { index, node ->
                DvPill(
                    text = node.name.ifBlank { "根目录" },
                    selected = index == path.lastIndex,
                    onClick = { onCrumb(index) },
                )
                if (index < path.lastIndex) {
                    DvGlyph(DvGlyph.ChevronRight, tint = p.faint, sizeDp = 10)
                }
            }
        }
        OutlinedTextField(
            value = search,
            onValueChange = onSearch,
            singleLine = true,
            label = { Text("筛选当前文件夹", style = DvType.Micro) },
            textStyle = DvType.Caption.copy(color = p.text),
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DvPill("名称${if (sort == "name") if (descending) " ↓" else " ↑" else ""}", selected = sort == "name", onClick = { onSort("name") })
            if (configKind == "p115") {
                DvPill("大小${if (sort == "size") if (descending) " ↓" else " ↑" else ""}", selected = sort == "size", onClick = { onSort("size") })
            }
            DvPill("日期${if (sort == "modified") if (descending) " ↓" else " ↑" else ""}", selected = sort == "modified", onClick = { onSort("modified") })
            DvPill("文件夹置顶", selected = foldersFirst, onClick = onToggleFoldersFirst)
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("video" to "视频", "audio" to "音乐", "image" to "图片", "subtitle" to "字幕", "other" to "其他").forEach { (key, label) ->
                DvPill(label, selected = key !in hiddenTypes, onClick = { onToggleType(key) })
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!selecting) {
                CloudButton("选择", glyph = DvGlyph.CheckCircle, onClick = onToggleSelect)
                if (pinned) DvPill("已固定", selected = true)
                Spacer(Modifier.weight(1f))
                CloudButton("刷新", glyph = DvGlyph.Refresh, onClick = onRefresh)
            } else {
                Text("已选 $selectionCount 个文件夹", style = DvType.Micro, color = p.muted, modifier = Modifier.weight(1f))
                CloudButton("创建媒体库（$selectionCount）", primary = true, enabled = selectionCount > 0, onClick = onCreateSelection)
                CloudButton("添加到已有库", enabled = selectionCount > 0, onClick = onAddToLibrary)
                CloudButton("取消", onClick = onCancelSelection)
            }
        }
        if (hasPrev || hasNext) {
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasPrev) CloudButton("上一页", onClick = onPrev)
                if (hasNext) CloudButton("下一页", onClick = onNext)
            }
        }
    }
}

@Composable
private fun FolderGridCard(
    node: CatalogNode,
    pinned: Boolean,
    bound: Boolean,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onManage: () -> Unit,
) {
    val p = DvTheme.palette
    val active = selected && selecting
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Card))
            .background(if (active) p.accentSoft else p.surface)
            .border(if (active) 1.5.dp else 1.dp, if (active) p.accent else p.divider, RoundedCornerShape(DvRadius.Card))
            .clickableNoRipple(onClick)
            .padding(8.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(76.dp).clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(if (node.isFolder) DvGlyph.Folder else DvGlyph.Media, tint = p.muted, sizeDp = 34)
            if (selected && selecting && node.isFolder) {
                DvGlyph(DvGlyph.CheckCircle, tint = p.accentInk, sizeDp = 18, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                node.name,
                style = DvType.Caption,
                fontWeight = FontWeight.Medium,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (node.isFolder && !selecting) {
                DvGlyph(
                    DvGlyph.More,
                    tint = p.faint,
                    sizeDp = 14,
                    modifier = Modifier.clickableNoRipple(onManage).padding(4.dp),
                )
            }
        }
        val info = CloudNodes.infoLine(node)
        if (info.isNotEmpty()) {
            Text(info, style = DvType.Micro, color = p.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val marks = buildList {
            if (pinned) add("已固定")
            if (bound) add("已入库")
        }
        if (marks.isNotEmpty()) {
            Text(marks.joinToString(" · "), style = DvType.Micro, color = p.accentInk, maxLines = 1)
        }
    }
}

@Composable
private fun FolderListRow(
    node: CatalogNode,
    pinned: Boolean,
    bound: Boolean,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onManage: () -> Unit,
) {
    val p = DvTheme.palette
    val active = selected && selecting
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control))
            .background(if (active) p.accentSoft else p.surface)
            .border(if (active) 1.5.dp else 1.dp, if (active) p.accent else p.divider, RoundedCornerShape(DvRadius.Control))
            .clickableNoRipple(onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting && node.isFolder) {
            DvGlyph(if (selected) DvGlyph.CheckCircle else DvGlyph.Folder, tint = if (selected) p.accentInk else p.faint, sizeDp = 16)
            Spacer(Modifier.width(8.dp))
        }
        Box(
            Modifier.size(38.dp).clip(RoundedCornerShape(DvRadius.Badge)).background(p.surfaceAlt),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(if (node.isFolder) DvGlyph.Folder else DvGlyph.Media, tint = p.muted, sizeDp = 20)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(node.name, style = DvType.Body, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val info = CloudNodes.infoLine(node)
            val marks = buildList {
                if (info.isNotEmpty()) add(info)
                if (pinned) add("已固定")
                if (bound) add("已入库")
            }
            if (marks.isNotEmpty()) {
                Text(marks.joinToString(" · "), style = DvType.Micro, color = if (pinned || bound) p.accentInk else p.faint, maxLines = 1)
            }
        }
        if (node.isFolder && !selecting) {
            DvGlyph(
                DvGlyph.More,
                tint = p.faint,
                sizeDp = 15,
                modifier = Modifier.clickableNoRipple(onManage).padding(6.dp),
            )
        }
    }
}
