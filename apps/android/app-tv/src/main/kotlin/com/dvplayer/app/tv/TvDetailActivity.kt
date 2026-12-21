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
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.tv.LocalDvRepo
import com.dvplayer.ui.tv.TvDensityScale
import com.dvplayer.ui.tv.TvDetailScreen

/**
 * TV 详情页容器：首页「最近添加」卡片 / Hero 轮播的落点（路由约定见
 * docs/M2-ANDROID.md §10：只有「继续观看」行直接进播放）。
 *
 * 进入方式：`--es item <itemId>`（和播放页同一个 extra 约定）。
 * 仓库复用 [DvRepoHolder]（和 TvApp / 播放页同一个实例，连接状态不重连）。
 * BACK 直接 finish 回上一页；播放从详情页起，回退栈仍是 首页 → 详情 → 播放。
 * 演职人员作品列表里打开某部作品也是起一个本页（同一个 extra 约定），
 * 回退栈逐层叠加、BACK 逐层退出。
 */
class TvDetailActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 页级转场：API 34+ 在本页注册 OPEN（进详情轻推入）/ CLOSE（出详情
        // 反向淡出）；API 34 以下由发起方 / finish() 兜底注册。
        TvTransitions.registerDetailTransitions(this)
        goFullscreen()
        val itemId = intent.getStringExtra("item").orEmpty()
        setContent {
            TvDensityScale {
                val context = LocalContext.current
                val repo = DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it }
                // 强调色跟着设置走（和 TvApp / 手机侧同款约定）。
                DvTheme(darkTheme = true, accent = AppearancePrefs.accentOf(this)) {
                    CompositionLocalProvider(LocalDvRepo provides repo) {
                        TvDetailScreen(
                            itemId = itemId,
                            onPlay = { playId ->
                                startActivity(
                                    Intent(this, TvPlaybackActivity::class.java)
                                        .putExtra("item", playId),
                                )
                                TvTransitions.openPlayback(this)
                            },
                            onOpenDetail = { openId ->
                                startActivity(
                                    Intent(this, TvDetailActivity::class.java)
                                        .putExtra("item", openId),
                                )
                                TvTransitions.openDetail(this)
                            },
                        )
                    }
                }
            }
        }
    }

    override fun finish() {
        super.finish()
        // API 34 以下的退场转场兜底（34+ 空操作，CLOSE 已在 onCreate 自注册）。
        TvTransitions.closeDetailAfterFinish(this)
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