package com.dvplayer.app.tv

import android.view.KeyEvent
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvPlaybackTab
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
 *
 * 键位语义（飞牛播放器口径，2026-12 改）：
 * - 初始控制层隐藏；按上不唤出、任意键也不唤出（controlsVisible 只由 ↓ / MENU 置真）；
 * - ↓：控制层没开时唤出控制条并把焦点送进第一颗胶囊（barFocused）；焦点在控制条里
 *   时再按 ↓ 进入控制面板（panelOpen，默认选中第一个标签页的内容第一项）；
 * - MENU：同 ↓（唤出控制条并进面板；面板已开时等同 ↓）；
 * - OK：控制条 / 面板 / 抽屉里交给焦点系统（激活胶囊 / 选值）；非控制态播放 / 暂停
 *   （有错重试）；媒体库加载失败时触发重新 load；
 * - ↑：不唤出控制条、不隐藏控制条。面板内容 → 标签行 → 控制条。焦点在控制条
 *   胶囊行里时无操作（控制条继续显示）；非控制态消费但不做任何事；
 * - BACK：不在这里消费（放行进默认链的 OnBackPressedDispatcher）；Activity 在
 *   控制条可见时先隐藏控制条，否则退出播放页；
 * - ←→：控制层焦点里交给焦点系统；非控制态 seek ±10s，长按阶梯加速（[seekStepMs]）；
 *   直播直链禁用；
 * - 物理媒体键始终有效（不让位 UI 状态）：播放 / 暂停、快进 / 快退（±10s，直播禁用）、
 *   停止（= 退出播放）、下一集 / 上一集（无选集忽略不报错）。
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
    // 任何按键只重置已可见控制层的 4.5s 淡出计时，不再唤出控制层。
    ui.controlsTick++
    when (keyCode) {
        KeyEvent.KEYCODE_MENU -> {
            // MENU = 唤出控制条（同 ↓）并进面板；控制层已开且焦点在控制条时也进面板。
            if (!ui.controlsVisible) {
                ui.controlsVisible = true
                ui.focusBarRequested = true
                return true
            }
            if (ui.panelOpen || ui.drawerOpen || ui.barFocused) {
                enterPanel(ui)
                return true
            }
            ui.focusBarRequested = true
            return true
        }

        KeyEvent.KEYCODE_DPAD_CENTER -> {
            // 控制层 / 面板 / 抽屉开着时 OK 交给焦点系统（激活胶囊 / 选值 / 换集）。
            if (ui.drawerOpen || ui.panelOpen || ui.barFocused) {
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
            // 面板 / 抽屉里 ↓ 交给焦点系统（选项行 / 季胶囊 → 剧集行移焦）。
            if (ui.drawerOpen) return false
            if (ui.panelOpen) {
                // 选集标签内容 = 剧集抽屉：抽屉收起后在面板里再按 ↓ / MENU 直接重新拉开并聚焦抽屉，
                // 否则面板是标签行 + 空内容区，没有可移动焦点的目标。
                if (ui.activeTab == TvPlaybackTab.EPISODES) {
                    enterPanel(ui)
                    return true
                }
                return false
            }
            if (!ui.controlsVisible) {
                // 第一次 ↓：唤出控制条并把焦点送进第一颗胶囊。
                ui.controlsVisible = true
                ui.focusBarRequested = true
                return true
            }
            if (ui.barFocused) {
                // 控制条已聚焦：再按 ↓ 进入控制面板（默认选中第一个标签页）。
                enterPanel(ui)
                return true
            }
            // 控制条可见但焦点不在控制条：补一次送焦点。
            ui.focusBarRequested = true
            return true
        }

        KeyEvent.KEYCODE_DPAD_UP -> {
            // ↑ 不唤出控制条（非控制态什么都不做）；控制层开着时逐层收：
            // 面板内容 → 标签行 → 控制条。焦点在控制条胶囊行时无操作（不隐藏）。
            if (!ui.controlsVisible) return true
            if (ui.drawerOpen) {
                // 抽屉（选集标签）↑ 收起回标签行（面板保留，焦点落当前标签胶囊）。
                ui.drawerOpen = false
                ui.panelFocused = false
                ui.barFocused = false
                ui.focusTabRow()
            } else if (ui.panelOpen && ui.tagRowFocused) {
                // 已在标签行：收起面板，焦点回控制条。
                ui.closePanel()
                ui.barFocused = false
                ui.focusBarRequested = true
            } else if (ui.panelOpen) {
                // 面板内容：先回标签行（面板不关）。
                ui.panelFocused = false
                ui.barFocused = false
                ui.focusTabRow()
            }
            // 控制条自身上按 ↑：不隐藏、不改变焦点。
            return true
        }

        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
            // 控制层 / 面板 / 抽屉开着且焦点在里面：交给焦点系统移焦 / 切标签。
            if (ui.drawerOpen || ui.panelOpen || ui.barFocused) {
                return false
            }
            // 控制条可见但焦点不在任何处（刚唤出 / 回控制条的过渡帧）：补送焦点，别当 seek。
            if (ui.controlsVisible) {
                ui.focusBarRequested = true
                return true
            }
            if (controls == null) return false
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
 * 进入控制面板：默认选中第一个标签页（有选集时是「选集」，否则「原画」），
 * 把焦点送进内容第一项（[TvPlaybackUi.panelFocusTick] 触发屏幕层 requestFocus）。
 * 面板已开时再按 ↓ / MENU：重新把焦点落回当前标签内容第一项。
 */
private fun enterPanel(ui: TvPlaybackUi) {
    if (!ui.panelOpen) {
        val first = if (!ui.live && ui.episodesAvailable) TvPlaybackTab.EPISODES else TvPlaybackTab.ORIGINAL
        ui.openPanel(first)
    } else if (ui.activeTab == TvPlaybackTab.EPISODES) {
        // 选集标签的内容是剧集抽屉（TvControlPanel 在 EPISODES 下不渲染内容项）：
        // 重新拉开抽屉并把焦点落回抽屉内的当前集 / 季胶囊（TvEpisodeDrawer 自己监听 focusTick）。
        ui.drawerOpen = true
        ui.tagRowFocused = false
        ui.panelContentFocused = false
        ui.panelOnTabRowRequest = false
        ui.panelFocusTick++
    } else {
        // 面板已开：把焦点重新落到当前标签内容第一项（标签行 / 内容区都可能持有焦点）。
        ui.drawerOpen = false
        ui.tagRowFocused = false
        ui.panelOnTabRowRequest = false
        ui.panelFocusTick++
    }
    ui.barFocused = false
    ui.panelFocused = true
    ui.controlsVisible = true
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
