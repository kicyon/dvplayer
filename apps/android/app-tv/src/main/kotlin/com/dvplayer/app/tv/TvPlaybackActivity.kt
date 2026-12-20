package com.dvplayer.app.tv

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dvplayer.core.HttpHeader
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.PlaySource
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.PlayerTitles
import com.dvplayer.data.childrenAll
import com.dvplayer.design.DvTheme
import com.dvplayer.player.DisplayHdrProbe
import com.dvplayer.player.DolbyVisionProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.EngineRouter
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.TrackKind
import com.dvplayer.player.TvRoutePolicy
import com.dvplayer.ui.tv.LocalDvRepo
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvPlaybackLoadingScreen
import com.dvplayer.ui.tv.TvPlaybackScreen
import com.dvplayer.ui.tv.TvPlaybackSettings
import com.dvplayer.ui.tv.TvPlaybackState
import com.dvplayer.ui.tv.TvPlaybackUi
import com.dvplayer.ui.tv.TvSeason
import com.dvplayer.ui.tv.TvSpec
import com.dvplayer.ui.tv.TvTrackPanelKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.dvplayer.data.runCatchingNoCancellation

/**
 * TV 播放页：整屏 SurfaceView + [TvPlaybackScreen] 的层。
 *
 * 进入方式：`--es item <sourceId:itemId>`（和手机侧同一个约定）；IPTV 直播
 * 走 `--es live_url <url> live_title <名> live_headers <json> live_proxy <代理>`
 * 直链分支（同手机 extras 约定，不经媒体库）。
 * 键位（新键位口径，docs/UI-DESIGN §5、docs/M2-ANDROID §10）：
 * - 进入播放页控制层隐藏；按上或任意其它键都不唤出（只刷新淡出计时）；
 * - ↓ 唤出控制条并聚焦第一颗胶囊「播放」；再按 ↓ 进入控制条面板（默认选中
 *   第一个标签页：有选集时「选集」，否则「原画」），面板标签行 = 选集 / 原画 /
 *   字幕 / 音轨 / 倍速 / 设置；
 * - 控制条内 ←→ 移焦、OK 激活胶囊；↑ 不隐藏控制条；BACK 隐藏控制条；
 * - 面板内标签行 ←→ 切标签、↓ / OK 进内容第一项，内容区 ←→ 选值、OK 确认；
 *   内容区 / 标签行按 ↑ 收起面板回控制条（选集抽屉内 ↑ 收起回标签行）；
 *   BACK 隐藏控制条；
 * - 非控制态：OK 播放/暂停（错误时重试）、←→ seek ±10s（长按阶梯加速
 *   10s→30s→60s，直播直链禁用），控制条可见但未聚焦时 ←→ 仍 seek；
 * - 物理媒体键始终有效：播放/暂停、快进/快退 ±10s（直播禁用）、停止（= 退出
 *   播放）、下一集/上一集（无选集忽略不报错）；
 * - 控制条可见且无操作 4.5s 淡出；focus 在控制条 / 面板 / 抽屉时不自淡出；
 * - BACK（控制层隐藏时）停播退出。
 *
 * TV 不做 PiP / 投屏 / 弹幕，会话是 [TvPlaybackSession] 精简版。
 */
class TvPlaybackActivity : ComponentActivity() {

    /** 键位分发和 Compose 共用的 UI 状态。 */
    private val ui = TvPlaybackUi()

    /** 当前会话；[dispatchKeyEvent] 和退出回调都要摸它。 */
    @Volatile private var sessionRef: TvPlaybackSession? = null

    /** 当前 ←/→ 按下的起点 eventTime（长按阶梯加速计时）；-1 = 没有按下的。 */
    @Volatile private var seekPressStartMs = -1L

