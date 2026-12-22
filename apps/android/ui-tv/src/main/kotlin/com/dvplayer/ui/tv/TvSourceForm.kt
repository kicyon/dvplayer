package com.dvplayer.ui.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.SourceAddress
import com.dvplayer.data.friendlyError
import java.io.File
import java.util.UUID

/**
 * TV 源管理：添加 / 编辑表单、源动作菜单、删除确认与类型弹层。
 *
 * 口径对齐手机侧 AddSourceSheet（字段、校验、按钮文案、错误文案都走
 * :data 的同一套 [SourceAddress] / [friendlyError]），交互按 TV 的 DPAD
 * 约定重做：所有输入走 [TvKeyboard]（不拉 IME）、焦点环 2dp 主色永不隐藏、
 * 弹层 BACK 先收自己再收外层。
 *
 * 类型是手机侧 SourceKindCatalog 的 TV 子集：网盘（115 / 夸克）仅扫码登录
 * ——TV 出二维码、手机 App 扫码授权（仅扫码，不做 Cookie 兜底）；
 * IPTV 没有 TV 屏；Plex 在 TV 降级为手填地址 + 令牌。
 * SMB / NFS / WebDAV 三端都还没有挂载流程。
 */

/** TV 可添加的源类型；id 与核心适配器 / [SourceConfig.kind] 一致。 */
internal object TvSourceKinds {
    /** 弹层里的顺序：媒体服务器在前、网盘居中、本地文件夹在后。 */
    val ids = listOf("fnos", "emby", "jellyfin", "plex", "p115", "quark", "local", "strm", "custom")

    fun isLocal(kind: String): Boolean = kind == "local" || kind == "strm"

    /** 自定义源走独立导入 / 管理弹层，不进普通服务器表单 / 网盘登录。 */
    fun isCustom(kind: String?): Boolean = kind == "custom"

    /**
     * 网盘源：115 / 夸克。没有地址 / 账号字段，只有扫码登录；
     * credential 由 [com.dvplayer.core.config.SourceStore] 写 Keystore。
     */
    fun isCloud(kind: String): Boolean = kind == "p115" || kind == "quark"

    /** 名称可留空：登录后核心会回报服务器真名（同手机侧 usesServerName）。 */
    fun usesServerName(kind: String): Boolean =
        kind == "plex" || kind == "emby" || kind == "jellyfin"
}

/** 表单里一个可编辑字段：决定键盘符号层、中文层、掩码与提交时的过滤。 */
internal enum class TvSourceField(
    val label: String,
    val secret: Boolean = false,
    /** 端口只要数字，不开符号层，少按一个键。 */
    val symbols: Boolean = true,
    /** 中文字段开屏上拼音候选层：源名称要能输中文，地址 / 账号类保持英文键盘。 */
    val chinese: Boolean = false,
) {
    Name("名称", chinese = true),
    Dir("目录"),
    Host("服务器地址"),
    Port("端口", symbols = false),
    User("用户名"),
    Password("密码", secret = true),
    Proxy("HTTP 代理（可选）"),
}

// ------------------------------------------------------------------ 本地源口径

/**
 * TV 端本地源可读目录：应用私有目录一定可用；外部私有目录只在设备有
 * 共享存储时存在。表单里作为提示与快速填入项——TV 沙箱读不到手机侧
 * 路径，填了也连不上，不如把能用的直接给出来。
 */
fun tvReadableDirs(context: Context): List<String> = buildList {
    add(context.filesDir.absolutePath)
    context.getExternalFilesDir(null)?.absolutePath?.let { add(it) }
}.distinct()

/**
 * 本地目录的保存前校验：null = 可用，否则一句说清缘由的报错。
 *
 * TV 上本地源能不能用只取决于应用进程读不读得到这个路径（核心在进程内
 * 直接扫文件系统）：不存在 / 无权限都在保存时就拦住并说明原因，不做
 * 「保存了再连失败」的假失败。文案里的「可读目录」指 [tvReadableDirs]。
 */
fun checkLocalDir(path: String): String? {
    val text = path.trim()
    if (text.isEmpty()) return "目录不能为空"
    // Android 上是「以 / 开头」；Windows 开发机 / JVM 单测的盘符绝对路径
    // （C:\... 或 C:/...）同样算绝对路径，Windows 文件 API 下也能正确校验。
    val isAbsolute = text.startsWith("/") ||
        Regex("^[A-Za-z]:[/\\\\]").containsMatchIn(text)
    if (!isAbsolute) return "目录需为以 / 开头的绝对路径"
    val file = File(text)
    if (!file.exists()) {
        return "目录不存在：TV 端只能读应用私有目录与共享存储（见下方可读目录）"
    }
    if (!file.isDirectory || file.listFiles() == null) {
        return "目录不可读：TV 端只能读应用私有目录与共享存储"
    }
    return null
}

