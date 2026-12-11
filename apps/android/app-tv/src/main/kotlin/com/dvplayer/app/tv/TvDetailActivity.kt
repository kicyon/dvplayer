package com.dvplayer.app.tv

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.tv.LocalDvRepo
import com.dvplayer.ui.tv.TvDetailScreen

/**
 * TV 详情页容器：首页「最近添加」卡片 / Hero 轮播的落点（路由约定见
 * docs/M2-ANDROID.md §10：只有「继续观看」行直接进播放）。
 *
 * 进入方式：`--es item <itemId>`（和播放页同一个 extra 约定）。
 * 仓库复用 [DvRepoHolder]（和 TvApp / 播放页同一个实例，连接状态不重连）。
 * BACK 直接 finish 回首页；播放从详情页起，回退栈仍是 首页 → 详情 → 播放。
 */
class TvDetailActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        goFullscreen()
        val itemId = intent.getStringExtra("item").orEmpty()
        setContent {
            val context = LocalContext.current
            val repo = DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it }
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalDvRepo provides repo) {
                    TvDetailScreen(
                        itemId = itemId,
                        onPlay = { playId ->
                            startActivity(
                                Intent(this, TvPlaybackActivity::class.java)
                                    .putExtra("item", playId),
                            )
                        },
                    )
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullscreen()
    }

    private fun goFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}