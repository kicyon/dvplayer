package com.dvplayer.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Plex 网页登录。
 *
 * Plex 没有「用户名 + 密码」接口：授权只能在 Plex 官方页面完成。核心持有 PIN
 * 流程，这里只把「浏览器地址 → 轮询 → 服务器」转成强类型对象。
 *
 * **线程**：所有方法都是阻塞的（核心内部用同步 HTTP），必须在工作线程调用。
 */
@Serializable
data class PlexLoginStart(
    val session: String,
    val authUrl: String,
    val pollAfterMs: Int = 2000,
)

/** 该 Plex 账号可见的一台服务器。`base` 与 `token` 可直接写进源配置。 */
@Serializable
data class PlexServer(
    val machineId: String,
    val name: String,
    val base: String,
    val token: String,
    val owned: Boolean = false,
    val online: Boolean = true,
    val httpsRequired: Boolean = false,
    val productVersion: String? = null,
    val lines: List<String> = emptyList(),
)

/** 一次轮询的结果。 */
@Serializable
data class PlexLoginPoll(
    val phase: String,
    val servers: List<PlexServer> = emptyList(),
    val pollAfterMs: Int = 2000,
) {
    val isAuthorized: Boolean get() = phase == "authorized"
    val isExpired: Boolean get() = phase == "expired"
}

/**
 * Plex 登录错误。核心这三条接口的错误码是字符串（`SESSION_UNKNOWN` /
 * `RATE_LIMITED`…），和通用 [CoreEnvelope] 的 Long code 不同，所以单独定义。
 */
class PlexLoginException(
    message: String,
    val code: String = "UNKNOWN",
    val retryable: Boolean = false,
) : Exception(message)

object PlexLogin {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** 这三条接口的独立外壳：`code` 是字符串。 */
    @Serializable
    private data class PlexEnvelope<T>(
        val ok: Boolean,
        val data: T? = null,
        val error: String? = null,
        val code: String? = null,
        val retryable: Boolean = false,
    )

    /** 开始一次登录。`deviceName` 会出现在 Plex 的授权页面上。 */
    fun start(deviceName: String = "DV Player"): PlexLoginStart =
        call(PlexLoginStart.serializer()) {
            Native.plexLoginStart(json.encodeToString(StartRequest.serializer(), StartRequest(deviceName)))
        }

    /** 轮询一次；[PlexLoginPoll.isAuthorized] 时 `servers` 就是可写进源配置的服务器。 */
    fun poll(session: String): PlexLoginPoll =
        call(PlexLoginPoll.serializer()) { Native.plexLoginPoll(session) }

    /** 放弃会话（关掉登录界面时调）。幂等，失败也不影响界面。 */
    fun cancel(session: String) {
        runCatching { Native.plexLoginCancel(session) }
    }

    @Serializable
    private data class StartRequest(@SerialName("deviceName") val deviceName: String)

    private fun <T> call(
        serializer: kotlinx.serialization.KSerializer<T>,
        invoke: () -> String,
    ): T {
        val text = invoke()
        val envelope = try {
            json.decodeFromString(PlexEnvelope.serializer(serializer), text)
        } catch (err: SerializationException) {
            throw PlexLoginException(
                "Plex 登录响应解析失败：${err.message}（原文：${text.take(200)}）",
                code = "INVALID_RESPONSE",
            )
        }
        if (!envelope.ok) {
            throw PlexLoginException(
                envelope.error ?: "Plex 登录失败",
                code = envelope.code ?: "UNKNOWN",
                retryable = envelope.retryable,
            )
        }
        return envelope.data ?: throw PlexLoginException(
            "核心没有返回登录状态", code = "MISSING_DATA")
    }
}
