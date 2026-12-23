package com.dvplayer.player

/**
 * 光盘标题表的解析与展示格式化（原盘播放用）。
 *
 * 数据来源是 mpv 的 `edition-list` 属性：盘 demuxer 把蓝光 / DVD 的每个标题
 * 变成一个 edition（TITLE 元数据形如 `title: 1 (01:42:00.000) (00000.mpls)`，
 * libbluray ≥ 1.5 还会在尾部追加标题名），菜单可用时末尾追加一条合成项
 * `Disc Menu`。用 `mpv_get_property_string` 读回来是 JSON 数组：
 * `[{"id":0,"title":"…","default":false,"metadata":{…}}, …]`。
 *
 * 这里不依赖 org.json（JVM 单测里它是 stub），用手写的字段扫描器解析；
 * 转义按标准 JSON 处理（`\" \\ \/ \b \f \n \r \t \uXXXX`）。注意 mpv 的 JSON
 * 写出端把非 ASCII 字节逐个转成 `\u00XX`，所以解码先收集字节再按 UTF-8 还原。
 */

/** 光盘标题表里的一行（由 mpv `edition-list` 解析而来）。 */
data class DiscTitle(
    /** edition-list 里的索引，也是切标题时给 mpv `edition` 属性的值。 */
    val index: Int,
    /** 展示文案，如 `标题 1 · 1:42:00` / `盘内菜单`。 */
    val label: String,
    /** 标题时长（毫秒）；内核没报时为 null。 */
    val durationMs: Long? = null,
    /** 是否盘内菜单合成项（选中它 = 进盘菜单，而不是播某个标题）。 */
    val isMenu: Boolean = false,
    /** 是否默认标题（edition-list 的 default 字段；正片续播入口认它）。 */
    val isDefault: Boolean = false,
)

object DiscEditions {

    /** 菜单可用时内核追加的合成项标题（demux_disc 写死的字串）。 */
    const val MENU_TITLE = "Disc Menu"

    /** TITLE 元数据里的时长段：`(H:MM:SS.mmm)`（mpv 的 %H:%M:%S.%T 格式）。 */
    private val DURATION_REGEX = Regex("""\((\d+):(\d{2}):(\d{2})\.(\d{3})\)""")

    /** 标题编号段：`title: N`。 */
    private val NUMBER_REGEX = Regex("""^title:\s*(\d+)""")

    /** 尾部括号段（标题名候选）：最后一个 `(...)`。 */
    private val TAIL_GROUP_REGEX = Regex("""\(([^()]*)\)\s*$""")

    /** 时长段的裸形态（不带外层括号）：`(01:42:00.000)` 里的内容。 */
    private val DURATION_PLAIN_REGEX = Regex("""\d+:\d{2}:\d{2}\.\d{3}""")

    /**
     * 解析 `edition-list` 的 JSON 字符串；null / 空数组 / 解析失败都返回空列表
     * （非盘片源、内核还没解析完都走这里，调用方拿空列表当「没有标题表」）。
     */
    fun parseEditionList(json: String?): List<DiscTitle> {
        if (json.isNullOrBlank()) return emptyList()
        val src = json
        var pos = 0
        fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
        skipWs()
        if (pos >= src.length || src[pos] != '[') return emptyList()
        pos++

        val out = mutableListOf<DiscTitle>()
        while (true) {
            skipWs()
            if (pos >= src.length) break
            when (src[pos]) {
                ']' -> {
                    pos++
                    return out
                }
                ',' -> pos++
                '{' -> {
                    pos++
                    var id = -1
                    var title: String? = null
                    var isDefault = false
                    var closed = false
                    while (pos < src.length) {
                        skipWs()
                        if (pos >= src.length) break
                        val c = src[pos]
                        if (c == '}') {
                            pos++
                            closed = true
                            break
                        }
                        if (c != '"') {
                            pos++
                            continue
                        }
                        val key = scanString(src, pos)
                        pos = key.second
                        skipWs()
                        if (pos >= src.length || src[pos] != ':') continue
                        pos++
                        skipWs()
                        if (pos >= src.length) break
                        when (src[pos]) {
                            '"' -> {
                                val value = scanString(src, pos)
                                pos = value.second
                                if (key.first == "title") title = value.first
                            }
                            '{', '[' -> pos = skipNested(src, pos)
                            else -> {
                                // 数字 / true / false / null：扫到分隔符为止。
                                val start = pos
                                while (pos < src.length && src[pos] !in ",}]") pos++
                                val token = src.substring(start, pos).trim()
                                when (key.first) {
                                    "id" -> id = token.toIntOrNull() ?: id
                                    "default" -> isDefault = token == "true"
                                }
                            }
                        }
                    }
                    // 截断的对象（没收到收尾括号）不算数：坏输入宁可少一行。
                    if (closed && (id >= 0 || title != null)) {
                        val index = if (id >= 0) id else out.size
                        out += toDiscTitle(index, title, isDefault)
                    }
                }
                else -> return out
            }
        }
        return out
    }

