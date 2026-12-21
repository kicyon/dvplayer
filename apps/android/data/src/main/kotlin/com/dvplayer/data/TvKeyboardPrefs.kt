package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** TV 端键盘模式的两个取值。 */
enum class TvKeyboardMode(val id: String) {
    /** 屏幕键盘（默认）：应用内 [com.dvplayer.ui.tv.TvKeyboard] 拼音键盘，不依赖 IME。 */
    Screen("screen"),

    /** 系统键盘：设备输入法 IME；键盘样式与候选由系统决定，应用不干预。 */
    System("system"),
    ;

    companion object {
        /** 落盘 id 还原；没写过或认不出都回屏幕键盘（默认档）。 */
        fun fromId(id: String?): TvKeyboardMode = entries.firstOrNull { it.id == id } ?: Screen
    }
}

/**
 * TV 端「键盘」偏好：屏幕键盘（默认）/ 系统键盘。
 *
 * 与其它 Prefs 同款用 Compose state 包一层：设置页切换后即时生效，
 * TvApp 把当前值经 LocalTvKeyboardMode 提供给全部文本输入处（搜索页、
 * 源表单、直播表单、各输入弹层），无需重启。设备没有可用输入法时
 * （可用 IME 判定见 ui-tv 的 tvHasUsableIme）输入处回退屏幕键盘并提示；
 * 本偏好只记录用户的选择，不承担可用性判定。
 */
class TvKeyboardPrefs(context: Context) {

    companion object {
        private const val FILE = "dv_tv_keyboard"
        private const val KEY_MODE = "keyboard_mode"
    }

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 用户选的键盘模式；键没写过时是屏幕键盘。 */
    var mode by mutableStateOf(TvKeyboardMode.fromId(sp.getString(KEY_MODE, null)))
        private set

    /** 落盘 [mode]；改动即时生效（输入处读当前值）。 */
    fun chooseMode(mode: TvKeyboardMode) {
        this.mode = mode
        sp.edit().putString(KEY_MODE, mode.id).apply()
    }
}