// ------------------------------------------------------------------ 网盘源口径

/**
 * 网盘源提交前校验（同手机侧 AddSourceSheet：名称非空且 credential 非空
 * 才能提交）。null = 可提交，否则是弹层里就地给出的报错。
 */
fun cloudSubmitError(name: String, credential: String): String? = when {
    credential.isBlank() -> "请先扫码登录网盘"
    name.isBlank() -> "名称不能为空"
    else -> null
}

/**
 * 网盘凭据失效的专门文案：核心报 `AUTH_EXPIRED`（凭据解析失败 /
 * 扫码会话过期，见核心 credential.rs 与 cloud/mod.rs 的 Display）时，
 * 给明确指向重新扫码的文案，不套通用的测连失败话术。
 *
 * 返回 null 表示不是凭据失效错误（走通用文案）。只在源已落盘之后调用，
 * 所以文案里带「已保存」。
 */
fun cloudReloginMessage(raw: String?): String? =
    if (cloudAuthExpired(raw)) {
        "已保存，但网盘凭据已失效，请重新扫码登录"
    } else {
        null
    }

/**
 * 是否网盘凭据失效错误（AUTH_EXPIRED）。TV 端没有 Cookie 输入框，核心那句
 * 「请先扫码或粘贴 Cookie」的 Cookie 半句在 TV 上是误导：动作菜单等展示处
 * 按 [cloudAuthExpired] 换成指向扫码的文案。
 */
fun cloudAuthExpired(raw: String?): Boolean = raw.orEmpty().contains("AUTH_EXPIRED")

// ------------------------------------------------------------------ 表单目标与弹层组

/**
 * 本次提交该用的源 id：[savedId] 是本轮弹层会话里已落盘过的 id——
 * 测连失败留在弹层改完再提交时复用它，addSource 的 upsert 变更新，
 * 不会重复加出一条同配置的新源；[initialId] 是编辑目标的 id；
 * 两者都没有才是新增，生成新 id。
 */
internal fun submitSourceId(savedId: String?, initialId: String?): String =
    savedId ?: initialId ?: "s-" + UUID.randomUUID().toString().take(8)

/** 表单弹层的目标：[initial] 为空是新增，[presetKind] 是类型弹层选中的类型。 */
class TvSourceFormTarget(val initial: SourceConfig?, val presetKind: String?)

/** 自定义源导入 / 管理弹层的目标：[initial] 为空是导入，非空是管理。 */
class TvCustomTarget(val initial: SourceConfig?)

/** TV 直播库页的目标：来源下 category == "live" 的媒体库。 */
class TvLiveTarget(
    val sourceId: String,
    val libraryId: String,
    val title: String,
)

/**
 * 源管理弹层组的持有状态：类型弹层 / 表单 / 自定义源 / 动作菜单 / 删除确认。
 * 设置页 remember 一份，弹层本体由 [TvSourceManagerDialogs] 渲染。
 */
class TvSourceManager {
    // 弹层开关由本文件的 TvSourceManagerDialogs 直接读写（同一套状态机）。
    var kindPicker by mutableStateOf(false)
    var form by mutableStateOf<TvSourceFormTarget?>(null)
    var custom by mutableStateOf<TvCustomTarget?>(null)
    var live by mutableStateOf<TvLiveTarget?>(null)
    var actionsFor by mutableStateOf<SourceConfig?>(null)
    var deleteTarget by mutableStateOf<SourceConfig?>(null)
    var cloudSource by mutableStateOf<SourceConfig?>(null)

    fun openAdd() {
        live = null
        kindPicker = true
    }

    fun openEdit(cfg: SourceConfig) {
        live = null
        actionsFor = null
        if (TvSourceKinds.isCustom(cfg.kind)) {
            form = null
            custom = TvCustomTarget(cfg)
        } else {
            custom = null
            form = TvSourceFormTarget(cfg, null)
        }
    }

    fun openActions(cfg: SourceConfig) {
        live = null
        actionsFor = cfg
    }

    fun openDelete(cfg: SourceConfig) {
        live = null
        actionsFor = null
        deleteTarget = cfg
    }

    fun openLive(target: TvLiveTarget) {
        live = null
        actionsFor = null
        kindPicker = false
        form = null
        custom = null
        deleteTarget = null
        cloudSource = null
        live = target
    }

    fun closeAll() {
        kindPicker = false
        form = null
        custom = null
        live = null
        actionsFor = null
        deleteTarget = null
        cloudSource = null
    }
}
