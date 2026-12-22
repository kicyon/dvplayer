package com.dvplayer.ui.tv

import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CatalogHome
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogListRow
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogProfile
import com.dvplayer.core.CatalogScanStatus
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.data.friendlyError
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.data.sourceKindLabel
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** TV 网盘入口路由栈：首页（账号资料 / 快捷入口 / 媒体库）→ 文件 / 建库 / 媒体库。 */
private sealed interface TvCloudRoute {
    data class Home(val sourceId: String) : TvCloudRoute
    data class Files(val sourceId: String, val path: List<CatalogNode>) : TvCloudRoute
    data class Create(val roots: List<CatalogNode>) : TvCloudRoute
    data class Library(val id: Long, val title: String) : TvCloudRoute
}

private fun tvCapacityLabel(used: Long?, total: Long?): String {
    if (total == null || total <= 0) return ""
    fun gb(value: Long): String = "%.2f GB".format(value / (1024.0 * 1024 * 1024))
    return if (used != null) "${gb(used)} / ${gb(total)}" else "共 ${gb(total)}"
}

/**
 * TV 网盘工作台入口（从设置页的网盘源操作菜单进入）：
 * 账号资料卡 + 快捷入口 / 媒体库首页、DPAD 友好的目录浏览、创建媒体库向导、
 * 媒体库浏览与管理（扫描 / 刮削 / 偏好 / 来源目录 / 移除）。
 */
@Composable
fun TvCloudHost(
    repo: DvRepository,
    sourceId: String,
    onClose: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val stack = remember(sourceId) { mutableStateListOf<TvCloudRoute>(TvCloudRoute.Home(sourceId)) }
    val current = stack.lastOrNull() ?: TvCloudRoute.Home(sourceId)
    val push: (TvCloudRoute) -> Unit = { route -> stack.add(route) }
    val pop: () -> Unit = {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else onClose()
    }
    BackHandler(enabled = true) { pop() }

    Box(Modifier.fillMaxSize()) {
        when (val route = current) {
            is TvCloudRoute.Home -> TvCloudHome(
                repo = repo,
                sourceId = route.sourceId,
                onOpenFiles = { node -> push(TvCloudRoute.Files(route.sourceId, listOf(node))) },
                onOpenCreate = { roots -> push(TvCloudRoute.Create(roots)) },
                onOpenLibrary = { lib -> push(TvCloudRoute.Library(lib.id, lib.name)) },
                onOpenDetail = onOpenDetail,
                onBack = onClose,
            )
            is TvCloudRoute.Files -> TvCloudFiles(
                repo = repo,
                route = route,
                onOpenChild = { child -> push(TvCloudRoute.Files(route.sourceId, route.path + child)) },
                onOpenCreate = { roots -> push(TvCloudRoute.Create(roots)) },
                onOpenLibrary = { lib -> push(TvCloudRoute.Library(lib.id, lib.name)) },
                onOpenDetail = onOpenDetail,
                onBack = pop,
            )
            is TvCloudRoute.Create -> TvCloudCreateScreen(
                repo = repo,
                initialRoots = route.roots,
                configs = repo.configs.filter { it.kind == "p115" || it.kind == "quark" },
                onBack = pop,
                onCreated = { id ->
                    // 创建完成：替换为媒体库页，便于立即看扫描状态。
                    val roots = route.roots
                    stack.removeAt(stack.lastIndex)
                    push(TvCloudRoute.Library(id, roots.firstOrNull()?.name ?: "网盘媒体库"))
                },
            )
            is TvCloudRoute.Library -> TvCloudLibrary(
                repo = repo,
                libraryId = route.id,
                initialTitle = route.title,
                onOpenDetail = onOpenDetail,
                onBack = pop,
            )
        }
    }
}

// ------------------------------------------------------------------ 首页

