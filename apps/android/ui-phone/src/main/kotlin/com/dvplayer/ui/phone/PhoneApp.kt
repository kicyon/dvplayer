package com.dvplayer.ui.phone

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvScaffold
import com.dvplayer.design.DvTab
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.data.AppearanceMode
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.data.runAndroidAutoSync
import com.dvplayer.ui.phone.data.SourceKindCatalog
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.data.SourceKindGroup
import com.dvplayer.ui.phone.screens.AddSourceKindDialog
import com.dvplayer.ui.phone.screens.AddSourceSheet
import com.dvplayer.ui.phone.screens.CustomSourceImportSheet
import com.dvplayer.ui.phone.screens.CustomSourceManageSheet
import com.dvplayer.ui.phone.screens.SourceSwitchSheet
import com.dvplayer.ui.phone.screens.busyOf
import com.dvplayer.ui.phone.screens.CategoryScreen
import com.dvplayer.ui.phone.screens.DiscoverScreen
import com.dvplayer.ui.phone.screens.MyMediaScreen
import com.dvplayer.ui.phone.screens.DetailScreen
import com.dvplayer.ui.phone.screens.IptvScreen
import com.dvplayer.ui.phone.screens.SearchScreen
import com.dvplayer.ui.phone.screens.SettingsScreen
import com.dvplayer.ui.phone.screens.SourceHomeScreen
import com.dvplayer.ui.phone.screens.SourceLiveScreen
import com.dvplayer.ui.phone.screens.cloud.CloudAccountHomeScreen
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import com.dvplayer.ui.phone.screens.cloud.CloudLibraryScreen
import com.dvplayer.ui.phone.screens.SourceListScreen
import com.dvplayer.ui.phone.screens.WatchScreen
import com.dvplayer.ui.phone.ui.DialogFullscreen
import com.dvplayer.ui.phone.ui.LocalRepo
import com.dvplayer.ui.phone.ui.PhoneTransitions
import com.dvplayer.ui.phone.ui.rememberPageTransitionsEnabled
import com.dvplayer.ui.phone.ui.routeFadeTransform
import com.dvplayer.ui.phone.ui.routePopTransform
import com.dvplayer.ui.phone.ui.routePushTransform
import com.dvplayer.ui.phone.ui.tabSwitchTransform
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 媒体 tab 里的页面栈。 */
sealed interface PhoneRoute {
    data object Sources : PhoneRoute
    data class SourceHome(val sourceId: String) : PhoneRoute
    data class Category(val sourceId: String, val libraryId: String, val title: String) : PhoneRoute
    data class Detail(val itemId: String) : PhoneRoute
    data class MyMedia(val sourceId: String) : PhoneRoute
    /** 「我的媒体」的排序 / 改名 / 隐藏管理页。 */
    data class ManageMedia(val sourceId: String) : PhoneRoute
    /** 网盘目录浏览（115 / 夸克 catalog page）。 */
    data class CloudFolder(val sourceId: String, val node: CatalogNode?) : PhoneRoute
    /** 自建网盘媒体库海报墙 / 管理工作台。 */
    data class CloudLibrary(val libraryId: Long, val title: String, val manager: Boolean = false) : PhoneRoute
}

/** 媒体栈内页面过渡的方向。 */
internal enum class RouteDirection {
    /** 压栈：新页从前进方向轻推入。 */
    Forward,

    /** 退栈：被退的页反向淡出。 */
    Backward,

    /** 栈顶替换（换源，深度不变）：纯淡入淡出。 */
    Replace,
}

