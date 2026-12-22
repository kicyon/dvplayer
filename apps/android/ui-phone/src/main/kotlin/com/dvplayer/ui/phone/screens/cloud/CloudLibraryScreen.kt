package com.dvplayer.ui.phone.screens.cloud

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogListPage
import com.dvplayer.core.CatalogListRow
import com.dvplayer.core.CatalogPreferences
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogScanStatus
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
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
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.ui.ScreenHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val LIBRARY_PAGE = 60
private val managerTypes = listOf(
    "all" to "全部类型", "movie" to "电影", "tv" to "剧集", "home" to "家庭视频", "unknown" to "未识别",
)

/**
 * 自建网盘媒体库：海报墙（hub discover catalog:<id>）+ 管理工作台
 * （catalog list 筛选 / 分页、扫描 / 刮削状态与取消、根目录绑定 / 解绑、
 * 手动匹配 / 海报 / 本地修正 / 刮削设置 / 移除 / 重命名别名）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CloudLibraryScreen(
    repo: DvRepository,
    libraryId: Long,
    initialTitle: String,
    initialManager: Boolean = false,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenFolder: (CatalogNode) -> Unit = {},
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val homePrefs = remember { HomeLibraryPrefs(context) }
    // 库元信息 / 海报墙 / 管理工作台 / 筛选 / 滚动位置按库寄存在组合外面：
    // 进详情会把本页移出组合，`remember` 的东西全丢；返回时直接复用缓存，
    // 不再重拉（CategoryState 同一套约定，见 [CloudLibraryState]）。弹窗类
    // 瞬态 UI 不寄存，返回时回到关闭态。
    val state = rememberCloudLibraryState("lib:$libraryId")
    if (!state.managerSeeded) {
        // 首次组合按调用方参数决定初始视图；寄存后跨组合保留用户切换结果。
        state.manager = initialManager
        state.managerSeeded = true
    }
    val manager = state.manager
    val lib = state.lib
    val metaError = state.metaError
    val scanStatus = state.scanStatus
    val scanError = state.scanError
    val wallItems = state.wallItems
    val wallMore = state.wallMore
    val wallErrors = state.wallErrors
    val wallLoading = state.wallLoading
    val wallError = state.wallError
    val listPage = state.listPage
    val listLoading = state.listLoading
    val listError = state.listError
    val statusFilter = state.statusFilter
    val typeFilter = state.typeFilter
    val search = state.search
    val listOffset = state.listOffset
    val group = state.group
    val contentRevision = state.contentRevision
    val listRevision = state.listRevision
    var actionRow by remember { mutableStateOf<CatalogListRow?>(null) }
    var scrapeDialog by remember { mutableStateOf(false) }
    var scrapePrefsDialog by remember { mutableStateOf(false) }
    var rootsDialog by remember { mutableStateOf(false) }
    var moreDialog by remember { mutableStateOf(false) }
    var addRootPicker by remember { mutableStateOf(false) }
    var renameDialog by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    var removeConfirm by remember { mutableStateOf(false) }
    var matchDialog by remember { mutableStateOf<Triple<CatalogListRow, Boolean, Boolean>?>(null) }
    var localFixRow by remember { mutableStateOf<CatalogListRow?>(null) }
    val pulledStubs = state.pulledStubs
    val sourceKey = remember(lib) { lib?.roots?.firstOrNull()?.source ?: "cloud" }
    val aliasEntry = remember(sourceKey, lib?.name, homePrefs.revision) {
        lib?.let { library ->
            homePrefs.resolve(
                sourceKey,
                listOf(MediaLibrary("catalog:$libraryId", library.name, sourceKey, category = "cloud")),
                { it },
            ).firstOrNull()?.takeIf { !it.hidden }?.title
        }
    }
    val title = aliasEntry?.takeIf { it.isNotBlank() } ?: lib?.name ?: initialTitle

    suspend fun reloadMeta() {
        // 修订记发请求时的快照：响应在飞期间目录变化，这份内容不能冒充
        // 「已取到最新修订」（与 CloudFolderScreen.fetchPage 同一约定）。
        val revisionAtRequest = repo.catalogRevision
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess { home ->
                val found = home.libraries.firstOrNull { it.id == libraryId }
                if (found == null) state.metaError = "媒体库不可用，请检查来源账号"
                else {
                    state.lib = found
                    state.metaError = null
                    // 推进修订标记：目录修订没变时返回本页不再重发 home。
                    state.metaLoadedRevision = revisionAtRequest
                }
            }
            .onFailure { state.metaError = it.message }
    }

    /** 管理列表的「已取回 / 在飞」指纹：筛选 + 分组 + 修订全同即视为同一请求。 */
    fun listKey(resetGroup: CatalogListRow?): String =
        "${state.statusFilter}|${state.typeFilter}|${state.search}|" +
            "${resetGroup?.group}|${state.listRevision}|${repo.catalogRevision}"

    suspend fun loadWall(reset: Boolean) {
        if (!reset && (state.wallLoading || !state.wallMore)) return
        val request = ++state.wallRequest
        // 内容与修订都记发请求时的快照：响应在飞期间内容 / 目录再变化，
        // 这份数据不能冒充「已取到最新」（与 CloudFolderScreen.fetchPage 同一约定）。
        val revisionAtRequest = repo.catalogRevision
        val contentAtRequest = state.contentRevision
        state.wallLoading = true
        state.wallError = null
        if (reset) {
            // 在飞标记：meta 返回引起 effect 重跑时，同一次首屏取数不再重发。
            state.wallInFlight = true
            state.wallOffset = 0
            state.wallMore = false
            state.wallItems = emptyList()
            state.wallErrors = emptyList()
        }
        val start = if (reset) 0 else state.wallOffset
        val result = runCatchingNoCancellation {
            repo.discover(
                query = "",
                sources = emptyList(),
                libraries = listOf("catalog:$libraryId"),
                offset = start,
                limit = LIBRARY_PAGE,
            )
        }
        if (request != state.wallRequest) return
        result.onSuccess { loaded ->
            state.wallItems = if (reset) {
                loaded.items.distinctBy { it.id }
            } else {
                (state.wallItems + loaded.items).distinctBy { it.id }
            }
            state.wallOffset = start + LIBRARY_PAGE
            state.wallMore = loaded.more && loaded.items.isNotEmpty()
            state.wallErrors = loaded.errors
            if (reset) {
                // 推进「已取回」标记：返回本页时内容 / 目录修订没变，
                // 海报墙 effect 的守卫就跳过重拉（失败不推进，下次再试）。
                // 内容与修订记发请求时的快照，在飞期间的变化不被吸收。
                state.wallLoaded = true
                state.wallLoadedContent = contentAtRequest
                state.wallLoadedRevision = revisionAtRequest
            }
        }.onFailure { state.wallError = it.message }
        if (reset) state.wallInFlight = false
        state.wallLoading = false
    }

    suspend fun loadList(offset: Int, resetGroup: CatalogListRow? = state.group) {
        val request = ++state.listRequest
        val inFlightKey = listKey(resetGroup)
        // 在飞标记：meta 返回引起 effect 重跑时，同筛选的取数不再重发。
        state.listInFlightKey = inFlightKey
        state.listLoading = true
        state.listError = null
        if (offset == 0) state.listPage = state.listPage.copy(items = emptyList(), more = false)
        val result = runCatchingNoCancellation {
            repo.catalog.list(
                id = libraryId,
                kind = if (resetGroup == null) state.typeFilter else "all",
                status = if (resetGroup == null) state.statusFilter else "all",
                search = if (resetGroup == null) state.search else "",
                group = resetGroup?.group,
                offset = offset,
                limit = LIBRARY_PAGE,
            )
        }
        if (request != state.listRequest) return
        result.onSuccess { page ->
            state.listPage = page
            state.listOffset = offset
            // 推进「已取回」指纹：返回本页时筛选 / 修订都没变，
            // 管理列表 effect 的守卫就跳过重拉。
            state.listLoadedKey = inFlightKey
            // 低读：卡片先渲染，后台最多补 8 条 stub 详情，回来再刷新一次。
            val stubs = page.items.filter { row ->
                !row.missing &&
                    (row.details["stub"] as? JsonPrimitive)?.content == "true" &&
                    row.asset !in pulledStubs
            }.take(8)
            stubs.forEach { pulledStubs.add(it.asset) }
            if (stubs.isNotEmpty()) {
                scope.launch {
                    var changed = false
                    stubs.forEach { row ->
                        runCatchingNoCancellation { repo.catalog.readWork(libraryId, row.asset) }
                            .onSuccess { changed = true }
                    }
                    if (changed) state.listRevision++
                }
            }
        }.onFailure {
            state.listError = it.message
            if (offset == 0) state.listPage = state.listPage.copy(items = emptyList(), more = false)
        }
        state.listInFlightKey = null
        state.listLoading = false
    }

    LaunchedEffect(libraryId, repo.catalogRevision) {
        // 元信息已取回且目录修订没变（从详情返回）：复用缓存，不重发 home。
        if (state.lib != null && state.metaLoadedRevision == repo.catalogRevision) return@LaunchedEffect
        reloadMeta()
    }
    // 扫描 / 刮削状态轮询；message / scraped / running 变化时刷新可见列表 / 海报墙。
    LaunchedEffect(libraryId) {
        var lastKey = ""
        var wasRunning = false
        while (true) {
            val next = runCatchingNoCancellation { repo.catalog.status(libraryId) }.getOrNull()
            if (next != null) {
                state.scanStatus = next
                state.scanError = null
                val key = "${next.running}|${next.message}|${next.files}|${next.dirs}|${next.scraped}"
                if (key != lastKey) {
                    lastKey = key
                    if (wasRunning || next.running || next.message.isNotBlank()) {
                        state.contentRevision++
                        state.listRevision++
                    }
                }
                if (wasRunning && !next.running) {
                    repo.notifyCatalogChanged()
                    repo.onCatalogLocalChange?.invoke()
                }
                wasRunning = next.running
            } else if (state.scanError == null) {
                state.scanError = "任务状态暂时无法读取"
            }
            delay(1500)
        }
    }
    LaunchedEffect(state.manager, state.contentRevision, state.lib?.id, repo.catalogRevision) {
        if (!state.manager) {
            // 海报墙已按当前内容 / 目录修订取回、或同一次取数还在飞
            //（从详情返回 / meta 返回引起重跑）：复用，不重拉。
            val wallCached = (state.wallLoaded &&
                state.wallLoadedContent == state.contentRevision &&
                state.wallLoadedRevision == repo.catalogRevision) ||
                state.wallInFlight
            if (wallCached) return@LaunchedEffect
            loadWall(reset = true)
        }
    }
    LaunchedEffect(
        state.manager, state.statusFilter, state.typeFilter, state.search,
        state.group?.group, state.listRevision, state.lib?.id, repo.catalogRevision,
    ) {
        if (state.manager) {
            // 管理列表已按当前筛选 / 修订取回、或同筛选还在飞：复用，不重拉。
            val key = listKey(state.group)
            if (state.listLoadedKey == key || state.listInFlightKey == key) return@LaunchedEffect
            loadList(0, resetGroup = state.group)
        }
    }

    BackHandler {
        if (state.group != null) state.group = null
        else if (moreDialog || rootsDialog || actionRow != null || matchDialog != null || localFixRow != null
            || scrapeDialog || scrapePrefsDialog || renameDialog || removeConfirm || addRootPicker
        ) {
            // 弹层自己的 BackHandler 优先；这里仅在极端情况兜底退出页面。
            onBack()
        } else onBack()
    }

    Box(Modifier.fillMaxSize().background(p.background)) {
        if (manager) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                // 滚动状态由 state 寄存：进详情返回不回到顶部。
                state = state.managerScroll,
                contentPadding = PaddingValues(start = DvSpace.Gutter, end = DvSpace.Gutter, bottom = TabReserve),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    LibraryHeader(
                        title = title,
                        subtitle = subtitleOf(lib, listPage, metaError),
                        manager = manager,
                        scanStatus = scanStatus,
                        scanError = scanError,
                        group = group,
                        onBack = {
                            if (state.group != null) state.group = null else onBack()
                        },
                        onToggleManager = { state.manager = !state.manager },
                        onScan = {
                            scope.launch {
                                runCatchingNoCancellation { repo.catalog.scan(libraryId) }
                                    .onFailure { state.scanError = it.message }
                                    .onSuccess { state.scanError = null }
                            }
                        },
                        onCancel = {
                            scope.launch {
                                runCatchingNoCancellation { repo.catalog.cancel(libraryId) }
                                    .onSuccess { state.scanStatus = it }
                                    .onFailure { state.scanError = it.message }
                            }
                        },
                        onScrape = { scrapeDialog = true },
                        onPrefs = { scrapePrefsDialog = true },
                        onRoots = { rootsDialog = true },
                        onMore = { moreDialog = true },
                    )
                }
                if (group == null) {
                    item {
                        Column(Modifier.fillMaxWidth()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val counts = listPage.counts
                                listOf(
                                    "all" to "全部", "unmatched" to "待匹配", "failed" to "失败", "noPoster" to "缺海报",
                                ).forEach { (key, label) ->
                                    val count = when (key) {
                                        "all" -> counts?.all
                                        "unmatched" -> counts?.unmatched
                                        "failed" -> counts?.failed
                                        else -> counts?.noPoster
                                    }
                                    DvPill(label, selected = statusFilter == key, badge = count?.toInt(), onClick = {
                                        state.statusFilter = key
                                    })
                                }
                            }
                            FlowRow(
                                Modifier.padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                managerTypes.forEach { (key, label) ->
                                    DvPill(label, selected = typeFilter == key, onClick = { state.typeFilter = key })
                                }
                            }
                            OutlinedTextField(
                                value = search,
                                onValueChange = { state.search = it },
                                singleLine = true,
                                label = { Text("搜索本媒体库", style = DvType.Micro) },
                                textStyle = DvType.Caption.copy(color = p.text),
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            )
                        }
                    }
                } else {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CloudButton("返回媒体库", glyph = DvGlyph.Back, onClick = { state.group = null })
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${group?.title ?: ""} · ${if (group?.kind == "movie") "选择版本" else "选集"}",
                                style = DvType.Caption,
                                color = p.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (listLoading && listPage.items.isEmpty() && listError == null) {
                    item { CloudNotice("正在读取媒体库…") }
                }
                if (listError != null) {
                    item { CloudNotice("读取失败：$listError", error = true) }
                }
                if (!listLoading && listError == null && listPage.items.isEmpty()) {
                    item {
                        CloudNotice(
                            if (group != null) "没有可显示的选集" else if (search.isNotBlank() || statusFilter != "all" || typeFilter != "all")
                                "没有符合条件的内容" else "媒体库还没有内容 · 重新扫描来源目录后作品会显示在这里",
                        )
                    }
                }
                items(listPage.items, key = { "${group?.group ?: ""}:${it.asset}:${it.revision}" }) { row ->
                    ManagerRowCard(
                        row = row,
                        inGroup = group != null,
                        onOpen = {
                            if (row.missing) return@ManagerRowCard
                            if (group == null && !row.group.isNullOrEmpty()) {
                                state.group = row
                            } else {
                                onOpenDetail(row.node.itemId)
                            }
                        },
                        onActions = { actionRow = row },
                    )
                }
                if (listPage.items.isNotEmpty() || listOffset > 0) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("第 ${listOffset / LIBRARY_PAGE + 1} 页", style = DvType.Micro, color = p.faint)
                            Spacer(Modifier.weight(1f))
                            if (listOffset > 0) {
                                CloudButton("上一页", onClick = { scope.launch { loadList((listOffset - LIBRARY_PAGE).coerceAtLeast(0)) } })
                            }
                            if (listPage.more) {
                                CloudButton("下一页", onClick = { scope.launch { loadList(listOffset + LIBRARY_PAGE) } })
                            }
                        }
                    }
                }
            }
        } else {
            LazyVerticalGrid(
                // 滚动状态由 state 寄存：进详情返回不回到顶部。
                state = state.wallScroll,
                columns = GridCells.Fixed(LocalDvWindow.current.gridColumns()),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = DvSpace.Gutter, end = DvSpace.Gutter, bottom = TabReserve),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LibraryHeader(
                        title = title,
                        subtitle = subtitleOf(lib, listPage, metaError),
                        manager = manager,
                        scanStatus = scanStatus,
                        scanError = scanError,
                        group = group,
                        onBack = onBack,
                        onToggleManager = { state.manager = !state.manager },
                        onScan = {
                            scope.launch {
                                runCatchingNoCancellation { repo.catalog.scan(libraryId) }
                                    .onFailure { state.scanError = it.message }
                            }
                        },
                        onCancel = {
                            scope.launch {
                                runCatchingNoCancellation { repo.catalog.cancel(libraryId) }
                                    .onSuccess { state.scanStatus = it }
                                    .onFailure { state.scanError = it.message }
                            }
                        },
                        onScrape = { scrapeDialog = true },
                        onPrefs = { scrapePrefsDialog = true },
                        onRoots = { rootsDialog = true },
                        onMore = { moreDialog = true },
                    )
                }
                if (wallLoading && wallItems.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { CloudNotice("正在读取媒体库…") }
                }
                if (wallError != null) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        CloudNotice("媒体库读取失败：$wallError", error = true)
                    }
                }
                if (!wallLoading && wallError == null && wallItems.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        CloudNotice("这个媒体库还没有作品 · 重新扫描来源目录后显示在这里")
                    }
                }
                if (wallErrors.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(wallErrors.joinToString(" · "), style = DvType.Micro, color = p.warning)
                    }
                }
                items(wallItems, key = { it.id }) { item ->
                    PosterCard(item = item, onClick = { onOpenDetail(item.id) }, fillWidth = true, showsWatchedBadge = true)
                }
                if (wallMore) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                            CloudButton("加载更多", onClick = { scope.launch { loadWall(reset = false) } })
                        }
                    }
                }
            }
        }
    }

    // —— 弹窗 ——
    if (actionRow != null) {
        actionRow?.let { row ->
            CloudSheet(title = row.title.ifBlank { row.node.name }, onDismiss = { actionRow = null }) {
                CloudButton("匹配影片", glyph = DvGlyph.Search, onClick = {
                    actionRow = null
                    matchDialog = Triple(row, false, false)
                })
                CloudButton(if (row.posterLocked) "更换或解锁海报" else "更换海报", glyph = DvGlyph.Star, onClick = {
                    actionRow = null
                    matchDialog = Triple(row, true, false)
                })
                CloudButton("本地修正", onClick = {
                    actionRow = null
                    localFixRow = row
                })
                if (row.missing) {
                    Text("源文件缺失，可在来源目录重新扫描或解绑根目录。", style = DvType.Micro, color = p.warning)
                }
            }
        }
    }
    if (scrapeDialog) {
        CloudScrapeModeDialog(
            repo = repo,
            libraryId = libraryId,
            onDismiss = { scrapeDialog = false },
            onStarted = { scrapeDialog = false; state.listRevision++; state.contentRevision++ },
        )
    }
    if (scrapePrefsDialog) {
        CloudLibraryScrapePrefsDialog(
            repo = repo,
            libraryId = libraryId,
            onDismiss = { scrapePrefsDialog = false },
            onSaved = {
                scrapePrefsDialog = false
                scope.launch {
                    reloadMeta()
                    state.listRevision++
                    state.contentRevision++
                }
            },
        )
    }
    if (rootsDialog) {
        CloudSheet(title = "来源目录", onDismiss = { rootsDialog = false }) {
            val roots = lib?.roots.orEmpty()
            roots.forEach { node ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DvGlyph(DvGlyph.Folder, tint = p.muted, sizeDp = 14)
                    Spacer(Modifier.width(8.dp))
                    val account = repo.configs.firstOrNull { it.id == node.source }?.name
                    Text(
                        "${account ?: node.source} / ${if (node.itemId == "${node.source}:root") "根目录" else node.name}",
                        style = DvType.Caption,
                        color = p.text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (roots.size > 1) {
                        CloudButton("解绑", onClick = {
                            scope.launch {
                                runCatchingNoCancellation { repo.catalog.unbind(libraryId, node) }
                                    .onSuccess {
                                        reloadMeta()
                                        state.contentRevision++
                                        state.listRevision++
                                    }
                                    .onFailure { Toast.makeText(context, it.message ?: "解绑失败", Toast.LENGTH_SHORT).show() }
                            }
                        })
                    }
                }
                CloudButton("打开文件夹", onClick = { rootsDialog = false; onOpenFolder(node) })
            }
            CloudButton("添加来源目录", glyph = DvGlyph.Plus, onClick = { rootsDialog = false; addRootPicker = true })
            if (roots.isEmpty()) CloudNotice("这个库没有来源目录")
        }
    }
    if (moreDialog) {
        CloudSheet(title = "媒体库操作", onDismiss = { moreDialog = false }) {
            CloudButton("重命名显示名（本机别名）", onClick = {
                moreDialog = false
                renameText = title
                renameDialog = true
            })
            CloudButton("重新扫描", glyph = DvGlyph.Refresh, onClick = {
                moreDialog = false
                scope.launch { runCatchingNoCancellation { repo.catalog.scan(libraryId) } }
            })
            CloudButton("刮削设置", glyph = DvGlyph.Settings, onClick = { moreDialog = false; scrapePrefsDialog = true })
            CloudButton("停止当前任务", onClick = {
                moreDialog = false
                scope.launch { runCatchingNoCancellation { repo.catalog.cancel(libraryId) }.onSuccess { state.scanStatus = it } }
            })
            CloudButton("移除媒体库（不删网盘文件）", glyph = DvGlyph.Trash, onClick = {
                moreDialog = false
                removeConfirm = true
            })
        }
    }
    if (renameDialog) {
        AlertDialog(
            onDismissRequest = { renameDialog = false },
            containerColor = p.surface,
            title = { Text("重命名媒体库显示名", style = DvType.SectionTitle, color = p.text) },
            text = {
                Column {
                    Text("只改本机显示名；核心媒体库名不变，可随时清空恢复原名。", style = DvType.Micro, color = p.faint)
                    OutlinedTextField(
                        value = renameText,
                        onValueChange = { renameText = it },
                        singleLine = true,
                        label = { Text("别名", style = DvType.Micro) },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val library = lib
                    if (library != null) {
                        val pseudo = listOf(MediaLibrary("catalog:$libraryId", library.name, sourceKey, category = "cloud"))
                        val alias = if (renameText.trim() == library.name) "" else renameText.trim()
                        homePrefs.rename(sourceKey, pseudo, "catalog:$libraryId", alias)
                    }
                    renameDialog = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renameDialog = false }) { Text("取消") } },
        )
    }
    if (removeConfirm) {
        AlertDialog(
            onDismissRequest = { removeConfirm = false },
            containerColor = p.surface,
            title = { Text("移除本地媒体库？", style = DvType.SectionTitle, color = p.text) },
            text = { Text("移除本地媒体库？网盘文件和观看记录不会被删除。", style = DvType.Caption, color = p.muted) },
            confirmButton = {
                TextButton(onClick = {
                    removeConfirm = false
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.remove(libraryId) }
                            .onSuccess { onBack() }
                            .onFailure { Toast.makeText(context, it.message ?: "移除失败", Toast.LENGTH_SHORT).show() }
                    }
                }) { Text("移除", color = p.danger) }
            },
            dismissButton = { TextButton(onClick = { removeConfirm = false }) { Text("取消") } },
        )
    }
    if (addRootPicker) {
        CloudDirectoryPickerDialog(
            repo = repo,
            title = "添加来源目录",
            onPick = { node ->
                addRootPicker = false
                scope.launch {
                    runCatchingNoCancellation {
                        repo.catalog.bind(libraryId, node)
                        repo.catalog.scan(libraryId, node)
                    }.onSuccess {
                        reloadMeta()
                        state.contentRevision++
                        state.listRevision++
                    }.onFailure { Toast.makeText(context, it.message ?: "绑定失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onDismiss = { addRootPicker = false },
        )
    }
    matchDialog?.let { (row, postersOnly, _) ->
        CloudMatchDialog(
            repo = repo,
            libraryId = libraryId,
            row = row,
            postersOnly = postersOnly,
            onDismiss = { matchDialog = null },
            onDone = {
                matchDialog = null
                state.group = null
                state.listRevision++
                state.contentRevision++
            },
        )
    }
    localFixRow?.let { row ->
        CloudLocalFixDialog(
            repo = repo,
            libraryId = libraryId,
            row = row,
            onDismiss = { localFixRow = null },
            onDone = {
                localFixRow = null
                state.group = null
                state.listRevision++
                state.contentRevision++
            },
        )
    }
}


private fun subtitleOf(lib: CatalogLibrary?, page: CatalogListPage?, error: String?): String {
    if (error != null) return error
    val counts = page?.counts
    val parts = mutableListOf<String>()
    val all = counts?.all ?: lib?.count
    if (all != null && all > 0) parts += "$all 部作品"
    if (counts != null && counts.unmatched > 0) parts += "${counts.unmatched} 部待匹配"
    if (lib != null) parts += "${lib.roots.size} 个来源目录"
    if (lib?.partial == true) parts += "部分目录未连接"
    return parts.joinToString(" · ").ifEmpty { "还没有作品" }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryHeader(
    title: String,
    subtitle: String,
    manager: Boolean,
    scanStatus: CatalogScanStatus?,
    scanError: String?,
    group: CatalogListRow?,
    onBack: () -> Unit,
    onToggleManager: () -> Unit,
    onScan: () -> Unit,
    onCancel: () -> Unit,
    onScrape: () -> Unit,
    onPrefs: () -> Unit,
    onRoots: () -> Unit,
    onMore: () -> Unit,
) {
    val p = DvTheme.palette
    val running = scanStatus?.running == true
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        ScreenHeader(
            title = title,
            subtitle = subtitle,
            onBack = onBack,
            actions = {
                CloudButton(if (manager) "海报墙" else "管理媒体库", glyph = if (manager) DvGlyph.Grid else DvGlyph.Settings, onClick = onToggleManager)
            },
        )
        FlowRow(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CloudButton("刮削", glyph = DvGlyph.Star, onClick = onScrape)
            CloudButton("重新扫描", glyph = DvGlyph.Refresh, onClick = onScan)
            CloudButton("刮削设置", glyph = DvGlyph.Settings, onClick = onPrefs)
            CloudButton("来源目录", glyph = DvGlyph.Folder, onClick = onRoots)
            CloudButton("更多", glyph = DvGlyph.More, onClick = onMore)
        }
        val status = scanStatus
        if (status != null && (status.running || status.message.isNotBlank()) || scanError != null) {
            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when {
                        scanError != null -> scanError
                        status == null -> ""
                        !status.running -> status.message.ifBlank { "就绪" }
                        status.message == "正在停止" -> status.message
                        status.message == "正在刮削" || status.scraped > 0 ->
                            "正在刮削… · 已处理 ${status.scraped} 项"
                        else -> {
                            val line = status.message.ifBlank { "正在扫描目录…" }
                            if (status.files > 0) "$line · 已发现 ${status.files} 个视频" else line
                        }
                    },
                    style = DvType.Micro,
                    color = if (scanError != null) p.danger else p.muted,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (running) {
                    Spacer(Modifier.width(6.dp))
                    CloudButton("停止", onClick = onCancel)
                }
            }
        }
        if (group != null) {
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun ManagerRowCard(
    row: CatalogListRow,
    inGroup: Boolean,
    onOpen: () -> Unit,
    onActions: () -> Unit,
) {
    val p = DvTheme.palette
    val episodeTitle = row.details["episodeTitle"]?.let { (it as? JsonPrimitive)?.content }.orEmpty()
    val title = when {
        inGroup && episodeTitle.isNotBlank() -> episodeTitle
        inGroup && row.episode != null -> "第 ${row.episode} 集"
        row.title.isNotBlank() -> row.title
        else -> row.node.name
    }
    val stillObject = (row.details["stillObject"] as? JsonObject)
        ?.get("objectId")
        ?.let { (it as? JsonPrimitive)?.content }
        ?.takeIf { it.isNotBlank() }
        ?.let { "syncobj:$it" }
    val posterObject = (row.details["posterObject"] as? JsonObject)
        ?.get("objectId")
        ?.let { (it as? JsonPrimitive)?.content }
        ?.takeIf { it.isNotBlank() }
        ?.let { "syncobj:$it" }
    val poster = (if (inGroup) {
        row.details["still"]?.let { (it as? JsonPrimitive)?.content }.orEmpty()
            .ifBlank { stillObject.orEmpty() }
            .ifBlank { row.poster }
            .ifBlank { posterObject.orEmpty() }
    } else {
        row.poster.ifBlank { posterObject.orEmpty() }
    })
    val pending = row.kind == "unknown" || row.state == "unmatched" || row.state == "ambiguous"
    val failed = row.state == "failed"
    val parts = buildList {
        row.year?.let { add(it.toString()) }
        if (inGroup) {
            row.episode?.let { ep ->
                add(if (row.season != null) "S%02d E%02d".format(row.season, ep) else "第 $ep 集")
            }
        } else if (row.count > 1) {
            add(if (row.kind == "movie") "${row.count} 个版本" else "${row.count} 集")
        }
        if (row.missing) add("文件缺失")
        when {
            failed -> add("刮削失败")
            pending -> add("待匹配")
            poster.isBlank() -> add("缺海报")
        }
    }
    Column {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Card)).background(p.surface)
                .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Card))
                .then(if (row.missing) Modifier else Modifier.clickableNoRipple(onOpen))
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CloudArt(
                poster.takeIf { it.isNotBlank() },
                Modifier.width(64.dp).height(if (inGroup) 38.dp else 96.dp),
                targetWidth = 160,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = DvType.CardTitle,
                    color = if (row.missing) p.faint else p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (parts.isNotEmpty()) {
                    Text(
                        parts.joinToString(" · "),
                        style = DvType.Micro,
                        color = when {
                            failed -> p.danger
                            pending -> p.warning
                            else -> p.muted
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (inGroup) {
                    Text(row.node.name, style = DvType.Micro, color = p.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (failed && row.message.isNotBlank()) {
                    Text(row.message, style = DvType.Micro, color = p.danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (row.locked || row.posterLocked) {
                    Text(
                        when {
                            row.locked && row.posterLocked -> "匹配与海报已锁定"
                            row.locked -> "匹配已锁定"
                            else -> "海报已锁定"
                        },
                        style = DvType.Micro,
                        color = p.accentInk,
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            CloudButton("操作", glyph = DvGlyph.More, onClick = onActions)
        }
    }
}

/**
 * 自建媒体库页的状态：按库寄存在组合外面。
 *
 * 进详情会把本页移出组合，`remember` 的东西全丢；照 [CategoryState] 的约定
 * 寄存到这里，返回时库元信息、海报墙、管理工作台（含筛选 / 分页 / 分组）、
 * 滚动位置都保住。目录修订变化（notifyCatalogChanged）或扫描状态推进照常
 * 静默重拉。弹窗类瞬态 UI 不寄存，返回时回到关闭态。开 `internal` 供单测构造。
 */
internal class CloudLibraryState {
    /** 库元信息（名称 / 根目录 / 数量）。 */
    var lib by mutableStateOf<CatalogLibrary?>(null)
    var metaError by mutableStateOf<String?>(null)
    /** 元信息成功取回时的目录修订；没变 → 返回不重发 home。 */
    var metaLoadedRevision: Int = -1
    /** 扫描 / 刮削状态（轮询 effect 实时刷新）。 */
    var scanStatus by mutableStateOf<CatalogScanStatus?>(null)
    var scanError by mutableStateOf<String?>(null)
    /** 管理工作台 / 海报墙视图切换。 */
    var manager by mutableStateOf(false)
    /** manager 是否已按调用方 initialManager 参数播种（首次组合用）。 */
    var managerSeeded = false
    // —— 海报墙 ——
    var wallItems by mutableStateOf<List<MediaItem>>(emptyList())
    var wallMore by mutableStateOf(false)
    var wallErrors by mutableStateOf<List<String>>(emptyList())
    var wallLoading by mutableStateOf(true)
    var wallError by mutableStateOf<String?>(null)
    var wallOffset by mutableIntStateOf(0)
    /** 海报墙取数世代计数：晚到的旧请求按世代丢弃。 */
    var wallRequest by mutableIntStateOf(0)
    /** 海报墙是否已取回，以及取回时的内容 / 目录修订。 */
    var wallLoaded = false
    var wallLoadedContent: Int = -1
    var wallLoadedRevision: Int = -1
    /** 海报墙首屏取数是否在飞：meta 返回引起 effect 重跑时不重发。 */
    var wallInFlight = false
    // —— 管理工作台列表 ——
    var listPage by mutableStateOf(CatalogListPage())
    var listLoading by mutableStateOf(false)
    var listError by mutableStateOf<String?>(null)
    /** 管理列表取数世代计数：晚到的旧请求按世代丢弃。 */
    var listRequest by mutableIntStateOf(0)
    var statusFilter by mutableStateOf("all")
    var typeFilter by mutableStateOf("all")
    var search by mutableStateOf("")
    var listOffset by mutableIntStateOf(0)
    /** 分组视图（选集 / 版本选择）；null 为普通列表。 */
    var group by mutableStateOf<CatalogListRow?>(null)
    /** 内容修订（扫描状态推进）：变化时静默重拉海报墙 / 管理列表。 */
    var contentRevision by mutableIntStateOf(0)
    /** 列表修订（stub 补全 / 刮削启动）：变化时静默重拉管理列表。 */
    var listRevision by mutableIntStateOf(0)
    /** 上次成功取回的管理列表指纹（筛选 + 修订）；一致 → 返回不重拉。 */
    var listLoadedKey: String? = null
    /** 正在飞的管理列表请求指纹；同筛选重跑（meta 返回）时不重发。 */
    var listInFlightKey: String? = null
    /** 已补过 stub 详情的资产，避免重复补。 */
    val pulledStubs = mutableSetOf<Long>()
    /** 管理工作台 / 海报墙滚动状态：跟内容一起寄存，返回不回到顶部。 */
    val managerScroll = LazyListState()
    val wallScroll = LazyGridState()
}

/** 媒体库页状态缓存：最多留 8 个库（最近使用的优先）。只在主线程组合里读写，无需加锁。 */
private val cloudLibraryStates = object : LinkedHashMap<String, CloudLibraryState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CloudLibraryState>,
    ): Boolean = size > MAX_CACHED_CLOUD_LIBRARY_STATES
}

private const val MAX_CACHED_CLOUD_LIBRARY_STATES = 8

@Composable
private fun rememberCloudLibraryState(key: String): CloudLibraryState =
    remember(key) {
        cloudLibraryStates.getOrPut(key) { CloudLibraryState() }
    }
