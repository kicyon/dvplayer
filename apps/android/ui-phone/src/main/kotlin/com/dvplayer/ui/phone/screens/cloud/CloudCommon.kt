package com.dvplayer.ui.phone.screens.cloud

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CatalogProfile
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI

/**
 * 网盘 / 自建库图片：既支持核心图片键（`src:catalog/...`，经仓库取），
 * 也支持 catalog `list` 直接返回的本地绝对路径（接近 / 海报缓存）。
 */
@Composable
fun CloudArt(
    path: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    targetWidth: Int = 0,
    sourceId: String? = null,
) {
    val p = DvTheme.palette
    val repo = com.dvplayer.ui.phone.ui.LocalRepo.current
    val rawPath = path?.trim().orEmpty()
    // catalog/...、syncobj:... 这类图片键统一经核心 hub imageSource 解析
    // （同步对象按需下载到本地），不当成 HTTP 或本地文件直接读。
    val trimmed = if (
        sourceId != null &&
        rawPath.isNotEmpty() &&
        !rawPath.startsWith("$sourceId:") &&
        (
            rawPath.startsWith("syncobj:") ||
                rawPath.startsWith("catalog/") ||
                rawPath.startsWith("catalogb/") ||
                rawPath.startsWith("catalog-still/")
            )
    ) "$sourceId:$rawPath" else rawPath
    val localFile = remember(trimmed) {
        when {
            trimmed.startsWith("file://") -> runCatching { File(URI(trimmed)) }.getOrNull()
            trimmed.startsWith("/") -> File(trimmed)
            else -> null
        }
    }
    var bitmap by remember(trimmed) {
        mutableStateOf<android.graphics.Bitmap?>(
            if (localFile == null) repo.cachedBitmap(trimmed.takeIf { it.isNotEmpty() }, targetWidth) else null,
        )
    }
    val sourceReady = repo.imagePathReady(trimmed)
    LaunchedEffect(trimmed, sourceReady, repo.catalogRevision) {
        if (!sourceReady) return@LaunchedEffect
        bitmap = runCatchingNoCancellation {
            if (localFile != null) {
                if (!localFile.isFile) null
                else withContext(Dispatchers.IO) { BitmapFactory.decodeFile(localFile.absolutePath) }
            } else if (trimmed.startsWith("syncobj:")) {
                // 对象缓存里的图片：走核心已有的 v2.object.cache 按需下载，不直连 HTTP。
                repo.cachedBitmap(trimmed, targetWidth) ?: repo.bitmap(trimmed, targetWidth)
            } else if (trimmed.isNotEmpty()) {
                repo.bitmap(trimmed, targetWidth)
            } else null
        }.getOrNull()
    }
    Box(
        modifier.clip(RoundedCornerShape(DvRadius.Poster)).background(p.surfaceAlt),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
            )
        } else {
            DvGlyph(DvGlyph.Media, tint = p.faint.copy(alpha = 0.35f), sizeDp = 22)
        }
    }
}

/** Base64 头像：只解码到内存展示，不落盘，也不展示 Cookie。 */
@Composable
private fun Avatar(base64: String, size: Dp) {
    val p = DvTheme.palette
    var bitmap by remember(base64) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(base64) {
        bitmap = withContext(Dispatchers.IO) {
            runCatching {
                val clean = base64.substringAfter("base64,")
                val bytes = Base64.decode(clean, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
    }
    Box(
        Modifier.size(size).clip(CircleShape).background(p.accentSoft),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            DvGlyph(DvGlyph.Star, tint = p.accentInk, sizeDp = (size.value * 0.4f).toInt())
        }
    }
}

/** 底部弹窗壳：滚动内容 + 标题 + 关闭（所有网盘工作台弹窗共用）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val p = DvTheme.palette
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        containerColor = p.surface,
        contentColor = p.text,
    ) {
        Box {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        style = DvType.SectionTitle,
                        color = p.text,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "关闭",
                        style = DvType.Caption,
                        color = p.muted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(DvRadius.Badge))
                            .clickableNoRipple(onDismiss)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    content()
                }
            }
            // 统一暗色应用内通知的宿主：sheet 是独立窗口，主窗口的根宿主会被
            // 它遮住，这里再挂一个——多宿主独立渲染、只有最上层可见。失败类
            // 提示（解绑 / 绑定失败）发生在 sheet 打开期间，靠它才看得见。
            DvToastHost(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            )
        }
    }
}

/**
 * 账号资料卡的状态：按源寄存在组合外面。
 *
 * 从详情 / 目录页返回会把资料卡移出组合，`remember` 的资料全丢、每次返回
 * 都重发一次 profile 请求；照 [CategoryState] 的约定寄存到这里，资料按
 * 刷新计数取一次就复用（手动「刷新」才重取）。开 `internal` 供单测构造。
 */
internal class CloudProfileState {
    var profile by mutableStateOf<CatalogProfile?>(null)
    var warning by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    /** 手动刷新计数：「刷新」按钮 +1，触发一次强制刷新。 */
    var tick by mutableIntStateOf(0)
    var refreshOnce by mutableStateOf(false)
    /** 上次成功取回资料时的刷新计数；与当前一致 → 返回不重发。 */
    var loadedTick: Int = -1
}

/** 资料卡状态缓存：最多留 8 个源（最近使用的优先）。只在主线程组合里读写，无需加锁。 */
private val cloudProfileStates = object : LinkedHashMap<String, CloudProfileState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CloudProfileState>,
    ): Boolean = size > MAX_CACHED_CLOUD_PROFILE_STATES
}

private const val MAX_CACHED_CLOUD_PROFILE_STATES = 8

