package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.Genre
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.appearStagger
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.ScreenHeader
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.dvplayer.data.runCatchingNoCancellation

private val CategoryOptions = listOf("全部", "剧集", "电影", "风格", "文件夹")

private val SortOptions = listOf(
    "added" to "最近添加",
    "name" to "名称",
    "rating" to "评分",
    "release" to "年份",
)

/**
 * 飞牛返回的是 TMDB 英文风格名，界面上按桌面端 Windows `GenreLabel` 显示中文。
 * 没收录的名字原样显示（Emby / 本地源可能直接给中文或自定义风格）。
 */
internal fun genreLabel(title: String): String = when (title) {
    "Action" -> "动作"
    "Adventure" -> "冒险"
    "Animation" -> "动画"
    "Comedy" -> "喜剧"
    "Crime" -> "犯罪"
    "Documentary" -> "纪录"
    "Drama" -> "剧情"
    "Family" -> "家庭"
    "Fantasy" -> "奇幻"
    "History" -> "历史"
    "Horror" -> "恐怖"
    "Music" -> "音乐"
    "Mystery" -> "悬疑"
    "Romance" -> "爱情"
    "Science Fiction" -> "科幻"
    "TV Movie" -> "电视电影"
    "Thriller" -> "惊悚"
    "War" -> "战争"
    "War & Politics" -> "战争与政治"
    "Western" -> "西部"
    "Action & Adventure" -> "动作冒险"
    "Sci-Fi & Fantasy" -> "科幻奇幻"
    "Kids" -> "儿童"
    "News" -> "新闻"
    "Reality" -> "真人秀"
    "Soap" -> "肥皂剧"
    "Talk" -> "脱口秀"
    "Sports" -> "体育"
    "Finance" -> "财经"
    "Education" -> "教育"
    "Lifestyle" -> "生活"
    "Local" -> "本地"
    "Others" -> "其他"
    else -> title
}

/**
 * 分类列表：一个库里的全部条目。
 *
 * 排序走 `ListQuery.sort`（核心只支持 added / name / rating / release 四种）。
 * 分页 60 一条，滚到底部继续取——Emby 上一个库几百部很正常，一次拉完要等太久。
 */
