package com.dvplayer.ui.phone.screens.cloud

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.dvplayer.core.CloudAccount
import com.dvplayer.core.CloudLogin
import com.dvplayer.core.CloudLoginApp
import com.dvplayer.core.CloudQr
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.ui.FixedMaskVisualTransformation
import com.dvplayer.ui.phone.ui.SecretRevealToggle
import com.dvplayer.ui.phone.ui.imeBringIntoView
import com.dvplayer.ui.phone.ui.rememberSecretReveal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 115 / 夸克登录区。
 *
 * 扫码、状态轮询、Cookie 兑换都在共享核心；这里只画二维码、切 115 登录端、
 * 粘贴 Cookie。登录成功后把不透明凭据交给父表单，由 SourceStore 写 Keystore。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CloudLoginPanel(
    kind: String,
    proxy: String,
    initialCredential: String,
    initialAccount: String,
    onAuthenticated: (credential: String, account: String) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val isP115 = kind.equals("p115", true)
    // 当前类型的最新值：begin 的在途请求回包时用它判断用户是否已切类型。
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
    var showCookie by remember(kind) { mutableStateOf(false) }
    var cookieText by remember(kind) { mutableStateOf("") }
    // Cookie 是长凭据：默认固定遮罩，点眼睛切回明文核对；切换不改值。
    val (cookieRevealed, toggleCookieReveal) = rememberSecretReveal()

    fun cancelSession() {
        val current = session ?: return
        session = null
        scope.launch(Dispatchers.IO) { CloudLogin.cancel(current) }
    }

    fun begin(useCookie: String? = null) {
        if (busy) return
        cancelSession()
        busy = true
        status = null
        statusIsError = false
        // 记下发起时的类型 / 扫码端：回包时若用户已切了网盘类型，
        // 这次启动创建的会话和结果都作废（见 onSuccess 里的守卫）。
        val startKind = kind
        val startApp = app
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    CloudLogin.start(kind = startKind, app = startApp, cookie = useCookie.orEmpty(), proxy = proxy)
                }
            }
            busy = false
            result.onSuccess { start ->
                // 请求期间切了网盘类型：撤掉为旧类型建的会话，状态和
                // onAuthenticated 都不写——否则旧类型的凭据会贴到新类型表单上。
                if (currentKind != startKind) {
                    if (start.session.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) { CloudLogin.cancel(start.session) }
                    }
                    return@onSuccess
                }
                apps = start.apps
                if (start.app.isNotBlank()) app = start.app
                if (start.isAuthorized) {
                    val token = start.credential.orEmpty()
                    if (token.isNotEmpty()) {
                        credential = token
                        account = start.account?.display() ?: account
                        onAuthenticated(token, account)
                        // 登录成功：粘贴框里的 Cookie 是凭据，立刻清掉。
                        cookieText = ""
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

    LaunchedEffect(session) {
        val current = session ?: return@LaunchedEffect
        // 发起轮询时的网盘类型：轮询在途时用户切了类型，回包作废——
        // 否则取消之后还会被旧类型的结果盖成「已登录」。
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
                    status = text
                    statusIsError = true
                    return@LaunchedEffect
                }
                status = "网络暂时不可用，正在重试…"
                statusIsError = false
                wait = (wait * 2).coerceIn(1500, 5000)
                continue
            }
            val value = poll.getOrThrow()
            // 轮询在途时切了类型：这次回包属于旧会话，丢弃。
            if (currentKind != startKind) return@LaunchedEffect
            if (value.isAuthorized) {
                val token = value.credential.orEmpty()
                if (token.isNotEmpty()) {
                    credential = token
                    account = value.account?.display() ?: account
                    onAuthenticated(token, account)
                    // 登录成功：粘贴框里的 Cookie 是凭据，立刻清掉。
                    cookieText = ""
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
                status = value.message.ifBlank { "登录会话已结束" }
                statusIsError = true
                return@LaunchedEffect
            }
            status = value.message.ifBlank { null }
            statusIsError = false
            wait = value.pollAfterMs.coerceIn(800, 30_000)
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Text(
            if (isP115) "115 账号" else "夸克账号",
            style = DvType.Caption,
            color = p.text,
        )
        Text(
            if (credential.isNotBlank()) {
                "已登录" + if (account.isBlank()) "" else "：$account"
            } else if (isP115) {
                "用 115 App 扫码；默认支付宝小程序，不影响网页端"
            } else {
                "用夸克 App 扫码，或粘贴 Cookie"
            },
            style = DvType.Micro,
            color = p.faint,
            modifier = Modifier.padding(top = 2.dp),
        )

        if (isP115 && apps.isNotEmpty()) {
            Text(
                "扫码端",
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                apps.forEach { item ->
                    val selected = item.id == app
                    Text(
                        item.label.removeSuffix("（推荐）"),
                        style = DvType.Micro,
                        color = if (selected) p.accent else p.muted,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .background(
                                if (selected) p.accent.copy(alpha = 0.14f) else p.surface,
                                RoundedCornerShape(DvRadius.Control),
                            )
                            .border(
                                1.dp,
                                if (selected) p.accent.copy(alpha = 0.5f) else p.divider,
                                RoundedCornerShape(DvRadius.Control),
                            )
                            .clickableNoRipple {
                                if (app != item.id) {
                                    app = item.id
                                    begin()
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                    )
                }
            }
        }

        if (qr != null) {
            Box(
                Modifier
                    .padding(top = 12.dp)
                    .size(188.dp)
                    .background(Color.White, RoundedCornerShape(DvRadius.Poster))
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                QrCanvas(qr!!)
            }
        }

        if (hint.isNotBlank() && qr != null) {
            Text(
                hint,
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier.padding(top = 8.dp),
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 10.dp),
        ) {
            if (session != null) {
                OutlinedButton(onClick = {
                    cancelSession()
                    qr = null
                    status = "已取消登录"
                    statusIsError = false
                }) {
                    Text("取消登录", style = DvType.Caption)
                }
                Spacer(Modifier.width(8.dp))
            }
            if (credential.isNotBlank()) {
                OutlinedButton(onClick = {
                    credential = ""
                    account = ""
                    begin()
                }) {
                    Text("重新登录", style = DvType.Caption)
                }
                Spacer(Modifier.width(8.dp))
            }
            OutlinedButton(onClick = { showCookie = !showCookie }) {
                Text(if (showCookie) "收起 Cookie" else "粘贴 Cookie", style = DvType.Caption)
            }
        }

        if (status != null) {
            Text(
                status!!,
                style = DvType.Micro,
                color = if (statusIsError) p.danger else p.faint,
                modifier = Modifier.padding(top = 6.dp),
            )
        }

        if (showCookie) {
            OutlinedTextField(
                value = cookieText,
                onValueChange = { cookieText = it },
                // Cookie 是长凭据：固定遮罩（不随长度打点、不泄字符数），登录成功后
                // 清空。点眼睛切回明文核对，切换只改显示、不改值。
                visualTransformation = if (cookieRevealed) {
                    VisualTransformation.None
                } else {
                    FixedMaskVisualTransformation()
                },
                trailingIcon = {
                    SecretRevealToggle(
                        revealed = cookieRevealed,
                        onToggle = toggleCookieReveal,
                        tint = p.faint,
                    )
                },
                label = { Text("Cookie", style = DvType.Micro) },
                placeholder = {
                    Text(
                        if (isP115) "粘贴包含 UID/CID/SEID 的整段 Cookie" else "粘贴包含 __puus 的整段 Cookie",
                        style = DvType.Micro,
                    )
                },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .imeBringIntoView(),
            )
            OutlinedButton(
                onClick = { begin(useCookie = cookieText.trim()) },
                enabled = cookieText.isNotBlank() && !busy,
                modifier = Modifier.padding(top = 8.dp),
            ) {
                Text(if (busy) "验证中…" else "用 Cookie 登录", style = DvType.Caption)
            }
        }
    }
}

private fun CloudAccount.display(): String =
    userName.ifBlank { userId }

@Composable
private fun QrCanvas(qr: CloudQr) {
    Canvas(Modifier.fillMaxWidth().height(168.dp)) {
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
