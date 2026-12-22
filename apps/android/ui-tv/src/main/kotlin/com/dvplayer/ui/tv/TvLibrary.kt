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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CatalogHome
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.MediaLibrary
import com.dvplayer.data.DvRepository
import com.dvplayer.data.libraryFallbackArts
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSkeleton
import com.dvplayer.design.DvTheme

/**
 * 媒体库页：网盘自建媒体库的拼贴卡网格，首页入口卡进入。
 *
 * 卡片是桌面端「我的媒体」库卡的 TV 形态：2:1 拼贴封面走数据层
 * [com.dvplayer.data.LibraryCollage]（与桌面端 LibraryCollageRenderer 同一套
 * 样式口径，库名烙进封面），没合成出封面时退回三格海报 / 渐变色块。
 * 数据与 [TvCloudHost] 同一条管线（[com.dvplayer.data.CloudCatalogRepository.home]），
 * 不另建索引；OK 进库浏览复用网盘工作台的库页（[TvCloudLibrary]，含筛选 / 打开详情），
 * 不重复造浏览组件。路由栈：列表 ↔ 库浏览，BACK 逐层回退，列表层 BACK 关本页回首页
 * （宿主的 [TvCloudHost] 同款口径）。
 *
 * 列表数据、网格滚动位置、封面缓存与逐卡焦点请求器都提升到本页持有：
 * 从库页返回时列表不重拉、不闪加载，滚动位置与原聚焦卡都保留
 * （[DvRepository.catalogRevision] 变化时仍会重拉，数据新鲜度不受影响）。
 * 空态 / 加载 / 失败都对齐网盘工作台的引导口径，不留空白屏。
 */
