package com.dvplayer.app.tv

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dvplayer.core.DvClientInfo
import com.dvplayer.ui.tv.TvApp
import com.dvplayer.ui.tv.TvDensityScale
import com.dvplayer.ui.tv.TvKeyHook
import com.dvplayer.ui.tv.TvNavKey
import com.dvplayer.ui.tv.tvNavKeyFor

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 菜单 / 设置键根拦截：菜单键开合应用侧边抽屉，设置键进应用内设置页
        //（路由口径见 ui-tv 的 [tvNavKeyFor]）。包一层 window.callback（见
        // [wrapWindowKeys]，平台键事件链经 Window.Callback 进 Activity）是应用侧
        // 最上游：Compose onPreviewKeyEvent 之前先过这里；消费只发生在这层，
        // Compose 侧不再重复消费同一键。
        //
        // 设置键码实测（2026-12-15，API 36 ATV 模拟器）：当前 compileSdk 的
        // KEYCODE_SETTINGS 常量为 176，部分平台文档 / 遥控器固件按 175 上报，
        // 两个码都拦；其中 176 在个别系统镜像上会被系统策略在派发前抢去拉起
        // 系统设置（键到不了本 Activity，应用侧无从消费），175 则能到达本层。
        // KEYCODE_MENU(82) 能到达，由此键开合抽屉。
        wrapWindowKeys { event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@wrapWindowKeys false
            when (tvNavKeyFor(event.keyCode)) {
                TvNavKey.Drawer -> {
                    TvKeyHook.onMenuKey?.invoke()
                    true
                }
                TvNavKey.SettingsPage -> {
                    TvKeyHook.onSettingsKey?.invoke()
                    true
                }
                null -> false
            }
        }
        // Emby / Jellyfin 认证头要带设备名和应用版本：建源之前注入。
        DvClientInfo.init(this, "Android")
        // TV 是全屏画布：隐藏系统栏并 edge-to-edge。真 TV 没有这两根条，
        // 手机模拟验证时不处理会让状态栏 / 导航栏挤掉一截画面。
        goFullscreen()
        setContent {
            // 密度归一到 960dp 设计画布（1080p/4K 盒子不再显得整体偏小）。
            TvDensityScale {
                TvApp(
                    // 路由约定（docs/M2-ANDROID.md §10）：继续观看行直接进播放；
                    // 其余媒体（最近添加 / Hero）先落详情页。
                    onOpenDetail = { itemId ->
                        startActivity(
                            android.content.Intent(this, TvDetailActivity::class.java)
                                .putExtra("item", itemId),
                        )
                        // 页级转场兜底注册（API 34+ 空操作，详情页已自注册 OPEN）。
                        TvTransitions.openDetail(this)
                    },
                    onPlayItem = { itemId ->
                        startActivity(
                            android.content.Intent(this, TvPlaybackActivity::class.java)
                                .putExtra("item", itemId),
                        )
                        TvTransitions.openPlayback(this)
                    },
                    // IPTV 直播直链（同手机 extras 约定）：播放页走直链分支，
                    // 不经媒体库。
                    onPlayLive = { url, title, headersJson, proxy ->
                        startActivity(
                            android.content.Intent(this, TvPlaybackActivity::class.java)
                                .putExtra("live_url", url)
                                .putExtra("live_title", title)
                                .putExtra("live_headers", headersJson)
                                .putExtra("live_proxy", proxy),
                        )
                        TvTransitions.openPlayback(this)
                    },
                )
            }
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
