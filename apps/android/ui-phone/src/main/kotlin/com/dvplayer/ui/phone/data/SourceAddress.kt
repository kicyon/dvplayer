package com.dvplayer.ui.phone.data

/**
 * 媒体源地址的解析与拼装。
 *
 * 用户不该被逼着敲 `http://`：手机键盘上打协议头很费劲，而且从别处复制来的
 * 地址常常已经带了协议。这里统一成「主机 + 端口」两栏输入，粘贴完整地址时
 * 自动拆开；保存时再拼回核心要的完整 URL。
 */
object SourceAddress {

    /** 解析出来的地址三要素。 */
    data class Parts(
        /** `http` / `https`。 */
        val scheme: String,
        /** 主机名或 IP，不含协议和端口。 */
        val host: String,
        /** 端口；null 表示用该协议的默认端口。 */
        val port: Int?,
    ) {
        /** 拼回完整 URL（不带尾部斜杠）。 */
        fun toUrl(): String {
            val h = host.trim()
            if (h.isEmpty()) return ""
            // IPv6 字面量要带方括号，否则 `::1` 里的冒号会被当成端口分隔。
            val hostText = if (h.contains(':') && !h.startsWith("[")) "[$h]" else h
            val p = port?.takeIf { it in 1..65535 }
            return if (p == null) "$scheme://$hostText" else "$scheme://$hostText:$p"
        }
    }

    /**
     * 由三栏（协议胶囊 + 主机栏 + 端口栏）拼出核心要的完整 URL。
     *
     * 主机栏可能残留协议或端口（手打完整地址、粘贴后没拆干净都算），这里统一
     * 再解析一次：地址里显式写了协议就听它的，否则用胶囊选的；端口栏填了就以
     * 端口栏为准，留空则用地址里带的端口，再没有就用 [fallbackPort]。
     */
    fun compose(
        scheme: String,
        host: String,
        portText: String,
        fallbackPort: Int? = null,
    ): String {
        val text = host.trim()
        if (text.isEmpty()) return ""
        val parsed = parse(text, scheme)
        // 显式带了协议但 parse 拒了（非 http/https，或 URL 本身残缺）：返回空，
        // 不拼 `https://ftp://…` 这类怪 URL。提交侧会先被 [validate] 的报错拦住，
        // 这里是兜底，别让任何调用方把怪字符串存进 base。
        if (parsed == null && text.contains("://")) return ""
        val chosenScheme = if (text.contains("://")) parsed?.scheme ?: scheme else scheme
        val chosenPort = portText.trim().toIntOrNull() ?: parsed?.port ?: fallbackPort
        return Parts(chosenScheme, parsed?.host ?: text, chosenPort).toUrl()
    }

    /**
     * 该类源是否参与多线路（自动 / 手动切换）。
     *
     * 只有走 HTTP 的服务器源支持；本地目录和 SMB / NFS / WebDAV 挂载永远只用
     * `base`，路径不能被当成线路去连。
     */
    fun supportsLines(kind: String): Boolean =
        kind.lowercase() in setOf("fnos", "feiniu", "emby", "jellyfin", "plex")

    /** 各类型的默认端口（用户没填端口时提示用）。 */
    fun defaultPort(kind: String): Int? = when (kind) {
        "emby" -> 8096
        "jellyfin" -> 8096
        "plex" -> 32400
        "fnos", "feiniu" -> 8005
        else -> null
    }

