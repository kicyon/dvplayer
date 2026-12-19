package com.dvplayer.ui.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/** 播放页的跨组件 UI 状态：Activity 的键位分发和 Compose 共用。 */
class TvPlaybackUi {
    /** 每次有按键自增，控制层重新出现并 4.5s 后淡出。 */
    var controlsTick by mutableIntStateOf(0)

    /** 控制层当前是否可见（屏幕负责自动隐藏）。 */
    var controlsVisible by mutableStateOf(true)

    /** 焦点在控制条里：OK / ←→ 交给焦点系统，不再当播放键 / seek。 */
    var barFocused by mutableStateOf(false)

    /** Activity 请求把焦点送进控制条（屏幕收到后真正 requestFocus）。 */
    var focusBarRequested by mutableStateOf(false)

    /** ←→ seek 的浮动提示，如「快进 10s」。 */
    var seekHint by mutableStateOf<String?>(null)

    /** MENU 信息层。 */
    var infoOpen by mutableStateOf(false)

    /** 选集抽屉。 */
    var drawerOpen by mutableStateOf(false)

    /** 当前条目有没有选集（季或集）：没有就不让抽屉开，别弹一个空壳。 */
    var episodesAvailable by mutableStateOf(false)

    /** 轨道 / 字幕面板：控制条音轨 / 字幕胶囊 OK 打开，null 关着。 */
    var trackPanel by mutableStateOf<TvTrackPanelKind?>(null)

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

    val barFocusRequester = FocusRequester()
}

/** 界面用的一条轨道（app-tv 的会话翻好递过来）。 */
data class TvTrack(val id: String, val title: String, val selected: Boolean)

/** 轨道 / 字幕面板的种类。 */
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

/** 选集抽屉里的一集：剧照 + 集号标签 + 集名（服务端刮削才有）+ 是否当前集。 */
data class TvEpisode(
    val id: String,
    val title: String,
    val name: String? = null,
    val image: String?,
    val current: Boolean,
    /**
     * 已看进度 0..1（核心 records()，与手机端选集面板、观看页同源）。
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
