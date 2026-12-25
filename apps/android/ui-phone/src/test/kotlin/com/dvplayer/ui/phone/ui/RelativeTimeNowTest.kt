package com.dvplayer.ui.phone.ui

import android.os.Looper
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dvplayer.data.relativeTime
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/**
 * [rememberRelativeTimeNow]：回前台（ON_START）后「现在」必须校正，
 * 使「X 分钟前」文案跟着真实时间走；校正延后到 resume 过渡结束再写。
 *
 * 还原修复（「现在」在组合期算死、不随回前台刷新）时，回前台拨动时钟后
 * 文案仍停在旧值，`relative text refreshes after returning to foreground` 必失败。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class RelativeTimeNowTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `relative text refreshes after returning to foreground`() {
        var fakeNow = 1_700_000_000_000L
        // 播放发生在 30 秒前：首组合时文案是「刚刚」。
        val playedAt = fakeNow - 30_000
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val now = rememberRelativeTimeNow(now = { fakeNow })
                Text(relativeTime(playedAt, now))
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("刚刚").assertExists()

        // 回前台：ON_START 后延后校正。拨钟、派发 ON_START、idle 主线程跑完
        // postDelayed 后，同一播放记录应显示「1 分钟前」。
        fakeNow += 60_000
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        shadowOf(Looper.getMainLooper())
            .idleFor(RESUME_SETTLE_MS + 200, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        compose.onNodeWithText("刚刚").assertDoesNotExist()
        compose.onNodeWithText("1 分钟前").assertExists()
    }
}