@Composable
fun CategoryScreen(
    repo: DvRepository,
    sourceId: String,
    libraryId: String,
    title: String,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()

    // 列表 / 筛选 / 滚动位置按（源, 库）寄存在组合外面：进详情会把本页移出
    // 组合，`remember` 的东西全丢；返回时直接复用缓存，不再重拉首屏
    //（SourceHomeScreen 首屏缓存同一套约定，见 [CategoryState]）。
    val state = rememberCategoryState(sourceId, libraryId)
    // 网盘源：直接进 catalog page 目录浏览器（不拉旧 children、不取直链）。
    val sourceConfig = remember(sourceId) { repo.configs.firstOrNull { it.id == sourceId } }
    val sourceKind = sourceConfig?.kind.orEmpty()
    val isCloud = sourceKind == "p115" || sourceKind == "quark"
    var cloudFolder by remember(libraryId) { mutableStateOf<Pair<String, String>?>(null) }
    if (isCloud && sourceConfig != null) {
        CloudFolderScreen(
            repo = repo,
            parentId = "${sourceConfig.id}:root",
            title = title.ifBlank { sourceConfig.name },
            onBack = onBack,
            onOpenDetail = onOpenDetail,
            sourceId = sourceConfig.id,
            startNode = CloudNodes.root(sourceConfig),
        )
        return
    }

    val kinds = when (state.category) {
        "剧集" -> listOf("tv", "series")
        "电影" -> listOf("movie")
        "文件夹" -> listOf("folder")
        else -> emptyList()
    }
    val query = ListQuery(
        kinds = kinds,
        genre = state.genre.takeIf { state.category == "风格" },
        sort = state.sort,
        descending = state.desc,
    )
    // 筛选指纹：分类 / 风格 / 排序 / 升降序全同 → 返回本页时不重拉。
    val queryKey = buildString {
        append(state.category); append('|')
        append(state.genre.orEmpty()); append('|')
        append(state.sort); append('|')
        append(state.desc)
    }

    // 风格列表按需取：桌面端也是切到「风格」才拉 genres；取过就复用
    //（状态寄存在组合外，返回不重拉）。
    LaunchedEffect(libraryId, state.category) {
        if (state.category == "风格" && state.genres.isEmpty()) {
            state.genres = runCatchingNoCancellation { repo.genres(libraryId) }.getOrDefault(emptyList())
        }
    }

    LaunchedEffect(
        libraryId, state.category, state.genre, state.sort, state.desc,
        repo.watchedRevision,
    ) {
        val cached = state.loadedKey == queryKey
        if (cached && state.watchedRevision == repo.watchedRevision) {
            // 从详情返回本页：筛选没变、观看状态也没变——列表和滚动位置
            // 都还在手里，直接复用，不重拉首屏。
            return@LaunchedEffect
        }
        // 只有观看状态变了（详情里标记 / 取消已看、播放完成）才静默重拉：
        // 旧列表先留着、滚动不丢，回来后整表替换，让「已看」角标跟上。
        val silent = cached
        if (!silent) {
            // 换筛选条件就先清掉旧列表 / 分页：请求期间不能拿上一屏冒充结果，
            // 失败后也不能让「加载更多」按旧 page 追加到新 query 上。
            state.items = emptyList()
            state.total = 0
            state.page = 1
            state.hasMore = false
            state.error = null
        }
        // loading 两条路径都置位：静默重拉期间也挡住「加载更多」，
        // 免得旧页追加和整表替换打架（列表非空，不会闪「加载中…」文字）。
        state.loading = true
        // 观看修订记发请求时的快照：响应在飞期间观看状态再变化，这份
        // 列表不能冒充「已跟上最新修订」，否则返回时守卫误判不重拉。
        val watchedAtRequest = repo.watchedRevision
        val res = runCatchingNoCancellation {
            repo.items(libraryId, page = 1, pageSize = 60, query = query)
        }
        // repo.items 是阻塞 JNI，旧协程取消后仍可能晚到；别让它写回错误 / loading。
        if (!isActive) return@LaunchedEffect
        res.onSuccess {
            state.items = it.items
            state.total = it.total
            state.hasMore = it.hasMore
            state.page = 1
            state.error = null
            state.loadedKey = queryKey
            state.watchedRevision = watchedAtRequest
        }.onFailure {
            // 静默重拉失败保留旧列表、不弹错（下次返回再试）；首拉失败才显错误。
            if (!silent) state.error = it.message
        }
        state.loading = false
    }

    fun loadMore() {
        if (state.loading || !state.hasMore) return
        scope.launch {
            state.loading = true
            runCatchingNoCancellation {
                repo.items(libraryId, page = state.page + 1, pageSize = 60, query = query)
            }.onSuccess {
                state.items = state.items + it.items
                state.page += 1
                state.hasMore = it.hasMore
            }
            state.loading = false
        }
    }

    val folder = cloudFolder
    if (isCloud && folder != null) {
        CloudFolderScreen(
            repo = repo,
            parentId = folder.first,
            title = folder.second,
            onBack = { cloudFolder = null },
            onOpenDetail = onOpenDetail,
        )
        return
    }

    LazyVerticalGrid(
        // 照 macOS 的浏览页：标题 + 筛选 + 海报网格，没有大图 hero。
        // 滚动状态寄存在组合外（state.grid）：进详情返回不丢位置。
        state = state.grid,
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
            ScreenHeader(
                title = title,
                subtitle = buildString {
                    if (state.total > 0) append("${state.total} 部")
                    if (state.total > 0) append(" · ")
                    append(SortOptions.firstOrNull { it.first == state.sort }?.second.orEmpty())
                },
                onBack = onBack,
            )
        }

        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 类型筛选：和桌面浏览页一致，切类型时清掉旧的风格选择。
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CategoryOptions.forEach { name ->
                        DvPill(
                            text = name,
                            selected = state.category == name,
                            onClick = {
                                state.category = name
                                state.genre = null
                            },
                        )
                    }
                }
                if (state.category == "风格" && state.genres.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        state.genres.forEach { g ->
                            DvPill(
                                text = genreLabel(g.title),
                                selected = state.genre == g.id,
                                onClick = {
                                    state.genre =
                                        if (state.genre == g.id) null else g.id
                                },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 8.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SortOptions.forEach { (value, label) ->
                        DvPill(
                            text = label,
                            selected = state.sort == value,
                            onClick = { state.sort = value },
                        )
                    }
                    Spacer(Modifier.width(2.dp))
                    DvPill(
                        text = if (state.desc) "降序" else "升序",
                        selected = false,
                        onClick = { state.desc = !state.desc },
                    )
                }
            }
        }

            // 换筛选 / 排序后旧列表已清空，请求期间给个提示，别让页面像是被清掉了。
            if (state.loading && state.items.isEmpty() && state.error == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                        Text("加载中…", style = DvType.Caption, color = p.faint)
                    }
                }
            }

            if (state.error != null) {
                val err = state.error
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                        Text("加载失败：$err", style = DvType.Caption, color = p.danger)
                    }
                }
            }

            if (state.items.isEmpty() && !state.loading && state.error == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                        Text("没有匹配的条目", style = DvType.Caption, color = p.faint)
                    }
                }
            }

            itemsIndexed(state.items, key = { _, it -> it.id }) { index, item ->
                PosterCard(
                    item = item,
                    onClick = {
                        if (isCloud && item.kind == "folder") {
                            cloudFolder = item.id to item.title
                        } else {
                            onOpenDetail(item.id)
                        }
                    },
                    // 首屏逐张淡入（每张晚 26ms），滚回来不重播。
                    modifier = Modifier.appearStagger(index),
                    fillWidth = true,
                    // 库内 Grid 开「已看」角标（仅两处之一）。
                    showsWatchedBadge = true,
                )
            }

            if (state.hasMore) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 14.dp)
                            .clickableNoRipple { loadMore() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (state.loading) "加载中…" else "加载更多",
                            style = DvType.Caption,
                            color = p.accentInk,
                        )
                    }
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }) {
                Spacer(Modifier.height(8.dp))
            }
    }
}