@Composable
private fun TvCloudHome(
    repo: DvRepository,
    sourceId: String,
    onOpenFiles: (CatalogNode) -> Unit,
    onOpenCreate: (List<CatalogNode>) -> Unit,
    onOpenLibrary: (CatalogLibrary) -> Unit,
    onOpenDetail: (String) -> Unit,
    onBack: () -> Unit,
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg = remember(repo.configs.toList(), sourceId) { repo.configs.firstOrNull { it.id == sourceId } }
    val isCloud = cfg?.let { it.kind == "p115" || it.kind == "quark" } == true
    var home by remember(sourceId) { mutableStateOf<CatalogHome?>(null) }
    var profile by remember(sourceId) { mutableStateOf<CatalogProfile?>(null) }
    var profileError by remember(sourceId) { mutableStateOf<String?>(null) }
    var error by remember(sourceId) { mutableStateOf<String?>(null) }
    var loading by remember(sourceId) { mutableStateOf(true) }
    var pendingProfile by remember(sourceId) { mutableStateOf(false) }
    var refreshTick by remember(sourceId) { mutableStateOf(0) }
    var profileTick by remember(sourceId) { mutableStateOf(0) }
    var records by remember(sourceId) { mutableStateOf<List<com.dvplayer.core.PlayRecord>>(emptyList()) }

    LaunchedEffect(sourceId, refreshTick, repo.catalogRevision) {
        loading = true
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess {
                home = it
                error = null
            }
            .onFailure { error = it.message }
        records = runCatchingNoCancellation { repo.records() }
            .getOrDefault(emptyList())
            .filter { it.sourceId == sourceId }
        loading = false
    }
    LaunchedEffect(sourceId, isCloud, profileTick) {
        if (!isCloud) {
            profile = null
            profileError = null
            return@LaunchedEffect
        }
        pendingProfile = true
        profileError = null
        runCatchingNoCancellation { repo.catalog.profile(sourceId, refresh = profileTick > 0) }
            .onSuccess { profile = it }
            .onFailure { profileError = it.message ?: "账号资料暂时不可用" }
        pendingProfile = false
    }

    val root = cfg?.let { CloudNodes.root(it) }
    val conn = repo.connections[sourceId]
    val offline = conn != null && !conn.ok
    val shortcuts = home?.shortcuts
        ?.filter { it.node.source == sourceId && !it.hidden }
        .orEmpty()
    val libraries = home?.libraries
        ?.filter { lib -> lib.roots.any { it.source == sourceId } }
        .orEmpty()

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    cfg?.name ?: "网盘",
                    color = palette.text,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    cfg?.let { sourceKindLabel(it.kind) } ?: "",
                    color = palette.faint,
                    fontSize = 12.sp,
                )
            }
            TvDialogButton("刷新", onClick = { refreshTick++; profileTick++ })
        }
        Spacer(Modifier.height(10.dp))
        if (offline) {
            Text(
                "当前离线，使用已建立的本机索引：${friendlyError(conn?.error)}",
                color = palette.warning,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(6.dp))
            TvDialogButton("重新连接", onClick = {
                scope.launch {
                    repo.reconnect(sourceId)
                    profileTick++
                    refreshTick++
                }
            })
        }

        if (isCloud) {
            Spacer(Modifier.height(12.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(palette.surface, RoundedCornerShape(14.dp))
                    .padding(16.dp),
            ) {
                val p = profile
                if (p != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val avatarBitmap = remember(p.avatar) {
                            if (p.avatar.isBlank()) null else runCatching {
                                val bytes = Base64.decode(p.avatar.substringAfterLast(',', p.avatar), Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                        }
                        Box(
                            Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(palette.glassPill),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (avatarBitmap != null) {
                                Image(
                                    bitmap = avatarBitmap.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Text(
                                    p.displayName.take(1).ifBlank { "网" },
                                    color = palette.text,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                p.displayName.ifBlank { cfg?.name ?: "网盘账号" },
                                color = palette.text,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                listOf(
                                    p.userId.takeIf { it.isNotBlank() && p.userId != p.name }?.let { "ID：$it" } ?: "",
                                    p.membership.takeIf { it.isNotBlank() } ?: if (p.vip) "会员" else "普通用户",
                                ).filter { it.isNotBlank() }.joinToString(" · "),
                                color = palette.muted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val capacity = tvCapacityLabel(p.used, p.total)
                            if (capacity.isNotBlank()) {
                                Text(capacity, color = palette.subtle, fontSize = 12.sp)
                            }
                            if (p.warning.isNotBlank()) {
                                Text(p.warning, color = palette.warning, fontSize = 12.sp)
                            }
                        }
                        TvDialogButton(
                            text = if (pendingProfile) "刷新中…" else "刷新资料",
                            onClick = { if (!pendingProfile) profileTick++ },
                        )
                    }
                } else {
                    Text(
                        if (pendingProfile) "正在读取账号资料…" else if (profileError != null) "账号资料暂时不可用：${profileError}" else "暂无账号资料",
                        color = if (profileError != null) palette.warning else palette.faint,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    TvDialogButton("重试读取资料", onClick = { profileTick++ })
                }
                Text("只展示昵称 / 会员与容量，不显示 Cookie。", color = palette.faint, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }

        Spacer(Modifier.height(14.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (root != null) {
                TvDialogButton("浏览网盘文件", color = palette.accentInk, onClick = { onOpenFiles(root) })
                TvDialogButton("新建媒体库", onClick = { onOpenCreate(listOf(root)) })
            }
            TvDialogButton("刷新首页", onClick = { refreshTick++ })
        }
        if (error != null) {
            Spacer(Modifier.height(8.dp))
            Text("首页读取失败：$error", color = palette.danger, fontSize = 13.sp)
        }
        if (loading && home == null) {
            Spacer(Modifier.height(10.dp))
            Text("正在读取媒体库和快捷入口…", color = palette.faint, fontSize = 13.sp)
        }

        val watching = records.filter { it.progress > 0.01 && it.progress < 0.995 }.take(8)
        if (watching.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text("继续观看 · 仅此账号", color = palette.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            watching.forEach { rec ->
                val ep = listOfNotNull(rec.seasonNumber?.let { "S%02d".format(it) }, rec.episodeNumber?.let { "E%02d".format(it) }).joinToString("")
                TvCloudRow(
                    title = rec.seriesTitle?.takeIf { it.isNotBlank() }?.let { "$it · ${rec.title}" } ?: rec.title,
                    subtitle = listOf(ep.takeIf { it.isNotBlank() } ?: "", "看过 ${(rec.progress * 100).toInt()}%")
                        .filter { it.isNotBlank() }.joinToString(" · "),
                ) { onOpenDetail(rec.itemId) }
            }
        }

        if (shortcuts.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Text("快捷入口", color = palette.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            shortcuts.forEach { shortcut ->
                TvCloudRow(
                    title = shortcut.name.ifBlank { shortcut.node.name },
                    subtitle = "${shortcut.node.source} / ${shortcut.node.name}",
                ) { onOpenFiles(shortcut.node) }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text("网盘媒体库", color = palette.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (libraries.isEmpty() && !loading) {
            Spacer(Modifier.height(6.dp))
            Text("还没有媒体库。可以先浏览网盘文件，或用当前根目录新建一个。", color = palette.faint, fontSize = 13.sp)
        } else {
            libraries.forEach { lib ->
                TvCloudRow(
                    title = lib.name,
                    subtitle = buildString {
                        append("${lib.count} 个视频")
                        append(" · ${lib.roots.size} 个来源目录")
                        append(" · ${libraryModeLabel(lib.mode)}")
                        if (lib.online) append(" · 联网刮削")
                    },
                ) { onOpenLibrary(lib) }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

/** 等一次扫描 / 刮削任务结束后触发一次本机 WebDAV 同步，避免只改本地不落远端。 */
private suspend fun awaitTvCatalogIdle(repo: DvRepository, libraryId: Long) {
    kotlinx.coroutines.delay(800)
    repeat(600) {
        val status = runCatching { repo.catalog.status(libraryId) }.getOrNull()
        if (status?.running != true) {
            repo.notifyCatalogChanged()
            repo.onCatalogLocalChange?.invoke()
            return
        }
        kotlinx.coroutines.delay(1200)
    }
}

internal fun libraryModeLabel(mode: String): String = when (mode) {
    "movie" -> "电影"
    "tv" -> "剧集"
    "anime" -> "动漫"
    "home" -> "家庭影音"
    else -> "自动识别"
}
// ------------------------------------------------------------------ 目录浏览

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TvCloudFiles(
    repo: DvRepository,
    route: TvCloudRoute.Files,
    onOpenChild: (CatalogNode) -> Unit,
    onOpenCreate: (List<CatalogNode>) -> Unit,
    onOpenLibrary: (CatalogLibrary) -> Unit,
    onOpenDetail: (String) -> Unit,
    onBack: () -> Unit,
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sourceId = route.sourceId
    val current = route.path.last()
    val cfg = remember(repo.configs.toList(), sourceId) { repo.configs.firstOrNull { it.id == sourceId } }
    val sortOptions = remember(cfg?.kind) {
        if (cfg?.kind == "p115") listOf("name", "size", "modified") else listOf("name", "modified")
    }
    var sortIndex by remember(sourceId) { mutableStateOf(0) }
    val sort = sortOptions.getOrElse(sortIndex) { "name" }
    var descending by remember(sourceId) { mutableStateOf(false) }
    var items by remember(sourceId) { mutableStateOf<List<CatalogNode>>(emptyList()) }
    var nextCursor by remember(sourceId) { mutableStateOf<Long?>(null) }
    var loading by remember(sourceId) { mutableStateOf(false) }
    var error by remember(sourceId) { mutableStateOf<String?>(null) }
    var loadGeneration by remember(sourceId) { mutableStateOf(0) }
    var refreshTick by remember(sourceId) { mutableStateOf(0) }
    var home by remember(sourceId) { mutableStateOf<CatalogHome?>(null) }
    var selecting by remember(sourceId) { mutableStateOf(false) }
    val selected = remember(sourceId) { mutableStateMapOf<String, CatalogNode>() }
    var actionNode by remember(sourceId) { mutableStateOf<CatalogNode?>(null) }
    var scrapeTarget by remember(sourceId) { mutableStateOf<Pair<CatalogLibrary, CatalogNode>?>(null) }
    var pickingLibrary by remember(sourceId) { mutableStateOf(false) }

    LaunchedEffect(sourceId, refreshTick) {
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess { home = it }
    }

    suspend fun loadPage(cursor: Long, append: Boolean) {
        val generation = ++loadGeneration
        loading = true
        error = null
        val result = runCatchingNoCancellation {
            repo.catalog.page(current, cursor = cursor, limit = 100, sort = sort, descending = descending)
        }
        if (generation != loadGeneration) return
        result.onSuccess { page ->
            items = if (append) items + page.nodes else page.nodes
            nextCursor = page.next
        }.onFailure { err ->
            if (!append) items = emptyList()
            error = err.message
        }
        loading = false
    }

    LaunchedEffect(current.key, sort, descending, refreshTick, repo.catalogRevision) {
        items = emptyList()
        nextCursor = null
        loadPage(0, append = false)
    }

    val libraries = home?.libraries.orEmpty()
    val shown = remember(items) { items.sortedByDescending { it.isFolder } }

    if (scrapeTarget != null) {
        val (lib, node) = scrapeTarget!!
        TvCloudScrapeModeDialog(
            title = "刮削目录 · ${lib.name}",
            nodeName = node.name,
            onPick = { mode ->
                scrapeTarget = null
                scope.launch {
                    runCatchingNoCancellation { repo.catalog.scrape(lib.id, mode, node) }
                        .onSuccess { Toast.makeText(context, "已开始刮削目录", Toast.LENGTH_SHORT).show() }
                        .onFailure { Toast.makeText(context, it.message ?: "刮削失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onDismiss = { scrapeTarget = null },
        )
        return
    }

    if (pickingLibrary) {
        TvCloudLibraryPickerDialog(
            libraries = libraries.filter { lib ->
                selected.values.any { node -> lib.roots.none { root -> root.source == node.source && root.raw == node.raw } }
            },
            onPick = { lib ->
                val nodes = selected.values.toList()
                pickingLibrary = false
                selecting = false
                selected.clear()
                scope.launch {
                    var failure: String? = null
                    var bound = false
                    for (node in nodes) {
                        runCatchingNoCancellation { repo.catalog.bind(lib.id, node) }
                            .onSuccess { bound = true }
                            .onFailure { failure = it.message }
                    }
                    if (bound && failure == null) {
                        runCatchingNoCancellation { repo.catalog.scan(lib.id) }
                            .onFailure { failure = it.message }
                    }
                    refreshTick++
                    Toast.makeText(
                        context,
                        failure ?: "已添加到「${lib.name}」并开始扫描",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
            onDismiss = { pickingLibrary = false },
        )
        return
    }

    val menuNode = actionNode
    if (menuNode != null) {
        TvCloudNodeActionDialog(
            node = menuNode,
            libraries = libraries,
            onPin = {
                scope.launch {
                    runCatchingNoCancellation { repo.catalog.pin(menuNode) }
                        .onSuccess {
                            Toast.makeText(context, "已固定到首页", Toast.LENGTH_SHORT).show()
                            refreshTick++
                        }
                        .onFailure { Toast.makeText(context, it.message ?: "固定失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onCreate = { onOpenCreate(listOf(menuNode)) },
            onAddToLibrary = { lib ->
                scope.launch {
                    runCatchingNoCancellation {
                        repo.catalog.bind(lib.id, menuNode)
                        repo.catalog.scan(lib.id, menuNode)
                    }
                        .onSuccess {
                            Toast.makeText(context, "已添加到「${lib.name}」并开始扫描", Toast.LENGTH_SHORT).show()
                            refreshTick++
                            scope.launch { awaitTvCatalogIdle(repo, lib.id) }
                        }
                        .onFailure { Toast.makeText(context, it.message ?: "添加失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onOpenLibrary = { lib -> onOpenLibrary(lib) },
            onScan = { lib ->
                scope.launch {
                    runCatchingNoCancellation { repo.catalog.scan(lib.id, menuNode) }
                        .onSuccess {
                            Toast.makeText(context, "已开始扫描目录", Toast.LENGTH_SHORT).show()
                            awaitTvCatalogIdle(repo, lib.id)
                        }
                        .onFailure { Toast.makeText(context, it.message ?: "扫描失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onScrape = { lib -> scrapeTarget = lib to menuNode },
            onUnbind = { lib ->
                scope.launch {
                    runCatchingNoCancellation { repo.catalog.unbind(lib.id, menuNode) }
                        .onSuccess {
                            Toast.makeText(context, "已从「${lib.name}」解绑", Toast.LENGTH_SHORT).show()
                            refreshTick++
                        }
                        .onFailure { Toast.makeText(context, it.message ?: "解绑失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onDismiss = { actionNode = null },
        )
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 30.dp, vertical = 22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    current.name,
                    color = palette.text,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${cfg?.name ?: sourceId} / " + route.path.joinToString(" / ") { it.name },
                    color = palette.faint,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TvDialogButton("刷新", onClick = { refreshTick++ })
        }
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val sortLabel = when (sort) {
                "size" -> "大小"
                "modified" -> "修改时间"
                else -> "名称"
            }
            TvDialogButton("排序：$sortLabel", onClick = { sortIndex = (sortIndex + 1) % sortOptions.size })
            TvDialogButton(if (descending) "倒序：开" else "倒序：关", onClick = { descending = !descending })
            TvDialogButton(if (selecting) "取消多选" else "多选文件夹", onClick = {
                selecting = !selecting
                if (!selecting) selected.clear()
            })
            TvDialogButton(if (selecting) "新建媒体库（${selected.size}）" else "用当前目录建库", color = palette.accentInk, onClick = {
                if (selecting) {
                    if (selected.isNotEmpty()) onOpenCreate(selected.values.toList())
                } else {
                    onOpenCreate(listOf(current))
                }
            })
            if (selecting && selected.isNotEmpty()) {
                TvDialogButton("添加到已有库", onClick = { pickingLibrary = true })
            }
            TvDialogButton("操作当前目录", onClick = { actionNode = current })
        }
        Spacer(Modifier.height(6.dp))
        Text("进入文件夹只列出目录；不会解析播放直链，也不会自动扫描全盘。", color = palette.faint, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        if (loading && shown.isEmpty()) {
            Text("正在读取目录…", color = palette.faint, fontSize = 14.sp)
        }
        if (error != null) {
            Text("读取失败：$error", color = palette.danger, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            TvDialogButton("重试", onClick = { refreshTick++ })
        }
        if (!loading && error == null && shown.isEmpty()) {
            Text("此目录下没有文件", color = palette.faint, fontSize = 14.sp)
        }
        shown.forEach { node ->
            val selectedNow = selected.containsKey(node.key)
            val subtitle = if (node.isFolder) {
                "文件夹"
            } else {
                listOfNotNull(node.kind.takeIf { it.isNotBlank() && it != "video" }, CloudNodes.infoLine(node))
                    .filter { it.isNotBlank() }.joinToString(" · ")
            }
            TvCloudRow(
                title = node.name,
                subtitle = subtitle.takeIf { it.isNotBlank() },
                trailing = if (selecting && node.isFolder) {
                    if (selectedNow) "已选" else "选择"
                } else if (node.isFolder) {
                    "进入"
                } else {
                    null
                },
                selected = selecting && selectedNow,
                onClick = {
                    if (selecting) {
                        if (node.isFolder) {
                            if (selectedNow) selected.remove(node.key) else selected[node.key] = node
                        }
                    } else if (node.isFolder) {
                        onOpenChild(node)
                    } else if (node.itemId.isNotBlank()) {
                        onOpenDetail(node.itemId)
                    } else {
                        Toast.makeText(context, "该条目暂时无法打开", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
        if (nextCursor != null) {
            Spacer(Modifier.height(6.dp))
            TvDialogButton(if (loading) "加载中…" else "加载下一页", onClick = {
                if (!loading) {
                    val cursor = nextCursor ?: return@TvDialogButton
                    scope.launch { loadPage(cursor, append = true) }
                }
            })
        }
        if (selecting && selected.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("已选 ${selected.size} 个文件夹", color = palette.subtle, fontSize = 12.sp)
        }
        Spacer(Modifier.height(20.dp))
    }
}

// ------------------------------------------------------------------ 媒体库

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvCloudLibrary(
    repo: DvRepository,
    libraryId: Long,
    initialTitle: String,
    onOpenDetail: (String) -> Unit,
    onBack: () -> Unit,
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var home by remember(libraryId) { mutableStateOf<CatalogHome?>(null) }
    var status by remember(libraryId) { mutableStateOf<CatalogScanStatus?>(null) }
    var items by remember(libraryId) { mutableStateOf<List<CatalogListRow>>(emptyList()) }
    var more by remember(libraryId) { mutableStateOf(false) }
    var loading by remember(libraryId) { mutableStateOf(true) }
    var error by remember(libraryId) { mutableStateOf<String?>(null) }
    var kind by remember(libraryId) { mutableStateOf("all") }
    var statusFilter by remember(libraryId) { mutableStateOf("all") }
    var search by remember(libraryId) { mutableStateOf("") }
    var refreshTick by remember(libraryId) { mutableStateOf(0) }
    var actionRow by remember(libraryId) { mutableStateOf<CatalogListRow?>(null) }
    var scrapeOpen by remember(libraryId) { mutableStateOf(false) }
    var prefsOpen by remember(libraryId) { mutableStateOf(false) }
    var rootsOpen by remember(libraryId) { mutableStateOf(false) }
    var addRoot by remember(libraryId) { mutableStateOf(false) }
    var removeConfirm by remember(libraryId) { mutableStateOf(false) }
    var searchDialog by remember(libraryId) { mutableStateOf(false) }
    var matchTarget by remember(libraryId) { mutableStateOf<Pair<CatalogListRow, Boolean>?>(null) }
    var polling by remember(libraryId) { mutableStateOf(false) }
    // 宫格焦点：请求器页级持有（按行 key 索引）、节点重组合后重新挂上；
    // 操作弹层关闭重进组合 / 从详情页返回时落回原聚焦卡（ATV 惯例）。
    val gridState = rememberLazyGridState()
    val cardFocus = remember { HashMap<String, FocusRequester>() }
    var lastFocusedKey by remember { mutableStateOf<String?>(null) }

    val lib = home?.libraries?.firstOrNull { it.id == libraryId }
    val title = lib?.name ?: initialTitle

    LaunchedEffect(libraryId, refreshTick, repo.catalogRevision) {
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess { home = it }
        runCatchingNoCancellation { repo.catalog.status(libraryId) }
            .onSuccess {
                status = it
                if (it.running) polling = true
            }
    }
    LaunchedEffect(libraryId, kind, statusFilter, search, refreshTick, repo.catalogRevision) {
        loading = true
        error = null
        runCatchingNoCancellation {
            repo.catalog.list(
                id = libraryId,
                kind = kind,
                status = statusFilter,
                search = search,
                offset = 0,
                limit = 100,
            )
        }.onSuccess {
            items = it.items
            more = it.more
        }.onFailure {
            items = emptyList()
            more = false
            error = it.message
        }
        loading = false
    }
    // 首轮条目到达落焦点：进页落第一张卡（ATV 惯例）；弹层关闭重进组合
    // / 从详情页返回落回原聚焦卡（key 已不在结果集就落第一张）。
    LaunchedEffect(items.isNotEmpty()) {
        if (items.isEmpty()) return@LaunchedEffect
        val keys = items.map(::catalogRowKey).toSet()
        val restore = lastFocusedKey?.takeIf { it in keys }
        val target = cardFocus[restore ?: catalogRowKey(items.first())]
        runCatching { target?.requestFocus() }
    }
    LaunchedEffect(libraryId, polling) {
        if (!polling) return@LaunchedEffect
        while (polling) {
            val next = runCatchingNoCancellation { repo.catalog.status(libraryId) }.getOrNull()
            if (next != null) status = next
            if (next?.running != true) {
                polling = false
                repo.notifyCatalogChanged()
                repo.onCatalogLocalChange?.invoke()
                refreshTick++
            } else {
                delay(1200)
            }
        }
    }

    val dirs = repo.configs.filter { it.kind == "p115" || it.kind == "quark" }
    val kindOptions = listOf(
        "all" to "全部类型", "movie" to "电影", "tv" to "剧集", "home" to "家庭视频", "unknown" to "未识别",
    )
    val statusOptions = listOf(
        "all" to "全部", "unmatched" to "待匹配", "failed" to "失败", "noPoster" to "缺海报",
    )

    if (searchDialog) {
        TvInputDialog(
            title = "在媒体库中搜索",
            initial = search,
            onConfirm = {
                search = it.trim()
                searchDialog = false
            },
            onDismiss = { searchDialog = false },
            chinese = true,
        )
        return
    }

    if (addRoot) {
        TvCloudDirectoryPickerDialog(
            repo = repo,
            configs = dirs,
            onPick = { node ->
                addRoot = false
                rootsOpen = false
                scope.launch {
                    runCatchingNoCancellation {
                        repo.catalog.bind(libraryId, node)
                        repo.catalog.scan(libraryId, node)
                    }.onSuccess {
                        Toast.makeText(context, "已添加来源目录并开始扫描", Toast.LENGTH_SHORT).show()
                        polling = true
                        refreshTick++
                    }.onFailure { Toast.makeText(context, it.message ?: "添加失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onDismiss = { addRoot = false },
        )
        return
    }

    val matching = matchTarget
    if (matching != null) {
        TvCloudMatchDialog(
            repo = repo,
            libraryId = libraryId,
            row = matching.first,
            postersOnly = matching.second,
            onDismiss = { matchTarget = null },
            onDone = {
                matchTarget = null
                refreshTick++
            },
        )
        return
    }

    if (scrapeOpen) {
        TvCloudScrapeModeDialog(
            title = "刮削「$title」",
            nodeName = null,
            onPick = { mode ->
                scrapeOpen = false
                scope.launch {
                    runCatchingNoCancellation { repo.catalog.scrape(libraryId, mode, null) }
                        .onSuccess {
                            Toast.makeText(context, "已开始刮削", Toast.LENGTH_SHORT).show()
                            polling = true
                        }
                        .onFailure { Toast.makeText(context, it.message ?: "刮削失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onDismiss = { scrapeOpen = false },
        )
        return
    }

    if (prefsOpen) {
        TvCloudScrapePrefsDialog(
            repo = repo,
            libraryId = libraryId,
            onDismiss = { prefsOpen = false },
            onSaved = {
                prefsOpen = false
                refreshTick++
                Toast.makeText(context, "刮削偏好已保存", Toast.LENGTH_SHORT).show()
            },
        )
        return
    }

    if (rootsOpen) {
        val roots = lib?.roots.orEmpty()
        DialogShell {
            Column(Modifier.widthIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                Text("来源目录", color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text("$title · ${roots.size} 个来源目录", color = palette.faint, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                roots.forEach { root ->
                    val account = repo.configs.firstOrNull { it.id == root.source }?.name
                    TvCloudRow(
                        title = "${account ?: root.source} / ${root.name}",
                        subtitle = "来源目录",
                        trailing = if (roots.size > 1) "解绑" else null,
                        enabled = roots.size > 1,
                        onClick = {
                            if (roots.size > 1) {
                                scope.launch {
                                    runCatchingNoCancellation { repo.catalog.unbind(libraryId, root) }
                                        .onSuccess {
                                            Toast.makeText(context, "已解绑来源目录", Toast.LENGTH_SHORT).show()
                                            rootsOpen = false
                                            refreshTick++
                                        }
                                        .onFailure { Toast.makeText(context, it.message ?: "解绑失败", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        },
                    )
                }
                if (roots.size <= 1) {
                    Text("最后一个来源目录不能解绑，请移除整个媒体库。", color = palette.faint, fontSize = 12.sp)
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvDialogButton("添加来源目录", onClick = { addRoot = true })
                    TvDialogButton("关闭", onClick = { rootsOpen = false })
                }
            }
        }
        return
    }

    if (removeConfirm) {
        TvConfirmDialog(
            title = "移除本地媒体库？",
            message = "移除「$title」的本机索引；网盘文件和观看记录不会被删除。",
            confirmText = "移除",
            onConfirm = {
                removeConfirm = false
                scope.launch {
                    runCatchingNoCancellation { repo.catalog.remove(libraryId) }
                        .onSuccess { onBack() }
                        .onFailure { Toast.makeText(context, it.message ?: "移除失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onDismiss = { removeConfirm = false },
        )
        return
    }

    val selectedRow = actionRow
    if (selectedRow != null) {
        DialogShell {
            Column(Modifier.widthIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                Text(
                    selectedRow.title.ifBlank { selectedRow.node.name },
                    color = palette.text,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(selectedRow.node.name, color = palette.faint, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                if (selectedRow.missing) {
                    Text(
                        "源文件缺失，可在来源目录重新扫描或解绑根目录。",
                        color = palette.warning,
                        fontSize = 13.sp,
                    )
                } else {
                    if (selectedRow.node.itemId.isNotBlank()) {
                        TvCloudRow("打开详情 / 播放", subtitle = listOfNotNull(
                            selectedRow.year?.toString(),
                            libraryKindLabel(selectedRow.kind),
                            selectedRow.season?.let { "第 $it 季" },
                            selectedRow.episode?.let { "第 $it 集" },
                        ).joinToString(" · ").ifBlank { null }) {
                            actionRow = null
                            onOpenDetail(selectedRow.node.itemId)
                        }
                    }
                    TvCloudRow("匹配影片…", subtitle = "按片名 / 年份 / TMDB ID 搜索候选") {
                        actionRow = null
                        matchTarget = selectedRow to false
                    }
                    TvCloudRow("更换海报…", subtitle = "按 TMDB ID 查询海报候选并应用") {
                        actionRow = null
                        matchTarget = selectedRow to true
                    }
                    if (selectedRow.locked) {
                        TvCloudRow("恢复自动识别（解锁匹配）", subtitle = "撤销手动匹配，保留修订号") {
                            actionRow = null
                            scope.launch {
                                runCatchingNoCancellation { repo.catalog.unlock(libraryId, selectedRow.asset, selectedRow.revision) }
                                    .onSuccess {
                                        Toast.makeText(context, "已恢复自动识别", Toast.LENGTH_SHORT).show()
                                        refreshTick++
                                    }
                                    .onFailure { Toast.makeText(context, it.message ?: "解锁失败", Toast.LENGTH_SHORT).show() }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                TvDialogButton("关闭", onClick = { actionRow = null })
            }
        }
        return
    }

    // 固定头部（标题 / 状态 / 操作钮 / 筛选）+ 宫格占剩余高度内部滚动：
    // 头部不再随条目滚走，长列表滚动时筛选与扫描入口恒可达。
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 30.dp, vertical = 22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = palette.text,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val st = status
                val statusLine = when {
                    st == null -> "正在读取状态…"
                    st.running -> listOf("正在处理", st.message.ifBlank { "扫描 / 刮削中" }, "文件 ${st.files}", "目录 ${st.dirs}", "已刮削 ${st.scraped}")
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    else -> listOf(
                        lib?.let { "${it.count} 个视频" } ?: "",
                        lib?.let { "${it.roots.size} 个来源目录" } ?: "",
                        lib?.let { libraryModeLabel(it.mode) } ?: "",
                        st.message.takeIf { it.isNotBlank() } ?: "",
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                }
                Text(statusLine, color = palette.faint, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (lib?.partial == true) {
                    Text("部分来源目录暂不可用，列表只显示可访问内容。", color = palette.warning, fontSize = 12.sp)
                }
            }
            TvDialogButton("刷新", onClick = { refreshTick++ })
        }
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TvDialogButton(if (status?.running == true) "扫描中…" else "重新扫描", color = palette.accentInk, onClick = {
                if (status?.running != true) {
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.scan(libraryId) }
                            .onSuccess {
                                Toast.makeText(context, "已开始扫描", Toast.LENGTH_SHORT).show()
                                polling = true
                            }
                            .onFailure { Toast.makeText(context, it.message ?: "扫描失败", Toast.LENGTH_SHORT).show() }
                    }
                }
            })
            TvDialogButton("刮削…", onClick = { scrapeOpen = true })
            if (status?.running == true) {
                TvDialogButton("取消任务", color = palette.warning, onClick = {
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.cancel(libraryId) }
                            .onSuccess {
                                status = it
                                polling = false
                                Toast.makeText(context, "已请求取消任务", Toast.LENGTH_SHORT).show()
                                refreshTick++
                            }
                            .onFailure { Toast.makeText(context, it.message ?: "取消失败", Toast.LENGTH_SHORT).show() }
                    }
                })
            }
            TvDialogButton("刮削偏好", onClick = { prefsOpen = true })
            TvDialogButton("来源目录", onClick = { rootsOpen = true })
            TvDialogButton("移除媒体库", color = palette.danger, onClick = { removeConfirm = true })
        }
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            statusOptions.forEach { (key, label) ->
                TvPill(
                    text = label,
                    selected = statusFilter == key,
                    onClick = { statusFilter = key },
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            kindOptions.forEach { (key, label) ->
                TvPill(
                    text = label,
                    selected = kind == key,
                    onClick = { kind = key },
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton(
                text = if (search.isBlank()) "搜索条目" else "搜索：$search",
                onClick = { searchDialog = true },
            )
            if (search.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                TvDialogButton("清除搜索", onClick = { search = "" })
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            loading && items.isEmpty() -> Text(
                "正在读取媒体库条目…",
                color = palette.faint,
                fontSize = 14.sp,
            )
            error != null && items.isEmpty() -> Column {
                Text("读取失败：$error", color = palette.danger, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                TvDialogButton("重试", onClick = { refreshTick++ })
            }
            items.isEmpty() -> Text("没有符合条件的条目", color = palette.faint, fontSize = 14.sp)
            else -> LazyVerticalGrid(
                // 2:3 海报卡按最小 140dp 铺（略大于搜索页 124dp：媒体库卡
                // 带年 / 季集 meta 行，窄了挤不下）；同 TvDiscover / TvSearch 惯例。
                columns = GridCells.Adaptive(minSize = 140.dp),
                state = gridState,
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                // 纵向给聚焦放大留溢出位；横向同给（左右列卡贴视口边，
                // 放大溢出不留位会被裁）。
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                items(items, key = { catalogRowKey(it) }) { row ->
                    val key = catalogRowKey(row)
                    TvCatalogGridCard(
                        row = row,
                        focusRequester = cardFocus.getOrPut(key) { FocusRequester() },
                        onFocused = { focused -> if (focused) lastFocusedKey = key },
                        onClick = { actionRow = row },
                    )
                }
                if (more) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            TvDialogButton(
                                if (loading) "加载中…" else "加载更多",
                                onClick = {
                                    if (!loading) {
                                        scope.launch {
                                            loading = true
                                            runCatchingNoCancellation {
                                                repo.catalog.list(
                                                    id = libraryId,
                                                    kind = kind,
                                                    status = statusFilter,
                                                    search = search,
                                                    offset = items.size,
                                                    limit = 100,
                                                )
                                            }.onSuccess {
                                                items = items + it.items
                                                more = it.more
                                            }.onFailure { error = it.message }
                                            loading = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

/** 宫格卡 key：itemId（源前缀、可直达详情）优先；没有条目的文件夹节点落 source:raw。 */
private fun catalogRowKey(row: CatalogListRow): String =
    row.node.itemId.ifBlank { row.node.key }

/**
 * 媒体库宫格卡：2:3 海报 + 标题 + meta 行（年 · 类型 · 季集 · 版本数 ·
 * 缺失 / 已锁定）。OK 开操作弹层（打开详情 / 匹配 / 换海报，语义同列表版）。
 *
 * 海报取刮削 poster，缺省退节点缩略图，再缺由 [TvImage] 画占位底。meta 不含
 * 刮削状态 / 消息（状态筛选钮 + 操作弹层已覆盖这两类信息，卡面只留用户要看的）。
 * 焦点环画在海报上（2dp 主色）+ 聚焦放大走 tvFocusScale 惯例；标题并入可点击
 * 节点的合并语义（DPAD OK 与指针点击同一落点）。
 */
@Composable
private fun TvCatalogGridCard(
    row: CatalogListRow,
    focusRequester: FocusRequester,
    onFocused: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DvRadius.Poster)
    val meta = mutableListOf<String>()
    row.year?.let { meta.add(it.toString()) }
    libraryKindLabel(row.kind).takeIf { it.isNotBlank() }?.let { meta.add(it) }
    row.season?.let { meta.add("第 $it 季") }
    row.episode?.let { meta.add("第 $it 集") }
    if (row.group != null && row.count > 1) meta.add("共 ${row.count} 个版本")
    if (row.locked) meta.add("已锁定")
    if (row.missing) meta.add("文件缺失")
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusScale(focused),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .focusRequester(focusRequester)
                .onFocusChanged {
                    focused = it.isFocused
                    onFocused(it.isFocused)
                }
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = row.poster.ifBlank { row.node.thumb },
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 224,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            row.title.ifBlank { row.node.name },
            color = if (focused) palette.text else palette.subtle,
            fontSize = 13.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (meta.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(
                meta.joinToString(" · "),
                color = palette.faint,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun libraryKindLabel(kind: String): String = when (kind) {
    "movie" -> "电影"
    "tv", "series" -> "剧集"
    "anime" -> "动漫"
    "home" -> "家庭视频"
    "unknown" -> ""
    else -> ""
}
