package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf

/** Per-source preferences. Legacy global service-kind choices are deliberately not inherited. */
class LibraryCollagePrefs(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("dv_library_covers_v1", Context.MODE_PRIVATE)
    private val values = mutableStateMapOf<String, LibraryCollageOptions>()

    init {
        val stored = prefs.all
        val ids = stored.keys.mapNotNull {
            when {
                it.startsWith(ENABLED) -> it.removePrefix(ENABLED)
                it.startsWith(STYLE) -> it.removePrefix(STYLE)
                else -> null
            }
        }.distinct()
        ids.forEach { id ->
            values[id] = LibraryCollageOptions(
                // 没存过就用默认值（true）：新装应用直接是参考图的拼贴样式。
                enabled = stored[ENABLED + id] as? Boolean ?: LibraryCollageOptions().enabled,
                style = LibraryCollageStyle.fromStored(stored[STYLE + id] as? String),
            )
        }
    }

    operator fun get(sourceId: String): LibraryCollageOptions =
        values[sourceId] ?: LibraryCollageOptions()

    fun save(sourceId: String, options: LibraryCollageOptions) {
        require(sourceId.isNotBlank())
        prefs.edit()
            .putBoolean(ENABLED + sourceId, options.enabled)
            .putString(STYLE + sourceId, options.style.storedValue)
            .apply()
        values[sourceId] = options
    }

    fun remove(sourceId: String) {
        prefs.edit().remove(ENABLED + sourceId).remove(STYLE + sourceId).apply()
        values.remove(sourceId)
    }

    private companion object {
        const val ENABLED = "enabled:"
        const val STYLE = "style:"
    }
}
