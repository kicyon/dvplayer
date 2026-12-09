package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DvCore
import com.dvplayer.core.LineInfo
import com.dvplayer.core.LineProbeReport
import com.dvplayer.core.ProbedLine
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 线路选择器（底部弹层）。
 *
 * 类型 / 协议 / 端口 / 测速全部来自共享核心（`core/media/src/lines.rs`），
 * 这里只画：每条线路一行，当前线路打勾，底部一键测速 + 自动选择最快。
 * 打开即测一轮，延迟是选线路最有用的信息。
 *
 * 颜色用 [LineColors] 固定的一套琥珀色，和 macOS / Windows 同一张脸，
 * 不跟各端主题色走。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LineSheet(
    config: SourceConfig,
    onDismiss: () -> Unit,
    onSwitch: (String) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var lines by remember(config.id, config.base) { mutableStateOf<List<LineInfo>>(emptyList()) }
    var probed by remember(config.id, config.base) { mutableStateOf<Map<String, ProbedLine>>(emptyMap()) }
    var best by remember(config.id) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var probing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    suspend fun probe(): LineProbeReport? {
        if (probing) return null
        probing = true
        note = null
        val report = withContext(Dispatchers.IO) {
            runCatching { DvCore.probeLines(config) }.getOrNull()
        }
        probing = false
        if (report == null) {
            note = "测速失败，请稍后重试"
            return null
        }
        probed = report.lines.associateBy { it.url }
        best = report.best
        if (report.best == null) note = "没有可达的线路"
        return report
    }

    LaunchedEffect(config.id, config.base) {
        lines = withContext(Dispatchers.IO) {
            runCatching { DvCore.inspectLines(config) }.getOrElse { emptyList() }
        }
        loading = false
        if (lines.size > 1) probe()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(p.divider),
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            // 标题行：标题 + 服务器名，和 mac / Windows 同一顺序。
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("线路", style = DvType.SectionTitle, color = p.text)
                Spacer(Modifier.width(8.dp))
                Text(
                    config.name,
                    style = DvType.Caption,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (probing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.6.dp,
                        color = p.faint,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("测速中…", style = DvType.Micro, color = p.faint)
                }
            }

            Spacer(Modifier.size(12.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        if (p.isDark) Color.White.copy(alpha = 0.08f)
                        else Color.Black.copy(alpha = 0.09f),
                    ),
            )
            Spacer(Modifier.size(12.dp))

            when {
                loading -> Text(
                    "正在读取线路…",
                    style = DvType.Caption,
                    color = p.faint,
                    modifier = Modifier.padding(vertical = 24.dp),
                )

                lines.isEmpty() -> Text(
                    "这个源没有可用的线路。",
                    style = DvType.Caption,
                    color = p.faint,
                    modifier = Modifier.padding(vertical = 24.dp),
                )

                else -> Box(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        lines.forEach { line ->
                            LineRowItem(
                                line = line,
                                probed = probed[line.url],
                                probing = probing,
                                onClick = {
                                    if (line.current) {
                                        onDismiss()
                                    } else {
                                        onSwitch(line.url)
                                    }
                                },
                            )
                        }
                        if (lines.size > 7) {
                            Spacer(Modifier.height(20.dp))
                        }
                    }
                    if (lines.size > 7) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(12.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, p.surface),
                                    ),
                                ),
                        )
                    }
                }
            }

            if (lines.size > 7) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    DvGlyph(DvGlyph.ChevronDown, tint = p.faint, sizeDp = 10)
                }
            }

            Spacer(Modifier.size(14.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                LineActionButton(
                    text = "一键测速",
                    primary = false,
                    dark = p.isDark,
                    icon = DvGlyph.Refresh,
                    onClick = { scope.launch { probe() } },
                )
                Spacer(Modifier.weight(1f))
                LineActionButton(
                    text = "自动选择最快",
                    primary = true,
                    dark = p.isDark,
                    onClick = {
                        scope.launch {
                            val report = if (best == null) probe() else null
                            val target = best ?: report?.best
                            if (target == null) {
                                note = "没有可达的线路"
                            } else if (target == config.base) {
                                note = "已是最快线路"
                            } else {
                                onSwitch(target)
                            }
                        }
                    },
                )
            }

            note?.let {
                Text(
                    it,
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun LineRowItem(
    line: LineInfo,
    probed: ProbedLine?,
    probing: Boolean,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    val tint = kindTint(line.kind, p.isDark)
    val latency = probed?.latencyMs
    val latencyText = when {
        latency != null -> if (latency < 1) "<1 ms" else "$latency ms"
        probed != null -> "不可达"
        probing -> "检测中…"
        else -> "未测速"
    }
    val latencyColor = when (probed?.latencyTone) {
        "good" -> LineColors.local
        "slow" -> LineColors.remote(p.isDark)
        "unreachable" -> LineColors.unreachable(p.isDark)
        else -> p.faint
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(if (line.current) LineColors.selectedBackground(p.isDark) else Color.Transparent)
            .clickableNoRipple(onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LineKindMark(line.kind, tint)
        Spacer(Modifier.width(10.dp))

        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(tint.copy(alpha = 0.14f))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        line.kindLabel,
                        style = DvType.Micro,
                        fontWeight = FontWeight.SemiBold,
                        color = tint,
                    )
                }
                Spacer(Modifier.width(6.dp))
                AddressWithPort(
                    host = line.host,
                    port = line.port,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                if (line.scheme.isEmpty()) "地址格式无法解析" else "${line.scheme} · 端口 ${line.port}",
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        Spacer(Modifier.width(10.dp))
        Text(
            latencyText,
            style = DvType.Micro,
            color = latencyColor,
            textAlign = TextAlign.End,
            modifier = Modifier.width(64.dp),
        )
        Spacer(Modifier.width(10.dp))

        if (line.current) {
            Box(
                Modifier
                    .size(15.dp)
                    .clip(CircleShape)
                    .background(LineColors.accent),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(DvGlyph.Check, tint = LineColors.onAccent, sizeDp = 9)
            }
        } else {
            Box(
                Modifier
                    .size(15.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, LineColors.circle(p.isDark), CircleShape),
            )
        }
    }
}

/**
 * 地址列：主机名中间省略，端口单独固定显示。
 *
 * Compose 的 [TextOverflow.Ellipsis] 只做尾部省略，长 plex.direct 域名会把
 * 端口一起吃掉；这里按可用宽度对主机名做中间省略，`:port` 永远保留。
 */
@Composable
private fun AddressWithPort(
    host: String,
    port: Int,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val style = DvType.CardTitle.copy(fontWeight = FontWeight.SemiBold)
    val measurer = rememberTextMeasurer()
    val suffix = ":$port"
    val displayHost = if (host.contains(':')) "[$host]" else host
    val suffixWidth = with(measurer) {
        measure(AnnotatedString(suffix), style = style).size.width
    }

    BoxWithConstraints(modifier) {
        val budget = (constraints.maxWidth - suffixWidth).coerceAtLeast(0)
        val shownHost = remember(displayHost, budget) {
            middleEllipsize(displayHost, budget, measurer, style)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                shownHost,
                style = style,
                color = p.text,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                suffix,
                style = style,
                color = p.text,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** 在 [maxWidth] 内保留首尾、用省略号连接；宽度不够时返回空串。 */
private fun middleEllipsize(
    text: String,
    maxWidth: Int,
    measurer: androidx.compose.ui.text.TextMeasurer,
    style: TextStyle,
): String {
    if (maxWidth <= 0) {
        return ""
    }
    if (measurer.measure(AnnotatedString(text), style = style).size.width <= maxWidth) {
        return text
    }

    val ellipsis = "…"
    var low = 0
    var high = text.length
    var best = ellipsis
    while (low <= high) {
        val keep = (low + high) / 2
        val head = keep / 2
        val tail = keep - head
        val candidate = buildString {
            append(text.take(head))
            append(ellipsis)
            if (tail > 0) {
                append(text.takeLast(tail))
            }
        }
        if (measurer.measure(AnnotatedString(candidate), style = style).size.width <= maxWidth) {
            best = candidate
            low = keep + 1
        } else {
            high = keep - 1
        }
    }
    return best
}

/** 行首类型图标：房子 / 地球 / 中继，和 mac / Windows 同一套 14×14 线性路径。 */
@Composable
private fun LineKindMark(kind: String, tint: Color) {
    Box(
        Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(tint.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(14.dp)) {
            val unit = size.minDimension / 14f
            fun u(value: Float) = value * unit
            val stroke = Stroke(
                width = 1.4.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            )
            when (kind) {
                "local" -> {
                    val path = Path().apply {
                        moveTo(u(2.2f), u(6.4f))
                        lineTo(u(7.0f), u(2.0f))
                        lineTo(u(11.8f), u(6.4f))
                        moveTo(u(3.4f), u(5.8f))
                        lineTo(u(3.4f), u(11.8f))
                        lineTo(u(10.6f), u(11.8f))
                        lineTo(u(10.6f), u(5.8f))
                    }
                    drawPath(path, tint, style = stroke)
                }

                "relay" -> {
                    val path = Path().apply {
                        moveTo(u(10.8f), u(3.2f))
                        cubicTo(u(8.6f), u(1.6f), u(5.5f), u(1.7f), u(3.7f), u(3.4f))
                        cubicTo(u(1.7f), u(5.3f), u(1.7f), u(8.7f), u(3.7f), u(10.6f))
                        cubicTo(u(5.6f), u(12.4f), u(8.9f), u(12.4f), u(10.8f), u(10.8f))
                        moveTo(u(8.5f), u(1.2f))
                        lineTo(u(11.3f), u(2.1f))
                        lineTo(u(10.4f), u(4.8f))
                    }
                    drawPath(path, tint, style = stroke)
                }

                else -> {
                    drawCircle(
                        color = tint,
                        radius = u(4.8f),
                        center = Offset(size.width / 2f, size.height / 2f),
                        style = stroke,
                    )
                    drawLine(
                        color = tint,
                        start = Offset(u(2.2f), u(7f)),
                        end = Offset(u(11.8f), u(7f)),
                        strokeWidth = stroke.width,
                    )
                    val path = Path().apply {
                        moveTo(u(7f), u(2.2f))
                        cubicTo(u(4.2f), u(4.2f), u(4.2f), u(9.8f), u(7f), u(11.8f))
                        cubicTo(u(9.8f), u(9.8f), u(9.8f), u(4.2f), u(7f), u(2.2f))
                    }
                    drawPath(path, tint, style = stroke)
                }
            }
        }
    }
}

@Composable
private fun LineActionButton(
    text: String,
    primary: Boolean,
    dark: Boolean,
    icon: DvGlyph? = null,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(9.dp)
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(shape)
            .background(
                if (primary) LineColors.accent
                else if (dark) Color.White.copy(alpha = 0.06f)
                else Color.Black.copy(alpha = 0.04f),
            )
            .border(
                1.dp,
                if (primary) Color.Transparent
                else if (dark) Color.White.copy(alpha = 0.10f)
                else Color.Black.copy(alpha = 0.08f),
                shape,
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            DvGlyph(icon, tint = if (primary) LineColors.onAccent else p.text, sizeDp = 12)
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text,
            fontSize = 12.5.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
            color = if (primary) LineColors.onAccent else p.text,
            maxLines = 1,
        )
    }
}

private fun kindTint(kind: String, dark: Boolean): Color = when (kind) {
    "local" -> LineColors.local
    "relay" -> LineColors.accent
    else -> LineColors.remote(dark)
}

/** 三端固定的一套线路选择器颜色（不跟主题色走）。 */
private object LineColors {
    val accent = Color(0xFFFFB020)
    val onAccent = Color(0xFF1A1200)
    val local = Color(0xFF4ADE80)

    fun selectedBackground(dark: Boolean): Color =
        if (dark) Color(0xFF392A0E) else Color(0xFFFDF5E7)

    fun circle(dark: Boolean): Color =
        if (dark) Color(0xFF3B3B49) else Color(0xFFD7DBE2)

    fun remote(dark: Boolean): Color =
        if (dark) Color(0xFFBDBDCB) else Color(0xFF4B5361)

    fun unreachable(dark: Boolean): Color =
        if (dark) Color(0xFFE5484D) else Color(0xFFC8261B)
}