@Composable
fun TvLibraryScreen(
    repo: DvRepository,
    onOpenDetail: (String) -> Unit,
    /** 列表层 BACK：关本页回首页（宿主负责真正的页面切换）。 */
    onClose: () -> Unit,
) {
    val stack = remember { mutableStateListOf<Route>(Route.List) }
    val current = stack.lastOrNull() ?: Route.List

    // 列表数据页级持有：库页 → 列表返回不重拉、不闪加载态。
    var home by remember { mutableStateOf<CatalogHome?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    LaunchedEffect(repo.catalogRevision, refreshTick) {
        loading = true
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess {
                home = it
                error = null
            }
            .onFailure { error = it.message }
        loading = false
    }

    // 网格滚动位置页级持有：返回时保留滚动。
    val gridState = rememberLazyGridState()
    // 拼贴封面页级缓存：返回时封面直接回位，不闪一帧回退图。
    val covers = remember { mutableStateMapOf<Long, Bitmap?>() }
    // 逐卡焦点请求器与最后聚焦的库（页级持有，跨路由栈存活）：
    // 返回时焦点回到原来那张卡，库被删了就回第一张。
    val cardFocus = remember { HashMap<Long, FocusRequester>() }
    var lastFocusedId by remember { mutableStateOf<Long?>(null) }

    BackHandler(enabled = true) {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else onClose()
    }
    Box(Modifier.fillMaxSize()) {
        when (val route = current) {
            is Route.List -> TvLibraryList(
                repo = repo,
                home = home,
                loading = loading,
                error = error,
                onRetry = { refreshTick++ },
                gridState = gridState,
                covers = covers,
                cardFocus = cardFocus,
                lastFocusedId = lastFocusedId,
                onFocused = { lastFocusedId = it },
                onOpenLibrary = { lib -> stack.add(Route.Library(lib.id, lib.name)) },
                onBack = onClose,
            )
            is Route.Library -> TvCloudLibrary(
                repo = repo,
                libraryId = route.id,
                initialTitle = route.title,
                onOpenDetail = onOpenDetail,
                onBack = { stack.removeAt(stack.lastIndex) },
            )
        }
    }
}

/** 本页路由栈：媒体库列表 ↔ 单个库浏览（复用 [TvCloudLibrary]）。 */
private sealed interface Route {
    data object List : Route
    data class Library(val id: Long, val title: String) : Route
}

/**
 * 网格内容距视口边缘的留白：焦点放大（tvFocusScale 1.08）的溢出位。
 * 2:1 拼贴卡最宽 ~290dp，放大每侧溢出 ~11.6dp，12dp 留白刚好兜住，
 * 边缘卡聚焦时焦点环不被 LazyVerticalGrid 视口裁切。
 */
private val TvLibraryGridOverflow = 12.dp

/**
 * 媒体库列表：标题行 + 拼贴卡网格。
 *
 * 版式对齐桌面端「我的媒体」整页清单（库卡 2:1 拼贴封面 + 网格 16dp 间距），
 * 字号 / 间距按 TV 10 英尺口径放大。初始焦点落第一张卡；从库页返回时
 * 落回原聚焦卡（[lastFocusedId]）。
 */
@Composable
private fun TvLibraryList(
    repo: DvRepository,
    home: CatalogHome?,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    gridState: LazyGridState,
    covers: SnapshotStateMap<Long, Bitmap?>,
    cardFocus: HashMap<Long, FocusRequester>,
    lastFocusedId: Long?,
    onFocused: (Long) -> Unit,
    onOpenLibrary: (CatalogLibrary) -> Unit,
    onBack: () -> Unit,
) {
    val palette = DvTheme.palette
    val libraries = home?.libraries.orEmpty()
    val firstId = libraries.firstOrNull()?.id

    // 初始焦点：进页落第一张卡（ATV 惯例）；从库页返回落原聚焦卡。
    // 请求器页级持有、节点重组合后重新挂上，这里只管要焦点。
    LaunchedEffect(libraries.isNotEmpty()) {
        if (libraries.isEmpty()) return@LaunchedEffect
        val restore = lastFocusedId?.takeIf { id -> libraries.any { it.id == id } }
        val target = cardFocus[restore ?: firstId]
        runCatching { target?.requestFocus() }
    }

    Column(
        // 外层比安全边窄 [TvLibraryGridOverflow]：网格 / 标题各自补回，
        // 内容仍落在 32dp 安全边上，焦点放大的溢位在留白内不被视口裁切。
        Modifier
            .fillMaxSize()
            .padding(
                horizontal = TvSafeEdge - TvLibraryGridOverflow,
                vertical = 20.dp,
            ),
    ) {
        // 标题行：返回按钮 + 标题 + 计数（返回钮与 BACK 同语义，关页回首页）。
        Row(
            Modifier
                .padding(horizontal = TvLibraryGridOverflow)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(14.dp))
            Text(
                "媒体库",
                color = palette.text,
                fontSize = 26.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (libraries.isNotEmpty()) {
                Spacer(Modifier.width(12.dp))
                Text(
                    "${libraries.size} 个库",
                    color = palette.faint,
                    fontSize = 14.sp,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        val gridPadding = PaddingValues(
            horizontal = TvLibraryGridOverflow,
            vertical = TvLibraryGridOverflow,
        )
        when {
            loading && home == null -> TvLibraryGridSkeleton(gridPadding)
            error != null -> Column(Modifier.padding(horizontal = TvLibraryGridOverflow)) {
                Text("读取失败：$error", color = palette.danger, fontSize = 14.sp)
                Spacer(Modifier.height(10.dp))
                TvDialogButton("重试", onClick = onRetry)
            }
            libraries.isEmpty() -> Box(
                Modifier
                    .weight(1f)
                    .padding(horizontal = TvLibraryGridOverflow),
            ) {
                // 空态对齐网盘工作台的引导口径（不留空白屏）。
                TvEmptyHint(
                    glyph = DvGlyph.Folder,
                    title = "还没有媒体库。",
                    message = "可在设置页的网盘工作台浏览网盘文件，并新建媒体库。",
                )
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 260.dp),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = gridPadding,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(libraries, key = { it.id }) { lib ->
                    TvLibraryCard(
                        repo = repo,
                        lib = lib,
                        cover = covers[lib.id],
                        onCover = { covers[lib.id] = it },
                        focusRequester = cardFocus.getOrPut(lib.id) { FocusRequester() },
                        onFocusGained = { onFocused(lib.id) },
                        onClick = { onOpenLibrary(lib) },
                    )
                }
            }
        }
    }
}

/**
 * 加载骨架：与拼贴卡同版式（2:1 封面块 + 标题条 + meta 条），
 * 数据回来后直接换成真卡片，排版不跳（[DvSkeleton] 呼吸明暗惯例，
 * 观看页 WatchSkeleton 同款口径）。
 */
@Composable
private fun TvLibraryGridSkeleton(gridPadding: PaddingValues) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 260.dp),
        modifier = Modifier
            .fillMaxSize()
            .semantics { contentDescription = "正在读取媒体库…" },
        contentPadding = gridPadding,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        userScrollEnabled = false,
    ) {
        items(6) {
            Column(Modifier.fillMaxWidth()) {
                DvSkeleton(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(2f),
                    corner = DvRadius.Poster,
                )
                DvSkeleton(
                    Modifier
                        .padding(top = 8.dp)
                        .fillMaxWidth(0.66f)
                        .height(15.dp),
                    corner = 4.dp,
                )
                DvSkeleton(
                    Modifier
                        .padding(top = 6.dp)
                        .fillMaxWidth(0.4f)
                        .height(12.dp),
                    corner = 4.dp,
                )
            }
        }
    }
}