/**
 * 媒体 tab 的页面栈，带过渡方向。
 *
 * 栈本身仍是路由列表；包一层只为在压栈 / 退栈 / 替换栈顶前先把方向记下来，
 * 换页动画据此选推入还是反向淡出。方向在栈变化前同步写入，动画启动时读到的
 * 就是最近一次栈操作的方向。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class MediaStack(initial: PhoneRoute) {
    val routes = mutableStateListOf(initial)

    var direction by mutableStateOf(RouteDirection.Replace)
        private set

    val size: Int get() = routes.size

    fun push(route: PhoneRoute) {
        // 与栈顶相同的路由不再压入：列表项连击、或从观看 / 搜索标签再进已位于
        // 栈顶的同一详情，都会把同一路由压两次。媒体栈只渲染栈顶，多出来的一层
        // 是返回键第一下按不出反应的幻影层；同 id 的两层还会共享同一份寄存的
        // 页面状态（滚动 / 选中集等），去重从源头避免这种共享。
        if (routes.last() == route) return
        direction = RouteDirection.Forward
        routes.add(route)
    }

    fun pop() {
        direction = RouteDirection.Backward
        routes.removeAt(routes.lastIndex)
    }

    fun replaceTop(route: PhoneRoute) {
        direction = RouteDirection.Replace
        routes[routes.lastIndex] = route
    }
}

/** 源列表 / 设置页的「添加」只加网盘与媒体服务器；直播去直播页加。 */
private val serverKindGroups = setOf(SourceKindGroup.Storage, SourceKindGroup.Media)

private val PhoneTabs = listOf(
    DvTab("媒体", DvGlyph.Media),
    DvTab("直播", DvGlyph.Live),
    DvTab("观看", DvGlyph.Watch),
    DvTab("发现", DvGlyph.Star),
    DvTab("搜索", DvGlyph.Search),
    DvTab("设置", DvGlyph.Settings),
)

/**
 * 手机端入口。
 *
 * 四个 tab：媒体（源列表 → 源首页 → 分类 → 详情）/ 观看 / 搜索 / 设置。
 * 媒体 tab 内部是栈，切到别的 tab 再回来会停在原处。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
/**
 * [onPlay] 第二个参数是「这部剧」的条目 id（剧集播放时用来取同季的其他集）；
 * 电影没有父级，传 null。第三个参数 = 从头播放（忽略续播点，详情页「从头播放」钮）。
 * 第四个参数 = 已知片名（打开阶段播放器壳顶栏直接显示，不先闪空白）。
 */
