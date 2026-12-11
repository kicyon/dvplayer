package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.SourceState
import com.dvplayer.data.sourceBrandColor
import com.dvplayer.data.sourceMetrics
import com.dvplayer.data.sourceState
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.design.DvTheme

/**
 * 源列表：网格卡片（品牌块 + 名称 + 地址 + 状态 + 库指标）。
 *
 * 聚合首页不埋掉按源浏览——顶栏「源」按钮直达这里。
 * 卡片 OK 暂未接源首页（下一轮），现在只出焦点环。
 */
@Composable
fun SourceListPage() {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(text = "源", color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(10.dp))
            Text(
                text = "${repo.configs.size} 个源 · ${repo.connectedCount()} 个已连接",
                color = palette.muted,
                fontSize = 13.sp,
            )
        }
        Spacer(Modifier.height(14.dp))
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(repo.configs, key = { it.id }) { cfg ->
                TvSourceCard(cfg)
            }
        }
    }
}

@Composable
private fun TvSourceCard(cfg: SourceConfig) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val conn = repo.connections[cfg.id]
    val state = sourceState(conn, repo.reconnecting.contains(cfg.id))
    val metrics = sourceMetrics(repo.libraryOf(cfg.id), repo.counts, 2)
    val dot = when (state) {
        SourceState.Connected -> palette.success
        SourceState.Connecting -> palette.warning
        SourceState.Failed -> palette.danger
        SourceState.Idle -> palette.faint
    }
    val label = when (state) {
        SourceState.Connected -> "已连接"
        SourceState.Connecting -> "连接中"
        SourceState.Failed -> "失败"
        SourceState.Idle -> "未连接"
    }
    Column(
        Modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null) {}
            .tvFocusRing(focused, RoundedCornerShape(14.dp))
            .background(palette.surface, RoundedCornerShape(14.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(26.dp)
                    .background(sourceBrandColor(cfg.kind, Color(0xFF64748B)), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    cfg.kind.take(1).uppercase(),
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    cfg.name,
                    color = palette.text,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    sourceSubtitle(cfg.kind, cfg.base, cfg.paths),
                    color = palette.muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(dot, RoundedCornerShape(99.dp)))
            Spacer(Modifier.width(5.dp))
            Text(label, color = palette.subtle, fontSize = 12.sp)
            Spacer(Modifier.width(10.dp))
            metrics.shown.forEach { metric ->
                Text(
                    "${metric.label} ${metric.count ?: "—"}",
                    color = palette.faint,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.width(8.dp))
            }
        }
    }
}
