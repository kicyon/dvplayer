package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.dvplayer.design.DvAccent
import com.dvplayer.design.DvAccentPreset

/** 主题深浅：跟随系统 / 固定深色 / 固定浅色。 */
enum class AppearanceMode(val id: String, val label: String) {
    System("system", "跟随系统"),
    Dark("dark", "深色"),
    Light("light", "浅色"),
    ;

    companion object {
        /// 默认深色：桌面端首启也是深色界面，三端观感要一致。
        /// 用户在设置里选「跟随系统 / 浅色」照样生效，只是不再默认落在浅色上。
        fun byId(id: String?): AppearanceMode =
            entries.firstOrNull { it.id == id?.trim() } ?: Dark
    }
}

/**
 * 外观偏好：主题深浅 + 主题色。
 *
 * 键和桌面端同名（`appearance.mode` / `appearance.accent`），值格式也一致：
 * 预设 id（`amber` / `blue` / …）或 `custom:RRGGBB`。将来两端同步设置能直接对上。
 *
 * 状态是 Compose 可观察的（[mode] / [accentStored]），设置页改一下整棵界面立刻重绘；
 * 播放页是另一个进程内的 Activity，只读 [accentOf]。
 */
class AppearancePrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var mode: AppearanceMode by mutableStateOf(AppearanceMode.byId(prefs.getString(KEY_MODE, null)))
        private set

    /** 存的原值：预设 id、`custom:RRGGBB`，或 null（还没设置过）。 */
    var accentStored: String? by mutableStateOf(prefs.getString(KEY_ACCENT, null))
        private set

    /** 当前主题色的主色（填充色），文字色由 [DvAccent] 派生。 */
    val accentBase: Color get() = DvAccent.baseOf(accentStored)

    /** 当前选中的预设；自定义色返回 null。 */
    val preset: DvAccentPreset? get() = DvAccent.presetOf(accentStored)

    /** 存的是 `custom:RRGGBB`（设置页据此展开自定义区）。 */
    val isCustom: Boolean get() = DvAccent.customHex(accentStored) != null

    fun chooseMode(value: AppearanceMode) {
        if (value == mode) return
        mode = value
        prefs.edit().putString(KEY_MODE, value.id).apply()
    }

    fun choosePreset(value: DvAccentPreset) {
        val stored = DvAccent.encode(value)
        if (stored == accentStored) return
        accentStored = stored
        persistAccent()
    }

    /**
     * 自定义色：拖滑块时每帧都会调，[persist] 为 false 时不落盘，
     * 松手再调 [persistAccent]——否则拖动一次要写几十遍 SharedPreferences。
     */
    fun setCustom(argb: Int, persist: Boolean) {
        accentStored = DvAccent.encodeCustom(argb)
        if (persist) persistAccent()
    }

    fun persistAccent() {
        val stored = accentStored
        val editor = prefs.edit()
        if (stored == null) editor.remove(KEY_ACCENT) else editor.putString(KEY_ACCENT, stored)
        editor.apply()
    }

    /** 恢复默认主题色（等于没设置过）。 */
    fun resetAccent() {
        accentStored = null
        prefs.edit().remove(KEY_ACCENT).apply()
    }

    companion object {
        private const val FILE = "dv_appearance"
        private const val KEY_MODE = "appearance.mode"
        private const val KEY_ACCENT = "appearance.accent"

        /** 只读一次主色（播放页这种不需要响应式的地方用）。 */
        fun accentOf(context: Context): Color {
            val raw = context.applicationContext
                .getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getString(KEY_ACCENT, null)
            return DvAccent.baseOf(raw)
        }

        /** 自定义色当前取值的 RGB（0xRRGGBB），给滑块做初始值。 */
        fun rgbOf(color: Color): Int = color.toArgb() and 0xFFFFFF
    }
}