    /** 最近一次 ←/→ seek 执行的 eventTime（长按重复节流计时）。 */
    @Volatile private var seekLastAtMs = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 页级转场：API 34+ 在本页注册 OPEN（淡入接管）/ CLOSE（淡出交还）；
        // API 34 以下由发起方 / finish() 兜底注册。
        TvTransitions.registerPlaybackTransitions(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 根节点透明，黑底由窗口提供，SurfaceView 的视频才透得出来。
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        goFullscreen()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 控制层可见时 BACK 只隐藏控制条（面板一起收），再按 BACK 才退出播放页。
                if (ui.controlsVisible) {
                    ui.closeControls()
                    return
                }
                sessionRef?.close()
                finish()
            }
        })

        // TV 遥控器的物理键在这里统一路由：包一层 window.callback（见
        // [wrapWindowKeys]，和旧 dispatchKeyEvent 覆写同一拦截位）。抽屉关着
        // 时全部吃掉，开着时放给焦点系统。
        // BACK 不在这里拦：放行进默认链，由上面的 OnBackPressedDispatcher 统一
        // 处理（旧代码的 KEYCODE_BACK 分支也只是转发 super，语义不变；predictive
        // back 下键事件本就不派发，走 dispatcher 才是正路）。
        wrapWindowKeys(::handleTvKey)

        // IPTV 直播直链（同手机 extras 约定）：live_url 非空就走直链分支，
        // 不经过媒体库（无 repo.load / playSource / 续播 / DV 探测 / 选集）。
        val liveUrl = intent.getStringExtra("live_url")?.takeIf { it.isNotBlank() }
        val live = if (liveUrl != null) {
            LiveIntent(
                url = liveUrl,
                title = intent.getStringExtra("live_title")?.takeIf { it.isNotBlank() } ?: "直播",
                headers = parseLiveHeaders(intent.getStringExtra("live_headers")),
                proxy = intent.getStringExtra("live_proxy").orEmpty(),
            )
        } else {
            null
        }
        ui.live = live != null
        val itemId = intent.getStringExtra("item").orEmpty()
        // 播放页设置（HDR 直出 / 音频直通 / 自动连播）：Activity 持有一个 PlaybackPrefs
        // 实例，读与写都走它（新建实例的 mutableState 互不共享，界面不会刷新）。
        val playbackPrefs = PlaybackPrefs(applicationContext)
        setContent {
            // 强调色跟着设置走（和 TvApp / 详情页同款约定）。
            DvTheme(darkTheme = true, accent = AppearancePrefs.accentOf(this)) {
                TvPlaybackRoute(
                    itemId = itemId,
                    live = live,
                    ui = ui,
                    onSession = { sessionRef = it },
                    // 旧播放层在 Crossfade 退场后 dispose 时不能把新会话的引用清掉。
                    onSessionGone = { s -> if (sessionRef === s) sessionRef = null },
                    onCloseSession = {
                        val s = sessionRef
                        sessionRef = null
                        s?.close()
                    },
                    hasOtherSession = { s -> sessionRef?.let { it !== s } == true },
                    onSeek = { delta ->
                        sessionRef?.let { s ->
                            s.seekTo((s.state.value.positionMs + delta).coerceAtLeast(0))
                        }
                    },
                    onTogglePause = { sessionRef?.togglePause() },
                    onCycleAudio = { sessionRef?.cycleAudio() },
                    onToggleSubtitle = { sessionRef?.toggleSubtitle() },
                    onSetSpeed = { speed -> sessionRef?.setSpeed(speed) },
                    onSetAspect = { mode -> sessionRef?.setAspectMode(mode) },
                    onToggleHdrPassthrough = { enabled ->
                        playbackPrefs.chooseHdrPassthrough(enabled)
                    },
                    onToggleAudioPassthrough = { enabled ->
                        playbackPrefs.chooseAudioPassthrough(enabled)
                    },
                    onToggleAutoNext = { enabled ->
                        playbackPrefs.chooseAutoNext(enabled)
                    },
                    playbackPrefs = playbackPrefs,
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullscreen()
    }

    override fun finish() {
        super.finish()
        // API 34 以下的退场转场兜底（34+ 空操作，CLOSE 已在 onCreate 自注册）。
        TvTransitions.closePlaybackAfterFinish(this)
    }

    override fun onDestroy() {
        if (isFinishing) sessionRef?.close()
        runCatching { window.attributes = window.attributes.apply { screenBrightness = -1f } }
        super.onDestroy()
    }

    /**
     * TV 遥控器的物理键路由（[wrapWindowKeys] 的拦截器）：判定本体在
     * [routeTvKey]（纯函数，单测钉住键语义），这里只把平台事件的值递进去。
     * 平台侧的胶有两条：
     * - ←/→ 长按阶梯加速：用 [KeyEvent.eventTime] 给已持续时长计时，长按重复
     *   按 [SEEK_REPEAT_MIN_GAP_MS] 节流（阶梯步长的判定本体在纯函数里）；
     * - 停止键 = 退出播放：[routeTvKey] 消费后会话已 close，这里收尾退出页面
     *   （同 BACK 口径；纯函数够不到 finish）。
     */
    private fun handleTvKey(event: KeyEvent): Boolean {
        var holdMs = 0L
        var seekAllowed = true
        val isSeekKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (event.action == KeyEvent.ACTION_DOWN && isSeekKey) {
            val now = event.eventTime
            if (event.repeatCount == 0) {
                // 新按下：阶梯时长从这一刻起算。
                seekPressStartMs = now
                seekLastAtMs = now
            } else {
                // 长按重复：从按下起点计时；节流窗内的重复消费不 seek。
                if (seekPressStartMs < 0) seekPressStartMs = now
                holdMs = (now - seekPressStartMs).coerceAtLeast(0)
                seekAllowed = now - seekLastAtMs >= SEEK_REPEAT_MIN_GAP_MS
                if (seekAllowed) seekLastAtMs = now
            }
            // 只记有意义的边：按下与放行的 seek；被节流的重复不刷日志。
            if (event.repeatCount == 0 || seekAllowed) {
                Log.d(
                    TAG,
                    "seek 键：keyCode=${event.keyCode} repeat=${event.repeatCount}" +
                        " holdMs=$holdMs step=${seekStepMs(holdMs)} allowed=$seekAllowed",
                )
            }
        }
        val consumed = routeTvKey(
            event.action, event.keyCode, ui, sessionRef, holdMs, seekAllowed,
        )
        if (consumed && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_MEDIA_STOP
        ) {
            Log.i(TAG, "停止键：退出播放")
            finish()
        }
        return consumed
    }

    private fun goFullscreen() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private companion object {
        /** ←/→ 长按重复两次 seek 的最小间隔：高频重复不淹引擎，阶梯不被冲淡。 */
        const val SEEK_REPEAT_MIN_GAP_MS = 250L
    }
}

private const val TAG = "DvTvPlayback"

/** IPTV 直播直链入口参数（intent extras 解析后的形状）。 */
internal data class LiveIntent(
    val url: String,
    val title: String,
    val headers: List<HttpHeader>,
    val proxy: String,
)

/**
 * 直播请求头：`[{"name":…,"value":…}]`；解析失败就当没有（同手机口径）。
 * 用 kotlinx.serialization 而不是 org.json：Android 的 org.json 在纯 JVM
 * 单测里是 stub，真解析逻辑测不到。
 */
internal fun parseLiveHeaders(raw: String?): List<HttpHeader> {
    if (raw.isNullOrBlank()) return emptyList()
    return try {
        val element = kotlinx.serialization.json.Json.parseToJsonElement(raw)
        (element as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { item ->
                val obj = item as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.orEmpty()
                val value = obj["value"]?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.orEmpty()
                if (name.isBlank()) null else HttpHeader(name, value)
            }
            .orEmpty()
    } catch (_: Exception) {
        emptyList()
    }
}

/** 起播加载结果。 */
private sealed interface Load {
    data class Ready(
        val title: String,
        val sourceId: String,
        val play: PlaySource,
        val engineId: EngineId,
        val dvProfile: Int?,
        val proxy: String,
        val allowSelfSigned: Boolean,
        val info: MediaInfo?,
        val startMs: Long,
        /** 当前条目 id：选集抽屉标「正在播」用。 */
        val itemId: String,
        /** 多季容器下的季列表；单季 / 电影为空。 */
        val seasons: List<MediaItem>,
        /** 当前季的集列表（未过滤，[mapEpisodes] 负责）。 */
        val episodes: List<MediaItem>,
        val seasonIndex: Int,
        /** 观看记录（核心 records()，与手机端选集面板 / 观看页同源）；电影为空。 */
        val records: List<PlayRecord> = emptyList(),
        /** 降级原因（DV P5 改路由等），播放页规格 chips / 信息层写清；无降级为 null。 */
        val kernelNote: String?,
    /** 降级说明（如 `DV P5 → SDR（需代理）`）；没降级为 null。 */
    val kernelDegradation: String?,
    ) : Load

    data class Failed(val message: String) : Load
}

@Composable
private fun TvPlaybackRoute(
    itemId: String,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession) -> Unit,
    onSessionGone: (TvPlaybackSession) -> Unit,
    onCloseSession: () -> Unit,
    hasOtherSession: (TvPlaybackSession) -> Boolean,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    live: LiveIntent? = null,
    onSetSpeed: (Float) -> Unit = {},
    onSetAspect: (String) -> Unit = {},
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    playbackPrefs: PlaybackPrefs? = null,
) {
    val context = LocalContext.current
    if (live != null) {
        // 直播直链：没有要异步拉的媒体库数据，直接组会话进播放层。
        DirectPlayback(
            title = live.title,
            url = live.url,
            headers = live.headers,
            proxy = live.proxy,
            ui = ui,
            onSession = onSession,
            onSessionGone = onSessionGone,
            hasOtherSession = hasOtherSession,
            onTogglePause = onTogglePause,
            onCycleAudio = onCycleAudio,
            onToggleSubtitle = onToggleSubtitle,
            onSetSpeed = onSetSpeed,
            onSetAspect = onSetAspect,
            onToggleHdrPassthrough = onToggleHdrPassthrough,
            onToggleAudioPassthrough = onToggleAudioPassthrough,
            onToggleAutoNext = onToggleAutoNext,
            playbackPrefs = playbackPrefs,
        )
        return
    }
    // 主界面挂过 holder 就共用同一个仓库；直接 adb 进来时自己建一个连上。
    val repo = remember {
        (DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it })
    }
    // 换集：当前条目 id 一变就重跑 load；ReadyPlayback 的会话随新 url
    // 重建，旧会话在 DisposableEffect 里 close 掉。
    var currentItemId by remember(itemId) { mutableStateOf(itemId) }
    // 软解兜底重建计数：起播 stall 回调递增，ReadyPlayback 的会话 remember 键
    // 跟着变（复用换集机制：旧会话 close、新会话以软解起播）。每条目一次
    // （remember(itemId) 归零），软解实例不再挂 stall 回调，不循环。
    var softRetry by remember(itemId) { mutableIntStateOf(0) }
    // 媒体库加载失败后的重试计数：递增即重新 load。
    var loadAttempt by remember(itemId) { mutableIntStateOf(0) }
    // 换集重跑时先把值清成 null：produceState 的 state 无键，旧值会保留到
    // 新 load 完成，旧会话会继续出声（手机侧同款先停旧会话：
    // PlaybackActivity.kt）。producer 第一行清值，ReadyPlayback 离场、
    // DisposableEffect 顺带 close 旧会话。
    val loaded by produceState<Load?>(null, currentItemId, loadAttempt) {
        value = null
        value = withContext(Dispatchers.IO) { load(repo, context, currentItemId) }
    }

    // 打开阶段直接进播放器壳（顶栏 + 转圈胶囊），加载完交叉淡入真正的
    // 播放层；换集同样是壳淡入，避免从「正在连接媒体源」文字页硬切。
    Crossfade(
        targetState = loaded,
        animationSpec = tween(240),
        label = "tvPlaybackLoad",
    ) { current ->
        when (current) {
            null -> TvPlaybackLoadingScreen()

            is Load.Failed -> {
                // 媒体库加载失败时还没有会话，OK 键要能重新 load（而不是死路）。
                val retryHandler: () -> Unit = remember {
                    {
                        ui.retryLoad = null
                        loadAttempt++
                    }
                }
                DisposableEffect(ui, retryHandler) {
                    ui.retryLoad = retryHandler
                    onDispose { if (ui.retryLoad === retryHandler) ui.retryLoad = null }
                }
                TvPlaybackScreen(
                    ui = ui,
                    title = "播放失败",
                    sourceId = "",
                    state = TvPlaybackState(),
                    error = current.message,
                    onRetry = retryHandler,
                    onSeek = onSeek,
                    onTogglePause = onTogglePause,
                    onCycleAudio = onCycleAudio,
                    onToggleSubtitle = onToggleSubtitle,
                    seasons = emptyList(),
                    activeSeason = 0,
                    episodes = emptyList(),
                    onSeasonSelect = {},
                    onPlayEpisode = {},
                    spec = null,
                    onSelectTrack = { _, _ -> },
                    video = {},
                )
            }

            is Load.Ready -> ReadyPlayback(
                current,
                repo,
                context,
                ui,
                onSession,
                onSessionGone,
                hasOtherSession,
                onSeek,
                onTogglePause,
                onCycleAudio,
                onToggleSubtitle,
                onPlayEpisode = { id ->
                    // 重选当前集也收抽屉，别留在原地；换集时先立即关掉旧会话
                    // （Crossfade 退场还有 240ms，不能让它继续出声），再清回 null
                    // 重新 load（见 produceState 处）。面板 / 抽屉一起收，控制条保留。
                    ui.closePanel()
                    ui.barFocused = false
                    ui.focusBarRequested = false
                    ui.infoOpen = false
                    if (id != currentItemId) {
                        onCloseSession()
                        currentItemId = id
                    }
                },
                softRetry = softRetry,
                onStallFallback = { softRetry++ },
                onSetSpeed = onSetSpeed,
                onSetAspect = onSetAspect,
                onToggleHdrPassthrough = onToggleHdrPassthrough,
                onToggleAudioPassthrough = onToggleAudioPassthrough,
                onToggleAutoNext = onToggleAutoNext,
                playbackPrefs = playbackPrefs,
            )
        }
    }
}

