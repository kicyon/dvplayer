package com.dvplayer.app.tv

import android.view.KeyEvent
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvPlaybackUi

/**
 * 播放页键路由需要的会话操作。[TvPlaybackSession] 实现它；单测用假实现
 * 替换会话，钉住 [routeTvKey] 的判定（键语义变化必须先过这里的测试）。
 */
interface TvPlaybackControls {
    /** 当前错误文案；null = 没有错误。有错时 OK 键走重试。 */
    val errorText: String?

    /** 当前播放位置（毫秒），←→ 键 seek 用。 */
    val positionMs: Long

    fun togglePause()

    fun retry()

    fun seekTo(positionMs: Long)

    /** 物理停止键：停止并退出播放。会话释放内核；页面退出由 Activity 收尾。 */
    fun stop()
}

/**
 * 播放页物理键路由的纯函数（自 [TvPlaybackActivity.handleTvKey] 提出，
 * 判定顺序保持一致）。返回 true = 该键被消费、不进默认分发链；false =
 * 放行进默认链（View 树 / Compose 焦点系统 / OnBackPressedDispatcher）。
 * 抽屉关着时全部吃掉，开着时放给焦点系统。
 *
 * 键位语义（Android 官方 peek 口径）：
 * - OK：播放 / 暂停（有错重试）；任何键都会唤出控制层（controlsTick）；
 * - ↑↓ / MENU：唤出控件预览 / 控制栏（不暂停视频）；抽屉 / 轨道面板开着时
 *   ↑ 收起并把焦点送回控制条，焦点在控制条里时 ↑ 退出控制条；
 * - ←→：seek ±10s，长按阶梯加速（[seekStepMs]）；直播直链禁用；
 * - 物理媒体键始终有效（不让位 UI 状态）：播放 / 暂停、快进 / 快退（±10s，
 *   直播禁用）、停止（= 退出播放）、下一集 / 上一集（无选集忽略不报错）；
 * - BACK 不在这里消费（默认链的 OnBackPressedDispatcher 统一处理）。
 *
 * [action] / [keyCode] 取 [KeyEvent] 的 ACTION_DOWN / KEYCODE_* 值；
 * [ui] 是键位分发和 Compose 共用的 UI 状态（[TvPlaybackUi]）。
 * [ui.live]（直播直链模式）时 ←→ 与快进 / 快退 seek 键禁用（直播无时长语义）。
 *
 * [holdMs] 是 ←/→ 本次按下的已持续时长（毫秒），阶梯步长的判定依据；
 * 0 = 单击。由调用方（Activity）用 KeyEvent.eventTime 计时。
 * [seekAllowed] 是本次事件是否允许触发 seek：长按重复事件由调用方节流
 * （见 [TvPlaybackActivity] 的重复间隔），单击恒为 true。
 */
