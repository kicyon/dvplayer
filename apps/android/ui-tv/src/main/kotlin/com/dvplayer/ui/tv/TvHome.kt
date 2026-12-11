package com.dvplayer.ui.tv

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.data.HomeCard
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.HomeHero
import com.dvplayer.data.HomeRow
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay

/**
 * TV 首页：Hero 轮播 + 跨源聚合行（继续观看 / 最近添加）。
 *
 * Hero 取数来自 [HomeFeed.heroes]（照手机端管线：候选打散 + 详情补全），
 * 候选池为空回退续播卡；约 6s 一换 crossfade，指示器是「拉长胶囊 + 圆点」
 * （同手机约定）。Hero 进焦点序：聚焦时暂停轮播（桌面端悬停暂停同款
 * 约定，UI-DESIGN §6.4）。路由约定（docs/M2-ANDROID.md §10）：只有
 * 「继续观看」直接进播放，其余媒体先落详情页——含 Hero 与最近添加卡片；
 * Hero 候选池空回退续播卡时按续播走播放。
 */
@Composable
fun HomeScreen(feed: HomeFeed, onOpenDetail: (String) -> Unit, onPlayItem: (String) -> Unit) {
    val palette = DvTheme.palette
    val slides = remember(feed.heroes, feed.rows) {
        val heroes = feed.heroes
        if (heroes.isNotEmpty()) {
            heroes
        } else {
            feed.rows.firstOrNull { it.key == "resume" }?.cards.orEmpty().take(4).map {
                HomeHero(it.itemId, "继续观看", it.title, it.subtitle.orEmpty(), it.posterPath)
            }
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        if (slides.isNotEmpty()) {
            TvHero(slides) { hero ->
                // 续播回退帧（kicker「继续观看」）按路由约定直接进播放。
                if (hero.kicker == "继续观看") onPlayItem(hero.itemId) else onOpenDetail(hero.itemId)
            }
        }
        Spacer(Modifier.height(20.dp))
        if (feed.loading && feed.rows.all { it.cards.isEmpty() }) {
            Text(text = "正在连接媒体源…", color = palette.faint, fontSize = 13.sp)
        }
        feed.rows.forEach { row ->
            TvCardRow(row, onOpenDetail, onPlayItem)
            Spacer(Modifier.height(18.dp))
        }
    }
}

@Composable
private fun TvHero(slides: List<HomeHero>, onOpen: (HomeHero) -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    // 不以 slides 为键：hero 会渐进替换（基础卡 → 补全卡），索引要留住，
    // 别每次数据更新都跳回第一屏；列表变短时 safeIndex 兜回有效位。
    var index by remember { mutableIntStateOf(0) }
    val safeIndex = index.coerceIn(0, (slides.size - 1).coerceAtLeast(0))
    LaunchedEffect(slides.size) {
        while (true) {
            delay(6000)
            // 聚焦暂停：焦点在时别把用户正在读的帧抽走（失焦后自动续播）。
            if (!focused) index = (index + 1) % slides.size
        }
    }
    val heroShape = RoundedCornerShape(16.dp)
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .fillMaxWidth()
            .height(230.dp)
            // OK 的落点由调用方路由（详情 / 播放）；clickable 同时把它
            // 带进焦点序，焦点环 2dp 主色永不隐藏（UI-DESIGN §5）。
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null) {
                onOpen(slides[safeIndex])
            }
            .clip(heroShape)
            .tvFocusRing(focused, heroShape),
    ) {
        AnimatedContent(
            targetState = safeIndex,
            label = "hero",
            transitionSpec = { fadeIn(tween(500)) togetherWith fadeOut(tween(500)) },
        ) { i ->
            TvImage(
                path = slides[i].image,
                modifier = Modifier.fillMaxSize(),
                shape = heroShape,
                widthPx = 960,
            )
        }
        // 底部压暗：亮剧照上白字也读得清（同手机播放控制层的渐变思路）。
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))),
                ),
        )
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(24.dp),
        ) {
            Text(slides[safeIndex].kicker, color = palette.accentInk, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                slides[safeIndex].title,
                color = Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (slides[safeIndex].subtitle.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    slides[safeIndex].subtitle,
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slides.forEachIndexed { i, _ ->
                Box(
                    Modifier
                        .size(width = if (i == safeIndex) 18.dp else 5.dp, height = 5.dp)
                        .background(
                            if (i == safeIndex) palette.accent else Color.White.copy(alpha = 0.35f),
                            RoundedCornerShape(99.dp),
                        ),
                )
            }
        }
    }
}

@Composable
private fun TvCardRow(
    row: HomeRow,
    onOpenDetail: (String) -> Unit,
    onPlayItem: (String) -> Unit,
) {
    val palette = DvTheme.palette
    Column {
        Text(row.title, color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        if (row.cards.isEmpty()) {
            Text(text = "暂无内容", color = palette.faint, fontSize = 13.sp)
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                items(row.cards, key = { "${row.key}:${it.itemId}" }) { card ->
                    // 路由约定：继续观看行直接进播放，其余行先落详情页。
                    TvRowCard(
                        card,
                        resume = row.key == "resume",
                        onOpenItem = if (row.key == "resume") onPlayItem else onOpenDetail,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvRowCard(card: HomeCard, resume: Boolean, onOpenItem: (String) -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val width = if (resume) 160.dp else 96.dp
    val height = if (resume) 90.dp else 144.dp
    val shape = RoundedCornerShape(if (resume) 10.dp else 12.dp)
    Column(
        Modifier
            // 定宽：标题再长也在卡宽内省略，不把整行撑开。
            .width(width)
            .onFocusChanged { focused = it.isFocused }
            // OK 的落点由调用方路由（续播行 → 播放页，其余 → 详情页）。
            .clickable(interactionSource = interactionSource, indication = null) {
                onOpenItem(card.itemId)
            },
    ) {
        Box(Modifier.size(width, height).tvFocusRing(focused, shape)) {
            TvImage(
                path = card.posterPath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = if (resume) 320 else 192,
            )
            SourceBadge(card.sourceId, Modifier.align(Alignment.TopStart).padding(6.dp))
            if (resume && card.progress > 0.0) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.Black.copy(alpha = 0.5f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(card.progress.coerceIn(0.0, 1.0).toFloat())
                            .fillMaxHeight()
                            .background(palette.accent),
                    )
                }
            }
            // 剩余时间角标：压在进度条上方右下角，续播卡专属。
            if (resume && card.remainingSeconds > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 6.dp, bottom = 7.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        remainingLabel(card.remainingSeconds),
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            card.title,
            color = palette.subtle,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (resume && !card.subtitle.isNullOrBlank()) {
            Text(
                card.subtitle.orEmpty(),
                color = palette.faint,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 剩余时间的短写法：不到 1 小时按分钟报，超过按「小时+分」。 */
private fun remainingLabel(seconds: Long): String = when {
    seconds < 60 -> "剩 1 分钟"
    seconds < 3600 -> "剩 ${seconds / 60} 分钟"
    else -> "剩 ${seconds / 3600} 小时 ${seconds % 3600 / 60} 分"
}