@Composable
private fun ReadyPlayback(
    load: Load.Ready,
    repo: DvRepository,
    context: Context,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession) -> Unit,
    onSessionGone: (TvPlaybackSession) -> Unit,
    hasOtherSession: (TvPlaybackSession) -> Boolean,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onPlayEpisode: (String) -> Unit,
    softRetry: Int,
    onStallFallback: () -> Unit,
    onSetSpeed: (Float) -> Unit = {},
    onSetAspect: (String) -> Unit = {},
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    playbackPrefs: PlaybackPrefs? = null,
) {
    // Media3 失败回退 mpv 的计数：起播 / 解码出错时递增，会话按 mpv 重建一次
    // （手机侧 PlaybackController.recovery 同口径，只 Media3 → mpv，不循环）。
    var engineFallback by remember(load.play.url) { mutableIntStateOf(0) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val actualEngineId = if (engineFallback > 0 && load.engineId == EngineId.MEDIA3) {
        EngineId.MPV
    } else {
        load.engineId
    }
    val session = remember(load.play.url, softRetry, engineFallback) {
        TvPlaybackSession(
            context = context,
            repo = repo,
            source = load.play,
            engineId = actualEngineId,
            dvProfile = load.dvProfile,
            startPositionMs = load.startMs,
            proxy = load.proxy,
            mediaInfo = load.info,
            allowSelfSigned = load.allowSelfSigned,
            onStallFallback = onStallFallback,
            onEngineFallback = if (load.engineId == EngineId.MEDIA3 && engineFallback == 0) {
                { mainHandler.post { engineFallback++ } }
            } else {
                null
            },
            forceSoftDecode = softRetry > 0,
        )
    }
    // 会话挂到 Activity 上供键位分发；离开时摘掉。换集时旧会话走这里 close：
    // 只 save 不 close 的话上一集的内核不释放、还会继续出声（手机端换集也是
    // 先停旧会话）。close 幂等，Activity 退出路径重复调也没事。
    DisposableEffect(session) {
        onSession(session)
        onDispose {
            // 只摘自己：Crossfade 退场时旧层 dispose 晚于新会话挂上，
            // 不能把 sessionRef 清成 null。
            onSessionGone(session)
            session.close()
        }
    }

    val state by session.state.collectAsState()
    val error by session.error.collectAsState()

    // 播放中保持常亮（UI-DESIGN §5 TV 行「保持常亮」）；暂停 / 播完就放开，
    // 别让用户放着不动也耗电——与手机侧 PlaybackActivity 同语义（手机投屏时
    // 也常亮，TV 无投屏）。TV 无锁概念，这里是挡盒子屏保 / 休眠打断播放。
    // 换集时本组合随旧会话离场，DisposableEffect 摘旗，新会话按状态再挂。
    val activityWindow = androidx.activity.compose.LocalActivity.current?.window
    LaunchedEffect(state.paused, state.ended) {
        if (activityWindow == null) return@LaunchedEffect
        if (!state.paused && !state.ended) {
            activityWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(activityWindow, session) {
        onDispose {
            // 新旧播放层重叠时旧层的 dispose 不能清掉新会话刚挂上的常亮。
            if (!hasOtherSession(session)) {
                activityWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ---- 选集抽屉 ----
    // 季胶囊：标题空回退「第 N 季」。
    val seasons = remember(load.seasons) {
        load.seasons.mapIndexed { index, season ->
            TvSeason(
                id = season.id,
                title = season.title.ifBlank { "第 ${(season.seasonNumber ?: index + 1)} 季" },
            )
        }
    }
    // 当前季下标 + 该季的集列表。换集后 load 是新的，状态随 remember(load) 归位。
    var activeSeason by remember(load) { mutableIntStateOf(load.seasonIndex) }
    var seasonEpisodes by remember(load) { mutableStateOf(load.episodes) }
    // seasonEpisodes 是哪一季的：换季要重拉；新 load 归位时两者一致，不重拉。
    var loadedSeasonId by remember(load) {
        mutableStateOf(load.seasons.getOrNull(load.seasonIndex)?.id)
    }

    // 换季：重拉该季的集列表（repo.children 内部自带 IO 调度）。
    LaunchedEffect(activeSeason, load) {
        val season = load.seasons.getOrNull(activeSeason) ?: return@LaunchedEffect
        if (season.id == loadedSeasonId) return@LaunchedEffect
        // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
        val eps = runCatchingNoCancellation { repo.childrenAll(season.id) }
            .getOrDefault(emptyList())
        loadedSeasonId = season.id
        seasonEpisodes = eps
    }

    // 有没有选集决定 ↓ 键开不开抽屉（没有就不开，别弹空壳）。
    LaunchedEffect(load) {
        ui.episodesAvailable = load.seasons.isNotEmpty() || load.episodes.isNotEmpty()
    }

    val episodes = remember(seasonEpisodes, load.itemId, load.records) {
        mapEpisodes(seasonEpisodes, load.itemId, load.records)
    }

    // 物理下一集 / 上一集键入口：读最新的季列表 / 当前集 / 播放回调（换季、
    // 换集后自动跟新）；离场清掉——错误页 / 直播页没有选集，键忽略不报错。
    val navEpisodes by rememberUpdatedState(episodes)
    val navItemId by rememberUpdatedState(load.itemId)
    val navOnPlay by rememberUpdatedState(onPlayEpisode)
    val neighborHandler: (Int) -> Unit = remember(session) {
        { delta ->
            val target = neighborEpisodeId(navEpisodes, navItemId, delta)
            if (target != null) {
                Log.i(TAG, "邻集键：delta=$delta → $target")
                navOnPlay(target)
            } else {
                Log.i(TAG, "邻集键：delta=$delta 无邻集（无选集 / 已到边界），忽略")
            }
        }
    }
    DisposableEffect(ui, neighborHandler) {
        ui.playNeighborEpisode = neighborHandler
        // 只清自己：旧层退场晚于新层注册时别把新回调抹掉。
        onDispose { if (ui.playNeighborEpisode === neighborHandler) ui.playNeighborEpisode = null }
    }

    // 实际输出规格：内核来自路由结果，分辨率 / 帧率来自服务端详情；动态范围
    // 与实际音频输出优先用内核回报的 [TvPlaybackState.outputVideo] /
    // [TvPlaybackState.outputAudio]（实际直出 / 降级 / 直通 / 解码），拿不到才
    // 退回片源声称格式。实际解码编码在 state.videoCodec 里，屏幕层合并展示。
    val spec = remember(load, state.outputVideo, state.outputAudio, actualEngineId) {
        val v = load.info?.video
        val resolution = if (v?.width != null && v?.height != null) {
            listOfNotNull(
                "${v.width}×${v.height}",
                v.frameRate?.takeIf { it > 0 }?.let(::fpsLabel),
            ).joinToString(" · ")
        } else {
            null
        }
        TvSpec(
            kernel = if (actualEngineId == EngineId.MPV) "mpv" else "Media3",
            resolution = resolution,
            dynamicRange = state.outputVideo
                ?: if (v?.dolbyVision == true) "Dolby Vision" else null,
            degradation = listOfNotNull(
                load.kernelDegradation,
                if (engineFallback > 0) "Media3 失败 → 回退 mpv" else null,
            ).joinToString(" · ").ifBlank { null },
            note = listOfNotNull(
                load.kernelNote,
                if (softRetry > 0) "正在以软件解码重试…" else null,
            ).joinToString(" · ").ifBlank { null },
            audioOutput = state.outputAudio,
        )
    }

    val surfaceView = remember(session) {
        SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    session.attach(holder.surface, width, height)
                    session.attachView(this@apply)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                    session.attach(holder.surface, w, h)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    session.detach()
                }
            })
        }
    }

    CompositionLocalProvider(LocalDvRepo provides repo) {
        TvPlaybackScreen(
            ui = ui,
            title = load.title,
            sourceId = load.sourceId,
            state = state,
            error = error,
            onRetry = session::retry,
            onSeek = onSeek,
            onTogglePause = onTogglePause,
            onCycleAudio = onCycleAudio,
            onToggleSubtitle = onToggleSubtitle,
            seasons = seasons,
            activeSeason = activeSeason,
            episodes = episodes,
            onSeasonSelect = { index -> activeSeason = index },
            onPlayEpisode = onPlayEpisode,
            spec = spec,
            onSelectTrack = { kind, id ->
                when (kind) {
                    TvTrackPanelKind.AUDIO ->
                        id?.let { session.selectTrack(TrackKind.AUDIO, it) }
                    TvTrackPanelKind.SUBTITLE ->
                        session.selectTrack(TrackKind.SUB, id ?: "no")
                }
            },
            onSetSpeed = { speed ->
                ui.speed = speed
                onSetSpeed(speed)
            },
            onSetAspect = { mode ->
                ui.aspectMode = mode
                onSetAspect(mode)
            },
            aspectMode = ui.aspectMode,
            settings = playbackSettings(ui, spec, playbackPrefs),
            onToggleHdrPassthrough = onToggleHdrPassthrough,
            onToggleAudioPassthrough = onToggleAudioPassthrough,
            onToggleAutoNext = onToggleAutoNext,
            // 设置面板传的是「新的 hardwareDecode」；转成 software 再交给会话热切，
            // 成功才改界面状态（Media3 不支持热切，setSoftwareDecode 返回 false）。
            onToggleDecodeMode = { hardware ->
                val software = !hardware
                if (session.setSoftwareDecode(software)) ui.softwareDecode = software
            },
            video = {
                // AndroidView 的 factory 只跑一次：换集后 session 变了要连 View 一起换。
                key(session) {
                    AndroidView(factory = { surfaceView }, modifier = Modifier.fillMaxSize())
                }
            },
        )
    }
}

/**
 * 直播直链播放层：绕过媒体库的精简版 [ReadyPlayback]——无详情 / 选集 /
 * 续播 / DV 探测，引擎固定 MPV（同手机 LivePlayback 口径）、startMs=0、
 * allowSelfSigned、不写续播不报进度（[TvPlaybackSession] 的 live 口径）、
 * 无选集（↓ 不开抽屉）、不挂 stall 软解兜底（对齐手机，直播流不适用硬解
 * 活锁兜底的判定）。itemId 用 `live:$url` 占位，不进任何媒体库语义。
 */
@Composable
private fun DirectPlayback(
    title: String,
    url: String,
    headers: List<HttpHeader>,
    proxy: String,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession) -> Unit,
    onSessionGone: (TvPlaybackSession) -> Unit,
    hasOtherSession: (TvPlaybackSession) -> Boolean,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onSetSpeed: (Float) -> Unit = {},
    onSetAspect: (String) -> Unit = {},
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    playbackPrefs: PlaybackPrefs? = null,
) {
    val context = LocalContext.current
    // 会话构造仍要一个仓库实例（直播路径不碰它）：与主界面共用 holder。
    val repo = remember {
        (DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it })
    }
    val play = remember(url, headers) {
        PlaySource(
            itemId = "live:$url",
            title = title,
            url = url,
            headers = headers,
            isDirect = true,
        )
    }
    val session = remember(play.url) {
        TvPlaybackSession(
            context = context,
            repo = repo,
            source = play,
            engineId = EngineId.MPV,
            dvProfile = null,
            startPositionMs = 0,
            proxy = proxy,
            mediaInfo = null,
            allowSelfSigned = true,
            onStallFallback = null,
            forceSoftDecode = false,
            live = true,
        )
    }
    DisposableEffect(session) {
        onSession(session)
        onDispose {
            // 只摘自己：Crossfade 退场时旧层 dispose 晚于新会话挂上，
            // 不能把 sessionRef 清成 null。
            onSessionGone(session)
            session.close()
        }
    }

    val state by session.state.collectAsState()
    val error by session.error.collectAsState()

    // 播放中保持常亮（同 ReadyPlayback：暂停 / 出错放开）。
    val activityWindow = androidx.activity.compose.LocalActivity.current?.window
    LaunchedEffect(state.paused, state.ended) {
        if (activityWindow == null) return@LaunchedEffect
        if (!state.paused && !state.ended) {
            activityWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(activityWindow, session) {
        onDispose {
            // 新旧播放层重叠时旧层的 dispose 不能清掉新会话刚挂上的常亮。
            if (!hasOtherSession(session)) {
                activityWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val surfaceView = remember(session) {
        SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    session.attach(holder.surface, width, height)
                    session.attachView(this@apply)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                    session.attach(holder.surface, w, h)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    session.detach()
                }
            })
        }
    }

    // SourceBadge 等小组件要读 LocalDvRepo（同 ReadyPlayback 的包裹）。
    CompositionLocalProvider(LocalDvRepo provides repo) {
    TvPlaybackScreen(
        ui = ui,
        title = title,
        sourceId = "",
        state = state,
        error = error,
        onRetry = session::retry,
        // 直播禁 seek：控制条也不出 seek 胶囊，回调留空兜底。
        onSeek = {},
        onTogglePause = onTogglePause,
        onCycleAudio = onCycleAudio,
        onToggleSubtitle = onToggleSubtitle,
        seasons = emptyList(),
        activeSeason = 0,
        episodes = emptyList(),
        onSeasonSelect = {},
        onPlayEpisode = {},
        spec = TvSpec(
            kernel = "mpv",
            resolution = null,
            dynamicRange = state.outputVideo,
            degradation = null,
            note = null,
            audioOutput = state.outputAudio,
        ),
        onSelectTrack = { kind, id ->
            when (kind) {
                TvTrackPanelKind.AUDIO ->
                    id?.let { session.selectTrack(TrackKind.AUDIO, it) }
                TvTrackPanelKind.SUBTITLE ->
                    session.selectTrack(TrackKind.SUB, id ?: "no")
            }
        },
        onSetSpeed = { speed ->
            ui.speed = speed
            onSetSpeed(speed)
        },
        onSetAspect = { mode ->
            ui.aspectMode = mode
            onSetAspect(mode)
        },
        aspectMode = ui.aspectMode,
        // 直播直链走 mpv：解码方式可热切。
        settings = playbackSettings(ui, null, playbackPrefs),
        onToggleHdrPassthrough = onToggleHdrPassthrough,
        onToggleAudioPassthrough = onToggleAudioPassthrough,
        onToggleAutoNext = onToggleAutoNext,
        onToggleDecodeMode = { hardware ->
            val software = !hardware
            if (session.setSoftwareDecode(software)) ui.softwareDecode = software
        },
        video = {
            key(session) {
                AndroidView(factory = { surfaceView }, modifier = Modifier.fillMaxSize())
            }
        },
    )
    }
}

/** 帧率标签：整数显整数，否则保留到三位小数（23.976fps / 29.97fps）。 */
internal fun fpsLabel(fps: Double): String =
    if (fps % 1.0 == 0.0) "${fps.toLong()}fps"
    else "%.3f".format(fps).trimEnd('0').trimEnd('.') + "fps"

/** 设置面板的开关键值（从 PlaybackPrefs 读当前值；解码方式看内核能力）。 */
@Composable
private fun playbackSettings(
    ui: TvPlaybackUi,
    spec: TvSpec?,
    prefs: PlaybackPrefs?,
): TvPlaybackSettings {
    val context = LocalContext.current
    // 读同一个 PlaybackPrefs 实例（Activity 传入）：它里面的 mutableState 才会在
    // choose* 之后触发重组；这里新建实例只会读到旧值。
    val shared = prefs ?: remember(context) { PlaybackPrefs(context.applicationContext) }
    return TvPlaybackSettings(
        hdrPassthrough = shared.hdrPassthrough,
        audioPassthrough = shared.audioPassthrough,
        autoNext = shared.autoNext,
        hardwareDecode = !ui.softwareDecode,
        // 解码方式热切只有 mpv 支持（Media3 走平台解码器）；拿不到 spec 时按 mpv 默认放行。
        decodeSwitchable = spec?.kernel == null || spec.kernel == "mpv",
    )
}

/** 起播加载：直链 / 引擎路由 / 续播点，和手机侧同一套约定但只留 TV 要用的。 */
private suspend fun load(repo: DvRepository, context: Context, itemId: String): Load {
    Log.i("DvTvPlayback", "load itemId=$itemId")
    return try {
        if (!repo.ready) repo.connect()
        if (repo.connectedCount() == 0) return Load.Failed("没有已连接的媒体源")

        val sourceId = itemId.substringBefore(':', "")
        val play = repo.playSource(itemId)
        val detail = runCatchingNoCancellation { repo.detail(itemId) }.getOrNull()
        val info = repo.mediaInfo(itemId)
        val cfg = repo.configs.firstOrNull { it.id == sourceId }

        val prefs = PlaybackPrefs(context)
        val routedEngine = if (play.disc) {
            EngineId.MPV
        } else {
            runCatching {
                EngineRouter(context).choose(
                    play.url,
                    // 关闭「HDR 直出」时把 HDR10+ 也留给 mpv 做 SDR（Media3 无法强制 SDR）。
                    hdr10PlusToMedia3 = prefs.hdr10PlusToMedia3 && prefs.hdrPassthrough,
                )
            }.getOrDefault(
                com.dvplayer.player.RoutingPolicy.Decision(EngineId.MPV, "路由失败"),
            ).engine
        }
        // 本地文件起播前探 DV profile；网络源用核心 play_source 带出来的 profile
        // （拿不到为 null），再由下面的 dvForRoute 决定是否 HTTP 探测兜底路由。
        val dvProfile = if (play.url.contains("://")) {
            play.dvProfile
        } else {
            runCatching { DolbyVisionProbe.probe(play.url)?.profile }.getOrNull()
        }
        // TV 侧路由覆盖（2026-12 定，见 TvRoutePolicy）：
        // - 设备真能输出 DV（显示端 DV + 平台 DV 解码器，无代理）：P5 / P8 交
        //   Media3 走 MediaCodec 直出 DV（mpv 的 EGL 路径写不了 DV 元数据）；
        // - 无 DV 能力时 P5 仍交 Media3 只播 BL（老设备 mpv P5 软整形链路黑屏）；
        // - P7 / P8 留 mpv，BL 是 HDR10 兼容层：显示端支持 HDR10 就直出，否则 SDR；
        // - 带代理的源不切 Media3（默认 HttpDataSource 不走代理）。
        val dvForRoute = dvProfile
            ?: if (play.url.contains("://")) {
                runCatching {
                    DolbyVisionProbe.probeRemote(
                        play.url,
                        play.headers.map { it.name to it.value },
                        cfg?.allowSelfSigned ?: true,
                    )
                }.getOrNull()?.profile
            } else {
                null
            }
        val hdr = DisplayHdrProbe.probe(context)
        val routeDecision = TvRoutePolicy.decide(
            routed = routedEngine,
            disc = play.disc,
            dvProfile = dvForRoute,
            hasProxy = !cfg?.proxy.isNullOrBlank(),
            device = TvRoutePolicy.Device(
                dvDisplay = com.dvplayer.player.HdrType.DOLBY_VISION in hdr.types,
                dvDecoder = hdr.hasDolbyVisionDecoder,
                dvProfiles = hdr.dvDecoderProfiles,
            ),
            hdrEnabled = prefs.hdrPassthrough,
        )
        val engineId = routeDecision.engine
        if (engineId != routedEngine) {
            Log.i(TAG, "DV P$dvForRoute：TV 路由改 $engineId（原 $routedEngine）")
        }
        // 降级 / 实际输出说明：路由改了或 DV 走兼容层时写清，别让用户猜。
        val kernelNote = routeDecision.note
        val kernelDegradation = routeDecision.degradation

        // 续播：本地记录和服务端记录取较晚的（同手机端）；停在片尾就从头放。
        val local = PlaybackMemory(context).position(play.url)
        val server = play.positionSeconds.coerceAtLeast(0) * 1000
        val saved = maxOf(local, server)
        val durationMs = ((if (play.durationSeconds > 0) play.durationSeconds
            else detail?.runtimeSeconds ?: 0) * 1000)
        val nearEnd = durationMs > 0 && saved >= durationMs - 5_000
        val startMs = saved.takeIf { it >= 5_000L && !nearEnd } ?: 0L

        // 选集：和起播同一次 load 里拿，失败不挡播放（抽屉只是没得选）。
        // 门控日志：抽屉开不开全看这两个 size，静默吞失败会查无对证。
        val episodeBox = runCatchingNoCancellation { loadEpisodes(repo, detail) }
            .onFailure { Log.w(TAG, "loadEpisodes 异常：${it.message}") }
            .getOrDefault(EpisodeBox())
        Log.i(
            TAG,
            "选集门控：detail=${detail?.kind ?: "null"} seasons=${episodeBox.seasons.size} " +
                "eps=${episodeBox.episodes.size} first=${episodeBox.episodes.firstOrNull()?.title?.take(24)}",
        )
        // 选集抽屉的播放记录：和手机端选集面板、观看页继续观看同源（核心
        // records()）。TV 侧沿用「和起播同一次 load 里拿」的约定；有集才拉，
        // 失败当没有记录（抽屉只是不显示进度，不挡播放）。
        val records = if (episodeBox.episodes.isNotEmpty()) {
            runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        Load.Ready(
            // 顶栏标题过一遍共享的 PlayerTitles：飞牛 / Emby 刮削失败写的
            // 「（未命名）」「(未命名)」不算数，退到详情标题，再退到 itemId。
            title = PlayerTitles.realTitle(play.title)
                ?: PlayerTitles.realTitle(detail?.title)
                ?: itemId,
            sourceId = sourceId,
            play = play,
            engineId = engineId,
            // 远端探测到的 profile 也传给会话：mpv 起播前就知道是 DV（P5 先切软解、
            // P7/P8 直接按 HDR10 / SDR 策略呈现），不用等打开文件后补判闪一帧。
            dvProfile = dvForRoute,
            proxy = cfg?.proxy.orEmpty(),
            allowSelfSigned = cfg?.allowSelfSigned ?: true,
            info = info,
            startMs = startMs,
            itemId = itemId,
            seasons = episodeBox.seasons,
            episodes = episodeBox.episodes,
            seasonIndex = episodeBox.seasonIndex,
            records = records,
            kernelNote = kernelNote,
            kernelDegradation = kernelDegradation,
        )
    } catch (err: Exception) {
        Load.Failed("${err.javaClass.simpleName}：${err.message ?: "未知错误"}")
    }
}

/** 选集盒子：季列表（无多季容器时为空）、当前季的集、当前季下标。 */
private data class EpisodeBox(
    val seasons: List<MediaItem> = emptyList(),
    val episodes: List<MediaItem> = emptyList(),
    val seasonIndex: Int = 0,
)

/**
 * 选集：和手机侧 PlaybackActivity.loadEpisodes 同一条路——
 * 集 → 所属季 → 整部剧拿季列表；季能上溯就用季列表 + 当前季；上溯不到
 * （单层目录）就把当前容器当集源。电影 / 拿不到详情时全空。
 */
private suspend fun loadEpisodes(repo: DvRepository, detail: MediaDetail?): EpisodeBox {
    val kind = detail?.kind.orEmpty()
    if (kind == "movie" || kind == "video") return EpisodeBox()
    val seasonId = when (kind) {
        "episode" -> detail?.parentId
        "season" -> detail?.id
        else -> null
    }
    val seriesId = when (kind) {
        "series" -> detail?.id
        "season", "episode" -> {
            val container = seasonId ?: return EpisodeBox()
            runCatchingNoCancellation { repo.detail(container).parentId }.getOrNull()
        }
        else -> null
    }
    if (seriesId != null) {
        val seasons = runCatchingNoCancellation { repo.children(seriesId, pageSize = 200).items }
            .getOrDefault(emptyList())
            .filter { it.kind == "season" }
        if (seasons.isNotEmpty()) {
            val idx = seasons.indexOfFirst { it.id == seasonId }.takeIf { it >= 0 } ?: 0
            // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
            val eps = runCatchingNoCancellation { repo.childrenAll(seasons[idx].id) }
                .getOrDefault(emptyList())
            return EpisodeBox(seasons, eps, idx)
        }
    }
    val containerId = seasonId ?: detail?.singleChildId ?: detail?.id ?: return EpisodeBox()
    // 分批取全（合并按 Id 去重）：单层目录可能超一页，以前一次取 500 会截断丢集。
    val eps = runCatchingNoCancellation { repo.childrenAll(containerId) }
        .getOrDefault(emptyList())
    return EpisodeBox(episodes = eps)
}

/** 集列表 → 抽屉卡：过滤可播、按集号排、标当前集、挂观看进度。 */
internal fun mapEpisodes(
    list: List<MediaItem>,
    currentId: String,
    records: List<PlayRecord> = emptyList(),
): List<TvEpisode> =
    list.filter { it.kind == "episode" || it.isPlayable }
        .sortedBy { it.episodeNumber ?: Int.MAX_VALUE }
        .mapIndexed { index, ep ->
            val numLabel = "第 ${ep.episodeNumber ?: index + 1} 集"
            TvEpisode(
                id = ep.id,
                title = numLabel,
                // 集名：服务端刮削结果在 title 里；没刮削时是文件名或空串，
                // 和集号标签同串就不重复摆第二行。
                name = ep.title.trim().takeIf { it.isNotBlank() && it != numLabel },
                image = ep.backdropPath ?: ep.posterPath,
                current = ep.id == currentId,
                // 观看记录挂在实际播放的条目 id 上（剧集就是那一集），精确
                // 匹配；parentId / seriesId 是「从记录找回容器」用的，不属于
                // 单集，不映射。无记录 = 0，卡上不画进度。
                progress = records.firstOrNull { it.itemId == ep.id }?.progress?.toFloat()
                    ?: 0f,
            )
        }