internal fun routeTvKey(
    action: Int,
    keyCode: Int,
    ui: TvPlaybackUi,
    controls: TvPlaybackControls?,
    holdMs: Long = 0,
    seekAllowed: Boolean = true,
): Boolean {
    if (action != KeyEvent.ACTION_DOWN) return false
    ui.controlsTick++
    when (keyCode) {
        KeyEvent.KEYCODE_MENU -> {
            // MENU 职责并入控制栏：唤出控制栏（同 ↑↓），信息面板经条内
            // 「信息」胶囊进出（随控制层淡出），不再单独开合信息层。
            // controlsVisible 同步置真：focusBarRequested 的消费（requestFocus）
            // 与 controlsTick 的淡出计时同轮跑，若等 LaunchedEffect 异步翻旗，
            // 胶囊还没组合、requestFocus 必落空（淡出后第一步 ↑ 进不了条）。
            ui.controlsVisible = true
            ui.focusBarRequested = true
            return true
        }

        KeyEvent.KEYCODE_DPAD_CENTER -> {
            // 焦点在控制条 / 面板里时 OK 是「激活胶囊 / 选轨」，交给 Compose 焦点系统。
            if (ui.drawerOpen || ui.trackPanel != null || ui.barFocused) {
                return false
            }
            if (controls == null) {
                // 媒体库加载失败时还没有会话：OK 触发重新 load（错误层文案
                // 写的是「按 OK 重试」）。没有重试入口就放行（旧行为）。
                val retry = ui.retryLoad ?: return false
                retry()
                return true
            }
            if (controls.errorText != null) controls.retry() else controls.togglePause()
            return true
        }

        KeyEvent.KEYCODE_DPAD_DOWN -> {
            if (ui.drawerOpen || ui.trackPanel != null) return false
            // 唤出控制栏（与 ↑ 同义）。原「焦点在控制条再按 ↓ 开选集」的两段式
            // 已删：选集抽屉改由控制条「选集」胶囊 OK 打开。
            // controlsVisible 同步置真（理由同 MENU 分支的注释）。
            ui.controlsVisible = true
            // 焦点已在条内 / 正在送进去的路上时不重复请求。
            if (!ui.barFocused && !ui.focusBarRequested) ui.focusBarRequested = true
            return true
        }

        KeyEvent.KEYCODE_DPAD_UP -> {
            // 抽屉优先：抽屉从控制条里打开时 barFocused 还挂着 true，
            // 先判抽屉，不然第一下 ↑ 只清了 barFocused、抽屉收不起来。
            // 收抽屉 / 收面板后焦点回控制条：抽屉开着时控制条被让位隐藏
            // （见 TvPlaybackScreen 的 AnimatedVisibility），这里同步把旗
            // 翻回来，胶囊才组合得及接住 requestFocus（竞态同 MENU 分支）。
            if (ui.drawerOpen) {
                // 收抽屉后焦点回控制条，别悬空。
                ui.drawerOpen = false
                ui.barFocused = false
                ui.controlsVisible = true
                ui.focusBarRequested = true
            } else if (ui.trackPanel != null) {
                // 收面板后焦点回控制条，别悬空。
                ui.trackPanel = null
                ui.barFocused = false
                ui.controlsVisible = true
                ui.focusBarRequested = true
            } else if (ui.barFocused) {
                ui.barFocused = false
            } else {
                // 唤出控制栏（与 ↓ 同义，不暂停视频）。不再切音轨：
                // 切音轨收回控制条，走「音轨」胶囊（开面板选轨）。
                ui.controlsVisible = true
                ui.focusBarRequested = true
            }
            return true
        }

        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
            if (ui.drawerOpen || ui.trackPanel != null || ui.barFocused || controls == null) {
                return false
            }
            // 直播直链没有时长语义：seek 键吃掉不做任何事。
            if (ui.live) return true
            // 长按重复的节流窗内：消费但不 seek（阶梯时长照 holdMs 算）。
            if (!seekAllowed) return true
            val step = seekStepMs(holdMs)
            val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -step else step
            val target = (controls.positionMs + delta).coerceAtLeast(0)
            controls.seekTo(target)
            ui.seekHint = if (delta < 0) "快退 ${step / 1000}s" else "快进 ${step / 1000}s"
            return true
        }

        // ---- 物理媒体键：始终有效（主流承诺），不让位抽屉 / 面板 / 条焦点 ----

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
            // 与 OK 同义：有错重试，否则切暂停。会话缺失（还在加载 / 加载失败）
            // 时有加载重试入口就走重试，否则只消费。
            if (controls != null) {
                if (controls.errorText != null) controls.retry() else controls.togglePause()
            } else {
                ui.retryLoad?.invoke()
            }
            return true
        }

        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
            // 与 ←/→ 单击同档（10s），不做阶梯加速；直播无时长语义，只消费。
            if (ui.live) return true
            if (controls == null) return true
            val delta = if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -10_000L else 10_000L
            val target = (controls.positionMs + delta).coerceAtLeast(0)
            controls.seekTo(target)
            ui.seekHint = if (delta < 0) "快退 10s" else "快进 10s"
            return true
        }

        KeyEvent.KEYCODE_MEDIA_STOP -> {
            // 停止 = 退出播放（同 BACK 语义）：会话释放内核；页面退出由
            // Activity 在消费后收尾（纯函数够不到 finish）。
            controls?.stop()
            return true
        }

        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
            // 下一集 / 上一集：有选集时生效（换邻集），无则忽略不报错。
            // 入口由 Compose 层注册（读最新选集列表 / 当前集 / 播放回调），
            // null = 当前条目没有选集。
            val delta = if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) 1 else -1
            ui.playNeighborEpisode?.invoke(delta)
            return true
        }
    }
    return false
}

/**
 * ←/→ 长按阶梯步长：单击 / 短按 10s，中按（≥0.6s）30s，长按（≥1.5s）60s。
 * 持续时长按 KeyEvent.eventTime 由调用方计时；重复事件由调用方节流
 * （间隔 ≥ [TvPlaybackActivity] 的 SEEK_REPEAT_MIN_GAP_MS），阶梯不会被
 * 高频重复淹掉。松开后下一次按下从 10s 重新起算。
 */
internal fun seekStepMs(holdMs: Long): Long = when {
    holdMs < 600 -> 10_000L
    holdMs < 1_500 -> 30_000L
    else -> 60_000L
}

/**
 * 下一集 / 上一集键的邻集 id（delta = ±1）。没有选集 / 当前集不在列表里 /
 * 已到边界 = null（忽略不报错）。列表是当前已加载季的集列表（按集号排序），
 * 与选集抽屉同口径；不跨季换集。
 */
internal fun neighborEpisodeId(
    episodes: List<TvEpisode>,
    currentId: String,
    delta: Int,
): String? {
    if (episodes.isEmpty() || delta == 0) return null
    val index = episodes.indexOfFirst { it.id == currentId }
    if (index < 0) return null
    return episodes.getOrNull(index + delta)?.id
}