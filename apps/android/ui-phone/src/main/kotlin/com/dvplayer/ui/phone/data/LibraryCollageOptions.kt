package com.dvplayer.ui.phone.data

import java.text.BreakIterator
import java.util.Locale

enum class LibraryCollageStyle(val storedValue: String, val label: String) {
    Slice("slice", "斜切海报墙"),
    Tilt("tilt", "斜铺海报墙");

    companion object {
        fun fromStored(value: String?): LibraryCollageStyle =
            entries.firstOrNull { it.storedValue == value } ?: Slice
    }
}

/**
 * 合集卡默认开启：参考图 `ref-my-media-collections.png` 就是「左侧色块 + 库名 +
 * 右侧斜切海报拼贴」。不打开这个开关，卡片只能退回三格海报，和参考图不一致。
 *
 * 用户在设置里关掉仍然生效（存的是 false）。
 */
data class LibraryCollageOptions(
    val enabled: Boolean = true,
    val style: LibraryCollageStyle = LibraryCollageStyle.Slice,
)

internal data class LibraryCoverKey(
    val sourceId: String,
    val libraryId: String,
    val title: String,
    val style: LibraryCollageStyle,
    val arts: List<String>,
    val revision: Int,
    val refreshGeneration: Int,
)

internal fun collageArtPaths(paths: List<String>): List<String> =
    paths.asSequence().filter(String::isNotBlank).distinct().take(8).toList()

/**
 * Plex 统一回退图判据（三端同一口径）：「拼贴未启用 + plex」才显示品牌回退图。
 *
 * 不能用「封面 key 为空」当判据：connecting / reconnecting / 源未就绪时 key
 * 也为空，拼贴开着也会闪过回退图；macOS（!collage.enabled）与 Windows
 * （!options.Enabled）就是这个口径。
 */
internal fun usePlexLibraryFallback(collageEnabled: Boolean, sourceKind: String?): Boolean =
    !collageEnabled && sourceKind.equals("plex", ignoreCase = true)

internal fun libraryCoverTitle(title: String, serverNames: Collection<String>): String {
    val index = title.lastIndexOf(" · ")
    if (index <= 0) return title
    val suffix = title.substring(index + 3).trim()
    return if (suffix.isNotEmpty() && serverNames.any { it.equals(suffix, ignoreCase = true) }) {
        title.substring(0, index).trim()
    } else {
        title
    }
}

internal fun ellipsizeLibraryTitle(
    title: String,
    maxWidth: Float,
    measure: (String) -> Float,
): String {
    if (maxWidth <= 0f) return ""
    if (measure(title) <= maxWidth) return title
    val ellipsis = "…"
    if (measure(ellipsis) > maxWidth) return ""
    val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(title) }
    // Binary search the character boundaries: long server-provided names remain bounded.
    val boundaries = mutableListOf(0)
    var next = characters.next()
    while (next != BreakIterator.DONE) {
        boundaries += next
        next = characters.next()
    }
    var low = 0
    var high = boundaries.lastIndex
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (measure(title.substring(0, boundaries[middle]) + ellipsis) <= maxWidth) {
            low = middle
        } else {
            high = middle - 1
        }
    }
    return title.substring(0, boundaries[low]) + ellipsis
}
