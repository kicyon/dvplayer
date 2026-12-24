package com.dvplayer.ui.phone.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dvplayer.design.dvSafeTopPadding
import com.dvplayer.ui.phone.danmaku.DanmakuAss
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 手机播放页。
 *
 * 布局约定（UI-DESIGN §5）：
 * - 横竖屏同一套：整屏播放器，视频按自身比例居中（竖屏短剧不裁边）。
 * - 顶栏 / 底栏 / 两侧按钮全部悬浮，贴屏幕边；竖屏再把系统栏 inset 让出来。
 * - 3 秒无操作控制层淡出；锁屏后只剩画面，长按解锁。
 * - 手势在视频区域：左右滑 seek、双击暂停、长按 2×；点击唤出 / 收起。
 *
 * 现在视频是占位渐变；接内核时把 [video] 换成 SurfaceView 的 `AndroidView` 即可，
 * 控制层和状态都不用动。
 */
@Composable
fun PlayerScreen(
    model: PlayerUiModel,
    onBack: () -> Unit = {},
    onPip: () -> Unit = {},
    /** 投屏入口；为 null 时不显示（演示 / 预览）。 */
    onCast: (() -> Unit)? = null,
    /** 底栏右下角的横竖屏切换。 */
    onRotate: () -> Unit = {},
    initialPanel: PlayerPanel = PlayerPanel.None,
    initialMenuOpen: Boolean = false,
    /** 截图 / 演示时关掉 3 秒自动淡出。 */
    autoHide: Boolean = true,
    /**
     * 真内核的播放状态。为 null 时用 [model] 的静态值（预览 / 截图），
     * 传入后位置、时长、暂停、倍速、音轨都以它为准。
     */
    playback: PlayerPlaybackState? = null,
    /** 直播直链：时长恒为 0，不能拿 durationMs 当起播加载判据。 */
    live: Boolean = false,
    /**
     * 播放失败的原因。非空时在画面上盖一层「播放失败 + 原因 + 重试 / 返回」，
     * 而不是停在黑屏。PiP 里不显示（小窗点不到按钮）。
     */
    playbackError: String? = null,
    onRetry: () -> Unit = {},
    /**
     * 准备中：播放数据还没取到（取直链 / 选集 / 轨道表）。界面已经是完整
     * 播放页——控制条视觉正常但点击不响应（进度 0:00 / 0:00 展示不变），
     * 中间浮轻量转圈，控制条不自动淡出。顶栏关闭钮保持可用。
     */
    preparing: Boolean = false,
    /** 准备中加载超过慢阈值：转圈小字改慢提示，并露出轻量「重试」入口。 */
    slowLoad: Boolean = false,
    /** 慢加载时点「重试」：上层重跑取数（不退出播放页）。 */
    onRetryLoad: () -> Unit = {},
    /**
     * 打开 / 加载失败的原因。非空时盖页内错误蒙层（重试 / 返回），
     * 不再整页换成错误页——底下始终是播放器壳。
     */
    loadError: String? = null,
    onSeek: (Long) -> Unit = {},
    /**
     * 当前文件的章节快照（引擎 `chapters()`）。空 = 无章节：按钮行不出
     * 章节按钮。章节面板里点一行跳章在这里换算成章起点 seek。
     */
    chapters: List<PlayerChapter> = emptyList(),
    onTogglePause: () -> Unit = {},
    onSetSpeed: (Float) -> Unit = {},
    onSelectAudio: (String) -> Unit = {},
    onSelectSubtitle: (String) -> Unit = {},
    /** 字幕外观；播放页「字幕 → 样式」里边看边调，立即生效。 */
    subtitleStyle: com.dvplayer.core.SubtitleStyle = com.dvplayer.core.SubtitleStyle(),
    onSubtitleStyleChange: ((com.dvplayer.core.SubtitleStyle) -> Unit)? = null,
    onResetSubtitleStyle: (() -> Unit)? = null,
    /** 弹幕设置（总开关 / 显示设置 / 源 / 关键词），播放页与设置页共用。 */
    danmakuSettings: com.dvplayer.core.DanmakuSettings = com.dvplayer.core.DanmakuSettings(),
    /** 本集运行时开关：只影响这次播放，不写设置。 */
    danmakuItemEnabled: Boolean = true,
    /** 弹幕排版，由 App 按播放时间画，两个内核共用。 */
    danmakuPlan: DanmakuAss.Plan? = null,
    /** 当前是否可用（预览可关）。 */
    danmakuAvailable: Boolean = true,
    /** 弹幕加载状态 / 失败原因。 */
    danmakuStatus: String? = null,
    /** 手动搜索状态。 */
    danmakuSearching: Boolean = false,
    danmakuSearchResults: List<com.dvplayer.ui.phone.danmaku.DanmakuSearchResult> = emptyList(),
    danmakuSearchError: String? = null,
    /** 搜索框默认填的片名 / 集号（当前这一集的匹配信息）。 */
    danmakuSearchTitle: String? = null,
    danmakuSearchEpisode: Int? = null,
    /** 开关弹幕；为 null 时不显示弹幕入口（预览）。 */
    onDanmakuToggle: ((Boolean) -> Unit)? = null,
    /** 改弹幕设置（显示 / 源 / 关键词）。 */
    onDanmakuChange: ((com.dvplayer.core.DanmakuSettings) -> Unit)? = null,
    /** 手动搜索：片名、集号、年份。 */
    onDanmakuSearch: ((String, Int?, Int?) -> Unit)? = null,
    /** 选中一条搜索结果。 */
    onDanmakuPickResult: ((com.dvplayer.ui.phone.danmaku.DanmakuSearchResult) -> Unit)? = null,
    /** 导入本地弹幕文件。 */
    onDanmakuImport: (() -> Unit)? = null,
    /** 选集面板里点了某一集：带上这一集的条目 id 去换片。 */
    onPlayEpisode: ((String) -> Unit)? = null,
    /**
     * 选集面板被打开（含 `initialPanel` 直接落在选集的第一帧）。
     *
     * 上层借此在打开时刷新一份最新的观看记录：`records()` 是服务器请求，
     * 起播时不拉（不拖慢起播），打开面板才拉——「打开即最新」。
     */
    onEpisodePanelOpened: (() -> Unit)? = null,
    /** 换内核（重建 session）。为 null 表示只改本地状态（Demo）。 */
    onSwitchEngine: ((String) -> Unit)? = null,
    /**
     * 新内核已经出画（报出时长）。上层借此释放切内核时挂起的旧会话。
     * 为 null 表示没有可释放的（Demo / 预览）。
     */
    onEngineSettled: (() -> Unit)? = null,
    /**
     * 新内核播不了，把切换前那个内核接回来。
     *
     * 和 `onSwitchEngine(back)` 的区别：这里旧会话是挂起的（缓冲都还在），
     * 直接接回去就行，不需要重新打开流，也就不会有十几秒黑屏。
     */
    onRollbackEngine: (() -> Unit)? = null,
    /**
     * 画面比例变了（适应 / 填充 / 拉伸 / 16:9 / 4:3）。
     * 接到内核后由它真正裁切或拉伸画面，光改 Compose 容器的尺寸不够——
     * mpv / Media3 会按自己的比例在 Surface 里留黑边。
     */
    onAspectChanged: ((PlayerAspect) -> Unit)? = null,
    /**
     * 进入播放页时的画面比例。比例的真身在内核里：Activity 重建后由外部
     * 从会话恢复，避免菜单显示「适应」而画面还停在上次裁切的状态。
     */
    initialAspect: PlayerAspect = PlayerAspect.Fit,
    /** 定时关闭到点：暂停并退出播放页。 */
    onSleepTimerFired: () -> Unit = {},
    /**
     * 本剧（电影就是本片）的片头 / 片尾标记。片头在起播点落在片头里时自动跳
     * 一次，片尾只在进入区间后浮出「跳过片尾」，不自动跳。
     */
    marker: SkipMarker = SkipMarker(),
    /** 起播时自动跳过片头的一行提示；只弹一次。 */
    startNotice: String? = null,
    /**
     * 换集时用来重放 [startNotice]：提示文字每集都一样，光靠字符串 key 第二集
     * 不会重弹。
     */
    noticeKey: Any? = null,
    /** 本剧的跳过总开关；关掉后标记保留但不生效。 */
    onSetSkipEnabled: ((Boolean) -> Unit)? = null,
    /** 片尾处理：true = 自动跳，false = 只浮「跳过片尾」按钮。 */
    onSetAutoOutro: ((Boolean) -> Unit)? = null,
    onMarkIntro: ((Long) -> Unit)? = null,
    onClearIntro: (() -> Unit)? = null,
    onMarkOutro: ((Long) -> Unit)? = null,
    onClearOutro: (() -> Unit)? = null,
    onClearMarkers: (() -> Unit)? = null,
    /** 点了「跳过片尾」：上层负责切下一集（没有下一集就跳到末尾交给播完逻辑）。 */
    onSkipOutro: () -> Unit = {},
    /**
     * 画中画里：控制层全部隐藏，只留画面（PiP 小窗点不到这些按钮，
     * 露出来只会挡住画面）。
     */
    inPip: Boolean = false,
    /** 底色。接 SurfaceView 时传 Transparent，让下层视频 surface 透出来。 */
    background: Color = Color.Black,
    video: @Composable () -> Unit = { PlayerVideoPlaceholder("") },
) {
    val configuration = LocalConfiguration.current
    val landscape = configuration.screenWidthDp > configuration.screenHeightDp

    var locked by remember { mutableStateOf(false) }
    var chromeVisible by remember { mutableStateOf(true) }
    var panel by remember { mutableStateOf(initialPanel) }
    // 总开关关掉后播放器不再有弹幕入口；已经打开的面板一并收起。
    LaunchedEffect(danmakuSettings.enabled) {
        if (!danmakuSettings.enabled && panel == PlayerPanel.Danmaku) {
            panel = PlayerPanel.None
        }
    }
    // 选集面板打开时通知上层刷新观看记录：records() 是服务器请求，起播时
    // 不拉（不拖慢起播），打开面板才拉最新的一份。
    LaunchedEffect(panel) {
        if (panel == PlayerPanel.Episodes) onEpisodePanelOpened?.invoke()
    }
    var menuOpen by remember { mutableStateOf(initialMenuOpen) }
    var scrubbing by remember { mutableStateOf(false) }
    var seekPreviewMs by remember(model) { mutableStateOf(model.positionMs) }
    var boosting by remember { mutableStateOf(false) }
    // 长按 2× 前的速度，松手恢复。
    var speedBeforeBoost by remember { mutableStateOf(1f) }
    var lockHint by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    var levelOsd by remember { mutableStateOf<String?>(null) }
    // 连续手势里 levelOsd 的值常常不变（音量卡在同一档），只靠字符串变化
    // 重启计时会让气泡在手势中途提前消失；用计数器单独触发。
    var levelOsdTick by remember { mutableIntStateOf(0) }
    // 切内核的失败回滚：记录「这次切到哪个内核、之前是哪个」。
    // 新内核打不开这个片时（有些片 Media3 解不了、有些只吃 mpv），自动切回
    // 原来能播的那个并提示，而不是卡在错误页等用户自己退出去重进。
    // 只回滚一次（rollbackDone），避免两个内核互相弹回死循环。
    var engineSwitch by remember { mutableStateOf<Pair<String, String>?>(null) }
    var rollbackDone by remember { mutableStateOf(false) }
    // 新内核打开流要十几秒（实测约 16s），这期间 Surface 已销毁、新画面还没
    // 出来，整屏全黑且没有任何反馈——用户以为卡死了。切换期间盖一层「正在切换
    // 内核」，新内核报出时长或报错时收起。
    var engineSwitching by remember { mutableStateOf(false) }
    // 切换超时兜底：内核卡在打开中（不报错也不出时长）时，光等错误永远等不到。
    // 25 秒还没起播就按失败处理，回滚到原来那个内核。
    var switchTimedOut by remember { mutableStateOf(false) }
    // 画面比例：适应 / 填充 / 拉伸 / 16:9 / 4:3。
    var aspectMode by remember { mutableStateOf(initialAspect) }
    // 外部恢复的比例（Activity 重建 / 换内核后）同步回来：内核属性是真身，
    // 本地状态只是菜单上显示的那个值，两者不能分叉。
    LaunchedEffect(initialAspect) {
        if (aspectMode != initialAspect) {
            aspectMode = initialAspect
            onAspectChanged?.invoke(initialAspect)
        }
    }
    // 定时关闭：分钟数，0 = 关。
    var sleepMinutes by remember { mutableIntStateOf(0) }
    var sleepLeftSeconds by remember { mutableIntStateOf(0) }

    // Demo 模式下自己模拟状态；接了内核就全部用 playback 的值。
    var demoPaused by remember(model) { mutableStateOf(model.paused) }
    var demoPosition by remember(model) { mutableStateOf(model.positionMs) }
    var pendingSeekMs by remember { mutableStateOf<Long?>(null) }

    val durationMs = playback?.durationMs?.takeIf { it > 0 } ?: model.durationMs
    // keep-open 播完停在最后一帧时，内核的 pause 仍是 false；界面上要当暂停，
    // 否则按钮显示「暂停」，点了却什么都没发生。
    val ended = playback?.ended == true
    val paused = ended || (playback?.paused ?: demoPaused)
    val shownPosition = when {
        scrubbing -> seekPreviewMs
        else -> pendingSeekMs ?: playback?.positionMs ?: demoPosition
    }
    // 手势的 pointerInput 只在 key 变化时才重启，闭包里读到的普通 val 会一直停在
    // 第一次触摸时的值（Compose 只比较 handler 的类，同类 lambda 不会重开）。
    // 拖动起点必须取「此刻」的位置，所以走 State：每次重组都会刷新。
    val livePosition by rememberUpdatedState(shownPosition)

    fun commitSeek(target: Long) {
        // 时长还没报出来（刚打开流 / 切内核）时任何 seek 都会被夹成 0，看着就是
        // 「一划归零」，干脆不动。
        if (durationMs <= 0) return
        val ms = target.coerceIn(0, durationMs)
        if (playback != null) {
            pendingSeekMs = ms
            onSeek(ms)
        } else {
            demoPosition = ms
        }
    }

    fun switchPause() {
        // 播完后第一次点播放 = 从头重播。
        when (playTapAction(ended, playback != null)) {
            // seekTo 对 wasEnded 的会话会直接恢复播放（keep-open 语义），这里
            // 不能再 togglePause：它读内核此刻的状态（已是播放）取反，会把刚
            // 恢复的播放又按回暂停，点一次播放反而变成暂停。
            PlayTap.REPLAY -> commitSeek(0)
            PlayTap.TOGGLE -> onTogglePause()
            PlayTap.DEMO_TOGGLE -> demoPaused = !demoPaused
        }
    }

    // 片头：起播点落在片头里就跳一次。只认本次起播位置——用户自己拖回片头
    // 是想看，不能又被弹走。
    LaunchedEffect(startNotice, noticeKey) {
        if (startNotice != null) toast = startNotice
    }
    // 片尾：只浮按钮，不自动跳（和桌面端一致）。
    val inOutro = marker.inOutro(shownPosition, durationMs) && !ended

    // 左侧上下滑调亮度（窗口级，不改系统设置）；右侧上下滑调媒体音量。
    val context = LocalContext.current
    val activity = remember(context) { context as? Activity }
    val audio = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val maxVolume = remember(audio) { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
    var brightness by remember {
        mutableFloatStateOf(
            runCatching {
                // 播放页进来时 PlaybackActivity.onCreate 已设好窗口亮度
                // （用户调整过的会话缓存值，或默认 1f，见 PlaybackBrightnessCache），
                // 以它为准；没有覆盖时再读系统亮度。
                val windowValue = activity?.window?.attributes?.screenBrightness ?: -1f
                if (windowValue >= 0f) {
                    windowValue
                } else {
                    val system = Settings.System.getInt(
                        context.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS,
                        -1,
                    )
                    if (system in 1..255) system / 255f else 0.5f
                }
            }.getOrDefault(1f),
        )
    }
    var volume by remember { mutableIntStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) }

    fun applyBrightness(value: Float) {
        activity?.window?.let { window ->
            val params = window.attributes
            params.screenBrightness = value
            window.attributes = params
        }
    }

    fun applyVolume(value: Int) {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
    }
    // 内核名：接了内核就以内核报的为准（切内核后 session 重建会更新），
    // 否则用规格行里的值（预览 / 截图）。
    val engine = playback?.engine
        ?: model.chips.firstOrNull { it.accent }?.text
        ?: "mpv"

    var selectedAudio by remember(model) {
        mutableStateOf(model.audios.indexOfFirst { it.selected }.coerceAtLeast(0))
    }
    var selectedSubtitle by remember(model) {
        mutableStateOf(model.subtitles.indexOfFirst { it.selected }.coerceAtLeast(0))
    }

    // 起播加载：内核还没起播（started=false）。普通条目拿到时长也视为打开完成
    // （沿用旧口径）；直播 / 无时长流 durationMs 恒为 0，只能等 started。
    // 失败后重试时 started 会清回 false，buffering 置回 true：即使旧时长还在，
    // 也要重新盖起播加载层。此时画面是黑底，界面已经是播放器壳 + 中间转圈；
    // 起播后淡出，不硬切。
    val startupLoading = playback != null && playbackError == null &&
        !playback.started && (live || playback.durationMs <= 0L || playback.buffering)
    // 播放中等缓存（mpv paused-for-cache / Media3 STATE_BUFFERING）：短闪不弹，
    // 超过 260ms 才浮小胶囊，避开拖动 / 切轨短闪和起播大胶囊 260ms 退场。
    // 暂停时内核可能仍报 buffering，用户自己按的暂停不算「正在缓冲」。
    val bufferingSignal = playback?.buffering == true && !paused &&
        !startupLoading && playbackError == null
    var showBuffering by remember { mutableStateOf(false) }
    LaunchedEffect(bufferingSignal) {
        if (bufferingSignal) {
            kotlinx.coroutines.delay(260)
            showBuffering = true
        } else {
            showBuffering = false
        }
    }

    // 3 秒无操作淡出；面板 / 菜单 / 拖动 / 起播加载 / 准备中期间不淡出。
    LaunchedEffect(chromeVisible, panel, menuOpen, locked, scrubbing, autoHide, startupLoading, preparing) {
        if (autoHide && chromeVisible && panel == PlayerPanel.None && !menuOpen &&
            !locked && !scrubbing && !startupLoading && !preparing
        ) {
            delay(3000)
            chromeVisible = false
        }
    }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(1800)
            toast = null
        }
    }

    // 定时关闭倒计时：到 0 暂停并退出。播放中才走，暂停时不计时。
    LaunchedEffect(sleepMinutes, paused) {
        if (sleepMinutes <= 0) return@LaunchedEffect
        if (paused) return@LaunchedEffect
        while (sleepLeftSeconds > 0 && !paused) {
            delay(1_000)
            sleepLeftSeconds--
        }
        if (sleepLeftSeconds <= 0 && sleepMinutes > 0) {
            sleepMinutes = 0
            if (playback != null) onTogglePause()
            onSleepTimerFired()
        }
    }

    LaunchedEffect(levelOsdTick) {
        if (levelOsdTick > 0) {
            delay(1200)
            levelOsd = null
        }
    }

    LaunchedEffect(lockHint) {
        if (lockHint) {
            delay(1800)
            lockHint = false
        }
    }

    // seek 追平的主保护在会话层：PlaybackProgress 的追平窗在 seek 落地前拒绝
    // 引擎的旧位置采样，positionMs 保持目标不回跳（见 PlaybackProgress）。
    // 这里是 UI 侧兜底：万一状态流错过乐观值，等位置事件进来后对齐目标即解除。
    // 1500ms 邻近阈值与追平窗容差同值——会话层判定追上的那一刻这里恰好解除。
    LaunchedEffect(pendingSeekMs, playback?.positionMs) {
        val target = pendingSeekMs ?: return@LaunchedEffect
        val actual = playback?.positionMs
        if (actual != null && abs(actual - target) < 1_500) {
            pendingSeekMs = null
        } else {
            delay(1_200)
            pendingSeekMs = null
        }
    }

    LaunchedEffect(panel, menuOpen) {
        if (panel != PlayerPanel.None || menuOpen) {
            chromeVisible = true
        }
    }

    // 接了内核就用内核的真实轨道（含 id 与选中态）；Demo 才用本地下标。
    val audioTracks = playback?.audios?.takeIf { it.isNotEmpty() } ?: model.audios
    val subtitleTracks = playback?.subtitles?.takeIf { it.isNotEmpty() } ?: model.subtitles
    val shownAudios = if (playback != null && playback.audios.isNotEmpty()) {
        audioTracks
    } else {
        audioTracks.mapIndexed { index, track -> track.copy(selected = index == selectedAudio) }
    }
    val shownSubtitles = if (playback != null && playback.subtitles.isNotEmpty()) {
        subtitleTracks
    } else {
        subtitleTracks.mapIndexed { index, track -> track.copy(selected = index == selectedSubtitle) }
    }

    // 规格行：第一个 chip 是「内核 · HW/SW」，第二个是视频编码，后面接源给的
    // 动态范围 / 分辨率 / 帧率 / 码率。没接内核时就用模型里现成的。
    val liveChips = if (playback == null) {
        model.chips
    } else {
        buildList {
            val engineName = playback.engine ?: model.chips.firstOrNull()?.text
            val decode = when (playback.hardwareDecode) {
                true -> "HW"
                false -> "SW"
                null -> null
            }
            add(
                PlayerChip(
                    text = listOfNotNull(engineName?.takeIf { it.isNotBlank() }, decode)
                        .joinToString("·")
                        .ifBlank { "mpv" },
                    accent = true,
                ),
            )
            playback.videoCodec?.let { shortCodecName(it) }?.let { add(PlayerChip(it)) }
            addAll(model.chips.drop(1))
        }
    }

    // 时长 / 倍速 / 缓冲用内核的值。视频区块逐字段回退内核探测值
    // （本地播放没有服务端 mediaInfo；服务端字段齐全时合并是空操作）。
    val shownModel = model.copy(
        durationMs = durationMs,
        bufferedMs = playback?.bufferedMs ?: model.bufferedMs,
        bufferSpeedBps = playback?.bufferSpeedBps ?: model.bufferSpeedBps,
        speed = playback?.speed ?: model.speed,
        video = PlayerUiModelFactory.videoSheetWithProbe(model.video, playback?.videoProbe),
        chips = liveChips,
    )

    // 选集面板里当前集的进度跟内核的实时位置走：records 每 10 秒才上报一次，
    // 面板要显示「现在看到哪」；其它集用 records() 的快照（本次会话里不会变）。
    // 时长还没报出来（0）时退回快照。
    val shownEpisodes = if (playback != null && playback.durationMs > 0) {
        model.episodes.map { episode ->
            if (episode.current) {
                episode.copy(record = PlayerEpisodeRecord(playback.positionMs, playback.durationMs))
            } else {
                episode
            }
        }
    } else {
        model.episodes
    }

    /** 画面手势：点击唤出 / 收起、双击暂停、长按 2×、左右滑 seek。 */
    val gestures = Modifier
        .pointerInput(locked) {
            if (!locked) {
                detectTapGestures(
                    onTap = { chromeVisible = !chromeVisible },
                    onDoubleTap = {
                        switchPause()
                        chromeVisible = true
                    },
                    onLongPress = {
                        if (!boosting) {
                            speedBeforeBoost = playback?.speed ?: model.speed
                            boosting = true
                            // 真内核：长按期间 2×，松手恢复。
                            if (playback != null) onSetSpeed(2f)
                        }
                    },
                    onPress = {
                        tryAwaitRelease()
                        if (boosting) {
                            boosting = false
                            if (playback != null) onSetSpeed(speedBeforeBoost)
                        }
                    },
                )
            }
        }
        .pointerInput(locked, durationMs) {
            if (locked) return@pointerInput
            // 0 = 未定方向，1 = seek，2 = 亮度，3 = 音量
            var mode = 0
            var startX = 0f
            var totalX = 0f
            var totalY = 0f
            var basePosition = 0L
            var baseBrightness = brightness
            var baseVolume = volume

            detectDragGestures(
                onDragStart = { offset ->
                    startX = offset.x
                    totalX = 0f
                    totalY = 0f
                    mode = 0
                    basePosition = livePosition
                    baseBrightness = brightness
                    baseVolume = volume
                },
                onDrag = { _, amount ->
                    totalX += amount.x
                    totalY += amount.y
                    if (mode == 0) {
                        if (abs(totalX) > abs(totalY)) {
                            if (abs(totalX) > 8f) {
                                mode = 1
                                scrubbing = true
                                chromeVisible = true
                            }
                        } else if (abs(totalY) > 8f) {
                            mode = if (startX < size.width / 2f) 2 else 3
                        }
                    }
                    when (mode) {
                        1 -> {
                            // 相对当前位置增减：整屏宽度 ≈ 2 分钟（短视频按整片），
                            // 不是「手指在屏幕上的位置 = 全片进度」。
                            seekPreviewMs = gestureSeekTarget(
                                basePositionMs = basePosition,
                                totalX = totalX,
                                widthPx = size.width.toFloat(),
                                durationMs = durationMs,
                            )
                        }
                        2 -> {
                            brightness = (baseBrightness - totalY / size.height * 1.1f)
                                .coerceIn(0.02f, 1f)
                            applyBrightness(brightness)
                            // 会话缓存（进程级内存，不落盘）：本进程内再进播放页
                            // 沿用这个调整值；退出播放页 / 换集都不清。
                            PlaybackBrightnessCache.rememberUserAdjustment(brightness)
                            levelOsd = "亮度 ${(brightness * 100).roundToInt()}%"
                            levelOsdTick++
                        }
                        3 -> {
                            val next = (baseVolume - totalY / size.height * maxVolume * 1.6f)
                                .roundToInt()
                                .coerceIn(0, maxVolume)
                            if (next != volume) {
                                volume = next
                                applyVolume(next)
                            }
                            levelOsd = "音量 ${(next * 100 / maxVolume.coerceAtLeast(1))}%"
                            levelOsdTick++
                        }
                    }
                },
                onDragEnd = {
                    if (mode == 1) {
                        commitSeek(seekPreviewMs)
                        scrubbing = false
                    }
                    mode = 0
                },
                onDragCancel = {
                    if (mode == 1) {
                        commitSeek(seekPreviewMs)
                        scrubbing = false
                    }
                    mode = 0
                },
            )
        }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(background)) {
        // 弹出层（音轨 / 字幕 / 选集 / 齿轮 / 媒体信息）的玻璃取景层：录的是
        // 这一层的 drawContent，也就是视频 + 控制层 + OSD。面板压在上面时透出
        // 模糊后的画面，而不是一块实心色。Android 12 以下 rememberLayerBackdrop
        // 仍会返回对象，但 drawBackdrop 会跳过 blur，DvGlassSurface 的雾仍在。
        val panelBackdrop = rememberLayerBackdrop()
        // 视频区的目标比例：强制比例优先，否则用视频自身比例。
        val targetAspect = aspectMode.forcedAspect ?: model.videoAspect
        val containerAspect = maxWidth / maxHeight
        val videoWidth: Dp
        val videoHeight: Dp
        // 接了内核就让视频区整屏：内核按内容比例在其中居中，至少有一边贴满，
        // 黑边只来自片源本身。若这里再按帧比例收窄容器，手机这类超宽屏会先
        // 留一圈左右黑边，内核又留上下黑边 —— 看起来就是四周都是黑边。
        // Demo（没有内核）才自己按比例算容器。
        val engineControlsAspect = playback != null
        if (engineControlsAspect ||
            aspectMode == PlayerAspect.Fill ||
            aspectMode == PlayerAspect.Stretch
        ) {
            // 填充 / 拉伸 / 接了内核：视频区就是整屏，由 Surface 自己裁或拉伸。
            videoWidth = maxWidth
            videoHeight = maxHeight
        } else if (targetAspect > containerAspect) {
            videoWidth = maxWidth
            videoHeight = maxWidth / targetAspect
        } else {
            videoHeight = maxHeight
            videoWidth = maxHeight * targetAspect
        }
        // 填充模式裁掉溢出部分；拉伸模式让内容变形铺满。
        val videoModifier = when (aspectMode) {
            PlayerAspect.Fill -> Modifier.fillMaxSize().clipToBounds()
            PlayerAspect.Stretch -> Modifier.fillMaxSize()
            else -> Modifier.fillMaxSize()
        }
        // 内核在整屏 Surface 里按内容比例居中，黑边不属于画面；弹幕只画在内容矩形里。
        val contentAspect = targetAspect.takeIf { it > 0.1f } ?: (16f / 9f)
        val rect = danmakuContentRect(
            boxWidth = videoWidth.value,
            boxHeight = videoHeight.value,
            aspect = contentAspect,
            fill = aspectMode == PlayerAspect.Fill,
            stretch = aspectMode == PlayerAspect.Stretch,
        )
        val contentWidth = rect.width.dp
        val contentHeight = rect.height.dp
        val danmakuOffsetX = rect.offsetX.dp
        val danmakuOffsetY = rect.offsetY.dp
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(videoWidth, videoHeight)
                .then(videoModifier)
                // 录进玻璃取景层：面板透出来的就是这块视频。
                .layerBackdrop(panelBackdrop),
        ) {
            video()
            // 弹幕画在视频上、控制层下；两个内核都用这一份排版。
            DanmakuOverlay(
                plan = danmakuPlan,
                positionMs = shownPosition,
                paused = paused,
                contentWidth = contentWidth,
                contentHeight = contentHeight,
                offsetX = danmakuOffsetX,
                offsetY = danmakuOffsetY,
                speed = playback?.speed ?: 1f,
            )
        }
        // 手势盖满整屏：画面外的黑边也能点出控制层、滑动调亮度音量。
        Box(modifier = Modifier.fillMaxSize().then(gestures))

        // 媒体信息是全高抽屉，玻璃再厚也会把底下的顶栏 / 进度条透出来（重影）。
        // 抽屉打开时先把控制层收掉：这些按钮本来也被抽屉盖住点不到，画面更干净。
        if (!locked && chromeVisible && !inPip && panel != PlayerPanel.Info) {
            // 上下各压一层渐变：亮画面上顶栏图标和底部时间码才不会糊成一片。
            PlayerScrim(top = true, modifier = Modifier.align(Alignment.TopCenter))
            PlayerScrim(top = false, modifier = Modifier.align(Alignment.BottomCenter))
            PlayerTopBar(
                title = model.title,
                onBack = onBack,
                onPip = onPip,
                onCast = onCast,
                onDanmaku = if (danmakuSettings.enabled) {
                    onDanmakuToggle?.let {
                        {
                            menuOpen = false
                            panel = PlayerPanel.Danmaku
                        }
                    }
                } else {
                    null
                },
                onSettings = {
                    panel = PlayerPanel.None
                    menuOpen = true
                },
                bufferSpeedBps = shownModel.bufferSpeedBps,
                // 准备中右侧入口交互门控：视觉正常、点击不响应（关闭钮保持可用，见 PlayerTopBar）。
                enabled = !preparing,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    // 只让顶部，不让左右。
                    //
                    // 之前用的是 dvSafeEdgesPadding()，横屏时会按「左侧最大深度」
                    // 让出 32dp——但挖孔横屏是转到屏幕左侧**中部**（y≈720px），
                    // 顶栏在最上面（y 0–160px），两者根本不重叠，那 32dp 纯粹是
                    // 白让，导致左上角关闭按钮离屏幕边缘比右侧齿轮远一截。
                    .dvSafeTopPadding(),
            )
            PlayerSideActions(
                locked = locked,
                onToggleLock = {
                    locked = true
                    chromeVisible = false
                },
                onRotate = onRotate,
                landscape = landscape,
                modifier = Modifier.align(Alignment.Center),
            )
            PlayerBottomChrome(
                model = shownModel,
                positionMs = shownPosition,
                paused = paused,
                overlay = true,
                // 竖屏只留进度 + 按钮：片名在顶栏，规格收在媒体信息里。
                compact = !landscape,
                chapters = chapters,
                // 准备中整条交互门控：还没有可播的流，按钮点了也没有意义；
                // 视觉保持正常态（禁用态不置灰）。
                enabled = !preparing,
                onSeeking = { ratio -> seekPreviewMs = (ratio * durationMs).toLong() },
                onSeekStart = {
                    seekPreviewMs = shownPosition
                    scrubbing = true
                },
                onSeekEnd = {
                    commitSeek(seekPreviewMs)
                    scrubbing = false
                },
                // 点按轨道直接跳到触点（commitSeek 自带时长未报出的保护）。
                onTap = { ratio -> commitSeek((ratio * durationMs).toLong()) },
                onRewind = { commitSeek(shownPosition - 10_000) },
                onToggle = {
                    switchPause()
                    chromeVisible = true
                },
                onForward = { commitSeek(shownPosition + 10_000) },
                onEpisodes = { panel = PlayerPanel.Episodes },
                onChapters = { panel = PlayerPanel.Chapters },
                onSpeed = {
                    val current = playback?.speed ?: model.speed
                    val next = when (current) {
                        1f -> 1.25f
                        1.25f -> 1.5f
                        1.5f -> 2f
                        2f -> 0.5f
                        else -> 1f
                    }
                    if (playback != null) onSetSpeed(next) else toast = "倍速：${next}×"
                },
                onAudio = { panel = PlayerPanel.Audio },
                onSubtitle = { panel = PlayerPanel.Subtitle },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
            )
        }

        // —— 覆盖层 ——
        if (scrubbing && !inPip) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                PlayerHintBubble(
                    text = "${formatTime(seekPreviewMs)} / ${formatTime(durationMs)}",
                    modifier = Modifier
                        .dvSafeTopPadding()
                        .padding(top = 48.dp),
                )
            }
        }

        levelOsd?.let { text ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                PlayerHintBubble(text)
            }
        }

        if (boosting) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                PlayerHintBubble("2× 快进中")
            }
        }

        if (locked) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { lockHint = true },
                            onLongPress = {
                                locked = false
                                chromeVisible = true
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (lockHint) {
                    PlayerHintBubble("已锁定 · 长按解锁")
                }
            }
        }

        toast?.let { text ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                PlayerHintBubble(
                    text = text,
                    modifier = Modifier.padding(bottom = 72.dp),
                )
            }
        }

        // 片尾区间：浮一个「跳过片尾」，点了直接接下一集。不自动跳——片尾
        // 标记可能是猜的，直接跳走会让人错过结尾彩蛋。选了「自动跳过」就
        // 不再显示按钮，由上层到点直接切。菜单 / 面板打开时也收起来，免得
        // 盖住菜单项。
        if (inOutro && !inPip && !locked && !marker.autoOutro && !menuOpen && panel == PlayerPanel.None) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomEnd,
            ) {
                PlayerPillButton(
                    text = "跳过片尾",
                    onClick = {
                        onSkipOutro()
                        chromeVisible = true
                    },
                    modifier = Modifier.padding(end = 16.dp, bottom = 104.dp),
                )
            }
        }

        // 菜单打开时，点画面任意处先关菜单。透明层：不压暗画面。
        if (menuOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { menuOpen = false },
            )
        }

        // 画面比例：点画面任意处收起（透明层，不压暗画面）。
        if (panel == PlayerPanel.Ratio) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { panel = PlayerPanel.None },
            )
        }

        // 画面比例：和齿轮菜单同位置的小面板，只占右上角，不遮画面。
        AnimatedVisibility(
            visible = panel == PlayerPanel.Ratio,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(
                    top = if (landscape) 44.dp else 88.dp,
                    end = 8.dp,
                ),
        ) {
            PlayerRatioMenu(
                current = aspectMode,
                backdrop = panelBackdrop,
                onPick = { picked ->
                    aspectMode = picked
                    panel = PlayerPanel.None
                    toast = "画面比例：${picked.label}"
                    onAspectChanged?.invoke(picked)
                },
            )
        }

        // 弹幕：点画面任意处收起（透明层，不压暗画面）。
        if (panel == PlayerPanel.Danmaku) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { panel = PlayerPanel.None },
            )
        }

        AnimatedVisibility(
            visible = panel == PlayerPanel.Danmaku,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(
                    top = if (landscape) 44.dp else 88.dp,
                    end = 8.dp,
                ),
        ) {
            PlayerDanmakuMenu(
                settings = danmakuSettings,
                itemEnabled = danmakuItemEnabled,
                available = danmakuAvailable,
                status = danmakuStatus,
                searching = danmakuSearching,
                searchResults = danmakuSearchResults,
                searchError = danmakuSearchError,
                searchTitle = danmakuSearchTitle,
                searchEpisode = danmakuSearchEpisode,
                onToggle = { onDanmakuToggle?.invoke(it) },
                onChange = { onDanmakuChange?.invoke(it) },
                onSearch = { title, episode, year ->
                    onDanmakuSearch?.invoke(title, episode, year)
                },
                onPickResult = { onDanmakuPickResult?.invoke(it) },
                onImport = { onDanmakuImport?.invoke() },
                backdrop = panelBackdrop,
                // 面板本身吃掉空白处的点击，否则会穿透到后面的全屏收起层。
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
            )
        }

        // 齿轮菜单：锚在右上，不挡画面主体。
        AnimatedVisibility(
            visible = menuOpen,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(
                    top = if (landscape) 44.dp else 88.dp,
                    end = 8.dp,
                ),
        ) {
            PlayerSettingsMenu(
                model = model,
                backdrop = panelBackdrop,
                onDismiss = { menuOpen = false },
                onToggleEngine = {
                    val next = if (engine.contains("mpv", ignoreCase = true)) "Media3" else "mpv"
                    menuOpen = false
                    if (onSwitchEngine != null) {
                        // 记下切换方向，新内核起不来时按它回滚。
                        engineSwitch = engine to next
                        rollbackDone = false
                        engineSwitching = true
                        switchTimedOut = false
                        onSwitchEngine(next)
                        toast = "正在切到 $next…"
                    } else {
                        toast = "播放内核：$next（预览模式）"
                    }
                },
                onInfo = {
                    menuOpen = false
                    panel = PlayerPanel.Info
                },
                onEpisodes = {
                    menuOpen = false
                    panel = PlayerPanel.Episodes
                },
                onRatio = {
                    menuOpen = false
                    panel = PlayerPanel.Ratio
                },
                onDanmaku = if (danmakuSettings.enabled) {
                    onDanmakuToggle?.let {
                        {
                            menuOpen = false
                            panel = PlayerPanel.Danmaku
                        }
                    }
                } else {
                    null
                },
                danmakuEnabled = danmakuSettings.isVisible(danmakuItemEnabled),
                danmakuAvailable = danmakuAvailable,
                marker = marker,
                onMarkers = {
                    menuOpen = false
                    panel = PlayerPanel.Markers
                },
                ratioLabel = aspectMode.label,
                sleepLeftSeconds = sleepLeftSeconds,
                onSleep = {
                    // 关 → 15 → 30 → 60 → 90 → 关
                    sleepMinutes = when (sleepMinutes) {
                        0 -> 15
                        15 -> 30
                        30 -> 60
                        60 -> 90
                        else -> 0
                    }
                    sleepLeftSeconds = sleepMinutes * 60
                    menuOpen = false
                    toast = if (sleepMinutes == 0) "定时关闭：关" else "定时关闭：$sleepMinutes 分钟"
                },
            )
        }

        if (panel != PlayerPanel.None && panel != PlayerPanel.Info && panel != PlayerPanel.Ratio &&
            panel != PlayerPanel.Markers && panel != PlayerPanel.Danmaku
        ) {
            PlayerBottomSheet(
                panel = panel,
                model = shownModel.copy(
                    audios = shownAudios,
                    subtitles = shownSubtitles,
                    episodes = shownEpisodes,
                ),
                backdrop = panelBackdrop,
                wide = landscape,
                onDismiss = { panel = PlayerPanel.None },
                chapters = chapters,
                positionMs = shownPosition,
                onPickChapter = { index ->
                    // 章节列表行点按：跳到该章起点并收起面板（和选集点一集同一交互）。
                    panel = PlayerPanel.None
                    val startMs = chapters.getOrNull(index)?.startMs
                    scrubbing = false
                    if (startMs != null) commitSeek(startMs)
                },
                onPickAudio = {
                    val track = shownAudios.getOrNull(it)
                    if (track != null) {
                        if (playback != null && track.id.isNotEmpty()) {
                            onSelectAudio(track.id)
                        } else {
                            selectedAudio = it
                        }
                        toast = "音轨：${track.title}"
                    }
                    panel = PlayerPanel.None
                },
                onPickSubtitle = {
                    val track = shownSubtitles.getOrNull(it)
                    if (track != null) {
                        if (playback != null && track.id.isNotEmpty()) {
                            onSelectSubtitle(track.id)
                        } else {
                            selectedSubtitle = it
                        }
                        toast = "字幕：${track.title}"
                    }
                    panel = PlayerPanel.None
                },
                subtitleStyle = subtitleStyle,
                onSubtitleStyleChange = onSubtitleStyleChange,
                onResetSubtitleStyle = onResetSubtitleStyle,
                onOpenSubtitleStyle = { panel = PlayerPanel.SubtitleStyle },
                onPickEpisode = { index ->
                    panel = PlayerPanel.None
                    val episodeId = shownModel.episodes.getOrNull(index)?.id
                    if (episodeId != null && onPlayEpisode != null) {
                        onPlayEpisode.invoke(episodeId)
                    } else {
                        toast = "第 ${index + 1} 集（等下版接内核）"
                    }
                },
            )
        }

        // 媒体信息：横屏从右侧滑出，竖屏从底部滑出；点画面任意处收起。
        // 遮罩单独淡入淡出，抽屉本体只做位移，两者一起走完退出动画。
        AnimatedVisibility(
            visible = panel == PlayerPanel.Info,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { panel = PlayerPanel.None },
            )
        }
        AnimatedVisibility(
            visible = panel == PlayerPanel.Info,
            enter = if (landscape) {
                slideInHorizontally(initialOffsetX = { it })
            } else {
                slideInVertically(initialOffsetY = { it })
            },
            exit = if (landscape) {
                slideOutHorizontally(targetOffsetX = { it })
            } else {
                slideOutVertically(targetOffsetY = { it })
            },
            modifier = Modifier.align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter),
        ) {
            PlayerInfoPanel(
                // 视频区块吃内核探测值的逐字段回退（shownModel 已合并）。
                model = shownModel.copy(audios = shownAudios, subtitles = shownSubtitles),
                onDismiss = { panel = PlayerPanel.None },
                onPickAudio = { selectedAudio = it },
                onPickSubtitle = { selectedSubtitle = it },
                backdrop = panelBackdrop,
                wide = landscape,
            )
        }

        if (panel == PlayerPanel.Markers) {
            PlayerMarkersPanel(
                marker = marker,
                positionMs = shownPosition,
                durationMs = durationMs,
                onDismiss = { panel = PlayerPanel.None },
                onToggle = { on ->
                    onSetSkipEnabled?.invoke(on)
                    toast = if (on) "已开启跳过片头片尾" else "已关闭跳过片头片尾"
                },
                onToggleAutoOutro = { auto ->
                    onSetAutoOutro?.invoke(auto)
                    toast = if (auto) "片尾将自动跳过" else "片尾改为提示按钮"
                },
                onMarkIntro = { at ->
                    onMarkIntro?.invoke(at)
                    toast = "片头结束：${formatTime(at)}"
                    panel = PlayerPanel.None
                },
                onClearIntro = {
                    onClearIntro?.invoke()
                    toast = "已清除片头标记"
                },
                onMarkOutro = { at ->
                    onMarkOutro?.invoke(at)
                    toast = "片尾开始：${formatTime(at)}"
                    panel = PlayerPanel.None
                },
                onClearOutro = {
                    onClearOutro?.invoke()
                    toast = "已清除片尾标记"
                },
                onClearAll = {
                    onClearMarkers?.invoke()
                    toast = "已清除本剧标记"
                    panel = PlayerPanel.None
                },
                backdrop = panelBackdrop,
                wide = landscape,
            )
        }

        // 切内核失败：自动切回原来那个能播的内核，并提示一句。
        //
        // 之前的行为是「新内核报错 → 停在错误页」，只能退出去重进（用户实测）。
        // 这里判断「当前内核正是这次切换的目标」，说明是切换导致失败，回滚到
        // 切换前的内核，位置由上层沿用（PlaybackActivity 会用当前位置重建）。
        // 切换完成（新内核已起播 / 拿到时长）或失败（有错误）都收起「正在切换」。
        // 用 started 信号而不是比较时长数值：新旧内核时长可能恰好相同，会误超时回滚。
        if (engineSwitching) {
            val target = engineSwitch?.second
            // 新 session 建好前 playback 可能还是旧内核的状态（collectAsState 首帧沿用旧值）：
            // 先等上报的 engine 切到目标内核，再看 started / 时长，避免当帧误判「已完成」
            // 提前释放挂起的旧会话；也不再用「时长和切换前不同」判定（同片长会误超时）。
            val onTarget = target == null ||
                playback?.engine?.contains(target, ignoreCase = true) == true
            val settled = playbackError != null ||
                (onTarget && (playback?.started == true || (playback?.durationMs ?: 0L) > 0L))
            if (settled) {
                SideEffect {
                    engineSwitching = false
                    // 新内核确实出画了，旧会话的缓冲可以释放。
                    if (playbackError == null) onEngineSettled?.invoke()
                }
            }
        }
        // 超时：25 秒还没结果，按失败处理。
        if (engineSwitching) {
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(25_000)
                if (engineSwitching && playbackError == null) switchTimedOut = true
            }
        }

        if ((playbackError != null || switchTimedOut) && !inPip) {
            val pending = engineSwitch
            val switchedTo = pending?.second
            if (!rollbackDone && pending != null && switchedTo != null &&
                (engine.contains(switchedTo, ignoreCase = true) || switchTimedOut)
            ) {
                // 切换内核会重建 session，是实打实的副作用，必须放在 SideEffect 里，
                // 不能在组合过程中直接调（重组可能重复执行）。
                SideEffect {
                    rollbackDone = true
                    engineSwitch = null
                    engineSwitching = false
                    switchTimedOut = false
                    val back = pending.first
                    // 优先走「接回挂起的会话」：旧内核只是暂停了，缓冲都还在，
                    // 接回来立刻出画。没有可接的（Demo / 预览）才退回重新切。
                    if (onRollbackEngine != null) {
                        onRollbackEngine.invoke()
                    } else {
                        onSwitchEngine?.invoke(back)
                    }
                    toast = "这个内核播不了，已切回 $back"
                }
            }
        }

        // 切内核 / 起播加载 / 准备中 / 播放中缓冲：淡入淡出，不硬切。
        if (!inPip && playbackError == null && loadError == null) {
            val dimText = when {
                engineSwitching -> "正在切换内核…"
                else -> null
            }
            // 切内核时旧画面还在，压暗盖住它；起播 / 准备阶段底下是黑底，
            // 只浮轻量转圈，顶栏 / 底栏（播放器壳）保持可见。
            PlayerBufferingOverlay(
                visible = dimText != null,
                text = dimText.orEmpty(),
                dim = true,
            )
            // 起播加载与准备中共用同一个轻量转圈：准备中超过慢阈值改慢提示
            // 文案，并露出轻量「重试」入口（不做硬超时——慢源可能只是慢）。
            val loadingVisible = dimText == null && (startupLoading || preparing)
            val loadingText = when {
                preparing && slowLoad -> "网络较慢，仍在加载…"
                else -> "正在加载…"
            }
            PlayerBufferingOverlay(
                visible = loadingVisible,
                text = loadingText,
                dim = false,
                retry = if (preparing && slowLoad) onRetryLoad else null,
            )
            PlayerBufferingOverlay(
                visible = dimText == null && !startupLoading && !preparing &&
                    showBuffering && panel == PlayerPanel.None && !menuOpen,
                text = "正在缓冲…",
                dim = false,
            )
        }

        // 失败提示放最后：盖住控制层和面板，重试 / 返回是唯一可点的两个。
        // 打开 / 加载失败（loadError）与内核播放失败（playbackError）共用
        // 同一层蒙层：播放页是单屏状态机，失败不整页换页。
        if (loadError != null && !inPip) {
            PlayerPlaybackErrorOverlay(
                message = loadError,
                onRetry = onRetryLoad,
                onBack = onBack,
            )
        }
        if (playbackError != null && !inPip) {
            PlayerPlaybackErrorOverlay(
                message = playbackError,
                onRetry = onRetry,
                onBack = onBack,
            )
        }
    }
}

/** 播放按钮一次点按触发的动作。 */
internal enum class PlayTap {
    /** 播完态：从头重播（seekTo 对 wasEnded 的会话会直接恢复播放）。 */
    REPLAY,

    /** 接了内核的在播 / 暂停态：暂停 ↔ 恢复。 */
    TOGGLE,

    /** 演示（无内核）：只翻转本地模拟状态。 */
    DEMO_TOGGLE,
}

/**
 * 播放按钮点按该做什么。纯规则，由 `PlayerTapActionTest` 钉住契约：
 *
 * - 播完（[ended]）：点播放 = 从头重播。不能再补一次 togglePause——它读内核此刻
 *   的状态（seekTo 已恢复播放）取反，会把刚恢复的播放又按回暂停，「点一次播放
 *   反而变成暂停」，老实现就是这么写的。
 * - 没接内核（演示 / 截图）：没有真实暂停状态可切，只翻模拟态。
 */
internal fun playTapAction(ended: Boolean, hasKernel: Boolean): PlayTap = when {
    ended -> PlayTap.REPLAY
    hasKernel -> PlayTap.TOGGLE
    else -> PlayTap.DEMO_TOGGLE
}