fun PhoneApp(
    onPlay: (String, String?, Boolean, String?) -> Unit = { _, _, _, _ -> },
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit = { _, _, _, _ -> },
) {
    val context = LocalContext.current
    val repo = remember { DvRepository(context) }
    // 外观偏好：设置页改、这里读，Compose 状态一变整页立刻跟着换色。
    val appearance = remember { AppearancePrefs(context) }
    // 媒体库页面的版式 / 排序 / 最近打开，和源配置分开存。
    val libraryPrefs = remember { LibraryPrefs(context) }
    // 首页媒体库的顺序 / 别名 / 隐藏，按源各一份。
    val homePrefs = remember { HomeLibraryPrefs(context) }
    val playbackPrefs = remember { PlaybackPrefs(context) }
    val subtitleStylePrefs = remember { SubtitleStylePrefs(context) }
    val danmakuPrefs = remember { DanmakuPrefs(context) }
    val discoverPrefs = remember { DiscoverPrefs(context) }
    val searchPrefs = remember { SearchPrefs(context) }
    val discoverStore = remember { DiscoverStore(context, repo) }
    val darkTheme = when (appearance.mode) {
        AppearanceMode.System -> isSystemInDarkTheme()
        AppearanceMode.Dark -> true
        AppearanceMode.Light -> false
    }
    // 播放页（另一个 Activity）取剧照要复用这个仓库的位图缓存。
    LaunchedEffect(repo) { DvRepoHolder.repo = repo }
    val scope = rememberCoroutineScope()
    val syncLocalChange: () -> Unit = {
        scope.launch {
            runAndroidAutoSync(context, repo, playbackPrefs, subtitleStylePrefs, danmakuPrefs, homePrefs, discoverPrefs, true)
        }
    }

    LaunchedEffect(Unit) { repo.connect() }
    // 目录写操作后唤醒现有 WebDAV 自动同步（与源编辑 / 设置同一套 runner）。
    LaunchedEffect(repo) {
        repo.onCatalogLocalChange = { syncLocalChange() }
    }
    androidx.compose.runtime.DisposableEffect(repo) {
        onDispose { repo.onCatalogLocalChange = null }
    }
    val syncLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var syncResumed by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(syncLifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> syncResumed = true
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> syncResumed = false
                else -> Unit
            }
        }
        syncLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { syncLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(syncResumed) {
        if (!syncResumed) return@LaunchedEffect
        runAndroidAutoSync(context, repo, playbackPrefs, subtitleStylePrefs, danmakuPrefs, homePrefs, discoverPrefs, true)
        while (true) {
            kotlinx.coroutines.delay(60_000)
            if (syncResumed) {
                runAndroidAutoSync(context, repo, playbackPrefs, subtitleStylePrefs, danmakuPrefs, homePrefs, discoverPrefs, false)
            }
        }
    }

    var tab by remember { mutableStateOf(0) }
    val stack = remember { MediaStack(PhoneRoute.Sources) }
    var addingSource by remember { mutableStateOf(false) }
    // 自定义源走独立导入 / 管理面板，不进普通服务器表单。
    var customImportOpen by remember { mutableStateOf(false) }
    // 统一「添加」弹框选中的类型；新增表单不再自己切类型。
    var addingKind by remember { mutableStateOf<String?>(null) }
    var addPickerOpen by remember { mutableStateOf(false) }
    // 当前入口允许的类型分组：服务器列表 / 设置页只加网盘与媒体服务器。
    var addPickerGroups by remember {
        mutableStateOf(setOf(SourceKindGroup.Storage, SourceKindGroup.Media))
    }
    // 打开统一「添加」弹框，只展示这个入口允许的分组。
    fun openAddPicker(groups: Set<SourceKindGroup>) {
        addPickerGroups = groups
        addPickerOpen = true
    }
    // 从「添加」弹框选了直播：切到直播 tab 后由 IptvScreen 展开订阅表单。
    var iptvAddOpen by remember { mutableStateOf(false) }
    // 编辑 / 删除走同一份配置；添加和编辑共用一个弹窗（有 initial 就是编辑）。
    var editingSource by remember { mutableStateOf<SourceConfig?>(null) }
    var deletingSource by remember { mutableStateOf<SourceConfig?>(null) }
    // 源首页左上角「源名 ▾」弹出的切换面板。
    var switchingSource by remember { mutableStateOf(false) }
    // 观看 tab 每次切进来都重新拉：收藏 / 播放进度是别的页面改的，
    // 停留在 tab 里的状态会过期。
    var watchRevision by remember { mutableIntStateOf(0) }
    // 发现页盖着外部资料页时，顶部 inset 要让位，行为对齐媒体库详情页。
    var discoverDetailOpen by remember { mutableStateOf(false) }
    // 发现页命中的资源详情：盖在根层而不是切到媒体 tab，返回时自然留在发现页。
    var discoverResourceId by remember { mutableStateOf<String?>(null) }

    // 键盘弹起时收起浮空 tab：它要么挡住键盘，要么浮在键盘上沿，两种都不好看。
    // 用 isImeVisible 而不是量 ime 高度——API 28 上 ime inset 拿不到高度。
    val keyboardOpen = WindowInsets.isImeVisible

    // 只有带大图的源首页 / 详情页从屏幕顶上铺下来；网盘首页没有 hero，必须
    // 继续由 DvScaffold 让出状态栏，否则「网盘」标题和右上角账号胶囊会钻进
    // 系统状态栏，下面的内容也会贴着刘海显示。
    val topRoute = stack.routes.lastOrNull()
    val heroPage = tab == 0 && when (topRoute) {
        is PhoneRoute.SourceHome -> {
            val cfg = repo.configs.firstOrNull { it.id == topRoute.sourceId }
            // 与 macOS / Windows 同口径：自定义源只要有直播库就直接进直播视图，
            // 不再要求「所有库都是直播」（央视频满足，混合源此前被漏掉）。
            val hasLive = cfg != null && SourceKindCatalog.isCustom(cfg.kind) &&
                repo.libraryOf(topRoute.sourceId).any { it.category == "live" }
            cfg?.kind != "p115" && cfg?.kind != "quark" && !hasLive
        }
        is PhoneRoute.Detail -> true
        else -> false
    }

    // 返回：源首页的页面栈先退，退到只剩根页就交给系统（退出应用）；
    // 其他 tab 一律先回媒体 tab。
    //
    // 注意系统返回手势能不能生效，取决于 MainActivity 有没有把导航条藏起来——
    // 沉浸模式（hide(navigationBars())）会让系统关闭返回手势，边缘滑动被它拿
    // 去「唤出系统栏」，应用连事件都收不到。所以那边必须保留导航条。
    BackHandler(enabled = tab == 0 && stack.size > 1) {
        stack.pop()
    }
    BackHandler(enabled = tab != 0) {
        tab = 0
    }

    DvTheme(darkTheme = darkTheme, accent = appearance.accentBase) {
        CompositionLocalProvider(LocalRepo provides repo) {
            SystemBarIcons(dark = DvTheme.palette.isDark)
            Box(Modifier.fillMaxSize()) {
                DvScaffold(
                    tabs = PhoneTabs,
                    selectedTab = tab,
                    onTab = { next ->
                        if (next == 2 && tab != 2) watchRevision += 1
                        tab = next
                    },
                    showTab = !keyboardOpen,
                    backdropKey = tab to stack.routes.lastOrNull(),
                    topInset = !heroPage && !discoverDetailOpen,
                    // 搜索照参考图单独做成右侧的圆形按钮，胶囊里只留三个页签。
                    detachedTab = 4,
                ) {
                    // 主导航换页：纯淡入 + 轻微垂直位移；系统关闭动画时直接切换。
                    val pageTransitionsEnabled = rememberPageTransitionsEnabled()
                    val pageOffsetPx = with(LocalDensity.current) { PhoneTransitions.OFFSET.roundToPx() }
                    val tabContent: @Composable (Int) -> Unit = { current ->
                        when (current) {
                            0 -> MediaHost(
                                repo = repo,
                                prefs = libraryPrefs,
                                homePrefs = homePrefs,
                                stack = stack,
                                onOpenWatch = {
                                    watchRevision += 1
                                    // #20 在索引 1 插了直播 tab：观看现在是 2。
                                    tab = 2
                                },
                                onPlay = onPlay,
                                onPlayLive = onPlayLive,
                                onAddSource = { openAddPicker(serverKindGroups) },
                                onEditSource = { editingSource = it },
                                onDeleteSource = { deletingSource = it },
                                onOpenSwitcher = { switchingSource = true },
                            )
                            1 -> IptvScreen(
                                onPlay = onPlayLive,
                                // 直播页的「添加」直接展开订阅表单，不再弹通用类型框。
                                onAdd = { iptvAddOpen = true },
                                openAdd = iptvAddOpen,
                                onOpenAddConsumed = { iptvAddOpen = false },
                            )
                            2 -> WatchScreen(
                                repo = repo,
                                revision = watchRevision,
                                onPlay = { id, sid, title -> onPlay(id, sid, false, title) },
                                onOpenDetail = { stack.push(PhoneRoute.Detail(it)); tab = 0 },
                            )
                            3 -> DiscoverScreen(
                                prefs = discoverPrefs,
                                store = discoverStore,
                                onOpenDetail = { discoverResourceId = it },
                                onDetailOpenChange = { discoverDetailOpen = it },
                            )
                            4 -> SearchScreen(
                                repo = repo,
                                search = searchPrefs,
                                onOpenDetail = { stack.push(PhoneRoute.Detail(it)); tab = 0 },
                            )
                            else -> SettingsScreen(
                                repo = repo,
                                appearance = appearance,
                                playback = playbackPrefs,
                                subtitleStyle = subtitleStylePrefs,
                                danmaku = danmakuPrefs,
                                discover = discoverPrefs,
                                onLocalChange = syncLocalChange,
                                onAddSource = { openAddPicker(serverKindGroups) },
                                onReconnect = { scope.launch { repo.reconnect(it) } },
                                // 设置页里那个旧列表的删除也走同一套二次确认。
                                onRemoveSource = { deletingSource = it },
                            )
                        }
                    }
                    if (pageTransitionsEnabled) {
                        AnimatedContent(
                            targetState = tab,
                            transitionSpec = { tabSwitchTransform(pageOffsetPx) },
                            label = "tabSwitch",
                        ) { current -> tabContent(current) }
                    } else {
                        tabContent(tab)
                    }
                }

                // 注册在 DvScaffold 之后：详情盖着时返回键先关它，不会把 tab 切到媒体首页。
                BackHandler(enabled = discoverResourceId != null) {
                    discoverResourceId = null
                }
                // 盖在发现页上的详情：进出做淡入 / 反向淡出。退场动画期间还要渲染
                // 内容，所以 id 单独记一份，等动画放完再清；系统关闭动画时直接切换。
                val overlayTransitionsEnabled = rememberPageTransitionsEnabled()
                val overlayOffsetPx = with(LocalDensity.current) { PhoneTransitions.OFFSET.roundToPx() }
                var overlayDetailId by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(discoverResourceId) {
                    val id = discoverResourceId
                    if (id != null) {
                        overlayDetailId = id
                    } else {
                        // 比退场动画多留一点，动画放完再清内容。
                        delay(PhoneTransitions.ENTER_MS + 60L)
                        overlayDetailId = null
                    }
                }
                val overlayContent: @Composable (String) -> Unit = { id ->
                    DetailScreen(
                        repo = repo,
                        itemId = id,
                        onBack = { discoverResourceId = null },
                        onPlay = onPlay,
                        // 「资源」卡切源：盖在发现页根层上换条目，返回留发现页。
                        onOpenDetail = { discoverResourceId = it },
                    )
                }
                if (overlayTransitionsEnabled) {
                    AnimatedVisibility(
                        visible = discoverResourceId != null,
                        enter = fadeIn(tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING)) +
                            slideInHorizontally(
                                tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING),
                            ) { overlayOffsetPx },
                        exit = slideOutHorizontally(
                            tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING),
                        ) { overlayOffsetPx } +
                            fadeOut(tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING)),
                        label = "discoverDetail",
                    ) {
                        val id = overlayDetailId
                        if (id != null) {
                            overlayContent(id)
                        }
                    }
                } else {
                    discoverResourceId?.let { id -> overlayContent(id) }
                }

                // 源首页左上角「源名 ▾」的切换面板：挂在根层级，蒙层盖住整个窗口。
                if (switchingSource && stack.routes.lastOrNull() is PhoneRoute.SourceHome) {
                    val currentId = (stack.routes.last() as PhoneRoute.SourceHome).sourceId
                    SourceSwitchSheet(
                        configs = repo.configs,
                        connections = repo.connections,
                        currentId = currentId,
                        busy = { id -> busyOf(repo, id, repo.connections[id]) },
                        onPick = { config, connected ->
                            switchingSource = false
                            if (!connected) {
                                // 没连上的源先重连（和媒体库列表「点一下重试」一样），
                                // 连上后用户再点一次切过去。
                                scope.launch { repo.reconnect(config.id) }
                            } else if (config.id != currentId) {
                                // 换源 = 把栈顶这一页换成目标源的首页，深度不变：
                                // 再按返回仍然回媒体库列表，不会因为换了源就多出一层。
                                libraryPrefs.markOpened(config.id)
                                stack.replaceTop(PhoneRoute.SourceHome(config.id))
                            }
                        },
                        onBackToLibrary = {
                            // 先复位再退栈：不然 switchingSource 还是 true，下次
                            // 再进源首页时这个面板会自己又弹出来。
                            switchingSource = false
                            stack.pop()
                        },
                        onAddSource = {
                            switchingSource = false
                            openAddPicker(serverKindGroups)
                        },
                        onDismiss = { switchingSource = false },
                    )
                }

                val editingCustom = editingSource?.takeIf { SourceKindCatalog.isCustom(it.kind) }
                if (editingCustom == null && (addingSource || editingSource != null)) {
                    val initial = editingSource
                    AddSourceSheet(
                        initial = initial,
                        presetKind = addingKind,
                        initialCollage = initial?.let { repo.libraryCollagePrefs[it.id] }
                            ?: com.dvplayer.data.LibraryCollageOptions(),
                        onDismiss = {
                            addingSource = false
                            addingKind = null
                            editingSource = null
                        },
                        onConfirm = { config, collage ->
                            val wasEditing = initial != null
                            // 先落盘再收弹框：Keystore 写失败时弹框留在原处、
                            // 提示原因，用户填的内容不丢。
                            val failure = runCatching { repo.addSource(config, collage) }
                                .exceptionOrNull()
                            if (failure != null) {
                                DvToasts.show(failure.message ?: "保存源失败", DvToastDuration.LONG_MS)
                                return@AddSourceSheet
                            }
                            addingSource = false
                            addingKind = null
                            editingSource = null
                            syncLocalChange()
                            // 编辑就只重连这一条（顺带把新密码 / 新地址用上），
                            // 新增才整体重连——都是一次登录，差别只是别把别的源也重来一遍。
                            scope.launch {
                                if (wasEditing) repo.reconnect(config.id) else repo.connect()
                            }
                        },
                    )
                }

                if (customImportOpen) {
                    CustomSourceImportSheet(
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = { customImportOpen = false },
                        onImported = { config ->
                            val failure = runCatching { repo.addSource(config) }.exceptionOrNull()
                            if (failure != null) {
                                failure.message ?: "保存源失败"
                            } else {
                                customImportOpen = false
                                syncLocalChange()
                                scope.launch { repo.reconnect(config.id) }
                                null
                            }
                        },
                    )
                }

                editingCustom?.let { config ->
                    CustomSourceManageSheet(
                        config = config,
                        dataDir = config.dataDir.ifBlank { context.filesDir.absolutePath },
                        onDismiss = { editingSource = null },
                        onReconnect = { id -> scope.launch { repo.reconnect(id) } },
                        onRequestDelete = {
                            editingSource = null
                            deletingSource = config
                        },
                    )
                }

                if (addPickerOpen) {
                    AddSourceKindDialog(
                        onDismiss = { addPickerOpen = false },
                        allowedGroups = addPickerGroups,
                        onPick = { kind ->
                            addPickerOpen = false
                            val normalized = SourceKindCatalog.normalize(kind)
                            if (SourceKindCatalog.isCustom(normalized)) {
                                // 自定义源：专用导入面板，不进普通服务器 / 网盘表单。
                                addingSource = false
                                addingKind = null
                                customImportOpen = true
                            } else {
                                addingKind = normalized
                                addingSource = true
                            }
                            tab = 0
                        },
                    )
                }

                deletingSource?.let { config ->
                    RemoveSourceDialog(
                        config = config,
                        onDismiss = { deletingSource = null },
                        onConfirm = {
                            deletingSource = null
                            libraryPrefs.forget(config.id)
                            // 首页库配置（别名 / 排序 / 隐藏）一起清掉，
                            // 不然下次加回同一个 id 会带着旧配置回来。
                            homePrefs.forget(config.id)
                            if (SourceKindCatalog.isCustom(config.kind)) {
                                // 自定义源先清核心侧实例 / 私有资产，再删配置与安全存储密钥。
                                scope.launch {
                                    repo.removeCustomSource(config)
                                    repo.connect()
                                }
                            } else {
                                repo.removeSource(config.id)
                                scope.launch { repo.connect() }
                            }
                        },
                    )
                }

                // 统一暗色应用内通知的宿主：页面与弹层里经 DvToasts.show 触发的
                // 全部通知在此显示（替代系统 Toast 的白底卡片）；底部居中、浮在
                // 浮动 tab 栏上方，最顶层、不参与焦点、不拦截按键。独立窗口的
                // 弹层（CloudSheet / AlertDialog / UpdateDialog）与播放页各挂
                // 自己的宿主，多宿主独立渲染、只有最上层可见。
                DvToastHost(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = TabReserve + 12.dp),
                )
            }
        }
    }
}

