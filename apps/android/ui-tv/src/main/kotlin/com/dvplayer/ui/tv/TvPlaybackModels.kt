package com.dvplayer.ui.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/**
 * 播放页的跨组件 UI 状态：Activity 的键位分发和 Compose 共用。
 *
 * 控制层交互（飞牛播放器口径，2026-12 改）：
 * - [controlsVisible] 控制层外壳（标题 + 底部控制条）。初始隐藏；按上不唤出、任意键
 *   也不唤出；只有 ↓ / MENU 能唤出。焦点在控制条 / 面板 / 抽屉里及起播加载期间不淡出，
 *   否则 4.5s 无操作自动淡出；BACK 隐藏。
 * - 控制条 [barFocused]：←→ 在胶囊间移焦，OK 激活（后退 / 播放 / 前进直接执行；选集 /
 *   原画 / 字幕 / 音轨 / 倍速 / 设置 / 信息打开对应面板）。↑ 不隐藏控制条。
 * - 控制面板 [panelOpen]：标签行「选集 / 原画 / 字幕 / 音轨 / 倍速 / 设置」+ 内容区；
 *   控制条聚焦时再按 ↓ 进入面板，默认选中第一个标签页的内容第一项（[panelFocusTick]
 *   触发屏幕层 requestFocus）；面板内容 ↑ 回标签行，标签行 ↑ 回控制条；BACK 隐藏控制条。
 * - [drawerOpen] 选集抽屉（选集标签 / 选集胶囊打开：底部剧集横滑卡 + 季胶囊）。
 * - [infoOpen] 播放信息（「信息」胶囊，随控制条淡出）。
 */
class TvPlaybackUi {
    /** 每次有按键自增：控制层已可见时重置 4.5s 自动隐藏计时（不再唤出）。 */
    var controlsTick by mutableIntStateOf(0)

    /** 控制层当前是否可见（屏幕负责自动隐藏）。初始隐藏：按上 / 任意键都不唤出。 */
    var controlsVisible by mutableStateOf(false)

    /** 焦点在控制条（胶囊行）里：OK / ←→ 交给焦点系统，不再当播放键 / seek。 */
    var barFocused by mutableStateOf(false)

    /** Activity 请求把焦点送进控制条第一颗胶囊（屏幕收到后真正 requestFocus）。 */
    var focusBarRequested by mutableStateOf(false)

    /** ←→ seek 的浮动提示，如「快进 10s」。 */
    var seekHint by mutableStateOf<String?>(null)

    /** 控制面板（标签行 + 内容区）是否展开。 */
    var panelOpen by mutableStateOf(false)

    /** 面板当前标签页（[panelOpen] 为真时有效）。默认第一个标签页「原画」。 */
    var activeTab by mutableStateOf(TvPlaybackTab.ORIGINAL)

    /** 焦点在面板内容里（标签行下方的选项区）：↑ 回标签行由 Activity 键路由处理。 */
    var panelFocused by mutableStateOf(false)

    /** 每次请求把焦点落进面板内容第一项时自增（同一标签重开也重新拉焦点）。 */
    var panelFocusTick by mutableIntStateOf(0)

    /** MENU 信息层（并入控制层胶囊：随控制层淡出）。 */
    var infoOpen by mutableStateOf(false)

    /** 选集抽屉：标签行「选集」标签激活时就是它（底部横滑剧集卡），或控制条「选集」。 */
    var drawerOpen by mutableStateOf(false)

    /** 当前条目有没有选集（季或集）：没有就不让抽屉开，别弹一个空壳。 */
    var episodesAvailable by mutableStateOf(false)

    /**
     * 物理下一集 / 上一集键入口：±1 换邻集。播放层组合时注册（回调里读最新
     * 选集列表 / 当前集），离场时清掉；null = 当前条目没有选集（忽略不报错）。
     */
    var playNeighborEpisode: ((Int) -> Unit)? by mutableStateOf(null)

    /**
     * IPTV 直播直链模式：无时长语义（←→ seek 禁用、时长位显「直播」）、
     * 无选集。起播加载层照常走（用 state.started 判定起播完成，不看时长）。
     */
    var live by mutableStateOf(false)

    /**
     * 媒体库条目加载失败（还没有会话）时的重试入口：OK / 播放键触发重新
     * load。null = 当前不在加载失败态（正常由会话的 retry 处理）。
     */
    var retryLoad: (() -> Unit)? by mutableStateOf(null)

    /** 当前会话倍速（1f = 正常）；倍速面板写入，控制条显示当前值。 */
    var speed by mutableStateOf(1f)

    /** 当前画面比例（空串 = 适应）；「原画」标签页写入。 */
    var aspectMode by mutableStateOf("")

