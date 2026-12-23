package com.dvplayer.ui.tv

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.discover.DiscoverApi
import com.dvplayer.data.discover.DiscoverItem
import com.dvplayer.data.discover.DiscoverKind
import com.dvplayer.data.discover.DiscoverSection
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvToastDuration
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date

/**
 * TV 发现页：豆瓣 / TMDB 热门——与手机侧 DiscoverScreen 同一条数据层
 * （[:data] 的 [DiscoverStore] / [DiscoverApi]，按天缓存、手动刷新、命中
 * 媒体源进资源详情），语义对齐手机：五栏目切换、海报网格、点卡片先匹配
 * 本地源（命中直接进媒体详情，没命中开外部资料页）。
 *
 * 2026-12-14：发现页要做成手机端那样的查豆瓣 / TMDB——原先的跨源
 * 库聚合（每源每库一行）由本页替代；库浏览仍走源列表 / 设置页。
 *
 * TV 遥控器适配（与手机侧的差异）：
 * - 全部交互走 DPAD：栏目胶囊 / 卡片 / 弹层按钮都有焦点环 2dp 主色；
 *   五个栏目一排放得下，不做横向滚动；
 * - 外部资料页是整页覆盖层（BACK 关闭），保留订阅与「打开媒体详情」；
 *   豆瓣 / TMDB / IMDb 外链胶囊不上（TV 没有可靠的浏览器）；
 * - 文本输入（TMDB Key 等）在设置页「发现」组，走 [TvKeyboard]。
 */
