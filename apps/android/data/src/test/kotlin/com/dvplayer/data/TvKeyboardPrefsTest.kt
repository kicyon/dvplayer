package com.dvplayer.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * TV 端「键盘」偏好的持久化读写：缺省屏幕键盘，选系统键盘落盘后跨实例
 * 还在（与 TvSourcePrefsTest 同款模式）。断言分两层：实例内状态同步与
 * 跨实例持久化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TvKeyboardPrefsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("dv_tv_keyboard", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `默认屏幕键盘`() {
        assertEquals(TvKeyboardMode.Screen, TvKeyboardPrefs(context).mode)
    }

    @Test
    fun `chooseMode 后实例内状态同步`() {
        val prefs = TvKeyboardPrefs(context)
        prefs.chooseMode(TvKeyboardMode.System)
        assertEquals(TvKeyboardMode.System, prefs.mode)
    }

    @Test
    fun `choice survives a new instance`() {
        TvKeyboardPrefs(context).chooseMode(TvKeyboardMode.System)
        assertEquals(TvKeyboardMode.System, TvKeyboardPrefs(context).mode)
        TvKeyboardPrefs(context).chooseMode(TvKeyboardMode.Screen)
        assertEquals(TvKeyboardMode.Screen, TvKeyboardPrefs(context).mode)
    }

    @Test
    fun `fromId 认不出或没写过都回屏幕键盘`() {
        assertEquals(TvKeyboardMode.Screen, TvKeyboardMode.fromId(null))
        assertEquals(TvKeyboardMode.Screen, TvKeyboardMode.fromId("unknown"))
        assertEquals(TvKeyboardMode.Screen, TvKeyboardMode.fromId("screen"))
        assertEquals(TvKeyboardMode.System, TvKeyboardMode.fromId("system"))
    }
}