    /** 当前解码方式：true = 软解（设置面板切换「解码方式」）。 */
    var softwareDecode by mutableStateOf(false)


    /** 控制条第一颗胶囊「播放」的焦点请求器。 */
    val barFocusRequester = FocusRequester()

    /** 标签行里某个标签的请求器：面板打开 / 切标签 / 面板 ↑ 回标签行时落焦点。 */
    val tabRequesters: Map<TvPlaybackTab, FocusRequester> =
        TvPlaybackTab.entries.associateWith { FocusRequester() }

    /** 面板内容区第一项的请求器（与标签行分开，避免同一 FocusRequester 挂两个节点）。 */
    val panelFirstRequesters: Map<TvPlaybackTab, FocusRequester> =
        TvPlaybackTab.entries.associateWith { FocusRequester() }

    /**
     * 真实焦点是否在标签行：标签胶囊获得焦点时置真、失焦时清假（[TvPlaybackScreen] 的
     * TvTabRow 回调），不依赖请求标记；面板 ↑ 回标签行 / 标签行 ←→ 切标签都据此。
     */
    var tagRowFocused by mutableStateOf(false)

    /** 面板内容区（非标签行）是否持有焦点（↑ 回标签行 / 标签行 ↑ 收起面板的判断）。 */
    var panelContentFocused by mutableStateOf(false)

    /**
     * 是否请求把焦点落进标签行而不是内容第一项：只由 [focusTabRow] / [foldDrawerToTabRow]
     * 置位，屏幕层 LaunchedEffect 落焦时消费清零。它是请求标记；真实焦点状态看 [tagRowFocused]
     * （标签胶囊 onFocusChanged 回调维护）与 [panelContentFocused]。
     */
    var panelOnTabRowRequest by mutableStateOf(false)

    /** 展开面板的标签页（选集 = 抽屉；其它 = 标签行 + 内容区），并同步清掉信息层。 */
    fun openPanel(tab: TvPlaybackTab) {
        activeTab = tab
        panelOpen = true
        panelFocused = false
        tagRowFocused = false
        panelContentFocused = false
        panelOnTabRowRequest = false
        panelFocusTick++
        infoOpen = false
        drawerOpen = tab == TvPlaybackTab.EPISODES
    }

    /**
     * 标签行 → 标签：只切 activeTab（面板内容随之换），焦点留在标签行不动
     * （不增 panelFocusTick，免得抢走标签行焦点）。
     */
    fun selectTab(tab: TvPlaybackTab) {
        val wasDrawerOpen = drawerOpen
        activeTab = tab
        infoOpen = false
        drawerOpen = tab == TvPlaybackTab.EPISODES
        // 标签行内 ←→ 切标签：焦点仍在标签行不动（不增 panelFocusTick、不抢标签行焦点）。
        tagRowFocused = true
        panelContentFocused = false
        panelFocused = false
        // 选集抽屉 ⇄ 普通面板跨分支：标签行是全新焦点节点，旧节点销毁后焦点悬空，
        // 需重新请求落焦（同一分支内切标签则焦点不动）。
        if (wasDrawerOpen && !drawerOpen) {
            panelOnTabRowRequest = true
            panelFocusTick++
        }
        // 切到选集 = 抽屉展开（TvEpisodeDrawer 随 drawerOpen 显隐，自己落焦点）。
    }

    /** 面板 ↑ 回标签行：把焦点落到当前标签胶囊，不动 activeTab。 */
    fun focusTabRow() {
        tagRowFocused = true
        panelContentFocused = false
        panelFocused = false
        panelOnTabRowRequest = true
        panelFocusTick++
    }

    /** 选集抽屉 ↑ 收起回标签行：抽屉关掉、面板留着，焦点落当前标签胶囊（面板不关）。 */
    fun foldDrawerToTabRow() {
        drawerOpen = false
        panelFocused = false
        tagRowFocused = true
        panelOnTabRowRequest = true
        panelFocusTick++
    }

    /** 收起面板（↑ 回控制条 / 标签行）。 */
    fun closePanel() {
        panelOpen = false
        panelFocused = false
        tagRowFocused = false
        panelContentFocused = false
        panelOnTabRowRequest = false
        drawerOpen = false
    }

    /** 请求屏幕把面板焦点重新拉回当前标签内容第一项（切标签 / 进面板）。 */
    fun requestPanelFocus() {
        panelFocusTick++
    }

    /** 关闭控制层时顺带清掉焦点 / 面板 / 信息层（BACK 隐藏控制条）。 */
    fun closeControls() {
        controlsVisible = false
        barFocused = false
        panelFocused = false
        tagRowFocused = false
        panelContentFocused = false
        panelOnTabRowRequest = false
        panelOpen = false
        drawerOpen = false
        infoOpen = false
        focusBarRequested = false
    }
}

