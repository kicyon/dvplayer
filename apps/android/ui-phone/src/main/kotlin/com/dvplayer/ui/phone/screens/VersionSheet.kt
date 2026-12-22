package com.dvplayer.ui.phone.screens

import com.dvplayer.core.readableResolution
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dvplayer.core.ItemSource
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import com.dvplayer.data.VersionMode
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.screens.cloud.CloudButton
import com.dvplayer.ui.phone.screens.cloud.CloudNotice
import com.dvplayer.ui.phone.screens.cloud.CloudSheet

/**
 * 版本选择弹层：显示当前条目 / 集的全部来源版本（含离线不可用行）。
 * 点可用行即记住为明确选择；不可用行保留展示但不能选、不能播。
 */
@Composable
fun VersionSheet(
    rows: List<ItemSource>,
    currentItemId: String?,
    pickedId: String?,
    onSelect: (ItemSource) -> Unit,
    onPrefs: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = DvTheme.palette
    CloudSheet(title = "选择版本", onDismiss = onDismiss) {
        if (rows.isEmpty()) {
            CloudNotice("没有可用的版本信息")
        }
        rows.forEach { row ->
            val selected = row.itemId == pickedId || (pickedId == null && row.itemId == currentItemId)
            val label = row.label?.takeIf { it.isNotBlank() } ?: readableResolution(row.resolution)
            val progress = if (row.progress > 0.01 && row.progress < 0.995) {
                " · 看过 ${(row.progress * 100).toInt()}%"
            } else ""
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .background(if (selected) p.accentSoft else p.surfaceAlt)
                    .border(1.dp, if (selected) p.accent else p.divider, RoundedCornerShape(DvRadius.Control))
                    .then(
                        if (row.available) {
                            Modifier.clickableNoRipple { onSelect(row) }
                        } else Modifier
                    )
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            row.sourceName,
                            style = DvType.CardTitle,
                            color = if (row.available) p.text else p.faint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!row.available) {
                            Spacer(Modifier.width(6.dp))
                            Text("不可用", style = DvType.Micro, color = p.warning)
                        } else if (row.itemId == currentItemId) {
                            Spacer(Modifier.width(6.dp))
                            Text("当前", style = DvType.Micro, color = p.accentInk)
                        }
                    }
                    if (!label.isNullOrBlank() || progress.isNotEmpty()) {
                        Text(
                            buildString {
                                if (!label.isNullOrBlank()) append(label)
                                append(progress)
                            },
                            style = DvType.Micro,
                            color = p.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (selected && row.available) {
                    DvGlyph(DvGlyph.CheckCircle, tint = p.accentInk, sizeDp = 16)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CloudButton("版本偏好…", glyph = DvGlyph.Settings, onClick = onPrefs)
            Spacer(Modifier.weight(1f))
            CloudButton("关闭", onClick = onDismiss)
        }
    }
}

/** 版本默认选择偏好：自动 / 优先指定来源 / 每次询问 + 优先来源。 */
@Composable
fun VersionPrefsSheet(
    repo: DvRepository,
    onDismiss: () -> Unit,
) {
    val p = DvTheme.palette
    var mode by remember { mutableStateOf(repo.versionPrefs.mode) }
    var preferred by remember { mutableStateOf(repo.versionPrefs.preferredSourceId) }
    val sources = remember(repo.configs) {
        repo.configs.filter { it.kind != "local" && it.kind != "strm" }
    }
    fun setMode(next: VersionMode) {
        repo.versionPrefs.mode = next
        mode = next
    }
    CloudSheet(title = "版本偏好", onDismiss = onDismiss) {
        Text(
            "同一部片有多个版本时，默认怎么选。继续观看里已有确切进度的那份资源始终优先。",
            style = DvType.Micro,
            color = p.faint,
        )
        Text("默认选择", style = DvType.CardTitle, color = p.text)
        listOf(
            Triple(VersionMode.Auto, "自动选择", "当前来源 / 上次选过的版本优先。"),
            Triple(VersionMode.PreferSource, "优先指定来源", "有多个版本时先选下面指定的来源。"),
            Triple(VersionMode.Ask, "每次询问", "有多个候选时先打开版本菜单再播放。"),
        ).forEach { (value, title, hint) ->
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .background(if (mode == value) p.accentSoft else p.surfaceAlt)
                    .clickableNoRipple { setMode(value) }
                    .padding(10.dp),
            ) {
                Text(
                    (if (mode == value) "✓ " else "") + title,
                    style = DvType.Caption,
                    fontWeight = FontWeight.SemiBold,
                    color = if (mode == value) p.accentInk else p.text,
                )
                Text(hint, style = DvType.Micro, color = p.faint)
            }
        }
        Text("优先来源", style = DvType.CardTitle, color = p.text)
        if (sources.isEmpty()) {
            Text("还没有服务器或网盘账号。", style = DvType.Micro, color = p.faint)
        }
        sources.forEach { source: SourceConfig ->
            val selected = preferred == source.id
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .background(if (selected) p.accentSoft else p.surfaceAlt)
                    .clickableNoRipple {
                        repo.versionPrefs.preferredSourceId = source.id
                        preferred = source.id
                    }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    (if (selected) "✓ " else "") + source.name,
                    style = DvType.Caption,
                    color = if (selected) p.accentInk else p.text,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        CloudButton("关闭", onClick = onDismiss)
    }
}
