package com.dvplayer.ui.tv

import com.dvplayer.core.readableResolution
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.ItemSource
import com.dvplayer.data.VersionMode
import com.dvplayer.data.VersionPrefsStore
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme

/** TV 版本列表弹层：DPAD 可操作，离线行灰显不可播；支持仅当前版本切换。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvVersionSheet(
    rows: List<ItemSource>,
    currentItemId: String?,
    currentOnly: Boolean,
    onToggleCurrentOnly: () -> Unit,
    onPick: (ItemSource) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text("选择播放版本", color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvPill(
                    text = if (currentOnly) "仅当前版本 · 开" else "仅当前版本",
                    selected = currentOnly,
                    onClick = onToggleCurrentOnly,
                )
            }
            Spacer(Modifier.height(12.dp))
            if (rows.isEmpty()) {
                Text("暂无可用版本", color = palette.faint, fontSize = 13.sp)
            } else {
                rows.forEach { row ->
                    TvVersionRow(
                        source = row,
                        current = row.itemId == currentItemId,
                        onClick = { onPick(row) },
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            TvDialogButton("关闭", onClick = onDismiss)
        }
    }
}

@Composable
private fun TvVersionRow(
    source: ItemSource,
    current: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    val available = source.available
    val label = source.label?.takeIf { it.isNotBlank() }
        ?: readableResolution(source.resolution)
        ?: source.sourceName
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = available,
                onClick = onClick,
            )
            .background(if (focused) palette.glass else Color.Transparent, shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                color = if (available) palette.text else palette.faint,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (current) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "当前",
                    color = palette.accentInk,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .background(palette.accentSoft, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 1.5.dp),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                source.sourceName,
                color = if (available) palette.subtle else palette.faint,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (!available) "离线 / 不可用" else sourceProgressLabel(source.progress),
                color = palette.faint,
                fontSize = 11.sp,
            )
        }
    }
}

/** TV 版本偏好弹层：模式（自动 / 优先来源 / 每次询问）与优先来源。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvVersionPrefsDialog(
    prefs: VersionPrefsStore,
    sourceOptions: List<Pair<String, String>>,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    var mode by remember { mutableStateOf(prefs.mode) }
    var preferred by remember { mutableStateOf(prefs.preferredSourceId) }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text("版本偏好", color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text("同一部片 / 同一集有多个来源时默认选哪一版", color = palette.faint, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvPill(
                    text = "自动选择",
                    selected = mode == VersionMode.Auto,
                    onClick = {
                        mode = VersionMode.Auto
                        prefs.mode = VersionMode.Auto
                    },
                )
                TvPill(
                    text = "优先指定来源",
                    selected = mode == VersionMode.PreferSource,
                    onClick = {
                        mode = VersionMode.PreferSource
                        prefs.mode = VersionMode.PreferSource
                    },
                )
                TvPill(
                    text = "每次询问",
                    selected = mode == VersionMode.Ask,
                    onClick = {
                        mode = VersionMode.Ask
                        prefs.mode = VersionMode.Ask
                    },
                )
            }
            if (mode == VersionMode.PreferSource) {
                Spacer(Modifier.height(12.dp))
                Text("优先来源", color = palette.faint, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    sourceOptions.forEach { (id, name) ->
                        TvPill(
                            text = name,
                            selected = preferred == id,
                            onClick = {
                                preferred = id
                                prefs.preferredSourceId = id
                            },
                        )
                    }
                    if (sourceOptions.isEmpty()) {
                        Text("还没有可选的媒体源", color = palette.faint, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                when (mode) {
                    VersionMode.Auto -> "按原记录、记住的版本和进度自动选择。"
                    VersionMode.PreferSource -> "自动选择时优先来自指定来源的版本。"
                    VersionMode.Ask -> "有多个可用版本且没有续播记录时先让你选。"
                },
                color = palette.muted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(14.dp))
            TvDialogButton("关闭", onClick = onDismiss)
        }
    }
}