    /**
     * 解析用户输入。
     *
     * 支持这些写法，全部认：
     * - `http://192.168.1.10:8096`（完整 URL，从浏览器复制来的）
     * - `https://media.example.com`
     * - `192.168.1.10:8096`（主机 + 端口，没协议）
     * - `192.168.1.10`
     * - `media.example.com:8005`
     *
     * 协议缺省时按 `https` 优先还是 `http` 优先？——用 [fallbackScheme]，
     * 默认 `http`：局域网 Emby / FnOS 基本都是明文，公网才配 https，
     * 用户真要走 https 就在地址里带上，或手动切协议。
     *
     * 显式写了 http / https 以外的协议（`ftp://`、`file://` 之类）一律拒掉：
     * 服务器源只走 HTTP(S)——添加页的协议胶囊只有这两个选项，核心线路层
     * （`core/media` 的 `lines.rs`）也只认这两个协议。放行的话会原样存成
     * base、连接时才失败，不如在入口就拦下。
     */
    fun parse(raw: String, fallbackScheme: String = "http"): Parts? {
        var text = raw.trim()
        if (text.isEmpty()) return null

        // 去掉粘贴时可能带上的路径 / 查询串：`http://host:8096/web/index.html`
        var scheme = fallbackScheme
        val schemeMatch = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://").find(text)
        if (schemeMatch != null) {
            scheme = schemeMatch.groupValues[1].lowercase()
            if (scheme != "http" && scheme != "https") return null
            text = text.substring(schemeMatch.value.length)
        }

        // 去掉路径、查询、锚点、末尾斜杠。
        text = text.substringBefore('/').substringBefore('?').substringBefore('#')
        // 去掉可能残留的 `user@`（URL 里带账号的写法）。
        text = text.substringAfterLast('@')
        if (text.isBlank()) return null

        var host: String
        var port: Int? = null

        // IPv6 字面量 `[::1]:8096`
        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0) return null
            host = text.substring(1, close)
            val rest = text.substring(close + 1)
            if (rest.startsWith(":")) {
                port = rest.substring(1).toIntOrNull() ?: return null
            }
        } else {
            // 只在「最后一段是纯数字」时才当端口，避免把 IPv6 里的冒号当端口。
            val lastColon = text.lastIndexOf(':')
            if (lastColon >= 0) {
                val maybePort = text.substring(lastColon + 1)
                if (maybePort.isNotEmpty() && maybePort.all { it.isDigit() }) {
                    host = text.substring(0, lastColon)
                    port = maybePort.toIntOrNull() ?: return null
                } else {
                    host = text
                }
            } else {
                host = text
            }
            // 只剩一个冒号（`10.0.0.5:` / 裸写 `::1`）连不上，别让它拼成怪 URL。
            if (host.startsWith(':') || host.endsWith(':')) return null
        }

        host = host.trim()
        if (host.isEmpty()) return null

        // 四段数字按 IP 校验；其余当主机名，只做基本字符检查。
        val ipLike = Regex("^\\d+(\\.\\d+){3}$")
        if (ipLike.matches(host)) {
            val octets = host.split('.').map { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it == null || it !in 0..255 }) return null
        } else if (host.any { it.isWhitespace() }) {
            return null
        }

        if (port != null && port !in 1..65535) return null
        return Parts(scheme = scheme, host = host, port = port)
    }

    /**
     * 校验 + 给出可读的错误。
     *
     * 只拦「一定连不上」的写法，不做 DNS / 连通性检查。
     */
    fun validate(host: String, portText: String): String? {
        if (host.isBlank()) return null
        if (host.any { it.isWhitespace() }) return "地址里不能有空格"

        val port = portText.trim()
        if (port.isNotEmpty()) {
            val value = port.toIntOrNull() ?: return "端口必须是数字"
            if (value !in 1..65535) return "端口超出 1–65535"
        }

        // 用户可能整段粘进「主机」那一栏，这里也认一下。
        val parsed = parse(host)
        if (parsed == null) {
            // 显式写了协议但不是 http/https：parse 已拒，给个说得清缘由的文案，
            // 别让用户对着「格式不对」猜半天。
            val explicit = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://")
                .find(host.trim())?.groupValues?.get(1)?.lowercase()
            if (explicit != null && explicit != "http" && explicit != "https") {
                return "只支持 http / https 地址"
            }
            return "地址格式不对，检查主机名或 IP"
        }
        if (parsed.host.isBlank()) return "地址里没有主机名"

        val ipLike = Regex("^\\d+(\\.\\d+){3}$")
        if (ipLike.matches(parsed.host)) {
            val octets = parsed.host.split('.').map { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it == null || it !in 0..255 }) {
                return "IP 地址不合法，检查是不是少写了一段"
            }
        }
        return null
    }

    /** 端口栏的提示：该类型的默认端口，没有就留空。 */
    fun portHint(kind: String): String = defaultPort(kind)?.toString().orEmpty()

    /**
     * 这段输入是不是「整段地址」，该拆进三栏。
     *
     * 只在能确定是完整地址时才拆：带 `://`，或「主机:端口」且端口是纯数字。
     * 逐字符敲协议时中间会经过 `https:`（冒号后为空），那时不能拆，否则
     * `https:` 会被当成主机名，后面的字符全接错地方。
     */
    fun shouldSplit(raw: String): Boolean {
        val text = raw.trim()
        if (text.contains("://")) return true
        // IPv6 带端口：`[::1]:8096`
        if (Regex("^\\[[^]]+]:\\d+$").matches(text)) return true
        // 主机 / IP 带端口：`192.168.1.10:8096`、`media.example.com:8005`
        return Regex("^[^:/\\s]+:\\d+$").matches(text)
    }
}