    /** 由 edition 的 TITLE 元数据构造一行；元数据缺失时按索引给兜底文案。 */
    private fun toDiscTitle(index: Int, title: String?, isDefault: Boolean = false): DiscTitle {
        val isMenu = title == MENU_TITLE
        return DiscTitle(
            index = index,
            label = labelOf(index, title),
            durationMs = parseDurationMs(title),
            isMenu = isMenu,
            isDefault = isDefault,
        )
    }

    /**
     * 展示文案：`标题 N · 时长 · 标题名`（各段缺哪段省哪段）；
     * 合成项固定显示「盘内菜单」。TITLE 缺失时退回 `标题 <索引+1>`。
     */
    fun labelOf(index: Int, title: String?): String {
        if (title.isNullOrBlank()) return "标题 ${index + 1}"
        // 菜单合成项显示中文（内核元数据是英文哨兵值）。
        if (title == MENU_TITLE) return "盘内菜单"
        val number = NUMBER_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: (index + 1)
        val parts = mutableListOf("标题 $number")
        parseDurationMs(title)?.let { parts += formatDuration(it) }
        // 尾部括号段是标题名（libbluray ≥ 1.5）：时长段 / mpls 编号段不算。
        TAIL_GROUP_REGEX.find(title)?.groupValues?.get(1)
            ?.takeIf {
                it.isNotEmpty() && !it.endsWith(".mpls") &&
                    !DURATION_PLAIN_REGEX.matches(it)
            }
            ?.let { parts += it }
        return parts.joinToString(" · ")
    }

    /** 从 TITLE 元数据里解析时长（毫秒）；没有时长段返回 null。 */
    fun parseDurationMs(title: String?): Long? {
        if (title == null) return null
        val match = DURATION_REGEX.find(title) ?: return null
        val (h, m, s, ms) = match.destructured
        val hours = h.toLongOrNull() ?: return null
        val minutes = m.toLongOrNull() ?: return null
        val seconds = s.toLongOrNull() ?: return null
        val millis = ms.toLongOrNull() ?: return null
        return hours * 3_600_000 + minutes * 60_000 + seconds * 1_000 + millis
    }