/**
 * 分类页的界面状态：按（源, 库）寄存在组合外面。
 *
 * 首页 → 详情会把分类页从组合里移除，`remember` 的东西全丢；照
 * [SourceHomeState] 的约定寄存到这里，返回时直接复用——列表、筛选、
 * 滚动位置都保住，也不再重拉首屏（已看角标靠 [DvRepository.watchedRevision]
 * 变化时静默重拉跟进）。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class CategoryState {
    /** 网格滚动状态：跟列表一起寄存，返回不回到顶部。 */
    val grid = LazyGridState()
    var items by mutableStateOf<List<MediaItem>>(emptyList())
    var total by mutableStateOf(0L)
    var page by mutableIntStateOf(1)
    var sort by mutableStateOf("added")
    var desc by mutableStateOf(true)
    var category by mutableStateOf("全部")
    var genre by mutableStateOf<String?>(null)
    var genres by mutableStateOf<List<Genre>>(emptyList())
    var loading by mutableStateOf(true)
    var hasMore by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** 已成功取回首屏的筛选指纹；与当前一致且观看状态没变 → 返回不重拉。 */
    var loadedKey: String? = null
    /** 上次取首屏时的 [DvRepository.watchedRevision]；变了就静默重拉对角标。 */
    var watchedRevision by mutableIntStateOf(-1)
}

/**
 * 分类页状态缓存：最多留 8 个库（最近使用的优先），淘汰的库下次进入重拉。
 * 只在主线程组合里读写，无需加锁。
 */
private val categoryStates = object : LinkedHashMap<String, CategoryState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CategoryState>,
    ): Boolean = size > MAX_CACHED_CATEGORY_STATES
}

private const val MAX_CACHED_CATEGORY_STATES = 8

@Composable
private fun rememberCategoryState(sourceId: String, libraryId: String): CategoryState =
    remember(sourceId, libraryId) {
        categoryStates.getOrPut("$sourceId/$libraryId") { CategoryState() }
    }
