package com.dvplayer.ui.tv

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CatalogCandidate
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogListRow
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogPreferences
import com.dvplayer.core.CatalogRule
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.data.ScrapePrefs
import com.dvplayer.data.sourceKindLabel
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** 云盘弹层 / 列表共用的可聚焦行：DPAD 焦点环 + 选中态 + 禁用态。 */
@Composable
internal fun TvCloudRow(
    title: String,
    subtitle: String? = null,
    trailing: String? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    color: Color? = null,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .background(if (focused) palette.glass else Color.Transparent, shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                color = when {
                    !enabled -> palette.faint
                    color != null -> color
                    selected -> palette.accentInk
                    else -> palette.text
                },
                fontSize = 14.sp,
                fontWeight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (trailing != null || selected) {
                Spacer(Modifier.width(8.dp))
                Text(
                    trailing ?: "已选",
                    color = if (selected) palette.accentInk else palette.faint,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        }
        if (subtitle != null) {
            Spacer(Modifier.height(3.dp))
            Text(
                subtitle,
                color = palette.faint,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 刮削方式弹层（missing / retry / update / posters / force）。 */
@Composable
internal fun TvCloudScrapeModeDialog(
    title: String,
    nodeName: String?,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    val modes = listOf(
        Triple("missing", "补充缺失的资料和海报", "只处理还没有资料或海报的作品"),
        Triple("retry", "仅重试失败项", "重新尝试上次刮削失败的项目"),
        Triple("update", "更新全部资料", "重新获取所有作品的资料和海报"),
        Triple("posters", "仅刷新海报", "只更新海报，不修改文字资料"),
        Triple("force", "强制重新识别并刮削", "重新匹配未锁定作品；保留锁定的匹配和海报"),
    )
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(title, color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            if (nodeName != null) {
                Spacer(Modifier.height(4.dp))
                Text(nodeName, color = palette.faint, fontSize = 12.sp)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "仅处理已索引的视频，不重新扫描目录；不读取视频文件。",
                color = palette.faint,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            modes.forEach { (mode, label, desc) ->
                TvCloudRow(title = label, subtitle = desc, onClick = { onPick(mode) })
            }
            Spacer(Modifier.height(10.dp))
            TvDialogButton("取消", onClick = onDismiss)
        }
    }
}

/** 媒体库选择弹层（把目录添加到已有库）。 */
@Composable
internal fun TvCloudLibraryPickerDialog(
    libraries: List<CatalogLibrary>,
    onPick: (CatalogLibrary) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 480.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text("添加到已有媒体库", color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            if (libraries.isEmpty()) {
                Text("还没有可用的媒体库，请先新建。", color = palette.faint, fontSize = 13.sp)
            } else {
                libraries.forEach { lib ->
                    TvCloudRow(
                        title = lib.name,
                        subtitle = "${lib.count} 个视频 · ${lib.roots.size} 个来源目录",
                        onClick = { onPick(lib) },
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            TvDialogButton("取消", onClick = onDismiss)
        }
    }
}

/** 目录操作弹层：固定 / 建库 / 加入已有库 / 扫描 / 刮削 / 解绑。 */
@Composable
internal fun TvCloudNodeActionDialog(
    node: CatalogNode,
    libraries: List<CatalogLibrary>,
    onPin: () -> Unit,
    onCreate: () -> Unit,
    onAddToLibrary: (CatalogLibrary) -> Unit,
    onOpenLibrary: (CatalogLibrary) -> Unit,
    onScan: (CatalogLibrary) -> Unit,
    onScrape: (CatalogLibrary) -> Unit,
    onUnbind: (CatalogLibrary) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    val bound = libraries.filter { lib -> lib.roots.any { it.source == node.source && it.raw == node.raw } }
    val addable = libraries.filterNot { lib -> lib.roots.any { it.source == node.source && it.raw == node.raw } }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 540.dp)
                .heightIn(max = 600.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(node.name, color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text("目录操作", color = palette.faint, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            TvCloudRow("固定到首页", "在网盘首页显示这个目录的快捷入口") {
                onPin()
                onDismiss()
            }
            TvCloudRow("用此目录新建媒体库", "创建后立即扫描并建立本地索引") {
                onCreate()
                onDismiss()
            }
            if (addable.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("添加到已有媒体库", color = palette.faint, fontSize = 12.sp)
                addable.forEach { lib ->
                    TvCloudRow(lib.name) {
                        onAddToLibrary(lib)
                        onDismiss()
                    }
                }
            }
            if (bound.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("所属媒体库", color = palette.faint, fontSize = 12.sp)
                bound.forEach { lib ->
                    TvCloudRow("打开媒体库 · ${lib.name}", trailing = "${lib.count}") {
                        onOpenLibrary(lib)
                        onDismiss()
                    }
                    TvCloudRow("扫描此目录", "更新 ${lib.name} 里的这个目录") {
                        onScan(lib)
                        onDismiss()
                    }
                    TvCloudRow("刮削此目录", "按刮削方式处理 ${lib.name} 里的这个目录") {
                        onScrape(lib)
                        onDismiss()
                    }
                    TvCloudRow("从此库解绑", "只移除这个来源目录，不删除媒体库") {
                        onUnbind(lib)
                        onDismiss()
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            TvDialogButton("关闭", onClick = onDismiss)
        }
    }
}

/** 选目录弹层：选网盘账号 → 逐级进入 → 「选择当前目录」。 */
@Composable
internal fun TvCloudDirectoryPickerDialog(
    repo: DvRepository,
    configs: List<SourceConfig>,
    onPick: (CatalogNode) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    val stack = remember { mutableStateListOf<CatalogNode>() }
    var entries by remember { mutableStateOf<List<CatalogNode>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var next by remember { mutableStateOf<Long?>(null) }
    val current = stack.lastOrNull()
    BackHandler(enabled = true) {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else onDismiss()
    }
    LaunchedEffect(current?.key) {
        entries = emptyList()
        next = null
        error = null
        val node = current ?: return@LaunchedEffect
        loading = true
        runCatchingNoCancellation { repo.catalog.page(node, cursor = 0, limit = 100, sort = "name") }
            .onSuccess {
                entries = it.nodes.filter { child -> child.isFolder }
                next = it.next
            }
            .onFailure { error = it.message }
        loading = false
    }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .heightIn(max = 600.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                if (current == null) "选择网盘账号" else "选择目录",
                color = palette.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            if (current == null) {
                configs.forEach { cfg ->
                    TvCloudRow(cfg.name, subtitle = sourceKindLabel(cfg.kind)) {
                        stack.add(CloudNodes.root(cfg))
                    }
                }
                if (configs.isEmpty()) Text("还没有网盘账号", color = palette.faint, fontSize = 13.sp)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TvDialogButton("上一级", onClick = { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) })
                    Spacer(Modifier.width(10.dp))
                    Text(
                        current.name,
                        color = palette.muted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                entries.forEach { node ->
                    TvCloudRow(node.name, subtitle = "文件夹") { stack.add(node) }
                }
                if (loading) Text("正在读取目录…", color = palette.faint, fontSize = 12.sp)
                if (error != null) Text("读取失败：$error", color = palette.danger, fontSize = 12.sp)
                if (!loading && error == null && entries.isEmpty()) {
                    Text("此目录下没有子文件夹", color = palette.faint, fontSize = 12.sp)
                }
                if (next != null) {
                    TvDialogButton("加载下一页", onClick = {
                        val cursor = next ?: return@TvDialogButton
                        scope.launch {
                            loading = true
                            runCatchingNoCancellation {
                                repo.catalog.page(current, cursor = cursor, limit = 100, sort = "name")
                            }.onSuccess {
                                entries = entries + it.nodes.filter { child -> child.isFolder }
                                next = it.next
                            }.onFailure { error = it.message }
                            loading = false
                        }
                    })
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current != null) {
                    TvDialogButton("选择当前目录", color = palette.accentInk, onClick = {
                        onPick(current)
                        onDismiss()
                    })
                }
                TvDialogButton("取消", onClick = onDismiss)
            }
        }
    }
}

private data class TvRuleDraft(
    val node: CatalogNode,
    val include: Boolean = true,
    val mode: String = "inherit",
    val private: Boolean = false,
)

/** 创建媒体库 TV 向导：名称 / 类型 / 多来源目录 / 规则 / 拆库，创建后立即扫描。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvCloudCreateScreen(
    repo: DvRepository,
    initialRoots: List<CatalogNode>,
    configs: List<SourceConfig>,
    onBack: () -> Unit,
    onCreated: (Long) -> Unit,
) {
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    var name by remember(initialRoots) { mutableStateOf(initialRoots.firstOrNull()?.name?.takeIf { it.isNotBlank() && it != "根目录" } ?: "网盘媒体库") }
    var mode by remember { mutableStateOf("auto") }
    var online by remember { mutableStateOf(true) }
    var recursive by remember { mutableStateOf(true) }
    var split by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val roots = remember(initialRoots) { mutableStateListOf<CatalogNode>().also { it.addAll(initialRoots) } }
    val rules = remember { mutableStateMapOf<String, TvRuleDraft>() }
    var ruleCursor by remember { mutableStateOf<Long?>(null) }
    var rulesLoaded by remember { mutableStateOf(false) }
    var loadingRules by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var editingName by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<TvPickerState?>(null) }
    var pickingRoot by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<String?>(null) }
    var rulePicker by remember { mutableStateOf<TvPickerState?>(null) }

    val modes = listOf("auto" to "自动识别", "movie" to "电影", "tv" to "剧集", "anime" to "动漫", "home" to "家庭影音")

    suspend fun loadRules(append: Boolean = false) {
        val root = roots.firstOrNull() ?: return
        val cursor = if (append) ruleCursor ?: return else 0L
        loadingRules = true
        runCatchingNoCancellation { repo.catalog.page(root, cursor = cursor, limit = 100, sort = "name") }
            .onSuccess { page ->
                page.nodes.filter { it.isFolder }.forEach { node ->
                    if (!rules.containsKey(node.key)) rules[node.key] = TvRuleDraft(node)
                }
                ruleCursor = page.next
                rulesLoaded = true
            }
            .onFailure { error = it.message }
        loadingRules = false
    }

    if (editingName) {
        TvInputDialog(
            title = "媒体库名称",
            initial = name,
            onConfirm = {
                name = it.trim()
                editingName = false
            },
            onDismiss = { editingName = false },
            chinese = true,
        )
        return
    }

    if (picker != null) {
        val state = picker!!
        TvPickerDialog(
            title = state.title,
            subtitle = state.subtitle,
            options = state.options,
            selected = state.selected,
            onPick = {
                picker = null
                state.onPick(it)
            },
            onDismiss = { picker = null },
        )
        return
    }

    if (pickingRoot) {
        TvCloudDirectoryPickerDialog(
            repo = repo,
            configs = configs,
            onPick = { node ->
                if (roots.none { it.key == node.key }) roots.add(node)
                rules.clear()
                ruleCursor = null
                rulesLoaded = false
                pickingRoot = false
            },
            onDismiss = { pickingRoot = false },
        )
        return
    }

    val ruleKey = editingRule
    if (ruleKey != null) {
        val draft = rules[ruleKey]
        if (draft == null) {
            editingRule = null
        } else {
            BackHandler(enabled = true) {
                if (rulePicker != null) rulePicker = null else editingRule = null
            }
            if (rulePicker != null) {
                val state = rulePicker!!
                TvPickerDialog(
                    title = state.title,
                    subtitle = state.subtitle,
                    options = state.options,
                    selected = state.selected,
                    onPick = {
                        rulePicker = null
                        state.onPick(it)
                    },
                    onDismiss = { rulePicker = null },
                )
            } else {
                DialogShell {
                    Column(
                        Modifier
                            .widthIn(max = 520.dp)
                            .heightIn(max = 520.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(draft.node.name, color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Text("目录规则", color = palette.faint, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvPill("包含", selected = draft.include, onClick = {
                                rules[ruleKey] = draft.copy(include = true)
                            })
                            TvPill("排除", selected = !draft.include, onClick = {
                                rules[ruleKey] = draft.copy(include = false)
                            })
                        }
                        Spacer(Modifier.height(8.dp))
                        TvDialogButton(
                            "内容类型：" + (modes.firstOrNull { it.first == draft.mode }?.second ?: "继承"),
                            onClick = {
                            rulePicker = TvPickerState(
                                title = "此目录内容类型",
                                subtitle = "继承 = 跟随媒体库类型",
                                options = listOf("继承") + modes.map { it.second },
                                selected = (listOf("inherit") + modes.map { it.first }).indexOf(draft.mode).coerceAtLeast(0),
                                onPick = { index ->
                                    val keys = listOf("inherit") + modes.map { it.first }
                                    rules[ruleKey] = draft.copy(mode = keys.getOrElse(index) { "inherit" })
                                },
                            )
                        })
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvPill("联网刮削", selected = !draft.private, onClick = {
                                rules[ruleKey] = draft.copy(private = false)
                            })
                            TvPill("不联网（隐私目录）", selected = draft.private, onClick = {
                                rules[ruleKey] = draft.copy(private = true)
                            })
                        }
                        Spacer(Modifier.height(12.dp))
                        TvDialogButton("完成", color = palette.accentInk, onClick = { editingRule = null })
                    }
                }
            }
            return
        }
    }

    BackHandler(enabled = true) { onBack() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 30.dp, vertical = 22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(14.dp))
            Text("创建媒体库", color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(8.dp))
        Text("先建立本地索引，再刮削海报；不修改网盘文件。", color = palette.faint, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        TvCloudRow(
            title = "名称：${name.ifBlank { "未填写" }}",
            subtitle = "媒体库显示名称",
            onClick = { editingName = true },
        )
        TvCloudRow(
            title = "内容类型：${modes.firstOrNull { it.first == mode }?.second ?: "自动识别"}",
            subtitle = if (mode == "home") "家庭影音不联网刮削" else "决定条目按电影 / 剧集 / 动漫 / 家庭识别",
            onClick = {
                picker = TvPickerState(
                    title = "内容类型",
                    subtitle = null,
                    options = modes.map { it.second },
                    selected = modes.indexOfFirst { it.first == mode }.coerceAtLeast(0),
                    onPick = { index ->
                        mode = modes[index].first
                        if (mode == "home") online = false
                    },
                )
            },
        )
        TvCloudRow(
            title = "联网刮削",
            subtitle = "只发片名 / 年份 / ID 给 TMDB，不读视频文件",
            trailing = if (online && mode != "home") "开" else "关",
            selected = online && mode != "home",
            enabled = mode != "home",
            onClick = { online = !online },
        )
        Spacer(Modifier.height(8.dp))
        Text("来源目录", color = palette.faint, fontSize = 12.sp)
        roots.forEachIndexed { index, root ->
            val account = configs.firstOrNull { it.id == root.source }?.name
            TvCloudRow(
                title = if (root.itemId == "${root.source}:root") "${account ?: root.source} / 根目录" else "${account ?: root.source} / ${root.name}",
                trailing = if (roots.size > 1) "移除" else null,
                enabled = roots.size > 1,
                onClick = { if (roots.size > 1) roots.removeAt(index) },
            )
        }
        if (!split) {
            TvDialogButton("添加其他目录", onClick = { pickingRoot = true })
        } else {
            Text("拆库时仅保留一个来源目录并勾选要建库的子目录。", color = palette.faint, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        TvCloudRow(
            title = "包含子目录",
            trailing = if (recursive) "开" else "关",
            selected = recursive,
            onClick = { recursive = !recursive },
        )
        TvCloudRow(
            title = "按选中的一级子目录分别建库",
            subtitle = "拆库时仅保留一个来源目录并勾选要建库的子目录",
            trailing = if (split) "开" else "关",
            selected = split,
            onClick = {
                split = !split
                if (split && !rulesLoaded) scope.launch { loadRules(false) }
            },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TvPill("高级选项 / 目录规则", selected = advanced, onClick = {
                advanced = !advanced
                if (advanced && !rulesLoaded) scope.launch { loadRules(false) }
            })
            if (advanced || split) {
                TvPill("刷新子目录", selected = false, onClick = { scope.launch { loadRules(false) } })
            }
        }
        if (advanced || split) {
            Text("目录规则：包含/排除、类型覆盖、不联网；拆库时仅为包含项建库。", color = palette.faint, fontSize = 12.sp)
            rules.values.sortedBy { it.node.name.lowercase() }.forEach { rule ->
                TvCloudRow(
                    title = rule.node.name,
                    subtitle = buildString {
                        append(if (rule.include) "包含" else "排除")
                        append(" · ")
                        append(modes.firstOrNull { it.first == rule.mode }?.second ?: "继承类型")
                        append(" · ")
                        append(if (rule.private) "不联网" else "联网")
                    },
                    trailing = if (rule.include) "已选" else null,
                    selected = rule.include,
                    onClick = { editingRule = rule.node.key },
                )
            }
            if (loadingRules) Text("正在读取子目录…", color = palette.faint, fontSize = 12.sp)
            if (ruleCursor != null) {
                TvDialogButton("继续读取子目录", onClick = { scope.launch { loadRules(true) } })
            }
            if (rulesLoaded && rules.isEmpty()) {
                Text("此目录下没有子文件夹", color = palette.faint, fontSize = 12.sp)
            }
        }
        if (error != null) {
            Spacer(Modifier.height(6.dp))
            Text("创建失败：$error", color = palette.danger, fontSize = 13.sp)
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvDialogButton("取消", onClick = onBack)
            TvDialogButton(
                text = if (busy) "正在创建…" else "创建并扫描",
                color = palette.accentInk,
                onClick = {
                    if (busy) return@TvDialogButton
                    val trimmed = name.trim()
                    if (trimmed.isEmpty()) { error = "请填写媒体库名称"; return@TvDialogButton }
                    if (roots.isEmpty()) { error = "请选择来源目录"; return@TvDialogButton }
                    val selectedRules = rules.values.filter { it.include }
                    if (split && (roots.size != 1 || selectedRules.isEmpty())) {
                        error = "拆库时请保留一个来源目录，并读取、勾选要建库的子目录"
                        return@TvDialogButton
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
                            recursive = if (split) recursive else true,
                        )
                    }.toMutableList()
                    if (!split) {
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
                    val groups: List<Pair<String, List<CatalogNode>>> = if (split) {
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
                                val groupRules = if (split) {
                                    val key = groupRoots.first().key
                                    overrides.filter { it.node.key == key }
                                } else {
                                    overrides.toList()
                                }
                                val id = repo.catalog.create(
                                    name = groupName,
                                    mode = selectedMode,
                                    roots = groupRoots,
                                    online = allow,
                                    rules = groupRules,
                                )
                                repo.catalog.scan(id)
                                if (first == 0L) first = id
                            }
                        } catch (err: Throwable) {
                            failure = err.message ?: "请重试"
                        }
                        busy = false
                        if (failure != null) {
                            error = failure
                        } else if (first > 0L) {
                            onCreated(first)
                        }
                    }
                },
            )
        }
    }
}

/** 刮削偏好弹层：全局或单个库。TMDB 连接统一在设置里配置。 */
@Composable
internal fun TvCloudScrapePrefsDialog(
    repo: DvRepository,
    libraryId: Long?,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var inherit by remember { mutableStateOf(true) }
    var online by remember { mutableStateOf(false) }
    var raw by remember { mutableStateOf<JsonObject>(repo.scrapePrefs.prefs) }
    var picker by remember { mutableStateOf<TvPickerState?>(null) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(libraryId) {
        if (libraryId != null) {
            runCatchingNoCancellation { repo.catalog.preferences(libraryId) }
                .onSuccess { data: CatalogPreferences ->
                    inherit = data.inherit
                    online = data.online
                    raw = ScrapePrefs.normalize(if (data.inherit) repo.scrapePrefs.prefs else data.prefs)
                }
                .onFailure { error = it.message }
        }
        loading = false
    }

    fun flag(key: String): Boolean = ScrapePrefs.flag(raw, key)
    fun text(key: String): String = ScrapePrefs.text(raw, key)
    fun toggle(key: String): JsonObject = JsonObject(raw + (key to JsonPrimitive(!flag(key))))
    fun setText(key: String, value: String): JsonObject = JsonObject(raw + (key to JsonPrimitive(value)))

    BackHandler(enabled = true) {
        if (picker != null) picker = null else onDismiss()
    }

    if (picker != null) {
        val state = picker!!
        TvPickerDialog(
            title = state.title,
            subtitle = state.subtitle,
            options = state.options,
            selected = state.selected,
            onPick = {
                picker = null
                state.onPick(it)
            },
            onDismiss = { picker = null },
        )
        return
    }

    if (loading) {
        DialogShell {
            Column(Modifier.widthIn(max = 420.dp)) {
                Text(
                    if (libraryId == null) "全局刮削偏好" else "刮削偏好",
                    color = palette.text,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(12.dp))
                Text("正在读取偏好…", color = palette.faint, fontSize = 13.sp)
            }
        }
        return
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 620.dp)
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                if (libraryId == null) "全局刮削偏好" else "刮削偏好",
                color = palette.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "只读取网盘 NFO / 海报等允许的侧车，不读取视频文件。",
                color = palette.faint,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            if (libraryId != null) {
                TvCloudRow(
                    "沿用全局偏好",
                    subtitle = "关闭后为这个库单独保存覆盖值",
                    trailing = if (inherit) "开" else "关",
                    selected = inherit,
                    onClick = { inherit = !inherit },
                )
                TvCloudRow(
                    "联网刮削（此库）",
                    subtitle = "仅电影 / 剧集 / 动漫可用",
                    trailing = if (online) "开" else "关",
                    selected = online,
                    onClick = { online = !online },
                )
            }
            TvCloudRow(
                "读取模式",
                trailing = if (text("read") == "full") "完整" else "省流量",
                onClick = {
                    raw = setText("read", if (text("read") == "full") "low" else "full")
                },
            )
            TvCloudRow("读取 NFO 侧车", trailing = if (flag("nfo")) "开" else "关", selected = flag("nfo")) { raw = toggle("nfo") }
            TvCloudRow("使用目录内本地海报", trailing = if (flag("localPoster")) "开" else "关", selected = flag("localPoster")) { raw = toggle("localPoster") }
            TvCloudRow("跳过已锁定作品", trailing = if (flag("skipLocked")) "开" else "关", selected = flag("skipLocked")) { raw = toggle("skipLocked") }
            TvCloudRow("新增目录自动刮削", trailing = if (flag("autoNew")) "开" else "关", selected = flag("autoNew")) { raw = toggle("autoNew") }
            TvCloudRow("新入库条目自动刮削", trailing = if (flag("autoAdded")) "开" else "关", selected = flag("autoAdded")) { raw = toggle("autoAdded") }

            fun pickText(key: String, label: String, options: List<String>) {
                val currentValue = text(key)
                val all = (if (currentValue !in options) listOf(currentValue) else emptyList()) + options
                picker = TvPickerState(
                    title = label,
                    subtitle = null,
                    options = all,
                    selected = all.indexOf(currentValue).coerceAtLeast(0),
                    onPick = { raw = setText(key, all[it]) },
                )
            }

            TvCloudRow("资料语言", trailing = text("language")) {
                pickText("language", "资料语言", listOf("zh-CN", "zh-TW", "en-US", "ja-JP", "ko-KR"))
            }
            TvCloudRow("海报语言", trailing = text("posterLanguage")) {
                pickText("posterLanguage", "海报语言", listOf("zh", "en", "ja", "ko"))
            }
            TvCloudRow("海报回退语言", trailing = text("fallback")) {
                pickText("fallback", "海报回退语言", listOf("en", "original", "zh"))
            }
            TvCloudRow("无语言海报", trailing = text("last")) {
                pickText("last", "无语言海报", listOf("original", "zh", "en"))
            }
            TvCloudRow("电影海报尺寸", trailing = text("movieSize")) {
                pickText("movieSize", "电影海报尺寸", listOf("w342", "w500", "w780", "w1280", "original"))
            }
            TvCloudRow("剧集海报尺寸", trailing = text("tvSize")) {
                pickText("tvSize", "剧集海报尺寸", listOf("w342", "w500", "w780", "w1280", "original"))
            }
            TvCloudRow("背景图尺寸", trailing = text("backdropSize")) {
                pickText("backdropSize", "背景图尺寸", listOf("w780", "w1280", "original"))
            }
            TvCloudRow("剧照尺寸", trailing = text("stillSize")) {
                pickText("stillSize", "剧照尺寸", listOf("w185", "w300", "w500", "original"))
            }
            if (error != null) {
                Spacer(Modifier.height(6.dp))
                Text("读取失败：$error", color = palette.danger, fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvDialogButton(
                    text = if (saving) "保存中…" else "保存",
                    color = palette.accentInk,
                    onClick = {
                        if (saving) return@TvDialogButton
                        saving = true
                        scope.launch {
                            val failure = runCatching {
                                val normalized = ScrapePrefs.normalize(raw)
                                if (libraryId == null) {
                                    repo.scrapePrefs.update(normalized)
                                } else {
                                    repo.catalog.savePreferences(libraryId, online, inherit, normalized)
                                }
                            }.exceptionOrNull()
                            saving = false
                            if (failure != null) {
                                error = failure.message ?: "请重试"
                            } else {
                                onSaved()
                            }
                        }
                    },
                )
                TvDialogButton("取消", onClick = onDismiss)
            }
        }
    }
}

/** 手动匹配 / 更换海报（TV）：标题 / 年份 / TMDB ID、候选列表、整组作用范围。 */
@Composable
internal fun TvCloudMatchDialog(
    repo: DvRepository,
    libraryId: Long,
    row: CatalogListRow,
    postersOnly: Boolean,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(row.title.ifBlank { row.node.name }) }
    var year by remember { mutableStateOf(row.year?.toString().orEmpty()) }
    var tmdbText by remember { mutableStateOf(row.tmdb?.toString().orEmpty()) }
    var kind by remember { mutableStateOf(if (row.kind == "tv" || row.kind == "series") "tv" else "movie") }
    var wholeGroup by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<CatalogCandidate>>(emptyList()) }
    var chosen by remember { mutableStateOf<CatalogCandidate?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf(if (postersOnly) "输入 TMDB ID 后查询海报。" else "输入片名搜索，或填写 TMDB ID。") }
    var editing by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = true) {
        if (editing != null) editing = null else onDismiss()
    }

    if (editing != null) {
        val field = editing!!
        TvInputDialog(
            title = when (field) {
                "title" -> "片名"
                "year" -> "年份"
                "tmdb" -> "TMDB ID"
                else -> "输入"
            },
            initial = when (field) {
                "title" -> title
                "year" -> year
                else -> tmdbText
            },
            onConfirm = {
                when (field) {
                    "title" -> title = it.trim()
                    "year" -> year = it.filter(Char::isDigit).take(4)
                    else -> tmdbText = it.filter(Char::isDigit)
                }
                editing = null
            },
            onDismiss = { editing = null },
            chinese = field == "title",
        )
        return
    }

    fun search() {
        if (busy) return
        val tmdb = tmdbText.toLongOrNull()
        if (postersOnly && tmdb == null) {
            message = "请输入 TMDB ID"
            return
        }
        busy = true
        message = "查询中…"
        scope.launch {
            runCatchingNoCancellation {
                if (postersOnly) {
                    repo.catalog.posters(libraryId, row.asset, kind, tmdb!!)
                } else {
                    repo.catalog.searchTmdb(
                        id = libraryId,
                        asset = row.asset,
                        kind = kind,
                        tmdb = tmdb,
                        title = title,
                        year = year.takeIf { it.isNotBlank() },
                    )
                }
            }.onSuccess { list ->
                candidates = list
                chosen = null
                message = if (list.isEmpty()) "没有查询到结果" else "共 ${list.size} 个候选"
            }.onFailure { message = "查询失败：${it.message}" }
            busy = false
        }
    }

    fun confirm() {
        if (busy) return
        if (postersOnly) {
            val tmdb = tmdbText.toLongOrNull() ?: chosen?.id?.takeIf { it > 0 } ?: run {
                message = "请输入 TMDB ID 或选择海报"
                return
            }
            val path = chosen?.path
            if (path.isNullOrBlank()) {
                message = "请选择一张海报"
                return
            }
            busy = true
            scope.launch {
                runCatchingNoCancellation {
                    repo.catalog.applyPoster(
                        id = libraryId,
                        asset = row.asset,
                        revision = row.revision,
                        kind = kind,
                        tmdb = tmdb,
                        path = path,
                        wholeGroup = wholeGroup,
                    )
                }.onSuccess {
                    Toast.makeText(context, "海报已更新", Toast.LENGTH_SHORT).show()
                    onDone()
                }.onFailure { message = "保存失败：${it.message}" }
                busy = false
            }
            return
        }
        val candidate = chosen ?: run {
            val tmdb = tmdbText.toLongOrNull()
            if (tmdb == null) {
                message = "请选择匹配结果或填写 TMDB ID"
                return
            }
            CatalogCandidate(id = tmdb, title = title)
        }
        if (candidate.id <= 0) {
            message = "TMDB ID 必须是正整数"
            return
        }
        busy = true
        scope.launch {
            runCatchingNoCancellation {
                repo.catalog.applyMatch(
                    id = libraryId,
                    asset = row.asset,
                    revision = row.revision,
                    kind = kind,
                    tmdb = candidate.id,
                    artwork = true,
                    lockMatch = true,
                    wholeGroup = wholeGroup,
                )
            }.onSuccess {
                Toast.makeText(context, "匹配已保存", Toast.LENGTH_SHORT).show()
                onDone()
            }.onFailure { message = "保存失败：${it.message}" }
            busy = false
        }
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 620.dp)
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                if (postersOnly) "更换海报" else "手动匹配影片",
                color = palette.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(row.node.name, color = palette.faint, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
            if (!postersOnly) {
                TvCloudRow("片名：$title", onClick = { editing = "title" })
                TvCloudRow("年份：${year.ifBlank { "未填" }}", onClick = { editing = "year" })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvPill("电影", selected = kind == "movie", onClick = { kind = "movie" })
                    TvPill("剧集", selected = kind == "tv", onClick = { kind = "tv" })
                }
                Spacer(Modifier.height(6.dp))
            }
            TvCloudRow("TMDB ID：${tmdbText.ifBlank { "未填" }}") { editing = "tmdb" }
            TvCloudRow("作用于整组（多版本 / 多集）", trailing = if (wholeGroup) "开" else "关", selected = wholeGroup) {
                wholeGroup = !wholeGroup
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvDialogButton(
                    text = if (busy) "查询中…" else if (postersOnly) "查询海报" else "搜索 TMDB",
                    color = palette.accentInk,
                    onClick = { search() },
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(message, color = palette.muted, fontSize = 12.sp)
            candidates.forEach { hit ->
                val selected = if (postersOnly) chosen?.path == hit.path else chosen?.id == hit.id
                val label = if (postersOnly) {
                    listOf(hit.language.ifBlank { "未标语言" }, hit.width?.let { "$it×${hit.height ?: 0}" } ?: "", hit.path).filter { it.isNotBlank() }.joinToString(" · ")
                } else {
                    listOf(hit.title, hit.year?.toString().orEmpty(), hit.rating?.let { "★%.1f".format(it) }.orEmpty())
                        .filter { it.isNotBlank() }.joinToString(" · ")
                }
                TvCloudRow(
                    title = label,
                    subtitle = if (postersOnly) null else hit.originalTitle.takeIf { it.isNotBlank() && it != hit.title },
                    selected = selected,
                    onClick = {
                        chosen = hit
                        if (postersOnly && tmdbText.isBlank() && hit.id > 0) tmdbText = hit.id.toString()
                        if (!postersOnly && hit.title.isNotBlank()) title = hit.title
                    },
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvDialogButton(
                    text = if (postersOnly) "使用并锁定海报" else "确认匹配",
                    color = palette.accentInk,
                    onClick = { confirm() },
                )
                TvDialogButton("取消", onClick = onDismiss)
            }
        }
    }
}
