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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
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

    // 目录内容 / 筛选 / 排序 / 滚动位置按（源, 入口目录）寄存在组合外面：
    // 进详情会把本页移出组合，`remember` 的东西全丢；返回时直接复用缓存，
    // 不再重拉首屏（CategoryState 同一套约定，见 [CloudFolderState]）。
    val state = rememberCloudFolderState("$resolvedSourceId/${initialNode?.key}")
    val path = state.path
    if (!state.seeded && initialNode != null) {
        // 首次组合把入口目录播进面包屑；寄存后跨组合保留导航路径。
        path.add(initialNode)
        state.seeded = true
    }
    if (initialNode == null) {
        CloudNotice("媒体源不可用，请重新连接", error = true)
        return
    }

    var menuNode by remember { mutableStateOf<CatalogNode?>(null) }
    var createRoots by remember { mutableStateOf<List<CatalogNode>?>(null) }
    var createScrape by remember { mutableStateOf(false) }
    var addToLibNodes by remember { mutableStateOf<List<CatalogNode>?>(null) }
    var scrapeLibNode by remember { mutableStateOf<Pair<CatalogLibrary, CatalogNode?>?>(null) }
    var shortcutManager by remember { mutableStateOf(false) }
    var embeddedLibrary by remember { mutableStateOf<Triple<Long, String, Boolean>?>(null) }
    val current = path.lastOrNull() ?: initialNode
    val pinnedKeys = remember(state.shortcuts) {
        state.shortcuts.map { it.node.source to it.node.raw }.toSet()
    }
    val boundKeys = remember(state.libraries) {
        state.libraries.flatMap { lib -> lib.roots.map { it.source to it.raw } }.toSet()
    }

    fun openLibrary(id: Long, name: String, manager: Boolean = false) {
        if (onOpenLibrary != null) onOpenLibrary(id, name, manager) else embeddedLibrary = Triple(id, name, manager)
    }

    suspend fun fetchPage(cursor: Long, append: Boolean) {
        val generation = ++state.loadGeneration
        // 发请求时的修订快照：响应在飞期间目录再变化，这份内容不能冒充
        // 「已取到最新修订」，否则返回重进时守卫会误判跳过重拉。
        val revisionAtRequest = repo.catalogRevision
        state.loading = true
        state.error = null
        if (!append) state.items = emptyList()
        val result = runCatchingNoCancellation {
            repo.catalog.page(current, cursor = cursor, limit = PAGE_LIMIT, sort = state.sort, descending = state.descending)
        }
        if (generation != state.loadGeneration) return
        result.onSuccess {
            state.items = if (append) state.items + it.nodes else it.nodes
            state.nextCursor = it.next
            // 推进「已取回」标记：返回本页时目录 / 排序 / 修订都没变，
            // 下面两个 effect 的守卫就跳过重拉（失败不推进，下次再试）。
            // 修订记发请求时的快照而不是响应时的当前值（见上）。
            state.loadedDirKey = current.key
            state.loadedSortKey = "${state.sort}|${state.descending}"
            state.loadedDirRevision = revisionAtRequest
        }.onFailure {
            if (!append) state.items = emptyList()
            state.error = it.message
        }
        state.loading = false
    }

    LaunchedEffect(current.key, resolvedSourceId) {
        // 当前目录已取回且目录修订没变（从详情返回）：复用缓存，不重拉。
        if (state.loadedDirKey == current.key && state.loadedDirRevision == repo.catalogRevision) {
            return@LaunchedEffect
        }
        state.pageCursors.clear()
        state.pageCursors.add(0L)
        state.search = ""
        state.selection.clear()
        fetchPage(0, append = false)
    }
    LaunchedEffect(state.sort, state.descending) {
        // 当前排序组合已在当前目录取过（从详情返回）：复用缓存，不重拉。
        if (state.loadedSortKey == "${state.sort}|${state.descending}" &&
            state.loadedDirKey == current.key
        ) {
            return@LaunchedEffect
        }
        state.pageCursors.clear(); state.pageCursors.add(0L)
        fetchPage(0, append = false)
    }
    LaunchedEffect(state.reloadTick, resolvedSourceId, repo.catalogRevision) {
        // 快捷文件夹 / 媒体库列表已取回且刷新计数、目录修订都没变（从详情
        // 返回）：复用缓存，不重发 home。
        val homeCached = state.homeLoaded &&
            state.loadedReloadTick == state.reloadTick &&
            state.homeLoadedCatalogRevision == repo.catalogRevision &&
            state.homeLoadedSource == resolvedSourceId
        if (homeCached) return@LaunchedEffect
        // 同 fetchPage：修订记发请求时的快照，在飞期间目录变化不被吸收；
        // 刷新计数同理，用户在飞期间再点刷新时这一轮不能冒充那一轮。
        val revisionAtRequest = repo.catalogRevision
        val reloadAtRequest = state.reloadTick
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess {
                state.shortcuts = it.shortcuts
                state.libraries = it.libraries
                state.homeLoaded = true
                state.loadedReloadTick = reloadAtRequest
                state.homeLoadedCatalogRevision = revisionAtRequest
                state.homeLoadedSource = resolvedSourceId
            }
    }

    BackHandler {
        if (state.selecting) {
            state.selecting = false
            state.selection.clear()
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
        if (state.selection.containsKey(node.key)) state.selection.remove(node.key) else state.selection[node.key] = node
    }

    val visibleItems = remember(state.items, state.search, state.foldersFirst, state.hiddenTypes.toList()) {
        var list = state.items
        val query = state.search.trim()
        if (query.isNotEmpty()) list = list.filter { it.name.contains(query, ignoreCase = true) }
        list = list.filter { node ->
            node.isFolder || CloudNodes.fileCategory(node) !in state.hiddenTypes
        }
        if (state.foldersFirst) list.sortedByDescending { it.isFolder } else list
    }

    var actionNode by remember { mutableStateOf<CatalogNode?>(null) }

    fun showActions(node: CatalogNode) {
        menuNode = null
        actionNode = node
    }

    Box(Modifier.fillMaxSize().background(p.background)) {
        if (state.grid) {
            LazyVerticalGrid(
                // 滚动状态由 state 寄存：进详情返回不回到顶部。
                state = state.gridScroll,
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
                        loading = state.loading,
                        error = state.error,
                        grid = state.grid,
                        sort = state.sort,
                        descending = state.descending,
                        foldersFirst = state.foldersFirst,
                        search = state.search,
                        hiddenTypes = state.hiddenTypes,
                        selecting = state.selecting,
                        selectionCount = state.selection.size,
                        current = current,
                        pinned = (current.source to current.raw) in pinnedKeys,
                        hasPrev = state.pageCursors.size > 1,
                        hasNext = state.nextCursor != null,
                        status = buildString {
                            val shown = visibleItems.size
                            val page = if (state.pageCursors.size > 1 || state.nextCursor != null) "第 ${state.pageCursors.size} 页 · " else ""
                            append("$page$shown 项")
                            append(" · 按${if (state.sort == "modified") "修改时间" else if (state.sort == "size") "大小" else "名称"}${if (state.descending) "降序" else "升序"}")
                        },
                        onBack = {
                            if (state.selecting) { state.selecting = false; state.selection.clear() }
                            else if (path.size > 1) path.removeAt(path.lastIndex) else onBack()
                        },
                        onCrumb = { index ->
                            if (index < path.lastIndex) {
                                while (path.size > index + 1) path.removeAt(path.lastIndex)
                            }
                        },
                        onToggleGrid = { state.grid = !state.grid },
                        onSort = { key ->
                            if (state.sort == key) state.descending = !state.descending else { state.sort = key; state.descending = false }
                        },
                        onToggleFoldersFirst = { state.foldersFirst = !state.foldersFirst },
                        onSearch = { state.search = it },
                        onToggleType = { key -> if (key in state.hiddenTypes) state.hiddenTypes.remove(key) else state.hiddenTypes.add(key) },
                        onRefresh = { state.reloadTick++; state.pageCursors.clear(); state.pageCursors.add(0L); scope.launch { fetchPage(0, false) } },
                        onToggleSelect = {
                            state.selecting = !state.selecting
                            state.selection.clear()
                            if (state.selecting && current.isFolder) state.selection[current.key] = current
                        },
                        onPrev = {
                            if (state.pageCursors.size > 1) {
                                state.pageCursors.removeAt(state.pageCursors.lastIndex)
                                scope.launch { fetchPage(state.pageCursors.last(), false) }
                            }
                        },
                        onNext = {
                            state.nextCursor?.let { cursor ->
                                state.pageCursors.add(cursor)
                                scope.launch { fetchPage(cursor, true) }
                            }
                        },
                        onCreateSelection = { createScrape = false; createRoots = state.selection.values.toList() },
                        onAddToLibrary = { addToLibNodes = state.selection.values.toList() },
                        onCancelSelection = { state.selecting = false; state.selection.clear() },
                        onActions = { showActions(current) },
                    )
                }

                if (state.loading && state.items.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { CloudNotice("正在读取目录…") }
                }
                if (state.error != null && state.items.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { CloudNotice("读取失败：${state.error}", error = true) }
                }
                if (!state.loading && state.error == null && visibleItems.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        CloudNotice(
                            if (state.search.isNotBlank() || state.hiddenTypes.isNotEmpty()) "没有找到匹配的文件 · 试试其他关键词或清除筛选"
                            else "这个文件夹是空的",
                        )
                    }
                }
                items(visibleItems, key = { it.itemId.ifBlank { it.key } }) { node ->
                    FolderGridCard(
                        node = node,
                        pinned = node.isFolder && (node.source to node.raw) in pinnedKeys,
                        bound = node.isFolder && (node.source to node.raw) in boundKeys,
                        selected = state.selection.containsKey(node.key),
                        selecting = state.selecting,
                        onClick = {
                            if (state.selecting) {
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
                // 滚动状态由 state 寄存：进详情返回不回到顶部。
                state = state.listScroll,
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
                        loading = state.loading,
                        error = state.error,
                        grid = state.grid,
                        sort = state.sort,
                        descending = state.descending,
                        foldersFirst = state.foldersFirst,
                        search = state.search,
                        hiddenTypes = state.hiddenTypes,
                        selecting = state.selecting,
                        selectionCount = state.selection.size,
                        current = current,
                        pinned = (current.source to current.raw) in pinnedKeys,
                        hasPrev = state.pageCursors.size > 1,
                        hasNext = state.nextCursor != null,
                        status = buildString {
                            val shown = visibleItems.size
                            val page = if (state.pageCursors.size > 1 || state.nextCursor != null) "第 ${state.pageCursors.size} 页 · " else ""
                            append("$page$shown 项")
                            append(" · 按${if (state.sort == "modified") "修改时间" else if (state.sort == "size") "大小" else "名称"}${if (state.descending) "降序" else "升序"}")
                        },
                        onBack = {
                            if (state.selecting) { state.selecting = false; state.selection.clear() }
                            else if (path.size > 1) path.removeAt(path.lastIndex) else onBack()
                        },
                        onCrumb = { index -> while (path.size > index + 1) path.removeAt(path.lastIndex) },
                        onToggleGrid = { state.grid = !state.grid },
                        onSort = { key ->
                            if (state.sort == key) state.descending = !state.descending else { state.sort = key; state.descending = false }
                        },
                        onToggleFoldersFirst = { state.foldersFirst = !state.foldersFirst },
                        onSearch = { state.search = it },
                        onToggleType = { key -> if (key in state.hiddenTypes) state.hiddenTypes.remove(key) else state.hiddenTypes.add(key) },
                        onRefresh = { state.reloadTick++; state.pageCursors.clear(); state.pageCursors.add(0L); scope.launch { fetchPage(0, false) } },
                        onToggleSelect = {
                            state.selecting = !state.selecting
                            state.selection.clear()
                            if (state.selecting && current.isFolder) state.selection[current.key] = current
                        },
                        onPrev = {
                            if (state.pageCursors.size > 1) {
                                state.pageCursors.removeAt(state.pageCursors.lastIndex)
                                scope.launch { fetchPage(state.pageCursors.last(), false) }
                            }
                        },
                        onNext = {
                            state.nextCursor?.let { cursor ->
                                state.pageCursors.add(cursor)
                                scope.launch { fetchPage(cursor, true) }
                            }
                        },
                        onCreateSelection = { createScrape = false; createRoots = state.selection.values.toList() },
                        onAddToLibrary = { addToLibNodes = state.selection.values.toList() },
                        onCancelSelection = { state.selecting = false; state.selection.clear() },
                        onActions = { showActions(current) },
                    )
                }
                if (state.loading && state.items.isEmpty()) item { CloudNotice("正在读取目录…") }
                if (state.error != null && state.items.isEmpty()) item { CloudNotice("读取失败：${state.error}", error = true) }
                if (!state.loading && state.error == null && visibleItems.isEmpty()) {
                    item { CloudNotice(if (state.search.isNotBlank() || state.hiddenTypes.isNotEmpty()) "没有找到匹配的文件" else "这个文件夹是空的") }
                }
                items(visibleItems, key = { it.itemId.ifBlank { it.key } }) { node ->
                    FolderListRow(
                        node = node,
                        pinned = node.isFolder && (node.source to node.raw) in pinnedKeys,
                        bound = node.isFolder && (node.source to node.raw) in boundKeys,
                        selected = state.selection.containsKey(node.key),
                        selecting = state.selecting,
                        onClick = {
                            if (state.selecting) {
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
        val pinned = state.shortcuts.firstOrNull { it.node.source == node.source && it.node.raw == node.raw }
        val bound = state.libraries.filter { lib -> lib.roots.any { it.source == node.source && it.raw == node.raw } }
        val others = state.libraries.filterNot { lib -> lib.roots.any { it.source == node.source && it.raw == node.raw } }
        CloudSheet(title = node.name, onDismiss = { actionNode = null }) {
            if (node != current) {
                CloudButton("打开文件夹", glyph = DvGlyph.Folder, onClick = { actionNode = null; enter(node) })
            }
            CloudButton("选择文件夹（参与建库 / 追加）", glyph = DvGlyph.CheckCircle, onClick = {
                actionNode = null
                state.selecting = true
                state.selection.clear()
                state.selection[node.key] = node
            })
            if (pinned == null) {
                CloudButton("固定到首页", glyph = DvGlyph.Star, onClick = {
                    actionNode = null
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.pin(node); state.reloadTick++ }
                            .onFailure { state.error = it.message }
                    }
                })
            } else {
                CloudButton("取消固定", glyph = DvGlyph.Star, onClick = {
                    actionNode = null
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.shortcut(pinned.id, "remove"); state.reloadTick++ }
                            .onFailure { state.error = it.message }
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
                            .onFailure { state.error = it.message }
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
                            .onFailure { state.error = it.message }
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
                val rootList = state.libraries.toMutableList()
                createRoots = null
                state.reloadTick++
                openLibrary(id, roots.firstOrNull()?.name.orEmpty(), false)
                rootList.clear()
            },
        )
    }
    addToLibNodes?.let { nodes ->
        CloudAddToLibraryDialog(
            repo = repo,
            nodes = nodes,
            libraries = state.libraries,
            onDismiss = { addToLibNodes = null },
            onDone = { id ->
                val lib = state.libraries.firstOrNull { it.id == id }
                addToLibNodes = null
                state.selection.clear()
                state.selecting = false
                state.reloadTick++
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
                state.reloadTick++
                openLibrary(lib.id, lib.name, true)
            },
        )
    }
    if (shortcutManager) {
        CloudShortcutManagerDialog(
            repo = repo,
            shortcuts = state.shortcuts,
            onDismiss = { shortcutManager = false },
            onChanged = { state.reloadTick++ },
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

/**
 * 网盘目录页的状态：按（源, 入口目录）寄存在组合外面。
 *
 * 进详情会把本页移出组合，`remember` 的东西全丢；照 [CategoryState] 的约定
 * 寄存到这里，返回时目录内容、面包屑、排序 / 筛选、滚动位置都保住。目录修订
 * 变化（notifyCatalogChanged）或手动「刷新」照常重拉。弹窗类瞬态 UI（操作
 * 菜单 / 建库对话框等）不寄存，返回时回到关闭态。开 `internal` 供单测构造。
 */
internal class CloudFolderState {
    /** 面包屑导航路径：寄存后跨组合保留，返回不跳回根目录。 */
    val path = mutableStateListOf<CatalogNode>()
    /** 入口目录是否已播进 path（首次组合 seeding 用）。 */
    var seeded = false
    /** 当前目录条目。 */
    var items by mutableStateOf<List<CatalogNode>>(emptyList())
    var loading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    /** 下一页游标；null 表示没有下一页。 */
    var nextCursor by mutableStateOf<Long?>(null)
    /** 取数世代计数：晚到的旧请求按世代丢弃。 */
    var loadGeneration by mutableIntStateOf(0)
    /** 每页起始游标（「上一页 / 下一页」用）。 */
    val pageCursors = mutableStateListOf(0L)
    var sort by mutableStateOf("name")
    var descending by mutableStateOf(false)
    var grid by mutableStateOf(true)
    var foldersFirst by mutableStateOf(true)
    var search by mutableStateOf("")
    val hiddenTypes = mutableStateListOf<String>()
    var selecting by mutableStateOf(false)
    val selection = mutableStateMapOf<String, CatalogNode>()
    /** 快捷文件夹 / 媒体库（home 内容）。 */
    var shortcuts by mutableStateOf<List<CatalogShortcut>>(emptyList())
    var libraries by mutableStateOf<List<CatalogLibrary>>(emptyList())
    /** 手动刷新计数：头部「刷新」+1，触发目录与 home 内容重取。 */
    var reloadTick by mutableIntStateOf(0)
    /** 已取回的目录 key + 当时的目录修订；与当前一致 → 返回不重拉。 */
    var loadedDirKey: String? = null
    var loadedDirRevision: Int = -1
    /** 已取回的「排序|升降序」+ 目录 key；与当前一致 → 返回不重拉。 */
    var loadedSortKey: String? = null
    /** home 内容是否已取回，以及取回时的刷新计数 / 目录修订 / 源。 */
    var homeLoaded = false
    var loadedReloadTick: Int = -1
    var homeLoadedCatalogRevision: Int = -1
    var homeLoadedSource: String? = null
    /** 网格 / 列表滚动状态：跟内容一起寄存，返回不回到顶部。 */
    val gridScroll = LazyGridState()
    val listScroll = LazyListState()
}

/** 目录页状态缓存：最多留 8 个入口（最近使用的优先）。只在主线程组合里读写，无需加锁。 */
private val cloudFolderStates = object : LinkedHashMap<String, CloudFolderState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CloudFolderState>,
    ): Boolean = size > MAX_CACHED_CLOUD_FOLDER_STATES
}

private const val MAX_CACHED_CLOUD_FOLDER_STATES = 8

@Composable
private fun rememberCloudFolderState(key: String): CloudFolderState =
    remember(key) {
        cloudFolderStates.getOrPut(key) { CloudFolderState() }
    }
