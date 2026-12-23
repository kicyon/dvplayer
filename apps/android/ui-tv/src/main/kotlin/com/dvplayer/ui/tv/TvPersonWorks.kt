package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Person
import com.dvplayer.design.DvTheme

/**
 * 演职人员作品列表：详情页演职人员卡 OK 的落点（桌面端 DetailPage 的
 * PersonWorks 浮层同语义：personWorks 取作品、空则提示不进页、点作品进
 * 它的详情）。整屏覆盖层、BACK 关闭（BackHandler 在详情页组合）；海报网格
 * 与搜索页同语言（TvPosterCard + 自适应网格），键位全 DPAD：方向键移焦、
 * OK 打开作品详情。初始焦点落第一张作品卡（列表即内容，BACK 是退路）。
 */
@Composable
internal fun TvPersonWorksOverlay(
    person: Person,
    works: List<MediaItem>,
    onClose: () -> Unit,
    onOpenItem: (String) -> Unit,
) {
    val palette = DvTheme.palette
    val firstCardFocus = remember { FocusRequester() }
    // 初始焦点落第一张作品卡；网格未组合时 requestFocus 会落空，
    // 用 works 做键在内容就位后再要一次。
    LaunchedEffect(person.id, works.size) {
        runCatching { firstCardFocus.requestFocus() }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(palette.background)
            .padding(horizontal = TvSafeEdge, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    person.name,
                    color = palette.text,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val role = personRoleLabel(person)
                if (role != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(role, color = palette.muted, fontSize = 13.sp)
                }
            }
            Text("${works.size} 部作品", color = palette.faint, fontSize = 13.sp)
            Spacer(Modifier.width(14.dp))
            TvBarAction(text = "返回", onClick = onClose)
        }
        Spacer(Modifier.height(14.dp))
        LazyVerticalGrid(
            // 2:3 海报卡按最小 124dp 铺（同搜索页），卡片够大遥控好点。
            columns = GridCells.Adaptive(minSize = 124.dp),
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            // contentPadding 给焦点放大留溢出位：网格裁掉视口外的绘制，边缘卡
            // 聚焦放大（统一 1.06 档）后探出视口会被切环切角（同搜索页口径）。
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
        ) {
            items(works, key = { it.id }) { item ->
                TvPosterCard(
                    item = item,
                    onClick = { onOpenItem(item.id) },
                    focusRequester = if (works.firstOrNull()?.id == item.id) firstCardFocus else null,
                )
            }
        }
    }
}
