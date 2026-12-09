package com.dvplayer.ui.phone.data

import com.dvplayer.core.MediaLibrary
import java.text.BreakIterator

/**
 * 一个媒体库在首页上的显示设置。
 *
 * [alias] 只改本机显示名，空 = 用服务器原名；[hidden] 只影响首页入口，
 * 不改服务器上的库，也不影响搜索 / 详情。
 */
data class HomeLibraryEntry(
    val id: String,
    val alias: String = "",
    val hidden: Boolean = false,
)

/** 解析后的库：显示名已经套过别名，[hidden] 表示是否从首页隐藏。 */
data class HomeLibraryItem(
    val library: MediaLibrary,
    val title: String,
    val hidden: Boolean,
)

/**
 * 首页媒体库的顺序 / 别名 / 可见性。
 *
 * 规则三端一致（macOS `HomeLibraries.swift`、Windows `HomeLibraryConfig.cs`）：
 * - 配置里有的按配置顺序；服务器新出现、配置里没有的追加到末尾并默认显示；
 * - 配置里已不存在的 id 忽略；
 * - 别名去首尾空白、最多 [MAX_ALIAS] 个字素簇（emoji / 组合字符不截半，
 *   与 macOS `prefix`、.NET `SubstringByTextElements` 同口径），
 *   空 = 用 [fallbackTitle] 清洗过的原名；
 * - 别名是用户自己起的名字，不再走文件名清洗。
 */
object HomeLibraryConfig {
    const val MAX_ALIAS = 24

    fun normalize(
        libs: List<MediaLibrary>,
        entries: List<HomeLibraryEntry>,
    ): List<HomeLibraryEntry> {
        val known = libs.mapTo(HashSet()) { it.id }
        val seen = HashSet<String>()
        val result = ArrayList<HomeLibraryEntry>(libs.size)
        entries.forEach { entry ->
            if (entry.id.isBlank() || entry.id !in known || !seen.add(entry.id)) return@forEach
            result += entry.copy(alias = entry.alias.trim().truncateToGraphemes(MAX_ALIAS))
        }
        libs.forEach { lib ->
            if (seen.add(lib.id)) result += HomeLibraryEntry(lib.id)
        }
        return result
    }

    fun resolve(
        libs: List<MediaLibrary>,
        entries: List<HomeLibraryEntry>,
        fallbackTitle: (String) -> String,
    ): List<HomeLibraryItem> {
        val byId = libs.associateBy { it.id }
        return normalize(libs, entries).map { entry ->
            val lib = byId.getValue(entry.id)
            HomeLibraryItem(
                library = lib,
                title = entry.alias.ifBlank { fallbackTitle(lib.title) },
                hidden = entry.hidden,
            )
        }
    }
}

/**
 * 按字素簇（grapheme cluster）截断：emoji、组合音标、旗帜这类多码位
 * 字符不会被从中间切断。三端一致——macOS 用 `String.prefix`、
 * Windows 用 `StringInfo.SubstringByTextElements`，都是字素簇口径；
 * Kotlin 的 `String.take` 数的是 UTF-16 码元，会在代理对中间下刀。
 *
 * 注意 `java.text.BreakIterator` 对区域指示符对（旗帜 🇨🇳）每个 RI 都
 * 给一个边界，会把一面旗数成两个字素簇；这里把 RI 段内落在「半旗」
 * 位置的边界滤掉，和另外两端的整旗口径对齐。
 */
internal fun String.truncateToGraphemes(max: Int): String {
    if (isEmpty()) return this
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(this)

    var boundary = iterator.next()
    // BreakIterator 的首个边界依 JDK 实现可能是 0（起点）或直接是
    // 第一个字形簇的结尾：0 不算一个字形，跳过再数。
    if (boundary == 0) boundary = iterator.next()

    var count = 0
    var end = length
    while (boundary != BreakIterator.DONE) {
        if (!splitsRegionalIndicatorPair(boundary)) {
            count++
            if (count == max) {
                end = boundary
                break
            }
        }
        boundary = iterator.next()
    }
    return if (count < max) this else substring(0, end)
}

/** [boundary] 是否落在两个区域指示符之间（会把一面旗切成半个）。 */
private fun String.splitsRegionalIndicatorPair(boundary: Int): Boolean {
    if (boundary < 2 || boundary + 2 > length) return false
    if (!isRegionalIndicator(boundary - 2) || !isRegionalIndicator(boundary)) return false
    // 数一下这一段 RI 已经积了几个：奇数个说明下一个 RI 和它拼同一面旗。
    var q = boundary
    while (q >= 2 && isRegionalIndicator(q - 2)) q -= 2
    return ((boundary - q) / 2) % 2 == 1
}

private fun String.isRegionalIndicator(index: Int): Boolean {
    if (index < 0 || index + 1 >= length) return false
    val high = this[index]
    val low = this[index + 1]
    if (!Character.isHighSurrogate(high) || !Character.isLowSurrogate(low)) return false
    return Character.toCodePoint(high, low) in 0x1F1E6..0x1F1FF
}