@Composable
fun TvDiscoverScreen(
    prefs: DiscoverPrefs,
    store: DiscoverStore,
    onOpenDetail: (String) -> Unit,
) {
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    var searchingId by remember { mutableStateOf<String?>(null) }
    var detailItem by remember { mutableStateOf<DiscoverItem?>(null) }

    // 进页签拉一轮：当天已拉过只补匹配，不重复抓（同手机侧 DiscoverScreen）。
    androidx.compose.runtime.LaunchedEffect(Unit) {
        store.refresh(prefs, force = false)
    }

    // 资料页盖住整页时 BACK 先收它（根级「非首页回首页」由 TvRoot 兜底）。
    BackHandler(enabled = detailItem != null) { detailItem = null }

    // 点卡片：先即时匹配本地媒体源（同手机侧 open()）。命中进媒体详情，
    // 没命中开外部资料页；匹配期间卡片压「查找媒体源…」防重复点。
    fun open(item: DiscoverItem) {
        if (searchingId != null) return
        searchingId = item.id
        scope.launch {
            val resolved = runCatchingNoCancellation { store.matchNow(item) }.getOrNull() ?: item
            searchingId = null
            val hit = resolved.matchedItemId
            if (hit != null) {
                onOpenDetail(hit)
            } else {
                detailItem = resolved
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // ------------------------------------------------------------ 页头
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("发现", color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    val updated = store.feed.fetchedAt.takeIf { it > 0 }?.let {
                        // 可观察的 locale 读法（lint NonObservableLocale）：跟
                        // LocalLocale 走，用户改系统语言后重组即刷新。
                        SimpleDateFormat("HH:mm:ss", LocalLocale.current.platformLocale)
                            .format(Date(it))
                    }
                    Text(
                        text = if (updated != null) {
                            "豆瓣 / TMDB 热门 · 更新于 $updated"
                        } else {
                            "豆瓣 / TMDB 热门 · 点卡片查看媒体源或资料"
                        },
                        color = palette.muted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TvBarAction(
                    text = if (store.loading) "刷新中…" else "刷新",
                    onClick = { scope.launch { store.refresh(prefs, force = true) } },
                )
            }
            Spacer(Modifier.height(14.dp))

            // ------------------------------------------------------------ 栏目
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DiscoverSection.entries.forEach { section ->
                    TvPill(
                        text = section.label,
                        selected = section == store.section,
                        badge = store.feed.items[section.name]?.size ?: 0,
                        onClick = { store.section = section },
                    )
                }
            }

            // TMDB / 豆瓣的取数错误压在栏目下（同手机侧：不全量失败也能用）。
            store.feed.tmdbError?.takeIf { it.isNotBlank() }?.let { error ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = error,
                    color = palette.faint,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(12.dp))

            // ------------------------------------------------------------ 网格
            val items = store.feed.items[store.section.name].orEmpty()
            when {
                store.loading && items.isEmpty() -> CenterHint("正在加载热门…")
                items.isEmpty() -> TvEmptyHint(
                    glyph = DvGlyph.Star,
                    title = "暂时没有内容",
                    message = when {
                        !prefs.tmdbConfigured &&
                            (store.section == DiscoverSection.Bangumi || store.section == DiscoverSection.Upcoming) ->
                            "这一栏来自 TMDB，去设置 → 发现 填 API Key 后再刷新。"
                        !prefs.tmdbConfigured ->
                            "豆瓣热门会自动显示；要看 TMDB 的动漫 / 即将上映，去设置 → 发现 填 API Key。"
                        else -> "点右上「刷新」再试一次。"
                    },
                )
                else -> LazyVerticalGrid(
                    // 2:3 海报卡按最小 124dp 铺（同搜索页），卡片够大遥控好点。
                    columns = GridCells.Adaptive(minSize = 124.dp),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    // contentPadding 给焦点放大留溢出位：LazyVerticalGrid 会裁掉
                    // 视口外的绘制，边缘卡聚焦放大（统一 1.06 档，每侧溢出 ≤4.2dp）
                    // 后探出视口会被切环切角（同宫格页口径）。
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    items(items, key = { it.id }) { item ->
                        DiscoverPosterCard(
                            item = item,
                            prefs = prefs,
                            searching = searchingId == item.id,
                            onClick = { open(item) },
                        )
                    }
                }
            }
        }

        // ------------------------------------------------------------ 资料页
        detailItem?.let { item ->
            TvDiscoverDetailScreen(
                item = item,
                prefs = prefs,
                store = store,
                onBack = { detailItem = null },
                onOpenResource = { id ->
                    detailItem = null
                    onOpenDetail(id)
                },
            )
        }
    }
}

/**
 * 发现卡：2:3 海报 + 豆瓣 / TMDB 角标 + 评分角标 + 「在库」角标，
 * 焦点环 2dp 主色 + 聚焦放大统一档（与 TV 其它卡同一套语言）。
 */
@Composable
private fun DiscoverPosterCard(
    item: DiscoverItem,
    prefs: DiscoverPrefs,
    searching: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    // 聚焦放大走 tvFocusScale 统一档（与 TvPosterCard / TvRecordCard 同口径）：
    // 整卡（海报 + 标题）一起缩放，环留在海报上。
    Column(Modifier.fillMaxWidth().tvFocusScale(focused)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .onFocusChanged { focused = it.isFocused }
                .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                .tvFocusRing(focused, shape),
        ) {
            DiscoverPoster(
                item = item,
                prefs = prefs,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
            )
            // 来源角标：豆瓣 / TMDB。
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(5.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(item.source, color = Color.White, fontSize = 10.sp)
            }
            // 评分角标。
            item.rating?.let { rating ->
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text("★ $rating", color = Color.White, fontSize = 10.sp)
                }
            }
            // 已匹配本地媒体源。
            if (item.matchedItemId != null) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text("在库", color = Color(0xFF7BE0A0), fontSize = 10.sp)
                }
            }
            // 正在替它找媒体源。
            if (searching) {
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(99.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text("查找媒体源…", color = Color.White, fontSize = 10.sp)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.title,
            color = palette.subtle,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val meta = listOfNotNull(item.year, if (item.subscribed) "已订阅" else null)
            .joinToString(" · ")
        if (meta.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                meta,
                color = palette.faint,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 发现海报：豆瓣 / TMDB 的图不走仓库管线（URL 带来源各自的鉴权 / 代理口径），
 * 走 [DiscoverApi.image]（自带 32MB 位图缓存）；组合时先查同步缓存，
 * 滚回来的卡片不闪占位。
 */
@Composable
private fun DiscoverPoster(
    item: DiscoverItem,
    prefs: DiscoverPrefs,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(10.dp),
) {
    val palette = DvTheme.palette
    var bitmap by remember(item.id) { mutableStateOf(DiscoverApi.cachedImage(item, 240)) }
    androidx.compose.runtime.LaunchedEffect(item.id) {
        bitmap = DiscoverApi.image(item, 240, prefs) ?: bitmap
    }
    Box(modifier.clip(shape).background(palette.surfaceAlt)) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bmp.asImageBitmap(),
                null,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/**
 * 外部资料页（未命中媒体源的条目）：左海报右文字 + 订阅按钮，整页覆盖、
 * BACK 关闭。字段口径同手机侧 DiscoverDetailScreen（资料补全失败也照常
 * 显示已有字段 + 错误行）；差异：不上外链胶囊（TV 无可靠浏览器），
 * 订阅走 MoviePilot（未配置时按钮给提示文案，同手机侧）。
 */
@Composable
private fun TvDiscoverDetailScreen(
    item: DiscoverItem,
    prefs: DiscoverPrefs,
    store: DiscoverStore,
    onBack: () -> Unit,
    onOpenResource: (String) -> Unit,
) {
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    var detail by remember(item.id) { mutableStateOf(item) }
    var loadError by remember(item.id) { mutableStateOf<String?>(null) }
    var subscribing by remember { mutableStateOf(false) }

    androidx.compose.runtime.LaunchedEffect(item.id) {
        val (full, error) = store.detail(item, prefs)
        detail = full
        loadError = error
    }
    BackHandler(enabled = true) { onBack() }
    // 初始焦点落「返回」：资料页第一个动作是退出，不是订阅。
    val backFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { backFocus.requestFocus() }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 36.dp, vertical = 20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvBarAction(text = "返回", focusRequester = backFocus, onClick = onBack)
            }
            Spacer(Modifier.height(16.dp))
            Row {
                DiscoverPoster(
                    item = detail,
                    prefs = prefs,
                    modifier = Modifier
                        .width(230.dp)
                        .aspectRatio(2f / 3f),
                    shape = RoundedCornerShape(12.dp),
                )
                Spacer(Modifier.width(26.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        detail.source + " · " + if (detail.kind == DiscoverKind.Tv) "剧集" else "电影",
                        color = palette.faint,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        detail.title,
                        color = palette.text,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    detail.originalTitle?.takeIf { it.isNotBlank() && it != detail.title }?.let {
                        Spacer(Modifier.height(2.dp))
                        Text(it, color = palette.subtle, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    val meta = listOfNotNull(
                        detail.year,
                        detail.countries.take(2).joinToString(" / ").ifBlank { null },
                        detail.runtime,
                        detail.episodes,
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(meta, color = palette.subtle, fontSize = 13.sp)
                    }
                    if (detail.genres.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            detail.genres.take(4).joinToString(" / "),
                            color = palette.faint,
                            fontSize = 12.sp,
                        )
                    }
                    detail.rating?.let { rating ->
                        val votes = detail.voteCount?.let { "（$it 人）" }.orEmpty()
                        Spacer(Modifier.height(8.dp))
                        Text("★ $rating$votes", color = palette.accentInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (!loadError.isNullOrBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "资料没取全：$loadError",
                            color = palette.faint,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvDialogButton(
                            text = if (detail.subscribed) "已订阅" else "添加订阅",
                            onClick = {
                                if (detail.subscribed || subscribing) return@TvDialogButton
                                subscribing = true
                                scope.launch {
                                    val error = store.subscribe(detail, prefs)
                                    subscribing = false
                                    if (error != null) {
                                        DvToasts.show(error, DvToastDuration.LONG_MS)
                                    } else {
                                        detail = detail.copy(subscribed = true)
                                        DvToasts.show("已推送到 MoviePilot")
                                    }
                                }
                            },
                        )
                        detail.matchedItemId?.let { id ->
                            TvDialogButton(text = "打开媒体详情", onClick = { onOpenResource(id) })
                        }
                    }
                    if (!prefs.pilotConfigured) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "要订阅到 MoviePilot，去设置 → 发现 里填地址和 API Token。",
                            color = palette.faint,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            detail.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                TvDiscoverSection("简介") {
                    Text(overview, color = palette.subtle, fontSize = 13.sp)
                }
            }
            if (detail.director.isNotEmpty()) {
                TvDiscoverSection("导演") {
                    Text(detail.director.joinToString(" / "), color = palette.subtle, fontSize = 13.sp)
                }
            }
            if (detail.actors.isNotEmpty()) {
                TvDiscoverSection("主演") {
                    Text(detail.actors.joinToString(" / "), color = palette.subtle, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 资料页的小节：标题 + 内容（导演 / 主演 / 简介共用）。 */
@Composable
private fun TvDiscoverSection(title: String, content: @Composable () -> Unit) {
    val palette = DvTheme.palette
    Column(Modifier.padding(top = 18.dp)) {
        Text(title, color = palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun CenterHint(text: String) {
    val palette = DvTheme.palette
    Column(
        Modifier.fillMaxSize().padding(top = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = palette.muted, fontSize = 14.sp)
    }
}