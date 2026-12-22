package com.dvplayer.ui.tv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CloudAccount
import com.dvplayer.core.CloudLogin
import com.dvplayer.core.CloudLoginApp
import com.dvplayer.core.CloudQr
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV 端网盘（115 / 夸克）扫码登录区：TV 出二维码，手机 App 扫码授权。
 *
 * 口径移植手机侧 CloudLoginPanel（扫码会话、轮询节奏都在共享核心，这里只
 * 画二维码、切 115 登录端、回报状态）；TV 仅扫码登录、不做 Cookie 兜底，
 * 只有扫码一条路。二维码白底黑块放大到 260dp（手机 188dp），TV 观看距离下
 * 也够大够亮；轮询初始 1500ms、网络抖动退避到 5000ms，与手机一致。
 *
 * 状态机：
 * - 无凭据：自动出码（新增场景）；终态（过期 / 取消 / 失败）后由
 *   「获取二维码」按钮重新发起，不自动循环（二维码 300s 过期是常态）。
 * - 会话进行中：轮询核心，「取消登录」可随时收。
 * - 有凭据：显示「已登录：账号」，「重新登录」换账号（同手机编辑态口径）。
 *
 * 弹层销毁时 cancel 核心会话兜底（幂等；失败还有核心 300s TTL 兜底）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvCloudLogin(
    kind: String,
    proxy: String,
    initialCredential: String,
    initialAccount: String,
    onAuthenticated: (credential: String, account: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    val isP115 = kind.equals("p115", true)
    // 当前类型的最新值：begin 的在途请求回包时用它判断是否已作废。
    val currentKind by rememberUpdatedState(kind)

    var app by remember(kind) { mutableStateOf("alipaymini") }
    var apps by remember(kind) { mutableStateOf<List<CloudLoginApp>>(emptyList()) }
    var session by remember(kind) { mutableStateOf<String?>(null) }
    var qr by remember(kind) { mutableStateOf<CloudQr?>(null) }
    var hint by remember(kind) { mutableStateOf("") }
    var status by remember(kind) { mutableStateOf<String?>(null) }
    var statusIsError by remember(kind) { mutableStateOf(false) }
    var credential by remember(kind) { mutableStateOf(initialCredential) }
    var account by remember(kind) { mutableStateOf(initialAccount) }
    var busy by remember(kind) { mutableStateOf(false) }

    fun cancelSession() {
        val current = session ?: return
        session = null
        scope.launch(Dispatchers.IO) { CloudLogin.cancel(current) }
    }

    /** 向核心发起一次扫码会话（阻塞调用放 IO）；成功则出二维码并开始轮询。 */
    fun begin() {
        if (busy) return
        cancelSession()
        busy = true
        status = null
        statusIsError = false
        // 记下发起时的类型 / 扫码端：回包时若已作废（切类型），会话与结果都丢掉。
        val startKind = kind
        val startApp = app
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    CloudLogin.start(kind = startKind, app = startApp, proxy = proxy)
                }
            }
            busy = false
            result.onSuccess { start ->
                if (currentKind != startKind) {
                    if (start.session.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) { CloudLogin.cancel(start.session) }
                    }
                    return@onSuccess
                }
                apps = start.apps
                if (start.app.isNotBlank()) app = start.app
                if (start.isAuthorized) {
                    // TV 只走扫码（cookie 恒空），正常不会直接已授权；防御性承接。
                    val token = start.credential.orEmpty()
                    if (token.isNotEmpty()) {
                        credential = token
                        account = start.account?.display() ?: account
                        onAuthenticated(token, account)
                        qr = null
                        session = null
                        status = "已登录" + if (account.isBlank()) "" else "：$account"
                        statusIsError = false
                    } else {
                        status = "核心没有返回登录凭据"
                        statusIsError = true
                    }
                } else {
                    session = start.session
                    qr = start.qr
                    hint = start.hint
                    status = null
                    statusIsError = false
                }
            }.onFailure { err ->
                status = err.message ?: "网盘登录失败"
                statusIsError = true
            }
        }
    }

    // 面板被销毁时把核心里的扫码会话也丢掉；cancel 幂等，失败有 TTL 兜底。
    DisposableEffect(Unit) {
        onDispose {
            session?.let { id -> GlobalScope.launch(Dispatchers.IO) { CloudLogin.cancel(id) } }
        }
    }

    // 新加源时自动出二维码；编辑已有源先显示「已登录」，等用户点重新登录。
    LaunchedEffect(kind) {
        if (credential.isBlank()) begin()
    }

    // 轮询（照手机 CloudLoginPanel 口径）：初始 1500ms，网络抖动退避到 5000ms；
    // 过期 / 取消 / 失败是终态，终态后不自动重发，由「获取二维码」按钮再来。
    LaunchedEffect(session) {
        val current = session ?: return@LaunchedEffect
        val startKind = currentKind
        var wait = 1500
        while (session == current) {
            delay(wait.toLong())
            if (session != current) return@LaunchedEffect
            val poll = runCatching {
                withContext(Dispatchers.IO) { CloudLogin.poll(current) }
            }
            if (poll.isFailure) {
                val text = poll.exceptionOrNull()?.message ?: "登录状态读取失败"
                // 会话不存在 / 过期是终态，直接停；网络抖动继续退避。
                if (text.contains("AUTH_EXPIRED") || text.contains("不存在")) {
                    session = null
                    qr = null
                    // 凭据失效明确指向重新扫码，不套通用失败文案。
                    status = "扫码已过期或凭据已失效，请重新扫码登录"
                    statusIsError = true
                    return@LaunchedEffect
                }
                status = "网络暂时不可用，正在重试…"
                statusIsError = false
                wait = (wait * 2).coerceIn(1500, 5000)
                continue
            }
            val value = poll.getOrThrow()
            // 轮询在途时类型作废：这次回包丢弃。
            if (currentKind != startKind) return@LaunchedEffect
            if (value.isAuthorized) {
                val token = value.credential.orEmpty()
                if (token.isNotEmpty()) {
                    credential = token
                    account = value.account?.display() ?: account
                    onAuthenticated(token, account)
                    qr = null
                    session = null
                    status = "已登录" + if (account.isBlank()) "" else "：$account"
                    statusIsError = false
                } else {
                    session = null
                    status = "核心没有返回登录凭据"
                    statusIsError = true
                }
                return@LaunchedEffect
            }
            if (value.isTerminal) {
                session = null
                qr = null
                status = when (value.state) {
                    // 过期明确指向重扫。
                    "expired" -> "扫码已过期，请重新扫码登录"
                    "canceled" -> "已取消登录"
                    else -> value.message.ifBlank { "登录失败，请重试" }
                }
                statusIsError = value.state != "canceled"
                return@LaunchedEffect
            }
            status = value.message.ifBlank { null }
            statusIsError = false
            wait = value.pollAfterMs.coerceIn(800, 30_000)
        }
    }

    // 左二维码、右信息栈：说明 → 核心 hint → 扫码端 → 动作 → 状态行。
    // hint 放右栏说明之后而非二维码下方：左栏只有 260dp 的码，表单滚动视口
    // 放不下「码 + 折行 hint」，hint 会被裁在视口下缘；右栏整行宽可完整折行。
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 二维码。白底黑块 260dp（手机 188dp），TV 远距离也可扫。
            Box(
                Modifier
                    .size(260.dp)
                    .background(Color.White, RoundedCornerShape(10.dp))
                    .padding(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val matrix = qr
                if (matrix != null) {
                    QrCanvas(matrix)
                } else {
                    Text(
                        when {
                            credential.isNotBlank() -> "已登录"
                            busy -> "正在获取二维码…"
                            else -> "等待登录"
                        },
                        color = Color(0xFF666666),
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.width(18.dp))
            // 右：说明 + 核心 hint + 扫码端胶囊（仅 115）+ 动作按钮 + 状态行。
            Column(Modifier.weight(1f)) {
                Text(
                    if (credential.isNotBlank()) {
                        "已登录" + if (account.isBlank()) "" else "：$account"
                    } else if (isP115) {
                        "用 115 App 扫码；默认支付宝小程序，不影响网页端"
                    } else {
                        "用夸克 App 扫码授权登录"
                    },
                    color = palette.text,
                    fontSize = 13.5.sp,
                )
                if (hint.isNotBlank() && qr != null) {
                    Text(
                        hint,
                        color = palette.faint,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (isP115 && apps.isNotEmpty()) {
                    Text(
                        "扫码端",
                        color = palette.muted,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        apps.forEach { item ->
                            TvLoginAppChip(
                                // 胶囊只留首段名：括号注记（推荐 / 网页端互踢）
                                // 不进胶囊，选中网页端时核心 hint 会给出互踢提醒。
                                text = item.label.substringBefore("（"),
                                selected = item.id == app,
                                onClick = {
                                    if (app != item.id) {
                                        app = item.id
                                        begin()
                                    }
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                // 动作钮走弹层标准次按钮（玻璃胶囊 + 焦点环），与弹层按钮体系
                // 同语言；不再用表单大按钮悬在内容区中间。单一节点按状态换文案：
                // if/else 分支切换会销毁重建节点、焦点弹回名称字段。
                TvDialogButton(
                    text = when {
                        session != null -> "取消登录"
                        credential.isNotBlank() -> "重新登录"
                        else -> "获取二维码"
                    },
                    // 「取消登录」恒可点；busy（获取二维码在飞）期间禁用「获取/
                    // 重新登录」的视觉反馈，与旧 TvFormButton 分支语义一致。
                    enabled = session != null || !busy,
                    onClick = {
                        if (session != null) {
                            cancelSession()
                            qr = null
                            status = "已取消登录"
                            statusIsError = false
                        } else {
                            begin()
                        }
                    },
                )
                status?.let { text ->
                    Text(
                        text,
                        color = if (statusIsError) palette.danger else palette.faint,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

/**
 * 扫码端选择胶囊（登录区专用）：容器恒可见——选中 accentSoft 底 + accent
 * 描边 + 主色字，未选玻璃底 + 发丝描边 + muted 字，焦点环 2dp 主色（与
 * [TvPill] 同语言，但暗底上未选项不再是散字）。单行不折行，长标签在调用方
 * 取首段名。
 */
@Composable
private fun TvLoginAppChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(
                when {
                    selected -> palette.accentSoft
                    focused -> palette.glassPill
                    else -> palette.glass
                },
                shape,
            )
            .border(
                1.dp,
                if (selected) palette.accent.copy(alpha = 0.55f) else palette.divider,
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = when {
                selected -> palette.accentInk
                focused -> palette.text
                else -> palette.muted
            },
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

internal fun CloudAccount.display(): String =
    userName.ifBlank { userId }

/**
 * 二维码画布：按 [CloudQr.rows] 的 0/1 画方块（移植手机侧 QrCanvas，
 * 尺寸放大到 TV 档）。白底由外层 Box 提供，这里只画黑块。
 */
@Composable
private fun QrCanvas(qr: CloudQr) {
    Canvas(Modifier.fillMaxWidth().height(236.dp)) {
        val modules = qr.size.coerceAtLeast(1)
        val cell = size.minDimension / modules
        val left = (size.width - cell * modules) / 2f
        val top = (size.height - cell * modules) / 2f
        qr.rows.forEachIndexed { y, row ->
            row.forEachIndexed { x, bit ->
                if (bit == '1') {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(left + x * cell, top + y * cell),
                        size = Size(cell + 0.35f, cell + 0.35f),
                    )
                }
            }
        }
    }
}