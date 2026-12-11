package com.dvplayer.app.tv

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dvplayer.core.DvClientInfo
import com.dvplayer.ui.tv.TvApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Emby / Jellyfin 认证头要带设备名和应用版本：建源之前注入。
        DvClientInfo.init(this, "Android")
        // TV 是全屏画布：隐藏系统栏并 edge-to-edge。真 TV 没有这两根条，
        // 手机模拟验证时不处理会让状态栏 / 导航栏挤掉一截画面。
        goFullscreen()
        setContent {
            TvApp(
                // 路由约定（docs/M2-ANDROID.md §10）：继续观看行直接进播放；
                // 其余媒体（最近添加 / Hero）先落详情页。
                onOpenDetail = { itemId ->
                    startActivity(
                        android.content.Intent(this, TvDetailActivity::class.java)
                            .putExtra("item", itemId),
                    )
                },
                onPlayItem = { itemId ->
                    startActivity(
                        android.content.Intent(this, TvPlaybackActivity::class.java)
                            .putExtra("item", itemId),
                    )
                },
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 从别处回到本页（权限弹窗、最近任务等）时系统栏可能回来，再藏一次。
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