/** 控制面板标签页（顶部横向标签行：选集 / 原画 / 字幕 / 音轨 / 倍速 / 设置）。 */
enum class TvPlaybackTab(val label: String) {
    /** 选集（有剧集才出现；底部剧集横滑抽屉）。 */
    EPISODES("选集"),
    /** 原画：画面比例 / 画质。 */
    ORIGINAL("原画"),
    SUBTITLE("字幕"),
    AUDIO("音轨"),
    SPEED("倍速"),
    SETTINGS("设置"),
}

/** 界面用的一条轨道（app-tv 的会话翻好递过来）。 */
data class TvTrack(val id: String, val title: String, val selected: Boolean)

/** 轨道 / 字幕面板的种类（选轨回调的 kind 参数；与 [TvPlaybackTab] 对应）。 */
enum class TvTrackPanelKind { AUDIO, SUBTITLE }

/** 播放页实际输出规格：底部 chips 和信息层同源。 */
data class TvSpec(
    /** 当前内核（mpv / Media3）。 */
    val kernel: String,
    /** 分辨率 · 帧率，如 3840×2160 · 23.976fps；拿不到为 null。 */
    val resolution: String?,
    /** 动态范围：优先显示内核回报的实际输出（[TvPlaybackState.outputVideo]，如
     * `DV P5 → SDR` / `HDR10` / `HDR10 → SDR`）；还没拿到时退回片源声称格式。 */
    val dynamicRange: String?,
    /** 降级原因（如 `DV P5 → SDR（需代理）`、`Media3 失败 → 回退 mpv`）；没降级为 null。 */
    val degradation: String? = null,
    /** 非降级说明（如 `DV 原盘 → mpv 整形`、`正在以软件解码重试…`）；无说明为 null。 */
    val note: String?,
    /** 实际音频输出（如 `EAC3 直通` / `EAC3 解码 · 5.1`）；拿不到为 null。 */
    val audioOutput: String? = null,
)

/** 设置面板的开关键当前值（由 app-tv 从 PlaybackPrefs 递过来）。 */
data class TvPlaybackSettings(
    /** HDR 直出（总开关）；关掉后一律 SDR。 */
    val hdrPassthrough: Boolean = true,
    /** 音频直通（AC3 / EAC3 / DTS / DTS-HD / TrueHD）。 */
    val audioPassthrough: Boolean = true,
    /** 播完自动下一集（有选集才生效）。 */
    val autoNext: Boolean = false,
    /** 当前解码方式：true = 硬解优先（默认），false = 软解。 */
    val hardwareDecode: Boolean = true,
    /** 是否允许切换解码方式（拿不到内核能力时禁用）。 */
    val decodeSwitchable: Boolean = true,
) {
    companion object {
        val Default = TvPlaybackSettings()
    }
}

/** 选集抽屉里的一集：剧照 + 集号标签 + 集名（服务端刮削才有）+ 是否当前集。 */
data class TvEpisode(
    val id: String,
    val title: String,
    val name: String? = null,
    val image: String?,
    val current: Boolean,
    /**
     * 已看进度 0..1（核心 records()，和手机端选集面板、观看页同源）。
     * 0 = 没看过 / 记录没取到；卡上不画进度。
     */
    val progress: Float = 0f,
)

/** 选集抽屉里的一个季；单季 / 电影时列表为空，抽屉不显示季胶囊。 */
data class TvSeason(val id: String, val title: String)

/** 播放页观察的状态；只留 TV 控制层要用的字段。 */
data class TvPlaybackState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val paused: Boolean = true,
    val ended: Boolean = false,
    /** 内核正在等缓存 / 缓冲（mpv `paused-for-cache`、Media3 `STATE_BUFFERING`）。 */
    val buffering: Boolean = false,
    /**
     * 内核已起播（Media3 `STATE_READY` / mpv 播放位置开始推进）；直播等无时长流
     * 时长恒为 0，用这个信号结束起播加载层。一旦置真不再回退。
     */
    val started: Boolean = false,
    val bufferedMs: Long = 0,
    val audios: List<TvTrack> = emptyList(),
    val subtitles: List<TvTrack> = emptyList(),
    val videoCodec: String? = null,
    /** 内核回报的实际视频输出（HDR / DV / SDR 与直出 / 降级），见 PlayerEngine.outputInfo。 */
    val outputVideo: String? = null,
    /** 内核回报的实际音频输出（直通 / 解码），见 PlayerEngine.outputInfo。 */
    val outputAudio: String? = null,
    /** 起播 8s 后内核仍没有真实出视频（黑屏看门狗），界面要解释原因；画面后到会撤回。 */
    val noVideo: Boolean = false,
)