/**
 * 媒体库拼贴卡：整卡可聚焦可点击，2:1 拼贴封面 + 下方 meta 行。
 *
 * 封面三档（桌面端 LibraryCard 同款回退链）：
 * 1. 拼贴封面——数据层 [com.dvplayer.data.LibraryCollage] 按库内海报合成
 *    （样式跟桌面端口径，库名烙进封面）；
 * 2. 三格回退——[libraryFallbackArts] 海报不足用 backdrop 补位；
 * 3. 渐变色块 + 文件夹图标——两档都没有素材时。
 * 拼贴生成后封面自带库名，下方标题隐藏但保留高度（卡片高度不跳）；
 * 「N 个视频 · 模式」meta 行恒在。
 *
 * 焦点环画在封面上（2dp 主色）+ 聚焦放大走 tvFocusScale 惯例；标题并入
 * 可点击节点的合并语义（DPAD OK 与指针点击同一落点）。
 */
@Composable
private fun TvLibraryCard(
    repo: DvRepository,
    lib: CatalogLibrary,
    cover: Bitmap?,
    onCover: (Bitmap?) -> Unit,
    focusRequester: FocusRequester,
    onFocusGained: () -> Unit,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DvRadius.Poster)

    // 拼贴素材：海报优先（artworks.poster → posters），backdrop 只作补位；
    // 与手机侧网盘首页库卡同一取数口径。
    val sourceId = lib.roots.firstOrNull()?.source.orEmpty()
    val posters = remember(lib.artworks, lib.posters) {
        lib.artworks.mapNotNull { it.poster?.takeIf(String::isNotBlank) }.distinct()
            .ifEmpty { lib.posters.filter(String::isNotBlank).distinct() }
    }
    val backdrops = remember(lib.artworks) {
        lib.artworks.mapNotNull { it.backdrop?.takeIf(String::isNotBlank) }.distinct()
    }
    val fallbackArts = remember(posters, backdrops) {
        libraryFallbackArts(posters, backdrops)
    }
    // 拼贴封面合成：素材路径直接进仓库位图缓存；源被删（素材路径解析不到）
    // 或拼贴开关关掉时 key 为空，自然落回退链。结果写回页级缓存，
    // 返回本页时不重复合成。
    LaunchedEffect(repo.catalogRevision, lib.id, sourceId, posters, backdrops) {
        if (sourceId.isBlank()) {
            onCover(null)
            return@LaunchedEffect
        }
        val media = MediaLibrary(
            id = "catalog:${lib.id}",
            title = lib.name,
            sourceId = sourceId,
            category = "cloud",
        )
        val key = repo.libraryCoverKey(
            library = media,
            posters = posters,
            backdrops = backdrops,
            refreshGeneration = repo.catalogRevision,
            displayTitle = lib.name,
            allowOffline = true,
        )
        onCover(key?.let { repo.libraryCover(it) })
    }

    Column(
        Modifier
            .focusRequester(focusRequester)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocusGained()
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusScale(focused),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f)
                .clip(shape)
                .tvFocusRing(focused, shape),
        ) {
            val bmp = cover
            when {
                bmp != null -> Image(
                    bmp.asImageBitmap(),
                    null,
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                fallbackArts.isNotEmpty() -> Row(Modifier.fillMaxSize()) {
                    fallbackArts.forEach { art ->
                        TvImage(
                            path = art,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            shape = RoundedCornerShape(0.dp),
                            widthPx = 240,
                        )
                    }
                }
                else -> Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    palette.accent.copy(alpha = 0.20f),
                                    palette.surfaceAlt,
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    DvGlyph(DvGlyph.Folder, tint = palette.faint, sizeDp = 30)
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            lib.name,
            color = if (focused) palette.text else palette.subtle,
            fontSize = 15.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // 拼贴封面已把库名烙进图里：生成后隐藏文字标题、保留高度
            // （桌面端 LibraryCard 同口径，卡片高度不随封面到达跳变）。
            modifier = Modifier.alpha(if (cover == null) 1f else 0f),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "${lib.count} 个视频 · ${libraryModeLabel(lib.mode)}",
            color = palette.faint,
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}