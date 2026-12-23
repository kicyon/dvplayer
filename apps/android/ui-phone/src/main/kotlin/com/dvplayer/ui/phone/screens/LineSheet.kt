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
import androidx.compose.runtime.mutableIntStateOf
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
import com.dvplayer.core.DvCore
import com.dvplayer.core.LineInfo
import com.dvplayer.core.LineProbeReport
import com.dvplayer.core.ProbedLine
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.awaitBlockingOnDaemon
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 线路清单读取的超时预算。清单是纯解析（不联网），正常毫秒级返回；
 * 超过这个预算只可能是取数链路卡住（调度 / 原生调用不返回），给明确
 * 错误态而不是永久转圈。
 */
const val LINE_READ_TIMEOUT_MS = 10_000L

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
    /** 线路清单读取；默认走共享核心。测试注入用，语义与 [DvCore.inspectLines] 一致。 */
    readLines: (SourceConfig) -> List<LineInfo> = { DvCore.inspectLines(it) },
    /** 清单读取的超时预算，见 [LINE_READ_TIMEOUT_MS]；测试可缩短。 */
    readTimeoutMs: Long = LINE_READ_TIMEOUT_MS,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var lines by remember(config.id, config.base) { mutableStateOf<List<LineInfo>>(emptyList()) }
    var probed by remember(config.id, config.base) { mutableStateOf<Map<String, ProbedLine>>(emptyMap()) }
    var best by remember(config.id) { mutableStateOf<String?>(null) }
    // 读取态跟着 (id, base) 走：换源 / 切线后重开弹层，状态从头算，
    // 不残留上一个实例的 loading / 失败标记。
    var loading by remember(config.id, config.base) { mutableStateOf(true) }
    var loadFailed by remember(config.id, config.base) { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }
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

    LaunchedEffect(config.id, config.base, reloadTick) {
        loading = true
        loadFailed = false
        // 读取放独立线程 + 可取消等待：清单取数卡住时预算到点给错误态，
        // 不永久转圈（见 awaitBlockingOnDaemon 的注释）。
        val result = awaitBlockingOnDaemon(
            block = { readLines(config) },
            timeoutMs = readTimeoutMs,
            threadName = "dv-line-read",
        )
        when {
            // 超时 / 异常都落明确错误态：读取卡住时给重试入口，不永久转圈。
            result == null || result.isFailure -> loadFailed = true
            else -> lines = result.getOrNull().orEmpty()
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
                    .clip(RoundedCornerShape(DvRadius.Capsule))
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

                loadFailed -> Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "线路读取失败",
                        style = DvType.Caption,
                        color = p.faint,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                    )
                    Text(
                        "稍后再试一次，或重开弹层",
                        style = DvType.Micro,
                        color = p.faint,
                    )
                    Spacer(Modifier.size(10.dp))
                    LineActionButton(
                        text = "重试",
                        primary = true,
                        dark = p.isDark,
                        icon = DvGlyph.Refresh,
                        onClick = { reloadTick++ },
                    )
                }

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
            .clip(RoundedCornerShape(DvRadius.Control))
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
                        .clip(RoundedCornerShape(DvRadius.Badge))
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
                // 所有显示线路的地方统一用别名；地址放下面一行。
                Text(
                    line.name,
                    style = DvType.CardTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                if (line.scheme.isEmpty()) "地址格式无法解析"
                else "${line.address} · ${line.scheme}",
                style = DvType.Micro,
                color = p.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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


/** 行首类型图标：房子 / 地球 / 中继，和 mac / Windows 同一套 14×14 线性路径。 */
@Composable
private fun LineKindMark(kind: String, tint: Color) {
    Box(
        Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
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
    val shape = RoundedCornerShape(DvRadius.Control)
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
            fontSize = DvType.Caption.fontSize,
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
