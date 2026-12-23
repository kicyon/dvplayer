package com.dvplayer.ui.phone.screens.cloud

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dvplayer.core.CatalogCandidate
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogListRow
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogPreferences
import com.dvplayer.core.CatalogRule
import com.dvplayer.core.CatalogShortcut
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.data.ScrapePrefs
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.screens.CardBox
import com.dvplayer.ui.phone.screens.DvToggle
import com.dvplayer.ui.phone.screens.GroupTitle
import com.dvplayer.ui.phone.screens.SettingDivider
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private val libraryModes = listOf("auto", "movie", "tv", "anime", "home")
private val libraryModeLabels = mapOf(
    "auto" to "自动识别",
    "movie" to "电影",
    "tv" to "电视剧",
    "anime" to "动漫",
    "home" to "家庭视频（不联网）",
)
private val overrideModeLabels = mapOf(
    "inherit" to "继承上级",
    "auto" to "自动识别",
    "movie" to "电影",
    "tv" to "电视剧",
    "anime" to "动漫",
    "home" to "家庭视频",
)

private data class RuleUi(
    val node: CatalogNode,
    val include: Boolean = true,
    val mode: String = "inherit",
    val private: Boolean = false,
)

/** 选择网盘目录：账号 → 文件夹逐级浏览，仅文件夹可选；可返回上一级。 */
@Composable
fun CloudDirectoryPickerDialog(
    repo: DvRepository,
    title: String = "选择来源目录",
    onlySource: String? = null,
    onPick: (CatalogNode) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val stack = remember { mutableStateListOf<CatalogNode>() }
    var entries by remember { mutableStateOf<List<CatalogNode>>(emptyList()) }
    var next by remember { mutableStateOf<Long?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val current = stack.lastOrNull()
    val sources = remember(repo.configs) {
        repo.configs.filter { (it.kind == "p115" || it.kind == "quark") && (onlySource == null || it.id == onlySource) }
    }

    suspend fun loadPage(cursor: Long, append: Boolean) {
        val node = stack.lastOrNull() ?: return
        loading = true
        error = null
        runCatchingNoCancellation { repo.catalog.page(node, cursor = cursor, limit = 100, sort = "name") }
            .onSuccess {
                entries = if (append) entries + it.nodes.filter { n -> n.isFolder } else it.nodes.filter { n -> n.isFolder }
                next = it.next
            }
            .onFailure { error = it.message }
        loading = false
    }

    LaunchedEffect(stack.lastOrNull()?.key) {
        entries = emptyList()
        next = null
        if (current != null) loadPage(0, append = false)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        title = { Text(title, style = DvType.SectionTitle, color = p.text) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (current == null) {
                    Text("选择网盘账号", style = DvType.Micro, color = p.faint)
                    sources.forEach { config ->
                        Row(
                            Modifier.fillMaxWidth().clickableNoRipple {
                                stack.add(CloudNodes.root(config))
                            }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DvGlyph(DvGlyph.Folder, tint = p.muted, sizeDp = 16)
                            Spacer(Modifier.width(8.dp))
                            Text(config.name, style = DvType.Body, color = p.text)
                        }
                    }
                    if (sources.isEmpty()) Text("还没有网盘账号", style = DvType.Caption, color = p.faint)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CloudButton("上一级", onClick = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }, glyph = DvGlyph.Back)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            current.name,
                            style = DvType.Caption,
                            color = p.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    entries.forEach { node ->
                        Row(
                            Modifier.fillMaxWidth().clickableNoRipple { stack.add(node) }.padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DvGlyph(DvGlyph.Folder, tint = p.muted, sizeDp = 16)
                            Spacer(Modifier.width(8.dp))
                            Text(node.name, style = DvType.Body, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    when {
                        loading -> CloudNotice("正在读取目录…")
                        error != null -> CloudNotice("读取失败：$error", error = true)
                        entries.isEmpty() -> CloudNotice("此目录下没有子文件夹")
                    }
                    if (next != null) {
                        CloudButton("加载下一页", onClick = { scope.launch { next?.let { loadPage(it, append = true) } } })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = current != null,
                onClick = { current?.let(onPick) },
            ) { Text("选择此目录") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 创建媒体库向导：名称 / 类型 / 目录 / 规则 / 拆库；创建后立即扫描。 */
@Composable
fun CloudCreateLibraryDialog(
    repo: DvRepository,
    initialRoots: List<CatalogNode>,
    scrapeAfter: Boolean = false,
    onDismiss: () -> Unit,
    onCreated: (Long) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var name by remember(initialRoots) { mutableStateOf(initialRoots.firstOrNull()?.name.orEmpty()) }
    var mode by remember { mutableStateOf("auto") }
    var online by remember {
        mutableStateOf(ScrapePrefs.flag(repo.scrapePrefs.prefs, "autoNew") || scrapeAfter)
    }
    val roots = remember(initialRoots) { mutableStateListOf<CatalogNode>().also { it.addAll(initialRoots) } }
    var recursive by remember { mutableStateOf(true) }
    var split by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val rules = remember { mutableStateMapOf<String, RuleUi>() }
    var ruleCursor by remember { mutableStateOf<Long?>(0L) }
    var loadingRules by remember { mutableStateOf(false) }
    var pickingRoot by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val draftScope = rememberCoroutineScope()

    suspend fun loadRules(append: Boolean = false) {
        val root = roots.firstOrNull() ?: return
        val cursor = if (append) ruleCursor ?: return else 0L
        loadingRules = true
        runCatchingNoCancellation { repo.catalog.page(root, cursor = cursor, limit = 100, sort = "name") }
            .onSuccess { page ->
                page.nodes.filter { it.isFolder }.forEach { node ->
                    rules.putIfAbsent(node.key, RuleUi(node))
                }
                ruleCursor = page.next
            }
            .onFailure { error = it.message }
        loadingRules = false
    }

    CloudSheet(title = "创建媒体库", onDismiss = onDismiss) {
        if (scrapeAfter) {
            Text("先建立本地索引，再刮削海报。不修改网盘文件。", style = DvType.Micro, color = p.faint)
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("媒体库名称", style = DvType.Micro) },
            singleLine = true,
            enabled = !split,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("内容类型", style = DvType.Micro, color = p.muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            libraryModes.forEach { key ->
                val selected = mode == key
                CloudButton(
                    text = libraryModeLabels[key] ?: key,
                    primary = selected,
                    onClick = {
                        mode = key
                        if (key == "home") online = false
                    },
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("联网刮削（发片名 / 年份 / ID 给 TMDB）", style = DvType.Caption, color = p.text, modifier = Modifier.weight(1f))
            Text(
                if (online) "开" else "关",
                style = DvType.Caption,
                color = if (mode == "home") p.faint else p.accentInk,
                modifier = Modifier.clickableNoRipple {
                    if (mode != "home") online = !online
                }.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Text("来源目录", style = DvType.Micro, color = p.muted)
        roots.forEachIndexed { index, root ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DvGlyph(DvGlyph.Folder, tint = p.muted, sizeDp = 14)
                Spacer(Modifier.width(8.dp))
                val account = repo.configs.firstOrNull { it.id == root.source }?.name
                Text(
                    if (root.itemId == "${root.source}:root") "${account ?: root.source} / 根目录" else "${account ?: root.source} / ${root.name}",
                    style = DvType.Caption,
                    color = p.text,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (roots.size > 1) {
                    CloudButton("移除", onClick = { roots.removeAt(index) })
                }
            }
        }
        CloudButton(
            text = "添加其他目录",
            glyph = DvGlyph.Plus,
            enabled = !split,
            onClick = { pickingRoot = true },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("包含子目录", style = DvType.Caption, color = p.text, modifier = Modifier.weight(1f))
            Text(
                if (recursive) "开" else "关",
                style = DvType.Caption,
                color = p.accentInk,
                modifier = Modifier.clickableNoRipple { recursive = !recursive }.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("按选中的一级子目录分别建库", style = DvType.Caption, color = p.text)
                Text("拆库时仅保留一个来源目录并勾选要建库的子目录", style = DvType.Micro, color = p.faint)
            }
            Text(
                if (split) "开" else "关",
                style = DvType.Caption,
                color = p.accentInk,
                modifier = Modifier.clickableNoRipple {
                    split = !split
                    if (split && rules.isEmpty()) scope.launch { loadRules(false) }
                }.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            CloudButton(
                text = if (advanced) "收起高级选项" else "高级选项",
                glyph = DvGlyph.ChevronDown,
                onClick = {
                    advanced = !advanced
                    if (advanced && rules.isEmpty()) scope.launch { loadRules(false) }
                },
            )
        }
        if (advanced) {
            Text("取消勾选可排除目录；拆库时仅为勾选项建库。", style = DvType.Micro, color = p.faint)
            rules.values.sortedBy { it.node.name.lowercase() }.forEach { rule ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt)
                        .padding(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DvGlyph(if (rule.include) DvGlyph.CheckCircle else DvGlyph.Folder, tint = if (rule.include) p.accentInk else p.faint, sizeDp = 14)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            rule.node.name,
                            style = DvType.Caption,
                            color = p.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).clickableNoRipple {
                                rules[rule.node.key] = rule.copy(include = !rule.include)
                            },
                        )
                        CloudButton("排除/包含", onClick = { rules[rule.node.key] = rule.copy(include = !rule.include) })
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        overrideModeLabels.forEach { (key, label) ->
                            CloudButton(
                                text = label,
                                primary = rule.mode == key,
                                onClick = { rules[rule.node.key] = rule.copy(mode = key) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("不联网（隐私目录）", style = DvType.Micro, color = p.muted, modifier = Modifier.weight(1f))
                        Text(
                            if (rule.private) "开" else "关",
                            style = DvType.Micro,
                            color = p.accentInk,
                            modifier = Modifier.clickableNoRipple { rules[rule.node.key] = rule.copy(private = !rule.private) }.padding(4.dp),
                        )
                    }
                }
            }
            if (loadingRules) CloudNotice("正在读取子目录…")
            if (rules.isEmpty() && !loadingRules) CloudNotice("此目录下没有子文件夹")
            if (ruleCursor != null) {
                CloudButton("继续读取子目录", onClick = { scope.launch { loadRules(true) } })
            }
        }
        error?.let { Text("创建失败：$it", style = DvType.Micro, color = p.danger) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CloudButton("取消", onClick = onDismiss, modifier = Modifier.weight(1f))
            CloudButton(
                text = if (busy) "正在创建…" else "创建并扫描",
                primary = true,
                enabled = !busy && name.trim().isNotEmpty() && roots.isNotEmpty() && mode != "home" || (!busy && name.trim().isNotEmpty() && roots.isNotEmpty() && mode == "home"),
                modifier = Modifier.weight(1f),
                onClick = {
                    if (busy) return@CloudButton
                    val trimmed = name.trim()
                    if (trimmed.isEmpty()) { error = "请填写媒体库名称"; return@CloudButton }
                    val separate = split
                    val selectedRules = rules.values.filter { it.include }
                    if (separate && (roots.size != 1 || selectedRules.isEmpty())) {
                        error = "拆库时请保留一个来源目录，并读取、勾选要建库的子目录"
                        return@CloudButton
                    }
                    val selectedMode = mode
                    val allow = selectedMode != "home" && online
                    val overrides = rules.values.map { rule ->
                        CatalogRule(
                            node = rule.node,
                            excluded = !rule.include,
                            mode = if (rule.mode == "inherit") selectedMode else rule.mode,
                            online = !rule.private,
                            private = rule.private,
                            recursive = if (separate) recursive else true,
                        )
                    }.toMutableList()
                    if (!separate) {
                        roots.forEach { root ->
                            overrides.add(
                                CatalogRule(
                                    node = root,
                                    excluded = false,
                                    mode = selectedMode,
                                    online = true,
                                    private = false,
                                    recursive = recursive,
                                ),
                            )
                        }
                    }
                    val groups: List<Pair<String, List<CatalogNode>>> = if (separate) {
                        selectedRules.map { it.node.name to listOf(it.node) }
                    } else {
                        listOf(trimmed to roots.toList())
                    }
                    busy = true
                    error = null
                    scope.launch {
                        var first = 0L
                        var failure: String? = null
                        try {
                            for ((groupName, groupRoots) in groups) {
                                val groupRules = if (separate) {
                                    overrides.filter { rule -> rule.node.key == groupRoots.first().key }
                                } else overrides.toList()
                                val id = repo.catalog.create(
                                    name = groupName,
                                    mode = selectedMode,
                                    roots = groupRoots,
                                    online = allow,
                                    rules = groupRules,
                                )
                                if (first == 0L) first = id
                                repo.catalog.scan(id, initial = true)
                            }
                        } catch (err: Exception) {
                            failure = err.message ?: "创建失败"
                        }
                        busy = false
                        if (failure != null) {
                            error = failure
                            return@launch
                        }
                        if (scrapeAfter && allow && first > 0) {
                            runCatching { repo.catalog.scrape(first, "missing") }
                        }
                        DvToasts.show("已创建并开始扫描")
                        onCreated(first)
                    }
                },
            )
        }
    }
    if (pickingRoot) {
        CloudDirectoryPickerDialog(
            repo = repo,
            title = "添加来源目录",
            onPick = { node ->
                if (roots.none { it.key == node.key }) roots.add(node)
                pickingRoot = false
            },
            onDismiss = { pickingRoot = false },
        )
    }
}

/** 管理快捷文件夹：改名 / 上移 / 下移 / 隐藏 / 重新绑定 / 取消固定。 */
@Composable
fun CloudShortcutManagerDialog(
    repo: DvRepository,
    shortcuts: List<CatalogShortcut>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val allowedSources = remember(repo.configs) {
        repo.configs.filter { it.kind == "p115" || it.kind == "quark" }.map { it.id }.toSet()
    }
    var items by remember(shortcuts, allowedSources) {
        mutableStateOf(shortcuts.filter { it.node.source in allowedSources })
    }
    var error by remember { mutableStateOf<String?>(null) }
    var rename by remember { mutableStateOf<CatalogShortcut?>(null) }
    var renameText by remember { mutableStateOf("") }
    var rebind by remember { mutableStateOf<CatalogShortcut?>(null) }
    var confirmRemove by remember { mutableStateOf<CatalogShortcut?>(null) }

    suspend fun reload() {
        runCatchingNoCancellation { repo.catalog.home().shortcuts }
            .onSuccess { items = it.filter { shortcut -> shortcut.node.source in allowedSources }; onChanged() }
            .onFailure { error = it.message }
    }

    fun act(block: suspend () -> Unit) {
        scope.launch {
            error = null
            runCatchingNoCancellation { block() }
                .onFailure { error = it.message }
            reload()
        }
    }

    CloudSheet(title = "管理快捷文件夹", onDismiss = onDismiss) {
        if (items.isEmpty()) CloudNotice("还没有固定任何文件夹")
        items.forEach { item ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt).padding(10.dp),
            ) {
                Text(
                    item.name.ifBlank { item.node.name },
                    style = DvType.CardTitle,
                    color = if (item.hidden) p.faint else p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${repo.configs.firstOrNull { it.id == item.node.source }?.name ?: item.node.source} / ${item.node.name}",
                    style = DvType.Micro,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CloudButton("改名", onClick = {
                        rename = item
                        renameText = item.name
                    })
                    CloudButton("上移", onClick = { act { repo.catalog.shortcut(item.id, "up") } })
                    CloudButton("下移", onClick = { act { repo.catalog.shortcut(item.id, "down") } })
                    CloudButton(if (item.hidden) "显示" else "隐藏", onClick = {
                        act { repo.catalog.shortcut(item.id, if (item.hidden) "show" else "hide") }
                    })
                    CloudButton("重新绑定…", onClick = { rebind = item })
                    CloudButton("取消固定", onClick = { confirmRemove = item })
                }
            }
        }
        error?.let { Text("操作失败：$it", style = DvType.Micro, color = p.danger) }
    }

    rename?.let { item ->
        AlertDialog(
            onDismissRequest = { rename = null },
            containerColor = p.surface,
            title = { Text("重命名快捷文件夹", style = DvType.SectionTitle, color = p.text) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("名称", style = DvType.Micro) },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val next = item
                    rename = null
                    act { repo.catalog.shortcut(next.id, "rename", name = renameText) }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { rename = null }) { Text("取消") } },
        )
    }

    confirmRemove?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            containerColor = p.surface,
            title = { Text("取消固定「${item.name}」？", style = DvType.SectionTitle, color = p.text) },
            text = { Text("只会移除首页快捷入口，不删除网盘文件。", style = DvType.Caption, color = p.muted) },
            confirmButton = {
                TextButton(onClick = {
                    val target = item
                    confirmRemove = null
                    act { repo.catalog.shortcut(target.id, "remove") }
                }) { Text("移除", color = p.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("取消") } },
        )
    }

    rebind?.let { item ->
        CloudDirectoryPickerDialog(
            repo = repo,
            title = "重新绑定「${item.name}」",
            onlySource = item.node.source,
            onPick = { node ->
                val target = item
                rebind = null
                act { repo.catalog.shortcut(target.id, "rebind", node = node) }
            },
            onDismiss = { rebind = null },
        )
    }
}

/** 选择刮削方式（missing / retry / update / posters / force）。 */
@Composable
fun CloudScrapeModeDialog(
    repo: DvRepository,
    libraryId: Long,
    node: CatalogNode? = null,
    onDismiss: () -> Unit,
    onStarted: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var confirmForce by remember { mutableStateOf(false) }
    val modes = listOf(
        Triple("missing", "补充缺失的资料和海报", "只处理还没有资料或海报的作品"),
        Triple("retry", "仅重试失败项", "重新尝试上次刮削失败的项目"),
        Triple("update", "更新全部资料", "重新获取所有作品的资料和海报"),
        Triple("posters", "仅刷新海报", "只更新海报，不修改文字资料"),
        Triple("force", "强制重新识别并刮削", "重新匹配未锁定作品；保留锁定的匹配和海报"),
    )
    fun start(mode: String) {
        error = null
        scope.launch {
            runCatchingNoCancellation { repo.catalog.scrape(libraryId, mode, node) }
                .onSuccess {
                    DvToasts.show("已开始刮削")
                    onStarted()
                }
                .onFailure { error = it.message }
        }
    }
    CloudSheet(title = if (node == null) "刮削媒体库" else "刮削目录", onDismiss = onDismiss) {
        Text(
            if (node == null) "整个媒体库" else node.name,
            style = DvType.CardTitle,
            color = p.text,
        )
        Text(
            "仅处理已索引的视频，不重新扫描目录；按偏好读取网盘 NFO 和海报，不读取视频。",
            style = DvType.Micro,
            color = p.faint,
        )
        modes.forEach { (mode, title, desc) ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt)
                    .clickableNoRipple {
                        if (mode == "force") confirmForce = true else start(mode)
                    }.padding(12.dp),
            ) {
                Text(title, style = DvType.Body, fontWeight = FontWeight.SemiBold, color = p.text)
                Text(desc, style = DvType.Micro, color = p.muted)
            }
        }
        error?.let { Text("刮削失败：$it", style = DvType.Micro, color = p.danger) }
    }
    if (confirmForce) {
        AlertDialog(
            onDismissRequest = { confirmForce = false },
            containerColor = p.surface,
            title = { Text("强制刮削", style = DvType.SectionTitle, color = p.text) },
            text = { Text("将重新匹配未锁定的作品，保留锁定的匹配和海报。继续吗？", style = DvType.Caption, color = p.muted) },
            confirmButton = {
                TextButton(onClick = {
                    confirmForce = false
                    start("force")
                }) { Text("继续") }
            },
            dismissButton = { TextButton(onClick = { confirmForce = false }) { Text("取消") } },
        )
    }
}

/**
 * 单行下拉选择（刮削偏好字段）：行标题跟设置行基线 15sp Medium，
 * 下拉控件走控制档——字 13.5sp（[DvType.Control]）、圆角 [DvRadius.Control] 9、
 * 箭头 12dp（行内图标档）；同页同类选择器同宽（0.58 权重）。
 */
@Composable
private fun ChoiceRow(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    onChange: (String) -> Unit,
) {
    val p = DvTheme.palette
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = DvType.Body, fontWeight = FontWeight.Medium, color = p.text, modifier = Modifier.weight(0.42f))
        Box(Modifier.weight(0.58f)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt)
                    .clickableNoRipple { open = true }.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    options.firstOrNull { it.first == value }?.second ?: value,
                    style = DvType.Control,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                DvGlyph(DvGlyph.ChevronDown, tint = p.muted, sizeDp = 12)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = p.surface) {
                options.forEach { (key, text) ->
                    DropdownMenuItem(
                        text = { Text(text, style = DvType.Control, color = if (key == value) p.accentInk else p.text) },
                        onClick = { open = false; onChange(key) },
                    )
                }
            }
        }
    }
}

/** 开关行：行标题 15sp Medium + 胶囊开关，和设置页 [com.dvplayer.ui.phone.screens.DvToggle] 行同规格。 */
@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = DvType.Body, fontWeight = FontWeight.Medium, color = p.text, modifier = Modifier.weight(1f))
        DvToggle(checked, onChange)
    }
}