    /** 时长展示（与播放页时钟同口径）：有小时 `H:MM:SS`，否则 `MM:SS`。 */
    fun formatDuration(ms: Long): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /**
     * 扫一个 JSON 字符串（[start] 指向起始引号），返回（解码文本，收尾引号后的位置）。
     * 非 ASCII 内容按 mpv 写出端的形态还原：`\u00XX` 是逐字节转义，先收集字节
     * 再按 UTF-8 解码；源串里的字面非 ASCII 字符照常按 UTF-8 写入。
     */
    private fun scanString(src: String, start: Int): Pair<String, Int> {
        val bytes = java.io.ByteArrayOutputStream()
        var i = start + 1
        while (i < src.length) {
            val c = src[i]
            when {
                c == '"' -> {
                    i++
                    break
                }
                c == '\\' -> {
                    i++
                    if (i >= src.length) break
                    when (val e = src[i]) {
                        '"' -> bytes.write('"'.code)
                        '\\' -> bytes.write('\\'.code)
                        '/' -> bytes.write('/'.code)
                        'b' -> bytes.write('\b'.code)
                        'f' -> bytes.write('\u000C'.code)
                        'n' -> bytes.write('\n'.code)
                        'r' -> bytes.write('\r'.code)
                        't' -> bytes.write('\t'.code)
                        'u' -> {
                            if (i + 4 < src.length) {
                                val code = src.substring(i + 1, i + 5).toIntOrNull(16)
                                if (code != null) {
                                    // 本转义占掉的字符数（代理对占 10）。
                                    var consumed = 4
                                    when {
                                        code <= 0xFF -> bytes.write(code)
                                        Character.isHighSurrogate(code.toChar()) -> {
                                            // 代理对（标准 JSON 写出端的形态；mpv
                                            // 写出端不产这种）：与后随低代理段合成
                                            // 码点再按 UTF-8 写入。
                                            var low = -1
                                            if (i + 10 < src.length &&
                                                src[i + 5] == '\\' && src[i + 6] == 'u'
                                            ) {
                                                low = src.substring(i + 7, i + 11)
                                                    .toIntOrNull(16) ?: -1
                                            }
                                            if (low in 0xDC00..0xDFFF) {
                                                val cp = 0x10000 +
                                                    ((code - 0xD800) shl 10) +
                                                    (low - 0xDC00)
                                                writeUtf8(bytes, String(Character.toChars(cp)))
                                                consumed = 10
                                            } else {
                                                // 孤立高代理：按替换字符兜底。
                                                writeUtf8(bytes, "\uFFFD")
                                            }
                                        }
                                        else -> writeUtf8(bytes, String(Character.toChars(code)))
                                    }
                                    i += consumed
                                }
                            }
                        }
                        else -> bytes.write(e.code)
                    }
                }
                c.code < 0x80 -> bytes.write(c.code)
                else -> {
                    // 字面非 ASCII：代理对整体编码，单字符按 UTF-8 写入。
                    if (i + 1 < src.length &&
                        Character.isHighSurrogate(c) &&
                        Character.isLowSurrogate(src[i + 1])
                    ) {
                        writeUtf8(bytes, src.substring(i, i + 2))
                        i++
                    } else {
                        writeUtf8(bytes, src.substring(i, i + 1))
                    }
                }
            }
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8) to i
    }

    /** 按 UTF-8 把字符串写入字节缓冲（非 ASCII / 代理对都正确编码）。 */
    private fun writeUtf8(bytes: java.io.ByteArrayOutputStream, s: String) {
        for (b in s.toByteArray(Charsets.UTF_8)) bytes.write(b.toInt())
    }

    /** 跳过一个嵌套值（对象 / 数组），返回闭合括号后的位置。 */
    private fun skipNested(src: String, start: Int): Int {
        var i = start
        var depth = 0
        var inString = false
        while (i < src.length) {
            val c = src[i]
            when {
                inString -> when {
                    c == '\\' -> i++
                    c == '"' -> inString = false
                }
                c == '"' -> inString = true
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
                else -> Unit
            }
            i++
        }
        return i
    }
}

/**
 * 盘内菜单状态防抖（会话轮询 `disc-menu-active` 用）。
 *
 * 菜单换页（一级 → 二级）时内核会瞬间报一次 false 再报 true（桌面端实测
 * 20～40ms），直接采信会把「菜单还开着」误判成「已进正片」：控制层闪回来、
 * 进度被菜单时间污染。规则：true 立即生效；false 连续 [confirmReads] 次
 * 轮询才认定菜单收起（桌面端用 700ms 定时器做同一件事）。
 */
class DiscMenuGate(private val confirmReads: Int = 2) {

    /** 防抖后的菜单状态。 */
    var value: Boolean = false
        private set

    private var falseStreak = 0

    /** 喂入一次轮询读数，返回防抖后的状态。 */
    fun observe(rawActive: Boolean): Boolean {
        if (rawActive) {
            value = true
            falseStreak = 0
        } else {
            falseStreak++
            if (falseStreak >= confirmReads) value = false
        }
        return value
    }

    /** 复位（会话重载时调用：新文件的菜单状态从头观察）。 */
    fun reset() {
        value = false
        falseStreak = 0
    }
}