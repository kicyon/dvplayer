package com.dvplayer.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** 二维码矩阵：三端按 `rows` 里的 0/1 画方块。 */
@Serializable
data class CloudQr(
    val size: Int,
    val rows: List<String> = emptyList(),
)

/** 115 的可选登录端；夸克为空表。 */
@Serializable
data class CloudLoginApp(
    val id: String,
    val label: String,
    val recommended: Boolean = false,
)

@Serializable
data class CloudAccount(
    val userId: String = "",
    val userName: String = "",
    val isVip: Boolean = false,
    val memberType: String? = null,
    val avatarUrl: String? = null,
)

/** 开始登录的结果。`credential` 只在 Cookie 直登时出现。 */
@Serializable
data class CloudLoginStart(
    val session: String = "",
    val kind: String = "",
    val state: String = "waiting",
    val qr: CloudQr? = null,
    val hint: String = "",
    val pollAfterMs: Int = 1500,
    val expiresInMs: Long = 0,
    val app: String = "",
    val appLabel: String = "",
    val apps: List<CloudLoginApp> = emptyList(),
    val account: CloudAccount? = null,
    val credential: String? = null,
) {
    val isAuthorized: Boolean get() = state == "authorized"
}

/** 一次轮询的结果。`authorized` 时 `credential` 只出现这一次。 */
@Serializable
data class CloudLoginPoll(
    val state: String,
    val message: String = "",
    val pollAfterMs: Int = 1500,
    val account: CloudAccount? = null,
    val credential: String? = null,
) {
    val isAuthorized: Boolean get() = state == "authorized"
    val isTerminal: Boolean
        get() = state == "expired" || state == "canceled" || state == "failed"
}

/**
 * 115 / 夸克扫码登录。
 *
 * 会话、二维码矩阵与 Cookie 兑换都在共享核心；这里只做类型搬运。
 * **线程**：所有方法都是阻塞的（核心内部用同步 HTTP），必须在工作线程调用。
 */
object CloudLogin {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** 开始登录。`app` 只对 115 有效；`cookie` 非空时直接校验并返回已授权。 */
    fun start(
        kind: String,
        app: String = "",
        cookie: String = "",
        proxy: String = "",
    ): CloudLoginStart = call(CloudLoginStart.serializer()) {
        val request = StartRequest(kind = kind, app = app, cookie = cookie, proxy = proxy)
        Native.cloudLoginStart(json.encodeToString(StartRequest.serializer(), request))
    }

    fun poll(session: String): CloudLoginPoll =
        call(CloudLoginPoll.serializer()) { Native.cloudLoginPoll(session) }

    /** 取消会话；关掉登录界面时调，幂等。 */
    fun cancel(session: String) {
        if (session.isBlank()) return
        runCatching { Native.cloudLoginCancel(session) }
    }

    @Serializable
    private data class StartRequest(
        val kind: String,
        val app: String = "",
        val cookie: String = "",
        val proxy: String = "",
    )

    @Serializable
    private data class CloudEnvelope<T>(
        val ok: Boolean,
        val data: T? = null,
        val error: String? = null,
        val code: Long? = null,
    )

    private fun <T> call(
        serializer: kotlinx.serialization.KSerializer<T>,
        invoke: () -> String,
    ): T {
        val text = invoke()
        val envelope = try {
            json.decodeFromString(CloudEnvelope.serializer(serializer), text)
        } catch (err: SerializationException) {
            throw CoreException("网盘登录响应解析失败：${err.message}", null)
        }
        if (!envelope.ok) {
            throw CoreException(envelope.error ?: "网盘登录失败", envelope.code)
        }
        return envelope.data ?: throw CoreException("核心没有返回登录状态", null)
    }
}
