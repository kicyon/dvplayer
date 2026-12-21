package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.SourceAddress
import com.dvplayer.data.friendlyError
import com.dvplayer.data.lockedSourceKind
import com.dvplayer.data.sourceKindLabel
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.launch

// ------------------------------------------------------------------ 添加 / 编辑表单

/**
 * 添加 / 编辑源表单：居中卡片，字段竖排滚动，OK 逐字段进键盘编辑态
 * （屏幕键盘 [TvKeyboard] / 系统键盘 [TvImeInput]，按设置页「键盘」选项）。
 *
 * 提交 = 校验 → 落盘（[com.dvplayer.data.DvRepository.addSource]）→ 当场
 * 测连（[com.dvplayer.data.DvRepository.reconnect]，同手机侧「添加并连接」
 * 的语义）：连上直接收弹层，源列表的状态点 / 库指标 / 延迟已经刷好；连不上
 * 留在弹层里给出人话错误，改完可再提交。编辑时已存密码脱敏回显（眼睛按钮
 * 可切明文）；密码草稿留空 = 不改密码，回显后不动它保存即沿用原凭据。
 *
 * 网盘源（115 / 夸克）走云盘分支：没有地址 / 账号字段，内嵌 [TvCloudLogin]
 * 扫码登录，提交条件 = 名称非空且 credential 非空；编辑态只给
 * 「重新登录 / 删除」（[TvCloudSourceEditDialog]），不给字段编辑。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvSourceFormDialog(
    initial: SourceConfig?,
    presetKind: String?,
    /** 网盘编辑态的「删除」入口；null = 不显示。 */
    onDelete: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editing = initial != null
    // 旧配置里飞牛可能写成 `feiniu`，表单里统一归到 `fnos` 这一档（同手机侧）。
    val startingKind = if (initial != null) {
        val raw = initial.kind
        if (raw.equals("feiniu", true)) "fnos" else raw.lowercase()
    } else {
        presetKind ?: "emby"
    }

    var kind by remember { mutableStateOf(startingKind) }
    val isCloud = TvSourceKinds.isCloud(kind)
    // 网盘源的编辑态：不给字段编辑，只给重新登录 / 删除，走独立弹层。
    if (editing && isCloud) {
        TvCloudSourceEditDialog(cfg = initial!!, onDelete = onDelete, onDismiss = onDismiss)
        return
    }
    var name by remember {
        mutableStateOf(
            initial?.name
                // 本地 / 网盘源名称默认填类型中文名（同手机侧）。
                ?: if (TvSourceKinds.isLocal(startingKind) || TvSourceKinds.isCloud(startingKind)) {
                    sourceKindLabel(startingKind)
                } else {
                    ""
                },
        )
    }
    val initialParts = remember { SourceAddress.parse(initial?.base.orEmpty()) }
    var scheme by remember { mutableStateOf(initialParts?.scheme ?: "http") }
    var host by remember { mutableStateOf(initialParts?.host.orEmpty()) }
    var portText by remember { mutableStateOf(initialParts?.port?.toString().orEmpty()) }
    var userName by remember { mutableStateOf(initial?.username.orEmpty()) }
    var pass by remember { mutableStateOf("") }
    // 密码行的明文切换态：只影响回显，不改 pass（保存契约见 submit）。
    var passRevealed by remember { mutableStateOf(false) }
    var proxy by remember { mutableStateOf(initial?.proxy.orEmpty()) }
    var allowSelfSigned by remember { mutableStateOf(initial?.allowSelfSigned ?: true) }
    var localDir by remember { mutableStateOf(initial?.base.orEmpty()) }
    var onlineScrape by remember { mutableStateOf(initial?.onlineScrape ?: false) }
    // 网盘登录态：credential / account 由 [TvCloudLogin] 授权成功回调写入；
    // loginGeneration 在凭据失效（AUTH_EXPIRED）后 +1，用 key() 重建登录区
    // 重新出码（见 [cloudReloginMessage]）。
    var cloudCredential by remember { mutableStateOf(initial?.credential.orEmpty()) }
    var cloudAccount by remember { mutableStateOf(initial?.account.orEmpty()) }
    var loginGeneration by remember { mutableIntStateOf(0) }

    // 备用线路（多 line）：保存语义与手机侧同口径（见 TvBackupLines.kt）。
    // 编辑已有源时默认收起，不被旧线路撑长表单（同手机侧摘要卡约定）；
    // 草稿以旧别名种子（lineNames 以 URL 为键，同手机侧 lineDraftOf 的口径）。
    var lineDrafts by remember {
        mutableStateOf(
            initial?.let { cfg ->
                cfg.lines.map { tvLineDraftOf(it, cfg.lineNames[it].orEmpty()) }
            }.orEmpty(),
        )
    }
    // 主线路别名：TV 不提供主线路别名输入框（需求限于备用线路），隐藏态由旧
    // 配置种子（同手机侧 mainLineName 的种子口径），保存时按 base 重新键控，
    // 免得 TV 编辑把手机侧写进来的 primary 别名丢掉。
    var mainLineName by remember {
        mutableStateOf(initial?.let { cfg -> cfg.lineNames[cfg.base] }.orEmpty())
    }
    var linesExpanded by remember { mutableStateOf(false) }
    // 边沿触发的线路区焦点落点请求（见 [TvLineFocus]）。
    var lineFocusRequest by remember { mutableStateOf<TvLineFocus?>(null) }

    // 键盘编辑态：非空时卡片整体换成「字段预览 + 键盘」。
    var editingField by remember { mutableStateOf<TvSourceField?>(null) }
    // 正在用键盘编辑地址的备用线路 id：非空时同样整卡换成键盘视图。
    var editingLine by remember { mutableStateOf<String?>(null) }
    // 正在用键盘编辑别名的备用线路 id（中文层）：与地址编辑互斥。
    var editingLineName by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    // 目录浏览器（本地源「选择文件夹」的主路径），叠在表单弹层上。
    var browsingDirs by remember { mutableStateOf(false) }
    // 键盘收起后把焦点还给哪个字段行；弹层刚打开时是第一个字段。
    var pendingFocus by remember { mutableStateOf<TvSourceField?>(null) }
    val fieldFocus = remember { mutableStateMapOf<TvSourceField, FocusRequester>() }
    fun focusFor(field: TvSourceField): FocusRequester =
        fieldFocus.getOrPut(field) { FocusRequester() }

    var testing by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }
    // 本次弹层会话已落盘的源 id：测连失败再提交时复用（见 [submitSourceId]）。
    var savedId by remember { mutableStateOf<String?>(null) }

    // 键盘两档（设置页「键盘」选项）：系统键盘档要求设备有可用 IME，
    // 没有就回退屏幕键盘并提示；BACK 在 IME 弹出时先收键盘（系统语义），
    // 再按下面的 BackHandler 收编辑态。
    val useIme = tvUseSystemKeyboard(LocalTvKeyboardMode.current, tvHasUsableIme(context))
    TvImeFallbackNotice()

    val isLocal = TvSourceKinds.isLocal(kind)
    val usesServerName = TvSourceKinds.usesServerName(kind)
    val readableDirs = remember(context) { tvReadableDirs(context) }

    // 校验口径与手机侧一致：地址走 SourceAddress.validate（同一套文案），
    // 本地目录走 TV 的可读性校验（checkLocalDir），网盘走扫码凭据校验
    //（cloudSubmitError：名称非空且 credential 非空）。
    val addressError = if (isLocal || isCloud) null else SourceAddress.validate(host, portText)
    val nameError = if (name.isNotBlank() || usesServerName) null else "名称不能为空"
    // 备用线路逐条校验（同一套 SourceAddress.validate）：任何一条不合法就拦提交。
    val lineErrors = remember(lineDrafts) { tvLineErrors(lineDrafts) }
    val lineErrorText = lineErrors.mapIndexedNotNull { index, error ->
        error?.let { "备用线路 ${index + 1}：$it" }
    }.firstOrNull()
    val submitError = if (isLocal) {
        checkLocalDir(localDir) ?: nameError
    } else if (isCloud) {
        cloudSubmitError(name, cloudCredential)
    } else {
        addressError ?: nameError ?: lineErrorText
    }

    // 初始焦点落第一个字段（编辑与新增的字段序不同）。
    val firstField = if (isLocal) TvSourceField.Dir else TvSourceField.Name
    androidx.compose.runtime.LaunchedEffect(Unit) {
        // 字段行要等这一轮组合挂完才能 requestFocus，下一轮再要。
        pendingFocus = firstField
    }

    fun openField(field: TvSourceField) {
        if (testing) return
        draft = when (field) {
            TvSourceField.Name -> name
            TvSourceField.Dir -> localDir
            TvSourceField.Host -> host
            TvSourceField.Port -> portText
            TvSourceField.User -> userName
            TvSourceField.Password -> ""
            TvSourceField.Proxy -> proxy
        }
        editingField = field
        formError = null
    }

    /** 进屏幕键盘编辑某条备用线路的地址（键盘视图与字段编辑共用一套 draft）。 */
    fun openLineEdit(lineId: String) {
        if (testing) return
        val line = lineDrafts.firstOrNull { it.id == lineId } ?: return
        draft = line.address
        editingLine = lineId
        formError = null
    }

    /** 进屏幕键盘编辑某条备用线路的别名（中文层；留空 = 核心默认名）。 */
    fun openLineName(lineId: String) {
        if (testing) return
        val line = lineDrafts.firstOrNull { it.id == lineId } ?: return
        draft = line.name
        editingLineName = lineId
        formError = null
    }

    fun commitField() {
        // 备用线路地址：写回对应草稿，焦点还给它（边沿触发，见 TvLineFocus）。
        val lineId = editingLine
        if (lineId != null) {
            lineDrafts = lineDrafts.map { if (it.id == lineId) it.copy(address = draft) else it }
            lineFocusRequest = TvLineFocus(lineId, TvLineFocusElement.Address)
            editingLine = null
            return
        }
        // 备用线路别名：同一套回写口径，焦点还回别名栏。
        val nameLineId = editingLineName
        if (nameLineId != null) {
            lineDrafts = lineDrafts.map { if (it.id == nameLineId) it.copy(name = draft) else it }
            lineFocusRequest = TvLineFocus(nameLineId, TvLineFocusElement.Name)
            editingLineName = null
            return
        }
        val field = editingField ?: return
        when (field) {
            TvSourceField.Name -> name = draft
            TvSourceField.Dir -> localDir = draft.trim()
            TvSourceField.Host -> host = draft
            TvSourceField.Port -> portText = draft.filter(Char::isDigit)
            TvSourceField.User -> userName = draft
            TvSourceField.Password -> pass = draft
            TvSourceField.Proxy -> proxy = draft
        }
        pendingFocus = field
        editingField = null
    }

    /**
     * 线路卡的上移 / 下移 / 删除。操作后焦点跟随被移动的行（同 TvBackupLines
     * 的约定）：移动后落在被移动行的动作键上——移到了首 / 尾、原动作键不可用
     * 时落同行另一个动作键；删除后落顶进原位那条的地址栏，列表删空落「＋ 添加
     * 线路」，不留悬空焦点。
     */
    fun handleLineAction(lineId: String, action: TvLineAction) {
        val index = lineDrafts.indexOfFirst { it.id == lineId }
        if (index < 0) return
        when (action) {
            TvLineAction.Up -> {
                if (index == 0) return
                lineDrafts = tvMoveItem(lineDrafts, index, index - 1)
                val element =
                    if (index - 1 == 0) TvLineFocusElement.Down else TvLineFocusElement.Up
                lineFocusRequest = TvLineFocus(lineId, element)
            }
            TvLineAction.Down -> {
                if (index == lineDrafts.lastIndex) return
                lineDrafts = tvMoveItem(lineDrafts, index, index + 1)
                val element =
                    if (index + 1 == lineDrafts.lastIndex) TvLineFocusElement.Up else TvLineFocusElement.Down
                lineFocusRequest = TvLineFocus(lineId, element)
            }
            TvLineAction.Remove -> {
                lineDrafts = lineDrafts.filterNot { it.id == lineId }
                val next = lineDrafts.getOrNull(index) ?: lineDrafts.getOrNull(lineDrafts.lastIndex)
                lineFocusRequest = if (next != null) {
                    TvLineFocus(next.id, TvLineFocusElement.Address)
                } else {
                    TvLineFocus(null, TvLineFocusElement.Add)
                }
            }
        }
    }

    fun submit() {
        if (testing) return
        val error = submitError
        if (error != null) {
            formError = error
            // 有非法线路时把备用线路区展开，让用户看到就地红字（收起态只看得到条数）。
            if (!isLocal && lineErrors.any { it != null }) linesExpanded = true
            return
        }
        val savedKind = lockedSourceKind(initial, kind)
        val savedLocal = TvSourceKinds.isLocal(savedKind)
        val savedCloud = TvSourceKinds.isCloud(savedKind)
        // 测连失败后再提交时复用上次落盘的 id（见 [submitSourceId]），
        // upsert 变更新不重复加源。
        val id = submitSourceId(savedId, initial?.id)
        // 新建时端口留空按类型补默认端口；编辑不补，免得把老配置
        //（80 / 443 反代）改成别的端口（同手机侧；主地址与备用线路同一份）。
        val fallbackPort = if (editing) null else SourceAddress.defaultPort(savedKind)
        val base = if (savedLocal) {
            localDir.trim()
        } else if (savedCloud) {
            // 网盘源没有地址：base 为空串（同手机侧）。
            ""
        } else {
            SourceAddress.compose(
                scheme = scheme,
                host = host,
                portText = portText,
                fallbackPort = fallbackPort,
            )
        }
        // 备用线路：与手机侧同一份保存语义（拼 URL → 去空行 → 去与主线路
        // 重复 → 去重，见 [tvLineUrls]）。本地与网盘源不走线路语义
        //（网盘分支不渲染备用线路区，同手机侧 AddSourceSheet 对网盘源）。
        val savedLines = if (savedLocal || savedCloud) {
            emptyList()
        } else {
            tvLineUrls(lineDrafts, base, fallbackPort)
        }
        val saved = SourceConfig(
            id = id,
            name = name.trim(),
            kind = savedKind,
            base = base,
            // paths 与 lines 同口径：编辑时原样保留手机侧写进来的数据，
            // TV 表单不碰它们；新增为空。credential / account 网盘源例外，
            // 来自扫码登录回调（落盘时 SourceStore 写 Keystore）。
            paths = initial?.paths.orEmpty(),
            username = userName.trim(),
            // 编辑时留空 = 沿用旧密码，而不是把密码清空（同手机侧）。
            password = if (editing && pass.isEmpty()) initial!!.password else pass,
            dataDir = initial?.dataDir.orEmpty(),
            proxy = proxy.trim(),
            allowSelfSigned = allowSelfSigned,
            lines = savedLines,
            // 别名以 URL 为键重建（同手机侧 buildMap）：草稿带着旧别名种子，
            // 「按 URL 保留、被删丢弃」由种子 + 重建继承；空别名不写。
            lineNames = if (savedLocal || savedCloud) {
                emptyMap()
            } else {
                tvLineNames(mainLineName, lineDrafts, base, fallbackPort)
            },
            onlineScrape = savedKind == "strm" && onlineScrape,
            credential = if (savedCloud) cloudCredential else initial?.credential.orEmpty(),
            account = if (savedCloud) cloudAccount else initial?.account.orEmpty(),
        )
        // 先落盘再测连：Keystore / 写入失败时弹层留在原处、说明原因。
        val failure = runCatching { repo.addSource(saved) }.exceptionOrNull()
        if (failure != null) {
            formError = "保存源失败：${failure.message ?: "请重试"}"
            return
        }
        // 落盘成功：记住 id。测连失败留在弹层再提交时 upsert 同一 id。
        savedId = id
        formError = null
        testing = true
        scope.launch {
            repo.reconnect(saved.id)
            val conn = repo.connections[saved.id]
            testing = false
            if (conn?.ok == true) {
                onDismiss()
            } else {
                // 不做假失败：源已落盘，连接结果如实回报，改完可再提交。
                val expired = if (savedCloud) cloudReloginMessage(conn?.error) else null
                if (expired != null) {
                    // 凭据失效用专门文案，并清掉凭据重建登录区重新出码，
                    // 用户重扫后再提交（savedId 复用，upsert 同一源）。
                    cloudCredential = ""
                    cloudAccount = ""
                    loginGeneration++
                }
                formError = expired ?: ("已保存，但连接失败：" + friendlyError(conn?.error))
            }
        }
    }

    // BACK：键盘开着先收键盘（字段 / 线路地址 / 线路别名；系统键盘档
    // IME 弹出时 BACK 先收键盘是系统语义，收完再到这里）；测试连接中不撤
    //（reconnect 绑在弹层的 scope 上）。
    BackHandler(enabled = !testing) {
        val lineId = editingLine
        val nameLineId = editingLineName
        when {
            editingField != null -> {
                pendingFocus = editingField
                editingField = null
            }
            lineId != null -> {
                lineFocusRequest = TvLineFocus(lineId, TvLineFocusElement.Address)
                editingLine = null
            }
            nameLineId != null -> {
                lineFocusRequest = TvLineFocus(nameLineId, TvLineFocusElement.Name)
                editingLineName = null
            }
            else -> onDismiss()
        }
    }

    DialogShell {
        val field = editingField
        val lineId = editingLine
        val nameLineId = editingLineName
        if (field == null && lineId == null && nameLineId == null) {
            // ------------------------------------------------------------ 表单
            Column(
                Modifier
                    .widthIn(max = 720.dp)
                    .heightIn(max = 470.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            (if (editing) "编辑 " else "添加 ") + sourceKindLabel(kind),
                            color = palette.text,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            when {
                                editing -> "只改要改的，密码不变则保持原样"
                                isLocal -> "本地目录直接读文件系统，不需要账号"
                                isCloud -> "TV 出二维码，用手机的 115 / 夸克 App 扫码授权"
                                kind == "plex" -> "填 Plex 服务器地址与令牌"
                                else -> "填服务器地址和账号"
                            },
                            color = palette.faint,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (editing) {
                        // 编辑时类型锁定（同手机侧 lockedSourceKind 的口径）。
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "类型",
                                color = palette.muted,
                                fontSize = 13.sp,
                                modifier = Modifier.width(118.dp),
                            )
                            Text(
                                sourceKindLabel(kind),
                                color = palette.text,
                                fontSize = 14.sp,
                            )
                        }
                    }
                    if (isLocal) {
                        TvFormRow(
                            label = TvSourceField.Name.label,
                            value = name,
                            placeholder = "名称",
                            focusRequester = focusFor(TvSourceField.Name),
                            focused = pendingFocus == TvSourceField.Name && editingField == null,
                            onClick = { openField(TvSourceField.Name) },
                        )
                        TvFormRow(
                            label = "目录",
                            value = localDir,
                            placeholder = "点按浏览选择文件夹",
                            focusRequester = focusFor(TvSourceField.Dir),
                            // 浏览器开着时不算「该有焦点」：关掉后值才从 false 翻
                            // true，焦点回还才会触发（否则弹层移除后焦点落顶栏）。
                            focused = pendingFocus == TvSourceField.Dir && editingField == null && !browsingDirs,
                            // 主路径：应用内目录浏览器（DPAD 逐级进目录、选当前目录）。
                            onClick = { browsingDirs = true },
                        )
                        // TV 可读目录快速填入：私有目录永远可用，外部目录看设备。
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            readableDirs.forEachIndexed { index, dir ->
                                TvPill(
                                    text = if (index == 0) "填入私有目录" else "填入共享存储目录",
                                    selected = false,
                                    onClick = {
                                        localDir = dir
                                        formError = null
                                    },
                                )
                            }
                            // 手输降为次级入口：浏览器覆盖不到的路径才用键盘填。
                            TvPill(
                                text = "手动输入目录",
                                selected = false,
                                onClick = { openField(TvSourceField.Dir) },
                            )
                        }
                        if (kind == "strm") {
                            TvFormToggleRow(
                                title = "联网刮削（TMDB，默认关）",
                                hint = "只在点「刮削」时请求 TMDB，不访问网盘。",
                                on = onlineScrape,
                                onChange = { onlineScrape = it },
                            )
                        }
                        TvFormHint(
                            "本地目录直接读文件系统。TV 端只能读应用私有目录与共享存储，" +
                                "手机侧的路径在 TV 上看不到。",
                        )
                    } else if (isCloud) {
                        TvFormRow(
                            label = TvSourceField.Name.label,
                            value = name,
                            placeholder = "名称",
                            focusRequester = focusFor(TvSourceField.Name),
                            focused = pendingFocus == TvSourceField.Name && editingField == null,
                            onClick = { openField(TvSourceField.Name) },
                        )
                        // 扫码登录区：TV 出码、手机扫（无 Cookie 兜底）。
                        // loginGeneration 变化即重建（凭据失效后重新出码）。
                        key(loginGeneration) {
                            TvCloudLogin(
                                kind = kind,
                                proxy = proxy,
                                initialCredential = cloudCredential,
                                initialAccount = cloudAccount,
                                onAuthenticated = { credential, account ->
                                    cloudCredential = credential
                                    cloudAccount = account
                                    formError = null
                                },
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        TvFormRow(
                            label = "HTTP 代理（可选）",
                            value = proxy,
                            placeholder = "http://127.0.0.1:7890",
                            focusRequester = focusFor(TvSourceField.Proxy),
                            focused = pendingFocus == TvSourceField.Proxy && editingField == null,
                            onClick = { openField(TvSourceField.Proxy) },
                        )
                        TvFormHint(
                            "扫码登录后按文件浏览；播放时才取直链，不在后台扫全盘。" +
                                "代理对出码与播放都生效；留空直连。",
                        )
                    } else {
                        TvFormRow(
                            label = TvSourceField.Name.label,
                            value = name,
                            placeholder = if (usesServerName) "留空使用服务器名称" else "名称",
                            focusRequester = focusFor(TvSourceField.Name),
                            focused = pendingFocus == TvSourceField.Name && editingField == null,
                            onClick = { openField(TvSourceField.Name) },
                        )
                        // 协议切换：http / https 两枚胶囊（同手机侧）。
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "协议",
                                color = palette.muted,
                                fontSize = 13.sp,
                                modifier = Modifier.width(118.dp),
                            )
                            TvPill("http", selected = scheme == "http", onClick = { scheme = "http" })
                            TvPill("https", selected = scheme == "https", onClick = { scheme = "https" })
                        }
                        TvFormRow(
                            label = "服务器地址",
                            value = host,
                            placeholder = "192.168.1.10",
                            focusRequester = focusFor(TvSourceField.Host),
                            focused = pendingFocus == TvSourceField.Host && editingField == null,
                            onClick = { openField(TvSourceField.Host) },
                        )
                        TvFormRow(
                            label = "端口",
                            value = portText,
                            placeholder = SourceAddress.portHint(kind).ifBlank { "留空用默认" },
                            focusRequester = focusFor(TvSourceField.Port),
                            focused = pendingFocus == TvSourceField.Port && editingField == null,
                            onClick = { openField(TvSourceField.Port) },
                        )
                        // 备用线路：默认收起成摘要卡，OK 展开逐条编辑（同手机侧
                        // 摘要卡约定）；本地源没有线路，这块不出现在本地分支。
                        TvBackupLinesSection(
                            lines = lineDrafts,
                            errors = lineErrors,
                            expanded = linesExpanded,
                            portHint = SourceAddress.portHint(kind),
                            focusRequest = lineFocusRequest,
                            onFocusRequestConsumed = { lineFocusRequest = null },
                            onExpand = {
                                if (lineDrafts.isEmpty()) {
                                    // 同手机侧：没有线路时摘要卡 OK 直接添加一条并展开。
                                    val added = tvNewLineDraft()
                                    lineDrafts = lineDrafts + added
                                    linesExpanded = true
                                    lineFocusRequest =
                                        TvLineFocus(added.id, TvLineFocusElement.Address)
                                } else {
                                    linesExpanded = true
                                    lineFocusRequest = TvLineFocus(
                                        lineDrafts.first().id,
                                        TvLineFocusElement.Address,
                                    )
                                }
                            },
                            onCollapse = {
                                linesExpanded = false
                                lineFocusRequest =
                                    TvLineFocus(null, TvLineFocusElement.Summary)
                            },
                            onEditAddress = ::openLineEdit,
                            onEditName = ::openLineName,
                            onAction = { actionLineId, action ->
                                handleLineAction(actionLineId, action)
                            },
                            onAdd = {
                                val added = tvNewLineDraft()
                                lineDrafts = lineDrafts + added
                                lineFocusRequest =
                                    TvLineFocus(added.id, TvLineFocusElement.Address)
                            },
                        )
                        TvFormRow(
                            label = "用户名",
                            value = userName,
                            placeholder = if (kind == "plex") "Plex 账号（可留空）" else "可留空",
                            focusRequester = focusFor(TvSourceField.User),
                            focused = pendingFocus == TvSourceField.User && editingField == null,
                            onClick = { openField(TvSourceField.User) },
                        )
                        TvFormRow(
                            label = if (kind == "plex") "Plex 令牌" else "密码",
                            // 已存密码脱敏回显（非空白）；pass 是编辑草稿，
                            // 空 = 不动它（保存时沿用原密码，见 submit 契约）。
                            value = pass.ifEmpty { initial?.password.orEmpty() },
                            placeholder = if (editing) "未填写" else "",
                            isSecret = true,
                            revealed = passRevealed,
                            onToggleReveal = { passRevealed = !passRevealed },
                            focusRequester = focusFor(TvSourceField.Password),
                            focused = pendingFocus == TvSourceField.Password && editingField == null,
                            onClick = { openField(TvSourceField.Password) },
                        )
                        TvFormRow(
                            label = "HTTP 代理（可选）",
                            value = proxy,
                            placeholder = "http://127.0.0.1:7890",
                            focusRequester = focusFor(TvSourceField.Proxy),
                            focused = pendingFocus == TvSourceField.Proxy && editingField == null,
                            onClick = { openField(TvSourceField.Proxy) },
                        )
                        if (scheme == "https") {
                            TvFormToggleRow(
                                title = "允许自签名证书",
                                hint = "自签名的 NAS 需要打开；关闭后按内置 CA 严格校验",
                                on = allowSelfSigned,
                                onChange = { allowSelfSigned = it },
                            )
                        }
                        TvFormHint(
                            when (kind) {
                                "fnos" -> "FnOS 影视接口一般走 http://主机:8005（也有 15666）。"
                                "plex" -> "Plex 授权登录在手机端；TV 端手动填服务器地址，" +
                                    "令牌填「Plex 令牌」栏（Plex 账户页面可查）。"
                                "emby", "jellyfin" -> "地址填服务器根地址，不要带 /web 后缀。" +
                                    SourceAddress.defaultPort(kind)?.let { "端口留空就用 $it。" }.orEmpty()
                                else -> "地址填服务器根地址。"
                            },
                        )
                        TvFormHint("代理对这个源的接口、海报和播放都生效；留空直连。")
                    }
                }
                // 报错文案放滚动区外：校验失败时恒在按钮上方可见，不用滚动找。
                formError?.let { error ->
                    Text(error, color = palette.danger, fontSize = 12.5.sp)
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TvFormButton(
                        text = if (testing) "正在测试连接…" else if (editing) "保存" else "添加并连接",
                        accent = !testing,
                        onClick = { submit() },
                        modifier = Modifier.weight(1f),
                    )
                    TvFormButton(
                        text = "取消",
                        enabled = !testing,
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            // -------------------------------------------- 键盘（表单字段 / 线路地址 / 线路别名）
            val secret = field?.secret == true
            // 敏感字段草稿的明文切换态：只影响这里的回显，不改草稿值；
            // 换字段（remember 键变化）即复位。
            var secretRevealed by remember(field) { mutableStateOf(false) }
            val lineIndex = when {
                lineId != null -> lineDrafts.indexOfFirst { it.id == lineId }
                nameLineId != null -> lineDrafts.indexOfFirst { it.id == nameLineId }
                else -> -1
            }
            val titleText = field?.label
                ?: "备用线路 ${lineIndex + 1} · " +
                    if (nameLineId != null) "别名" else "地址"
            val hintText = when {
                field == TvSourceField.Port -> "只收数字；留空用该类型的默认端口"
                field == TvSourceField.Password && editing -> "不改动直接「完成」，保持原密码"
                field == TvSourceField.Dir -> "手动输入只在浏览器找不到路径时用"
                nameLineId != null -> "别名（留空用核心默认名）"
                field != null -> ""
                else -> "主机、主机:端口 或完整 URL；不写协议按 http"
            }
            Column(Modifier.widthIn(max = 760.dp)) {
                if (useIme) {
                    // 系统键盘档：输入框即回显（敏感字段密码视觉变换，没有
                    // 眼睛切换），「完成」按钮承担屏幕键盘主键的回写语义；
                    // 端口等字段的字符过滤在 commitField 写回时做（IME 可输入
                    // 任意字符，写回按字段口径清洗）。
                    Text(
                        titleText,
                        color = palette.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (hintText.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(hintText, color = palette.faint, fontSize = 11.5.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    TvImeInput(
                        value = draft,
                        onValueChange = { draft = it },
                        onDone = { commitField() },
                        secret = secret,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            titleText,
                            color = palette.text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            // 打字内容实时回显在这里：空串也给出占位，保证显示条始终可见。
                            when {
                                secret -> tvSecretEcho(draft, secretRevealed, maxDots = 24)
                                draft.isEmpty() -> "在这里输入…"
                                else -> draft
                            },
                            color = if (draft.isEmpty()) palette.faint else palette.text,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        // 敏感草稿有内容时给眼睛切换目标（DPAD 可达、OK 切明文）。
                        if (secret && draft.isNotEmpty()) {
                            Spacer(Modifier.width(8.dp))
                            TvSecretEyeToggle(
                                revealed = secretRevealed,
                                onToggle = { secretRevealed = !secretRevealed },
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(hintText, color = palette.faint, fontSize = 11.5.sp)
                    Spacer(Modifier.height(10.dp))
                    TvKeyboard(
                        onType = { key ->
                            // 端口只收数字，符号层也不给开。
                            if (field != TvSourceField.Port || key.all { it.isDigit() }) {
                                draft += key
                            }
                        },
                        onBackspace = { draft = draft.dropLast(1) },
                        onClear = { draft = "" },
                        onSearch = { commitField() },
                        // 别名开中文层（拼音候选）、不开符号层；线路地址与主地址
                        // 同配置（`. : /` 打得出端口和 URL）。
                        symbols = when {
                            nameLineId != null -> false
                            field != null -> field.symbols
                            else -> true
                        },
                        chinese = when {
                            nameLineId != null -> true
                            field != null -> field.chinese
                            else -> false
                        },
                        confirmLabel = "完成",
                    )
                }
            }
        }
    }

    // 目录浏览器：本地源的主选路入口，叠在表单弹层之上；BACK 层级语义见弹层内。
    if (browsingDirs) {
        TvFolderBrowserDialog(
            initialDir = localDir,
            onPick = { picked ->
                localDir = picked
                formError = null
                browsingDirs = false
                pendingFocus = TvSourceField.Dir
            },
            onDismiss = {
                browsingDirs = false
                pendingFocus = TvSourceField.Dir
            },
        )
    }
}

// ------------------------------------------------------------------ 网盘编辑弹层

/**
 * 网盘源的编辑弹层：不给字段编辑，只给「重新登录 / 删除」。
 *
 * 重新登录成功 → 立即落盘新凭据并测连（同添加流程的落盘 + 测连）；不改
 * 就关闭、沿用已保存的登录（同手机侧「重新扫码可换账号；不改就沿用已保存
 * 的登录」语义）。删除走 [TvSourceManager] 的二次确认——调用方先收本层
 * 再开确认，避免删除后弹层还停在已删的源上。
 */
@Composable
private fun TvCloudSourceEditDialog(
    cfg: SourceConfig,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    var credential by remember { mutableStateOf(cfg.credential) }
    var account by remember { mutableStateOf(cfg.account) }
    var formError by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var loginGeneration by remember { mutableIntStateOf(0) }

    BackHandler(enabled = !testing) { onDismiss() }

    // 重新登录成功：落盘新凭据 → 测连 → 成功收弹层 / 失败留弹层说明。
    fun saveAfterRelogin(newCredential: String, newAccount: String) {
        if (testing) return
        val saved = cfg.copy(credential = newCredential, account = newAccount)
        val failure = runCatching { repo.addSource(saved) }.exceptionOrNull()
        if (failure != null) {
            formError = "保存源失败：${failure.message ?: "请重试"}"
            return
        }
        formError = null
        testing = true
        scope.launch {
            repo.reconnect(saved.id)
            val conn = repo.connections[saved.id]
            testing = false
            if (conn?.ok == true) {
                onDismiss()
            } else {
                val expired = cloudReloginMessage(conn?.error)
                if (expired != null) {
                    // 核心仍报凭据失效：清掉并重建登录区重新出码，让用户重扫。
                    credential = ""
                    account = ""
                    loginGeneration++
                }
                formError = expired ?: ("已保存，但连接失败：" + friendlyError(conn?.error))
            }
        }
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 720.dp)
                .heightIn(max = 470.dp),
        ) {
            Text(
                "编辑 " + sourceKindLabel(cfg.kind),
                color = palette.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "重新扫码可换账号；不改就沿用已保存的登录",
                color = palette.faint,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
            Spacer(Modifier.height(12.dp))
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                key(loginGeneration) {
                    TvCloudLogin(
                        kind = cfg.kind,
                        proxy = cfg.proxy,
                        initialCredential = credential,
                        initialAccount = account,
                        onAuthenticated = { newCredential, newAccount ->
                            credential = newCredential
                            account = newAccount
                            saveAfterRelogin(newCredential, newAccount)
                        },
                    )
                }
            }
            // 报错文案放滚动区外（同主表单口径）。
            formError?.let { error ->
                Text(error, color = palette.danger, fontSize = 12.5.sp)
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onDelete != null) {
                    TvFormButton(
                        text = "删除",
                        enabled = !testing,
                        onClick = { onDelete() },
                        modifier = Modifier.weight(1f),
                    )
                }
                TvFormButton(
                    text = "取消",
                    enabled = !testing,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 表单小件

/**
 * 表单里的可输入行：标签 + 值框。值框是焦点目标（OK 进键盘），焦点环
 * 2dp 主色；[focused] 为真时把焦点要过来（初始焦点 / 键盘收起后还焦点）。
 * 非 Lazy 容器不会自动把聚焦项滚进可视区，这里手动 bring。
 *
 * 敏感行（[isSecret]）的值按 [tvSecretEcho] 打点回显；[onToggleReveal]
 * 非空且有值时在框右侧给出眼睛切换目标（DPAD 可达、OK 切明文 / 脱敏）。
 */
@Composable
private fun TvFormRow(
    label: String,
    value: String,
    placeholder: String,
    focusRequester: FocusRequester,
    focused: Boolean,
    isSecret: Boolean = false,
    revealed: Boolean = false,
    onToggleReveal: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var hasFocus by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(9.dp)
    // 1.13 的 relocation API：工厂函数造 requester，bringIntoView 是挂起函数。
    val bringIntoView = remember { BringIntoViewRequester() }
    androidx.compose.runtime.LaunchedEffect(focused) {
        if (focused) runCatching { focusRequester.requestFocus() }
    }
    androidx.compose.runtime.LaunchedEffect(hasFocus) {
        // 非 Lazy 容器不会自动把聚焦项滚进可视区，聚焦时手动 bring。
        if (hasFocus) runCatching { bringIntoView.bringIntoView() }
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = palette.muted,
            fontSize = 13.sp,
            modifier = Modifier.width(118.dp),
        )
        Box(
            Modifier
                .weight(1f)
                .bringIntoViewRequester(bringIntoView)
                .focusRequester(focusRequester)
                .onFocusChanged { hasFocus = it.isFocused }
                .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                .background(palette.surfaceAlt, shape)
                .tvFocusRing(hasFocus, shape)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            val showPlaceholder = value.isEmpty() && placeholder.isNotEmpty()
            Text(
                when {
                    showPlaceholder -> placeholder
                    isSecret -> tvSecretEcho(value, revealed)
                    else -> value
                },
                color = if (showPlaceholder || value.isEmpty()) palette.faint else palette.text,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 敏感行的明文切换：只在有值时出现（没值没有可切换的东西）。
        if (isSecret && onToggleReveal != null && value.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            TvSecretEyeToggle(revealed = revealed, onToggle = onToggleReveal)
        }
    }
}

/** 表单里的开关行：左主文案 + 说明，右侧 [TvSwitch]（同设置页行版式）。 */
@Composable
private fun TvFormToggleRow(
    title: String,
    hint: String,
    on: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val palette = DvTheme.palette
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(118.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.text, fontSize = 13.5.sp)
            Text(hint, color = palette.faint, fontSize = 11.5.sp, modifier = Modifier.padding(top = 1.dp))
        }
        Spacer(Modifier.width(8.dp))
        TvSwitch(on, onChange)
    }
}

/** 表单里的说明行：字段口径的补充说明（同手机侧表单的底部提示）。 */
@Composable
private fun TvFormHint(text: String) {
    val palette = DvTheme.palette
    Text(
        text,
        color = palette.faint,
        fontSize = 11.5.sp,
        modifier = Modifier.padding(start = 118.dp, top = 1.dp),
    )
}

/**
 * 表单底部按钮：主按钮主色填充（焦点环保白色才看得见，同键盘搜索键的
 * 例外约定），次按钮玻璃底。[enabled] 为假（测试中）不可聚焦触发。
 */
@Composable
internal fun TvFormButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .onFocusChanged { focused = it.isFocused && enabled }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .background(
                when {
                    accent -> palette.accent
                    focused -> palette.glassPill
                    else -> palette.glass
                },
                shape,
            )
            .then(
                if (focused) {
                    Modifier.border(2.dp, if (accent) Color.White else palette.accent, shape)
                } else {
                    Modifier
                },
            )
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = when {
                accent -> palette.onAccent
                enabled -> palette.text
                else -> palette.faint
            },
            fontSize = 14.sp,
            fontWeight = if (accent || focused) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}