/**
 * 系统栏图标颜色跟着内容页深浅走。
 *
 * 窗口是 edge-to-edge 的，状态栏 / 导航栏底色由 DvScaffold 自己画；图标只有黑白两档，
 * 浅色背景必须切黑图标，否则白图标压在浅底上等于消失。
 */
@Composable
private fun SystemBarIcons(dark: Boolean) {
    val view = LocalView.current
    val windowBackground = DvTheme.palette.background
    if (view.isInEditMode) return
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
        // 键盘弹出时导航栏会临时回来；透明的话露出的是输入法自己那块黑底，
        // 所以给导航栏一个和页面同色不透明的底。
        window.navigationBarColor = windowBackground.toArgb()
    }
}

@Composable
private fun MediaHost(
    repo: DvRepository,
    prefs: LibraryPrefs,
    homePrefs: HomeLibraryPrefs,
    stack: MediaStack,
    onOpenWatch: () -> Unit,
    onPlay: (String, String?, Boolean, String?) -> Unit,
    onPlayLive: (String, String, String, String) -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onOpenSwitcher: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val route = stack.routes.last()
    val routeContent: @Composable (PhoneRoute) -> Unit = { current ->
        when (current) {
            is PhoneRoute.Sources -> SourceListScreen(
                repo = repo,
                prefs = prefs,
                onOpenSource = {
                    prefs.markOpened(it)
                    stack.push(PhoneRoute.SourceHome(it))
                },
                onReconnect = { scope.launch { repo.reconnect(it) } },
                onAddSource = onAddSource,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                // 手动换线路：写回设置后重连这一条。下一轮连接会用上新的 base，
                // 万一还是连不上，核心会继续按备用线路往下试。
                onSwitchLine = { config, line ->
                    if (repo.switchLine(config.id, line)) {
                        scope.launch { repo.reconnect(config.id) }
                    }
                },
            )

            is PhoneRoute.SourceHome -> {
                val cfg = repo.configs.firstOrNull { it.id == current.sourceId }
                val hasLive = cfg != null && SourceKindCatalog.isCustom(cfg.kind) &&
                    repo.libraryOf(current.sourceId).any { it.category == "live" }
                if (cfg?.kind == "p115" || cfg?.kind == "quark") {
                    CloudAccountHomeScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        onOpenSwitcher = onOpenSwitcher,
                        onOpenFiles = { node -> stack.push(PhoneRoute.CloudFolder(current.sourceId, node)) },
                        onOpenLibrary = { id, title -> stack.push(PhoneRoute.CloudLibrary(id, title)) },
                        onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                        onOpenWatch = onOpenWatch,
                    )
                } else if (hasLive) {
                    // 有直播库的自定义源直接进入直播指南（与 macOS / Windows 一致），
                    // 不再先铺一层无意义的频道海报首页 / 通用详情页。
                    val first = repo.libraryOf(current.sourceId).firstOrNull {
                        it.category == "live" && it.id.isNotBlank()
                    }
                    SourceLiveScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        libraryId = first?.id.orEmpty(),
                        title = first?.title?.ifBlank { cfg?.name ?: "直播" } ?: (cfg?.name ?: "直播"),
                        onBack = { stack.pop() },
                        onPlayLive = onPlayLive,
                        onPlayItem = { itemId, name -> onPlay(itemId, null, false, name) },
                    )
                } else SourceHomeScreen(
                    repo = repo,
                    sourceId = current.sourceId,
                    homePrefs = homePrefs,
                    onOpenCategory = { libId, title -> stack.push(PhoneRoute.Category(current.sourceId, libId, title)) },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    onOpenSwitcher = onOpenSwitcher,
                    onOpenMyMedia = { stack.push(PhoneRoute.MyMedia(current.sourceId)) },
                    onOpenWatch = onOpenWatch,
                )
            }

            is PhoneRoute.MyMedia -> {
                val cfg = repo.configs.firstOrNull { it.id == current.sourceId }
                if (cfg?.kind == "p115" || cfg?.kind == "quark") {
                    CloudAccountHomeScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        onOpenSwitcher = onOpenSwitcher,
                        onOpenFiles = { node -> stack.push(PhoneRoute.CloudFolder(current.sourceId, node)) },
                        onOpenLibrary = { id, title -> stack.push(PhoneRoute.CloudLibrary(id, title)) },
                        onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                        onOpenWatch = onOpenWatch,
                    )
                } else SourceHomeScreen(
                    repo = repo,
                    sourceId = current.sourceId,
                    homePrefs = homePrefs,
                    onOpenCategory = { libId, title -> stack.push(PhoneRoute.Category(current.sourceId, libId, title)) },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    onOpenSwitcher = onOpenSwitcher,
                    onOpenMyMedia = { stack.push(PhoneRoute.ManageMedia(current.sourceId)) },
                    onOpenWatch = onOpenWatch,
                    myMediaMode = true,
                    onBack = { stack.pop() },
                    onManageMedia = { stack.push(PhoneRoute.ManageMedia(current.sourceId)) },
                )
            }

            is PhoneRoute.ManageMedia -> MyMediaScreen(
                repo = repo,
                prefs = homePrefs,
                sourceId = current.sourceId,
                onBack = { stack.pop() },
                onOpenCategory = { libId, title -> stack.push(PhoneRoute.Category(current.sourceId, libId, title)) },
            )

            is PhoneRoute.Category -> {
                val liveLibrary = repo.libraryOf(current.sourceId)
                    .firstOrNull { it.id == current.libraryId && it.category == "live" }
                if (liveLibrary != null) {
                    SourceLiveScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        libraryId = current.libraryId,
                        title = current.title.ifBlank { liveLibrary.title },
                        onBack = { stack.pop() },
                        onPlayLive = onPlayLive,
                        onPlayItem = { itemId, name -> onPlay(itemId, null, false, name) },
                    )
                } else {
                    CategoryScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        libraryId = current.libraryId,
                        title = current.title,
                        onBack = { stack.pop() },
                        onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    )
                }
            }

            is PhoneRoute.CloudFolder -> {
                val cfg = repo.configs.firstOrNull { it.id == current.sourceId }
                CloudFolderScreen(
                    repo = repo,
                    parentId = current.node?.itemId ?: "${current.sourceId}:root",
                    title = current.node?.name ?: cfg?.name ?: "我的文件",
                    onBack = { stack.pop() },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    sourceId = current.sourceId,
                    startNode = current.node,
                    onOpenLibrary = { id, title, manager -> stack.push(PhoneRoute.CloudLibrary(id, title, manager)) },
                )
            }

            is PhoneRoute.CloudLibrary -> CloudLibraryScreen(
                repo = repo,
                libraryId = current.libraryId,
                initialTitle = current.title,
                initialManager = current.manager,
                onBack = { stack.pop() },
                onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                onOpenFolder = { node -> stack.push(PhoneRoute.CloudFolder(node.source, node)) },
            )

            is PhoneRoute.Detail -> DetailScreen(
                repo = repo,
                itemId = current.itemId,
                onBack = { stack.pop() },
                onPlay = onPlay,
                // 「资源」卡切源：压一页进栈，返回键退回来。
                onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
            )
        }
    }

    // 系统关闭动画时直接切换；否则按栈操作的方向选过渡：
    // 压栈 = 从前进方向轻推入，退栈 = 反向淡出，换源替换栈顶 = 纯淡入淡出。
    if (!rememberPageTransitionsEnabled()) {
        routeContent(route)
        return
    }
    val offsetPx = with(LocalDensity.current) { PhoneTransitions.OFFSET.roundToPx() }
    AnimatedContent(
        targetState = route,
        transitionSpec = {
            when (stack.direction) {
                RouteDirection.Forward -> routePushTransform(offsetPx)
                RouteDirection.Backward -> routePopTransform(offsetPx)
                RouteDirection.Replace -> routeFadeTransform()
            }
        },
        label = "mediaRoute",
    ) { current -> routeContent(current) }
}

/**
 * 删除源前的二次确认。
 *
 * 删了要重建 hub 才会从库里消失，顺手清掉「最近打开」，免得下次又冒出来。
 */
@Composable
private fun RemoveSourceDialog(
    config: SourceConfig,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val p = DvTheme.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        title = { Text("删除「${config.name}」？", style = DvType.SectionTitle, color = p.text) },
        text = {
            Column {
                // 弹窗有自己的 window，不处理的话删源确认一出来系统栏就冒回去了。
                DialogFullscreen()
                Text(
                    if (SourceKindCatalog.isCustom(config.kind)) {
                        "会从这台设备移除这个自定义源及其私有资产；订阅原站和已导入的直播不受影响。之后想用可以重新添加。"
                    } else {
                        "会从这台设备移除这个源，服务器本身的数据和账号不受影响。之后想用可以重新添加。"
                    },
                    style = DvType.Caption,
                    color = p.muted,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("删除", color = p.danger)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = p.muted)
            }
        },
    )
}
