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
     * 无选集、不起播加载层（直播流时长恒为 0，不能拿它当「还在缓冲」）。
     */
    var live by mutableStateOf(false)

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
    /** 动态范围（当前仅识别 Dolby Vision；VideoInfo 无 HDR10/HLG 标志位，
     * colorRange 是扫描范围 tv/pc 不是动态范围，不用于此）。 */
    val dynamicRange: String?,
    /** 降级原因（如 DV P5 → 只播 BL）；没降级为 null。 */
    val note: String?,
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
    val bufferedMs: Long = 0,
    val audios: List<TvTrack> = emptyList(),
    val subtitles: List<TvTrack> = emptyList(),
    val videoCodec: String? = null,
    /** 起播 8s 后内核仍没有真实出视频（黑屏看门狗），界面要解释原因；画面后到会撤回。 */
    val noVideo: Boolean = false,
)