/**
 * 刮削偏好编辑（全局或单库）。`data` 为 null 时编辑全局 ScrapePrefs；
 * 传入库 preferences 时额外显示联网 / 继承开关。
 */
@Composable
fun CloudScrapePreferencesEditor(
    repo: DvRepository,
    libraryId: Long? = null,
    data: CatalogPreferences? = null,
    onSaved: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val initial = if (libraryId == null) repo.scrapePrefs.prefs else (data?.prefs ?: JsonObject(emptyMap()))
    fun flag(key: String) = (initial[key] as? JsonPrimitive)?.booleanOrNull ?: true
    fun text(key: String) = ScrapePrefs.text(initial, key)
    var autoNew by remember(initial) { mutableStateOf(flag("autoNew")) }
    var autoAdded by remember(initial) { mutableStateOf(flag("autoAdded")) }
    var read by remember(initial) { mutableStateOf(text("read")) }
    var skipLocked by remember(initial) { mutableStateOf(flag("skipLocked")) }
    var nfo by remember(initial) { mutableStateOf(flag("nfo")) }
    var localPoster by remember(initial) { mutableStateOf(flag("localPoster")) }
    var language by remember(initial) { mutableStateOf(text("language")) }
    var posterLanguage by remember(initial) { mutableStateOf(text("posterLanguage")) }
    var fallback by remember(initial) { mutableStateOf(text("fallback")) }
    var last by remember(initial) { mutableStateOf(text("last")) }
    var movieSize by remember(initial) { mutableStateOf(text("movieSize")) }
    var tvSize by remember(initial) { mutableStateOf(text("tvSize")) }
    var backdropSize by remember(initial) { mutableStateOf(text("backdropSize")) }
    var stillSize by remember(initial) { mutableStateOf(text("stillSize")) }
    var inherit by remember(data) { mutableStateOf(data?.inherit ?: true) }
    var online by remember(data) { mutableStateOf(data?.online ?: true) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun prefsJson(): JsonObject = ScrapePrefs.build(
        autoNew = autoNew,
        autoAdded = autoAdded,
        read = read,
        skipLocked = skipLocked,
        nfo = nfo,
        localPoster = localPoster,
        language = language,
        posterLanguage = posterLanguage,
        fallback = fallback,
        last = last,
        movieSize = movieSize,
        tvSize = tvSize,
        backdropSize = backdropSize,
        stillSize = stillSize,
    )

    Column(Modifier.fillMaxWidth()) {
        if (libraryId != null && data != null) {
            ScrapeGroup("本库覆盖") {
                SwitchRow(
                    label = if (data.home) "家庭视频不启用联网刮削" else "允许这个库自动联网刮削",
                    checked = if (data.home) false else online,
                    onChange = { if (!data.home) online = it },
                )
                SettingDivider()
                SwitchRow("使用全局偏好（继承）", inherit, onChange = { inherit = it })
            }
            Spacer(Modifier.height(12.dp))
        }
        if (libraryId == null || !inherit) {
            ScrapeGroup("自动刮削") {
                if (libraryId == null) {
                    SwitchRow("新建库时默认勾选联网刮削", autoNew, onChange = { autoNew = it })
                    SettingDivider()
                }
                SwitchRow("扫描后自动补充新增资源的资料", autoAdded, onChange = { autoAdded = it })
            }
            Spacer(Modifier.height(12.dp))
            ScrapeGroup("刮削优先级") {
                ChoiceRow(
                    "保存资料范围",
                    read,
                    listOf("low" to "只记身份，打开时再取详情", "full" to "扫描时取详情、海报和剧照"),
                ) { read = it }
                SettingDivider()
                SwitchRow("优先读取网盘同目录 NFO", nfo, onChange = { nfo = it })
                SettingDivider()
                SwitchRow("优先使用同目录海报", localPoster, onChange = { localPoster = it })
                SettingDivider()
                SwitchRow("批量刮削跳过已锁定匹配", skipLocked, onChange = { skipLocked = it })
            }
            Spacer(Modifier.height(12.dp))
            ScrapeGroup("标题和语言") {
                ChoiceRow(
                    "标题和简介",
                    language,
                    listOf("zh-CN" to "简体中文", "zh-TW" to "繁体中文", "en-US" to "英语", "ja-JP" to "日语", "ko-KR" to "韩语"),
                ) { language = it }
                SettingDivider()
                val languages = listOf("zh" to "中文", "en" to "英语", "ja" to "日语", "ko" to "韩语", "original" to "作品原语言", "any" to "不限语言")
                ChoiceRow("首选海报", posterLanguage, languages) { posterLanguage = it }
                SettingDivider()
                ChoiceRow("备用海报", fallback, languages) { fallback = it }
                SettingDivider()
                ChoiceRow(
                    "均无匹配时",
                    last,
                    listOf("original" to "优先作品原语言", "any" to "不限语言"),
                ) { last = it }
            }
            Spacer(Modifier.height(12.dp))
            ScrapeGroup("图片质量") {
                val posterSizes = listOf("w342" to "省流 · 342 px", "w500" to "标准 · 500 px", "w780" to "高清 · 780 px", "original" to "原图")
                ChoiceRow("电影海报", movieSize, posterSizes) { movieSize = it }
                SettingDivider()
                ChoiceRow("剧集海报", tvSize, posterSizes) { tvSize = it }
                SettingDivider()
                ChoiceRow(
                    "背景图",
                    backdropSize,
                    listOf("w780" to "780 px", "w1280" to "1280 px", "original" to "原图"),
                ) { backdropSize = it }
                SettingDivider()
                ChoiceRow(
                    "分集缩略图",
                    stillSize,
                    listOf("w185" to "185 px", "w300" to "300 px", "original" to "原图"),
                ) { stillSize = it }
                Text(
                    "图片宽度取决于原图，偏好在下次刮削时生效。",
                    style = DvType.Caption,
                    color = p.faint,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        error?.let {
            Text(
                "保存失败：$it",
                style = DvType.Micro,
                color = p.danger,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
            CloudButton(
                text = if (busy) "保存中…" else "保存",
                primary = true,
                enabled = !busy,
                large = true,
                onClick = {
                    if (busy) return@CloudButton
                    busy = true
                    error = null
                    scope.launch {
                        runCatchingNoCancellation {
                            if (libraryId == null) {
                                repo.scrapePrefs.update(prefsJson())
                                repo.notifyLocalCatalogChange()
                            } else {
                                repo.catalog.savePreferences(
                                    id = libraryId,
                                    online = online,
                                    inherit = inherit,
                                    prefs = prefsJson(),
                                )
                            }
                        }.onSuccess {
                            busy = false
                            DvToasts.show("已保存")
                            onSaved()
                        }.onFailure {
                            busy = false
                            error = it.message
                        }
                    }
                },
            )
        }
    }
}

/**
 * 刮削设置分组卡：组题在卡外 + [CardBox] 卡（内衬横 12 [DvSpace.CardPad]），
 * 跟设置主页「分组标题卡外 + 卡片装行」同构；编辑器共享弹窗（媒体库刮削设置）
 * 也走同一形态，平铺问题由此收口。
 */
@Composable
private fun ScrapeGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        GroupTitle(title)
        Spacer(Modifier.height(8.dp))
        CardBox {
            Column(Modifier.padding(horizontal = DvSpace.CardPad, vertical = 12.dp)) {
                content()
            }
        }
    }
}

/** 媒体库刮削设置弹窗。 */
@Composable
fun CloudLibraryScrapePrefsDialog(
    repo: DvRepository,
    libraryId: Long,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<CatalogPreferences?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(libraryId) {
        runCatchingNoCancellation { repo.catalog.preferences(libraryId) }
            .onSuccess { data = it }
            .onFailure { error = it.message }
    }
    CloudSheet(title = "媒体库刮削设置", onDismiss = onDismiss) {
        val loaded = data
        if (loaded == null) {
            if (error != null) CloudNotice("读取失败：$error", error = true) else CloudNotice("正在读取…")
        } else {
            CloudScrapePreferencesEditor(
                repo = repo,
                libraryId = libraryId,
                data = loaded,
                onSaved = { onSaved() },
            )
        }
    }
}

/** 手动匹配 / 海报选择弹窗。 */
@Composable
fun CloudMatchDialog(
    repo: DvRepository,
    libraryId: Long,
    row: CatalogListRow,
    postersOnly: Boolean,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val multiple = row.count > 1
    var kindTv by remember { mutableStateOf(row.kind == "tv") }
    var title by remember { mutableStateOf(row.title.ifBlank { row.node.name }) }
    var year by remember { mutableStateOf(row.year?.toString() ?: "") }
    var tmdbText by remember { mutableStateOf(row.matchedId?.toString() ?: "") }
    var candidates by remember { mutableStateOf<List<CatalogCandidate>>(emptyList()) }
    var chosen by remember { mutableStateOf<CatalogCandidate?>(null) }
    var chosenOpenTmdb by remember { mutableStateOf<Long?>(null) }
    var imagePath by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(if (postersOnly) "输入 TMDB ID 后查询海报。" else "输入片名搜索，或填写 TMDB ID。") }
    var statusError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var wholeGroup by remember { mutableStateOf(multiple) }
    var lockMatch by remember { mutableStateOf(true) }
    var artwork by remember { mutableStateOf(true) }

    fun kind(): String = if (kindTv) "tv" else "movie"

    suspend fun previewPath(path: String) {
        if (path.isBlank()) { imagePath = ""; return }
        runCatchingNoCancellation { repo.catalog.preview(libraryId, row.asset, path) }
            .onSuccess { imagePath = it }
            .onFailure { imagePath = "" }
    }

    fun search() {
        if (busy) return
        val rawTmdb = tmdbText.trim()
        val tmdb = if (rawTmdb.isNotEmpty()) rawTmdb.toLongOrNull()?.takeIf { it > 0 } else null
        if (rawTmdb.isNotEmpty() && tmdb == null) {
            status = "TMDB ID 必须是正整数"; statusError = true; return
        }
        if (postersOnly && tmdb == null) {
            status = "请先匹配作品，或填写 TMDB ID"; statusError = true; return
        }
        busy = true
        status = "正在查询 TMDB…"
        statusError = false
        scope.launch {
            runCatchingNoCancellation {
                if (postersOnly) {
                    repo.catalog.posters(libraryId, row.asset, kind(), tmdb!!)
                } else {
                    repo.catalog.searchTmdb(
                        id = libraryId,
                        asset = row.asset,
                        kind = kind(),
                        tmdb = tmdb,
                        title = title.trim(),
                        year = year.trim().ifEmpty { null },
                    )
                }
            }.onSuccess { list ->
                candidates = list
                chosen = null
                chosenOpenTmdb = null
                imagePath = ""
                status = "匹配结果 · ${list.size} 项"
                statusError = false
            }.onFailure {
                candidates = emptyList()
                status = it.message ?: "查询失败"
                statusError = true
            }
            busy = false
        }
    }

    fun apply(unlock: Boolean = false) {
        if (busy) return
        val selected = chosen
        val posterPath = selected?.path?.takeIf { it.isNotBlank() }
        val tmdb = when {
            postersOnly -> selected?.id?.takeIf { it > 0 } ?: tmdbText.trim().toLongOrNull() ?: chosenOpenTmdb
            selected?.id?.takeIf { it > 0 } != null -> selected!!.id
            else -> chosenOpenTmdb ?: tmdbText.trim().toLongOrNull()
        }
        if (!unlock && tmdb == null) {
            status = if (postersOnly) "请选择一张海报或填写 TMDB ID" else "请选择匹配结果"
            statusError = true; return
        }
        if (!unlock && postersOnly && posterPath == null) {
            status = "请先选择一张海报"
            statusError = true; return
        }
        busy = true
        scope.launch {
            runCatchingNoCancellation {
                if (postersOnly) {
                    repo.catalog.applyPoster(
                        id = libraryId,
                        asset = row.asset,
                        revision = row.revision,
                        kind = kind(),
                        tmdb = tmdb,
                        path = if (unlock) null else posterPath,
                        wholeGroup = wholeGroup,
                    )
                } else {
                    repo.catalog.applyMatch(
                        id = libraryId,
                        asset = row.asset,
                        revision = row.revision,
                        kind = kind(),
                        tmdb = tmdb!!,
                        artwork = artwork,
                        lockMatch = lockMatch,
                        wholeGroup = wholeGroup,
                    )
                }
            }.onSuccess {
                busy = false
                DvToasts.show(if (postersOnly) "海报已更新" else "匹配已保存")
                onDone()
            }.onFailure {
                busy = false
                status = it.message ?: "保存失败"
                statusError = true
            }
        }
    }

    CloudSheet(title = if (postersOnly) "更换海报" else "匹配影片", onDismiss = onDismiss) {
        Text("原始文件", style = DvType.Micro, color = p.muted)
        Text(row.node.name, style = DvType.Caption, color = p.subtle)
        if (postersOnly) {
            OutlinedTextField(
                value = tmdbText,
                onValueChange = { tmdbText = it; chosen = null; chosenOpenTmdb = null },
                label = { Text("TMDB ID", style = DvType.Micro) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it; candidates = emptyList(); chosen = null },
                label = { Text("片名 / 关键词", style = DvType.Micro) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CloudButton(if (kindTv) "剧集" else "电影", onClick = { kindTv = !kindTv; candidates = emptyList() })
                OutlinedTextField(
                    value = year,
                    onValueChange = { year = it },
                    label = { Text("年份", style = DvType.Micro) },
                    singleLine = true,
                    modifier = Modifier.weight(0.4f),
                )
                OutlinedTextField(
                    value = tmdbText,
                    onValueChange = { tmdbText = it; candidates = emptyList() },
                    label = { Text("TMDB ID", style = DvType.Micro) },
                    singleLine = true,
                    modifier = Modifier.weight(0.6f),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CloudButton(if (busy) "查询中…" else if (postersOnly) "查询海报" else "搜索", primary = true, enabled = !busy, onClick = { search() })
            Text(status, style = DvType.Micro, color = if (statusError) p.danger else p.muted)
        }
        if (imagePath.isNotBlank()) {
            CloudArt(imagePath, Modifier.fillMaxWidth().height(190.dp), targetWidth = 360)
        }
        if (row.matchedId != null && !postersOnly) {
            Text("当前 TMDB：${row.matchedId}", style = DvType.Micro, color = p.faint)
        }
        candidates.forEach { hit ->
            val selected = if (postersOnly) chosen?.path == hit.path else chosen?.id == hit.id
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .background(if (selected) p.accentSoft else p.surfaceAlt)
                    .clickableNoRipple {
                        chosen = hit
                        chosenOpenTmdb = hit.id.takeIf { it > 0 } ?: chosenOpenTmdb
                        if (postersOnly && hit.id > 0) tmdbText = hit.id.toString()
                        val path = if (postersOnly) hit.path else hit.posterPath
                        scope.launch { previewPath(path) }
                    }
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (postersOnly) {
                        val lang = when (hit.language) {
                            "zh" -> "中文"; "en" -> "英语"; "ja" -> "日语"; "" -> "无语言标记"; else -> hit.language
                        }
                        "$lang · ${hit.width ?: "?"} × ${hit.height ?: "?"} px"
                    } else {
                        buildString {
                            append(hit.title.ifBlank { "未命名" })
                            if (hit.year != null) append(" (${hit.year})")
                            if (hit.rating != null) append(" · %.1f 分".format(hit.rating))
                            if (hit.id > 0) append(" · TMDB ${hit.id}")
                        }
                    },
                    style = DvType.Caption,
                    color = if (selected) p.accentInk else p.text,
                    modifier = Modifier.weight(1f),
                )
                if (selected) DvGlyph(DvGlyph.CheckCircle, tint = p.accentInk, sizeDp = 16)
            }
        }
        if (candidates.isEmpty() && status.contains("结果")) CloudNotice("没有找到匹配结果")
        if (multiple) {
            SwitchRow(
                label = if (kindTv) "应用到整部剧" else "应用到所有版本",
                checked = wholeGroup,
                onChange = { wholeGroup = it },
            )
        }
        if (!postersOnly) {
            SwitchRow("锁定匹配结果", lockMatch, onChange = { lockMatch = it })
            SwitchRow("同时更新海报和背景图", artwork, onChange = { artwork = it })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (postersOnly && row.posterLocked) {
                CloudButton("解除海报锁定", enabled = !busy, onClick = { apply(unlock = true) })
            }
            Spacer(Modifier.weight(1f))
            CloudButton("取消", onClick = onDismiss)
            CloudButton(
                text = if (postersOnly) "使用并锁定海报" else "确认匹配",
                primary = true,
                enabled = !busy && if (postersOnly) {
                    chosen?.path?.isNotBlank() == true
                } else {
                    chosen != null || tmdbText.trim().toLongOrNull()?.let { it > 0 } == true
                },
                onClick = { apply() },
            )
        }
    }
}

/** 本地修正（不联网）：片名 / 类型 / TMDB ID + 恢复自动识别。 */
@Composable
fun CloudLocalFixDialog(
    repo: DvRepository,
    libraryId: Long,
    row: CatalogListRow,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var name by remember(row) { mutableStateOf(row.title.ifBlank { row.node.name }) }
    var kind by remember(row) { mutableStateOf(row.kind.takeIf { it in setOf("movie", "tv", "home", "unknown") } ?: "movie") }
    var tmdbText by remember(row) { mutableStateOf(row.tmdb?.toString() ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    CloudSheet(title = "本地修正", onDismiss = onDismiss) {
        Text("原始文件", style = DvType.Micro, color = p.muted)
        Text(row.node.name, style = DvType.Caption, color = p.subtle)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("片名", style = DvType.Micro) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("movie" to "电影", "tv" to "剧集", "home" to "家庭视频", "unknown" to "未识别").forEach { (key, label) ->
                CloudButton(label, primary = kind == key, onClick = { kind = key; if (key !in setOf("movie", "tv")) tmdbText = "" })
            }
        }
        if (kind in setOf("movie", "tv")) {
            OutlinedTextField(
                value = tmdbText,
                onValueChange = { tmdbText = it },
                label = { Text("TMDB ID（可选，仅用于本库分组，不联网）", style = DvType.Micro) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Text("只修改本库的这个文件，不改网盘文件名。", style = DvType.Micro, color = p.faint)
        error?.let { Text("保存失败：$it", style = DvType.Micro, color = p.danger) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (row.locked) {
                CloudButton("恢复自动识别", enabled = !busy, onClick = {
                    if (busy) return@CloudButton
                    busy = true
                    scope.launch {
                        runCatchingNoCancellation { repo.catalog.unlock(libraryId, row.asset, row.revision) }
                            .onSuccess { busy = false; onDone() }
                            .onFailure { busy = false; error = it.message }
                    }
                })
            }
            Spacer(Modifier.weight(1f))
            CloudButton("取消", onClick = onDismiss)
            CloudButton("保存并锁定", primary = true, enabled = !busy, onClick = {
                if (busy) return@CloudButton
                val tmdb = if (kind in setOf("movie", "tv") && tmdbText.trim().isNotEmpty()) {
                    tmdbText.trim().toLongOrNull()?.takeIf { it > 0 } ?: run {
                        error = "TMDB ID 必须是正整数"; return@CloudButton
                    }
                } else null
                busy = true
                error = null
                scope.launch {
                    runCatchingNoCancellation {
                        repo.catalog.match(libraryId, row.asset, row.revision, name, kind, tmdb)
                    }.onSuccess { busy = false; onDone() }
                        .onFailure { busy = false; error = it.message }
                }
            })
        }
    }
}

/** 多选目录后添加到已有媒体库。 */
@Composable
fun CloudAddToLibraryDialog(
    repo: DvRepository,
    nodes: List<CatalogNode>,
    libraries: List<CatalogLibrary>,
    onDismiss: () -> Unit,
    onDone: (Long) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    CloudSheet(title = "添加到已有媒体库", onDismiss = onDismiss) {
        Text("已选 ${nodes.size} 个目录；绑定后将重新扫描该库。", style = DvType.Micro, color = p.faint)
        libraries.forEach { lib ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control)).background(p.surfaceAlt)
                    .clickableNoRipple {
                        if (busy) return@clickableNoRipple
                        busy = true
                        error = null
                        scope.launch {
                            val failure = runCatchingNoCancellation {
                                nodes.forEach { node -> repo.catalog.bind(lib.id, node) }
                                repo.catalog.scan(lib.id)
                            }.exceptionOrNull()
                            busy = false
                            if (failure != null) error = failure.message else onDone(lib.id)
                        }
                    }.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(lib.name, style = DvType.Body, color = p.text)
                    Text("${lib.count} 部作品 · ${lib.mode}", style = DvType.Micro, color = p.faint)
                }
                DvGlyph(DvGlyph.ChevronRight, tint = p.muted, sizeDp = 14)
            }
        }
        if (libraries.isEmpty()) CloudNotice("还没有媒体库，请先创建")
        error?.let { Text("添加失败：$it", style = DvType.Micro, color = p.danger) }
    }
}
