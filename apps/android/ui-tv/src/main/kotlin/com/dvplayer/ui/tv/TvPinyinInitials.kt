package com.dvplayer.ui.tv

import com.dvplayer.core.MediaItem
import com.dvplayer.data.SearchScopePlan
import java.util.concurrent.ConcurrentHashMap

/**
 * 搜索首字母直筛的纯逻辑：汉字→首字母映射、标题→首字母串、子序列匹配。
 *
 * 与键盘中文层（[PinyinDictionary]）共用同一份内置词典 [PinyinIndex.BUILTIN]：
 * 单字表「音节 汉字连写」按频率序，反转成 汉字→音节 映射时每个字取**第一次出现**
 * 的音节——即词典的第一读音，多音字兜底就按这个口径（不追全量多音，别过度工程）。
 *
 * 匹配规则（单测钉住 [TvPinyinInitialsTest]）：
 * - 查询词必须是 trim 后非空且全为 a-z（大小写不敏感）才走本地直筛；
 *   含汉字 / 数字 / 标点的查询不做首字母匹配（交给服务端 discover / 拼音键盘上屏）；
 * - 标题首字母串：汉字取词典首字母，**词典未收录的汉字跳过**（精选词典的覆盖
 * 局限，生僻字 / 地名用字会掉出首字母串）；ASCII 字母数字保留（转小写）；
 *   其余字符（标点 / 空白）跳过；
 * - 匹配 = 查询字母按顺序作为首字母串的**子序列**出现（不要求连续）：
 *   「l」命中首字母串含 l 的项，「lyb」命中 琅(l)琊(y)榜(b) 这类按序拼写。
 */

/**
 * 汉字→首字母映射：遍历单字表（LinkedHashMap，行序即频率序），每个字只记
 * 第一次出现的音节首字母——多音字取词典第一读音的兜底口径。
 */
internal fun buildCharInitials(index: PinyinIndex): Map<Char, Char> {
    val out = LinkedHashMap<Char, Char>()
    index.singleChars.forEach { (syllable, chars) ->
        if (syllable.isEmpty()) return@forEach
        val initial = syllable[0]
        chars.forEach { ch -> if (ch !in out) out[ch] = initial }
    }
    return out
}

/**
 * 标题→拼音首字母串。汉字查 [buildCharInitials] 映射；ASCII 字母数字保留小写；
 * 词典未收录的汉字与标点 / 空白跳过。空标题得空串。
 */
internal fun titleInitials(title: String, charInitials: Map<Char, Char>): String {
    val sb = StringBuilder(title.length)
    title.forEach { ch ->
        val initial = charInitials[ch]
        when {
            initial != null -> sb.append(initial)
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' -> sb.append(ch.lowercaseChar())
            else -> Unit
        }
    }
    return sb.toString()
}

/** 是否首字母直筛查询：trim 后非空且全为字母（a-z，大小写不敏感）。 */
internal fun isInitialQuery(query: String): Boolean {
    val q = query.trim()
    return q.isNotEmpty() && q.all { it in 'a'..'z' || it in 'A'..'Z' }
}

/**
 * 首字母子序列匹配：查询（trim）的字母按顺序出现在首字母串里即命中，
 * 不要求连续；两侧大小写不敏感（[titleInitials] 产出恒小写，这里双保险）。
 * 查询为空恒不命中（调用方先用 [isInitialQuery] 过滤）。
 */
internal fun matchesInitials(initials: String, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return false
    var pos = 0
    for (i in q.indices) {
        val qc = q[i]
        while (pos < initials.length && !initials[pos].equals(qc, ignoreCase = true)) pos++
        if (pos >= initials.length) return false
        pos++
    }
    return true
}

/**
 * 本地首字母过滤：查询不是首字母查询时返回空表（不做本地过滤，交服务端）；
 * 否则按 [matchesInitials] 过滤 [items]，保持原顺序。
 */
internal fun filterByInitials(
    items: List<MediaItem>,
    query: String,
    charInitials: Map<Char, Char>,
): List<MediaItem> {
    if (!isInitialQuery(query)) return emptyList()
    val q = query.trim().lowercase()
    return items.filter { matchesInitials(titleInitials(it.title, charInitials), q) }
}

/**
 * 双通道合并：本地首字母结果在前，服务端结果按条目 id 去重后补充在后。
 * 本地为空时原样返回服务端结果；服务端为空时只剩本地——两路都不出重复条目
 * （搜索重复条目曾崩过页面，合并口径必须去重）。
 */
internal fun mergeSearchResults(
    local: List<MediaItem>,
    server: List<MediaItem>,
): List<MediaItem> {
    if (local.isEmpty()) return server
    val localIds = local.mapTo(HashSet()) { it.id }
    return local + server.filterNot { it.id in localIds }
}

/**
 * 首字母索引的缓存键：搜索范围签名（排序后的 sources + libraries + 跨源开关）。
 * 同范围同键；范围一变即换键，旧缓存自然失效。
 */
internal fun initialIndexKey(plan: SearchScopePlan): String =
    "s=${plan.sources.sorted().joinToString(",")}" +
        "|l=${plan.libraries.sorted().joinToString(",")}" +
        "|x=${plan.crossSource}"

/**
 * 首字母索引的进程级缓存：范围签名→范围内条目（带标题，供本地过滤）。
 *
 * 失效口径：只按范围键命中；无 TTL、不落盘、进程结束即清空——媒体内容变化
 * 以服务端为准，索引只是本地过滤的加速器，重进搜索页（或换范围）才会重拉。
 */
internal object TvInitialIndexCache {
    private val entries = ConcurrentHashMap<String, List<MediaItem>>()

    fun get(key: String): List<MediaItem>? = entries[key]

    fun put(key: String, items: List<MediaItem>) {
        entries[key] = items
    }

    /** 清空缓存（测试隔离用）。 */
    fun clear() = entries.clear()
}

/** 首字母索引分页拉取的页大小（与搜索 discover 的 limit 同档）。 */
internal const val INITIAL_INDEX_PAGE_SIZE = 60

/**
 * 首字母索引的条目上限：大库不全量硬扫，分页拉到上限即停。
 * 超出部分不在本地索引里（服务端通道仍覆盖它们）。
 */
internal const val INITIAL_INDEX_ITEM_LIMIT = 1200