@Composable
private fun rememberCloudProfileState(sourceId: String): CloudProfileState =
    remember(sourceId) {
        cloudProfileStates.getOrPut(sourceId) { CloudProfileState() }
    }

/** 账号资料卡：头像 / 昵称 / userId / 会员 / 容量与提示 / 刷新，离线兜底。 */
@Composable
fun CloudProfileCard(
    repo: DvRepository,
    sourceId: String,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val config = repo.configs.firstOrNull { it.id == sourceId }
    val state = rememberCloudProfileState(sourceId)

    LaunchedEffect(sourceId, state.tick) {
        if (state.loading) return@LaunchedEffect
        // 当前刷新计数下资料已取回（从详情 / 目录页返回）：复用缓存，不重发。
        if (state.profile != null && state.loadedTick == state.tick) return@LaunchedEffect
        state.loading = true
        val refresh = state.refreshOnce
        state.refreshOnce = false
        // 刷新计数记发请求时的快照：响应在飞期间用户再点刷新，这份
        // 旧一轮的资料不能冒充新一轮的结果（否则那一轮被静默吞掉）。
        val tickAtRequest = state.tick
        runCatchingNoCancellation { repo.catalog.profile(sourceId, refresh) }
            .onSuccess {
                state.profile = it
                state.warning = it.warning.takeIf { w -> w.isNotBlank() }
                state.loadedTick = tickAtRequest
            }
            .onFailure {
                // 离线 / 凭据过期：保留旧资料，只给一句可读提示，不显示原始 Cookie / 堆栈。
                // 失败不推进 loadedTick：下次返回再试。
                state.warning = "账号资料暂时无法刷新"
            }
        state.loading = false
    }

    val shape = RoundedCornerShape(DvRadius.Card)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(p.surface)
            .border(1.dp, if (p.isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f), shape)
            .padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val avatar = state.profile?.avatar.orEmpty()
            if (avatar.isNotEmpty()) {
                Avatar(avatar, if (compact) 28.dp else 40.dp)
            } else {
                Box(
                    Modifier
                        .size(if (compact) 28.dp else 40.dp)
                        .clip(CircleShape)
                        .background(p.accentSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    DvGlyph(DvGlyph.Star, tint = p.accentInk, sizeDp = if (compact) 13 else 17)
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                val display = state.profile?.displayName?.takeIf { it.isNotBlank() }
                    ?: config?.account?.takeIf { it.isNotBlank() }
                    ?: config?.name
                    ?: "网盘账号"
                Text(
                    display,
                    style = DvType.CardTitle,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val membership = state.profile?.membership?.takeIf { it.isNotBlank() }
                    ?: if (state.profile?.vip == true) "VIP 会员" else ""
                val sub = buildString {
                    if (membership.isNotEmpty()) append(membership)
                    val total = state.profile?.total
                    val used = state.profile?.used
                    if (total != null && total > 0 && used != null) {
                        if (isNotEmpty()) append(" · ")
                        append("${CloudNodes.formatSize(used)} / ${CloudNodes.formatSize(total)}")
                    }
                }
                if (sub.isNotEmpty()) {
                    Text(sub, style = DvType.Micro, color = p.muted, maxLines = 1)
                }
            }
            Text(
                if (state.loading) "刷新中…" else "刷新",
                style = DvType.Micro,
                color = if (state.loading) p.faint else p.accentInk,
                modifier = Modifier
                    .clip(RoundedCornerShape(DvRadius.Badge))
                    .clickableNoRipple {
                        if (!state.loading) {
                            state.refreshOnce = true
                            state.tick++
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        val used = state.profile?.used
        val total = state.profile?.total
        if (!compact && total != null && total > 0 && used != null) {
            Spacer(Modifier.height(8.dp))
            val fraction = (used.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat()
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(DvRadius.Capsule))
                    .background(p.surfaceAlt),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(fraction.coerceAtLeast(0.01f))
                        .height(5.dp)
                        .clip(RoundedCornerShape(DvRadius.Capsule))
                        .background(if (fraction > 0.9f) p.warning else p.accent),
                )
            }
        }
        state.warning?.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, style = DvType.Micro, color = p.warning)
        }
    }
}

/** 通用小按钮（弹窗 / 工具条）：与 DvPill 同一套观感，带按压反馈。
 *  [large] 为大尺寸档（横 24 / 竖 12，整高靠规范 44dp 大按钮档），
 *  用于表单保存这类主行动按钮；弹窗工具条维持小尺寸档。 */
@Composable
fun CloudButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    glyph: DvGlyph? = null,
    large: Boolean = false,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(DvRadius.Control)
    Row(
        modifier
            .clip(shape)
            .background(
                when {
                    !enabled -> p.surfaceAlt
                    primary -> p.accent
                    else -> p.accentSoft
                },
            )
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(
                horizontal = if (large) 24.dp else 12.dp,
                vertical = if (large) 12.dp else 8.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (glyph != null) {
            DvGlyph(
                glyph,
                tint = when {
                    !enabled -> p.faint
                    primary -> p.onAccent
                    else -> p.accentInk
                },
                sizeDp = 13,
            )
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text,
            style = DvType.Control,
            fontWeight = FontWeight.SemiBold,
            color = when {
                !enabled -> p.faint
                primary -> p.onAccent
                else -> p.accentInk
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 空态 / 错误 / 加载提示。 */
@Composable
fun CloudNotice(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    val p = DvTheme.palette
    Box(
        modifier.fillMaxWidth().padding(vertical = 28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = DvType.Caption,
            color = if (error) p.danger else p.faint,
        )
    }
}
