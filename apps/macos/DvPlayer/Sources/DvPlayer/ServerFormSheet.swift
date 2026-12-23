import SwiftUI
import AppKit
import DvCore

/// 服务器表单请求：`config == nil` 为新增（kind 是弹框里选的类型），
/// 非 nil 为编辑已有来源。弹层由 ShellView 窗口根整窗盖（压暗遮罩 +
/// 整窗居中），和自定义源弹层 / 确认卡片同口径。
struct ServerFormRequest: Identifiable {
    let id = UUID()
    let config: SourceConfig?
    let kind: String
    /// 截图巡检：启动就展开「高级选项」。
    var advancedExpanded: Bool = false
    /// 截图巡检：本地 / STRM 追加 N 行目录。
    var folderRows: Int = 0
}

/// 添加 / 编辑服务器表单：新增时从类型弹框翻转进来，编辑直接出现。
/// 垫与选类型弹框（AddSourcePicker）同口径的压暗遮罩：0.45 黑、
/// 卡片外点击收起表单，背景压暗 / 阻断点击与那层一致。
/// 整窗盖在 ShellView 窗口根：遮罩盖住顶栏与侧栏，卡片相对整窗居中，
/// 内容超过一屏时照常滚动不裁切（内层 VStack minHeight 顶到视口高，
/// 和 Windows 侧 MinHeight=ViewportHeight 同一思路）。
struct ServerFormSheet: View {
    @EnvironmentObject private var state: AppState
    let request: ServerFormRequest
    let onClose: () -> Void

    @State private var editing: SourceConfig
    @State private var kind: String
    /// 留空 = 用服务器自己的名字（Emby / Jellyfin 从 /System/Info/Public 读）。
    /// 不预填「飞牛影视」：切换类型时它会被当成用户取的名字存下来，
    /// 之后清空名称也拿不回真名。
    @State private var name: String
    @State private var base: String
    /// 本地文件夹可以加多个目录；非本地类型不用。
    @State private var folderPaths: [String]
    @State private var username: String
    @State private var password: String
    @State private var proxy: String
    /// 网盘登录拿到的凭据：保存时进 Keychain，不写 settings.json。
    @State private var cloudCredential: String
    @State private var cloudAccount: String
    /// HTTP 服务器源的备用线路：当前地址连不上时按顺序自动试。
    @State private var spareLines: [LineDraft]
    /// 主线路的别名（空 = 用核心默认名「主线路」）。
    @State private var mainLineName: String
    /// STRM 库：是否允许手动刮削时联网请求 TMDB。
    @State private var onlineScrape: Bool
    @State private var collage = LibraryCollageOptions()
    /// 「高级选项」分组是否展开：默认折叠；编辑已有源时若代理 / 备用线路 /
    /// 别名 / 联网刮削 / 海报墙已有值，onAppear 会自动展开，不藏起已填的数据。
    @State private var advancedExpanded: Bool
    @State private var saving = false
    /// 翻转角度：90 = 刚翻起，0 = 正面。新增从 90 翻入，编辑直接 0。
    @State private var formFlip: Double

    // —— Plex 网页登录 ——
    /// 进行中的登录会话；nil 表示没在登录。
    @State private var plexSession: String?
    /// 本轮登录拿到的服务器；选中后回填地址与令牌。
    @State private var plexServers: [PlexServer] = []
    @State private var plexSelectedServer: String = ""
    @State private var plexStatus: String?
    @State private var plexStatusIsError = false
    /// 轮询任务；关表单或重新登录时取消。
    @State private var plexTask: Task<Void, Never>?

    init(request: ServerFormRequest, onClose: @escaping () -> Void) {
        self.request = request
        self.onClose = onClose
        let config = request.config
        let selected = config?.kind ?? request.kind
        let folder = selected == "local" || selected == "strm"

        _editing = State(initialValue: config ?? SourceConfig(name: "", kind: selected, base: ""))
        _kind = State(initialValue: selected)
        _name = State(initialValue: config?.name ?? (["local", "strm", "p115", "quark"].contains(selected)
            ? Self.defaultName(for: selected) : ""))
        _base = State(initialValue: config?.base ?? "")
        let savedPaths = config?.paths?.filter { !$0.isEmpty } ?? []
        _folderPaths = State(initialValue: config != nil && folder
            ? (savedPaths.isEmpty ? [config!.base] : savedPaths)
            : [""])
        _username = State(initialValue: config?.username ?? "")
        _password = State(initialValue: config?.password ?? "")
        _proxy = State(initialValue: config?.proxy ?? "")
        _cloudCredential = State(initialValue: config.map {
            CloudCredentialStore.load(sourceId: $0.id) ?? ""
        } ?? "")
        _cloudAccount = State(initialValue: config?.account ?? "")
        _spareLines = State(initialValue: (config?.lines ?? [])
            .filter { !$0.isEmpty }
            .map { LineDraft(name: config?.lineNames?[$0] ?? "", url: $0) })
        _mainLineName = State(initialValue: config.flatMap { $0.lineNames?[$0.base] } ?? "")
        _onlineScrape = State(initialValue: config?.onlineScrape ?? false)
        _advancedExpanded = State(initialValue: false)
        _formFlip = State(initialValue: config == nil ? 90 : 0)
    }

    var body: some View {
        ZStack {
            // 压暗遮罩与 AddSourcePicker 的蒙层同值（0.45 黑）：表单浮在
            // 压暗的页面上，卡片外点击收起。
            Color.black.opacity(0.45)
                .ignoresSafeArea()
                .contentShape(Rectangle())
                .onTapGesture { closeForm() }

            // 居中放在整窗里：内层 VStack minHeight 顶到封顶高度 820，
            // 内容不足一屏时两个 Spacer 均分空余（上下留白相等），超过一屏时
            // VStack 被内容撑开、正常滚动不裁切（和 Windows 侧
            // MinHeight=ViewportHeight 同一思路）。maxWidth 锁住宽度提案：
            // 内层 VStack 不填宽的话长表单会塌成固有宽度。
            // ScrollView 必须有尺寸帽（maxHeight 820）：无界或顶到整窗高的
            // ScrollView 直接当 ZStack 子 view 会让窗口合成失败（黑屏/黑块）。
            ScrollView {
                VStack(spacing: 0) {
                    Spacer(minLength: 0)
                    form
                        .padding(12)
                    Spacer(minLength: 0)
                }
                .frame(maxWidth: .infinity, minHeight: 820)
            }
            .scrollIndicators(.hidden)
            // ScrollView 的内容默认让开安全区（顶部会整块下移一条）；弹层要盖整窗，
            // 居中基准才和窗口一致。
            .ignoresSafeArea()
            .frame(maxWidth: 540, maxHeight: 820)
        }
        // 弹层要盖整窗：不忽略安全区的话底部会少一条，居中基准偏低、上下留白不等。
        .ignoresSafeArea()
        .onAppear(perform: prepare)
        .transition(.opacity)
    }

    /// 出现时补齐 init 里拿不到的设置页数据（海报墙偏好），并跑巡检钩子；
    /// 新增路径把翻转角度从 90 收到 0，和选类型弹框同构。
    private func prepare() {
        if let config = request.config {
            collage = state.settings.libraryCollages[config.id] ?? LibraryCollageOptions()
            // 高级选项默认折叠；但这个源在代理 / 备用线路 / 别名 / 联网刮削 / 海报墙上已有值时
            // 自动展开，编辑不把已填的数据藏起来。
            advancedExpanded = !proxy.trimmingCharacters(in: .whitespaces).isEmpty
                || !spareLines.isEmpty || !mainLineName.isEmpty
                || onlineScrape || collage.enabled
        }
        if request.advancedExpanded {
            advancedExpanded = true
        }
        if request.folderRows > 1 {
            folderPaths = (1...request.folderRows).map { "/Volumes/macos-test/dir\($0)" }
        }
        if request.config == nil {
            DispatchQueue.main.async {
                withAnimation(.easeOut(duration: 0.32)) { formFlip = 0 }
            }
        }
    }

    /// 表单里的源已经在设置里（编辑）；新增时 `editing` 是草稿，不在设置里。
    private var isExisting: Bool {
        state.settings.sources.contains { $0.id == editing.id }
    }

    /// 本地文件夹源：地址是一个目录（或单个视频 / ISO），没有账号密码。
    private var isFolder: Bool { kind == "local" || kind == "strm" }

    /// Plex 登录后由核心回报服务器名称；Emby / Jellyfin 也是如此。
    /// 留空名称无需阻塞添加或编辑。
    private var usesServerName: Bool {
        kind == "plex" || kind == "emby" || kind == "jellyfin"
    }

    /// 需要「用户名 / 密码」的类型（飞牛影视也要，别只把文件协议算进来）。
    /// Plex 例外：它没有账号密码，走官方网页登录，表单换成登录面板。
    private var needsCredentials: Bool {
        ["fnos", "feiniu", "emby", "jellyfin", "smb", "cifs", "webdav"].contains(kind)
    }

    /// Plex 走官方网页授权，登录后由核心列服务器。
    private var needsPlexLogin: Bool { kind == "plex" }

    /// 115 / 夸克：扫码或粘贴 Cookie，地址与账号密码都不适用。
    private var isCloud: Bool { kind == "p115" || kind == "quark" }

    /// 走 HTTP 的服务器才有代理；本地目录、SMB / NFS / WebDAV 是系统挂载。
    private var needsProxy: Bool {
        ["fnos", "feiniu", "emby", "jellyfin", "plex", "p115", "quark"].contains(kind)
    }

    private static func typeNoun(_ kind: String) -> String {
        if kind == "local" { return "本地文件夹" }
        if kind == "strm" { return "STRM 文件夹" }
        if kind == "smb" || kind == "cifs" { return "SMB" }
        let label = MediaText.sourceKindLabel(kind)
        return label == kind ? "服务器" : label
    }

    private static func defaultName(for kind: String) -> String {
        switch kind {
        case "local": return "本地文件夹"
        case "strm": return "STRM 文件夹"
        case "smb", "cifs": return "SMB"
        case "nfs": return "NFS"
        case "webdav": return "WebDAV"
        default: return MediaText.sourceKindLabel(kind)
        }
    }

    private var defaultName: String { Self.defaultName(for: kind) }

    private var formTitle: String {
        let exists = state.settings.sources.contains { $0.id == editing.id }
        return (exists ? "编辑" : "添加") + Self.typeNoun(kind)
    }

    /// 新增时 `editing` 也有值（拿着表单的临时配置），别把标题写成「编辑」。
    private var addressLabel: String {
        switch kind {
        case "local", "strm": return "文件夹 / ISO"
        case "smb", "cifs": return "SMB 地址"
        case "nfs": return "NFS 地址"
        case "webdav": return "WebDAV 地址"
        default: return "服务器地址"
        }
    }

    private var addressPlaceholder: String {
        switch kind {
        case "local", "strm": return "/Volumes/Media 或 /path/to/movie.iso"
        case "smb", "cifs": return "smb://192.168.1.10/影视"
        case "nfs": return "nfs://192.168.1.10:/volume1/media"
        case "webdav": return "https://192.168.1.10:5006/dav"
        case "plex": return "http://192.168.1.10:32400"
        default: return "http://192.168.1.10:8005"
        }
    }

    private var credentialsLabel: String {
        switch kind {
        case "emby", "jellyfin": return "用户名（可留空，只用 API Key）"
        case "plex": return "账号（可留空）"
        default: return "用户名"
        }
    }

    private var passwordLabel: String {
        kind == "plex" ? "X-Plex-Token" : "密码"
    }

    private var hint: String {
        switch kind {
        case "local":
            return "可以选多个目录：里面的每个视频是一个条目，剧按 Season / S01E01 分季分集；同目录的 .nfo 和海报会一起读。"
        case "strm":
            return "目录里的每个 .strm 是一个条目；同目录 .nfo 和海报会一起读，播放时才解析 .strm 里的地址。默认不联网。"
        case "smb", "cifs":
            return "写到共享名；系统会把它挂载成目录，播放器直接读本地路径，ISO 原盘也能播。"
        case "nfs":
            return "NFS 不需要密码；Windows 需要在「启用或关闭 Windows 功能」里装 NFS 客户端。"
        case "webdav":
            return "WebDAV 会挂载成一个目录；Windows 需要 WebClient 服务（默认关闭）。"
        case "emby":
            return "Emby 用账号密码登录；也可以只填 API Key（用户名留空，密码框填 Key）。"
        case "jellyfin":
            return "Jellyfin 用账号密码登录；也可以只填 API Key（用户名留空，密码框填 Key）。"
        case "plex":
            return "点「登录 Plex」在官方页面授权，登录后自动列出服务器、地址和线路。"
        case "p115":
            return "扫码或粘贴 Cookie 登录 115 网盘；按目录浏览，播放时才取直链，不在后台扫全盘。"
        case "quark":
            return "扫码或粘贴 Cookie 登录夸克网盘；按目录浏览，播放时才取直链。"
        default:
            return "飞牛影视用账号密码登录。"
        }
    }

    /// 本地源去掉空行后的路径；其它类型不用。
    private var cleanedFolderPaths: [String] {
        folderPaths
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }

    private var currentAddressMissing: Bool {
        if needsPlexLogin || isCloud { return false }  // 地址由登录回填
        return isFolder ? cleanedFolderPaths.isEmpty : base.trimmingCharacters(in: .whitespaces).isEmpty
    }

    /// 备用线路：去空、去重，也不重复当前地址。
    private var cleanedSpareLines: [String] {
        let primary = base.trimmingCharacters(in: .whitespaces)
        var seen = Set<String>()
        return spareLines
            .map { $0.url.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && $0 != primary }
            .filter { seen.insert($0).inserted }
    }

    /// 写回配置的线路别名：只保留当前实际存在的线路，空别名不存。
    private var cleanedLineNames: [String: String]? {
        var names: [String: String] = [:]
        let primary = base.trimmingCharacters(in: .whitespaces)
        let primaryName = mainLineName.trimmingCharacters(in: .whitespaces)
        if !primary.isEmpty && !primaryName.isEmpty {
            names[primary] = primaryName
        }
        for line in spareLines {
            let url = line.url.trimmingCharacters(in: .whitespaces)
            let name = line.name.trimmingCharacters(in: .whitespaces)
            if !url.isEmpty && url != primary && !name.isEmpty {
                names[url] = name
            }
        }
        return names.isEmpty ? nil : names
    }

    /// 哪些类型支持线路别名：Plex 之外的 HTTP 服务器类型（Plex 的线路由登录带出、
    /// 表单里没有别名输入）。调用方传入锁定后的 config.kind，与 save() 里
    /// lines 行的写回同基准，避免表单状态与锁定类型不一致时误写。
    private func supportsLineNames(for kind: String) -> Bool {
        SourcesPage.httpKinds.contains(kind) && kind != "plex"
    }

    /// `https://host:port` → `host:port`；卡片副标题和表单共用。
    static func shortAddress(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: .whitespaces)
        for prefix in ["https://", "http://"] where text.hasPrefix(prefix) {
            text.removeFirst(prefix.count)
        }
        return text.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(formTitle)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)

            Text(hint)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .fixedSize(horizontal: false, vertical: true)

            // ══ 基础 ══ 必填常用项常显：名称、地址、账号密码、该类型成立所必需的目录。
            // 可选项（备用线路 / 联网刮削 / 代理 / 海报墙）收进下面的「高级选项」。
            VStack(alignment: .leading, spacing: 6) {

                FieldLabel(text: "名称")
                InputField(placeholder: usesServerName ? "留空使用服务器名称" : "名称",
                           text: $name)
            }

            // Plex 的地址与线路由登录后自动带出，不再让用户手填；网盘没有地址。
            if !needsPlexLogin && !isCloud {
            VStack(alignment: .leading, spacing: 6) {
                FieldLabel(text: isFolder ? "文件夹 / ISO（可以加多个）" : addressLabel)
                if isFolder {
                    VStack(alignment: .leading, spacing: 8) {
                        ForEach(folderPaths.indices, id: \.self) { index in
                            HStack(spacing: 8) {
                                InputField(placeholder: addressPlaceholder,
                                           text: $folderPaths[index])
                                if folderPaths.count > 1 {
                                    Button {
                                        folderPaths.remove(at: index)
                                    } label: {
                                        Image(systemName: "minus.circle")
                                            .font(.system(size: 14))
                                            .foregroundStyle(Theme.muted)
                                            .frame(width: 30, height: 30)
                                    }
                                    .buttonStyle(.plain)
                                    .help("移除这个文件夹")
                                }
                            }
                        }
                        HStack(spacing: 10) {
                            Button("选择…") { chooseFolders() }
                                .buttonStyle(SecondaryButtonStyle())
                            Button("+ 添加一个") { folderPaths.append("") }
                                .buttonStyle(SecondaryButtonStyle())
                        }
                        // 联网刮削是可选项，挪进「高级选项」；目录本身是这个类型必需的
                        // 「地址」，整段留在基础常显（高级选项分组）。
                    }
                } else {
                    HStack(spacing: 10) {
                        InputField(placeholder: addressPlaceholder, text: $base)
                    }
                }
            }
            }

            if isCloud {
                CloudLoginPanel(
                    kind: kind,
                    proxy: proxy.trimmingCharacters(in: .whitespaces),
                    credential: $cloudCredential,
                    account: $cloudAccount
                )
            }

            if needsPlexLogin {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Plex 账号")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.text)
                            Text(plexAccountLine)
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                        Spacer(minLength: 0)
                        Button(plexSession == nil ? "登录 Plex" : "取消登录") {
                            plexSession == nil ? startPlexLogin() : resetPlexLogin()
                        }
                        .buttonStyle(PrimaryButtonStyle())
                    }

                    if !plexServers.isEmpty {
                        VStack(alignment: .leading, spacing: 6) {
                            FieldLabel(text: "选择服务器")
                            ThemedMenu(
                                options: plexServers.map {
                                    ThemedMenuOption(value: $0.machineId,
                                                     label: plexServerLabel($0))
                                },
                                selection: $plexSelectedServer,
                                width: 240)
                            .onChange(of: plexSelectedServer) { id in
                                applyPlexServer(id)
                            }
                            Text("选中后会自动带出这个服务器的主地址和全部备用线路。")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                    }

                    if let plexStatus {
                        Text(plexStatus)
                            .font(.system(size: 11.5))
                            .foregroundStyle(plexStatusIsError ? Theme.danger : Theme.faint)
                    }
                }
            }

            if needsCredentials {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: credentialsLabel)
                        InputField(placeholder: "用户名", text: $username)
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: passwordLabel)
                        // 脱敏回显：编辑时已存密码以打点形态预填，眼睛图标切明文；
                        // 未编辑即保存 = 写回原值，凭据不变（保存逻辑按绑定值判断）。
                        SecretInputField(placeholder: isExisting ? "不变则保持原样" : passwordLabel,
                                         text: $password)
                    }
                }
            }

            // ══ 高级选项 ══ 默认折叠，可选项收进来：备用线路、联网刮削、代理、海报墙。
            // 上面的必填常用项不受影响；编辑已有源时这些项只要已有值，prepare 会自动
            // 展开，不把已填的数据藏起来。
            Button {
                withAnimation(.easeOut(duration: 0.16)) { advancedExpanded.toggle() }
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: advancedExpanded ? "chevron.down" : "chevron.right")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                    Text(advancedExpanded ? "收起高级选项" : "高级选项")
                        .font(.system(size: Tokens.control, weight: .semibold))
                        .foregroundStyle(Theme.text)
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.top, 2)

            if advancedExpanded {
                // HTTP 服务器：当前地址连不上时按顺序试这里的备用线路。
                if needsProxy && !needsPlexLogin && !isCloud {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: "线路别名（可选）")
                        HStack(spacing: 8) {
                            Text("主线路")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                                .frame(width: 48, alignment: .leading)
                            InputField(placeholder: "别名，如家里", text: $mainLineName)
                                .frame(width: 126)
                            Text(base.isEmpty ? "当前地址" : Self.shortAddress(base))
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                                .lineLimit(1)
                                .truncationMode(.middle)
                        }
                        ForEach(spareLines.indices, id: \.self) { index in
                            HStack(spacing: 8) {
                                Text("线路 \(index + 2)")
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(Theme.faint)
                                    .frame(width: 48, alignment: .leading)
                                InputField(placeholder: "别名", text: $spareLines[index].name)
                                    .frame(width: 126)
                                InputField(placeholder: addressPlaceholder,
                                           text: $spareLines[index].url)
                                Button {
                                    spareLines.remove(at: index)
                                } label: {
                                    Image(systemName: "minus.circle")
                                        .font(.system(size: 14))
                                        .foregroundStyle(Theme.muted)
                                        .frame(width: 30, height: 30)
                                }
                                .buttonStyle(.plain)
                                .help("移除这条线路")
                            }
                        }
                        Button("+ 添加线路") { spareLines.append(LineDraft(name: "", url: "")) }
                            .buttonStyle(SecondaryButtonStyle())
                            .padding(.top, 2)
                        Text("别名显示在卡片和线路选择器上；留空时单线路叫「主线路」，多线路叫「线路 N」。当前地址连不上时会按顺序自动尝试备用线路。")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }

                // 联网刮削（STRM）：可选项，从目录地址区挪进来。
                if kind == "strm" {
                    Toggle("联网刮削（TMDB，默认关）", isOn: $onlineScrape)
                        .font(.system(size: Tokens.card))
                        .foregroundStyle(Theme.text)
                        .toggleStyle(DvSwitchStyle())
                        .help("手动刮削时用 TMDB 补齐标题/海报；只在点「刮削」时请求，不访问网盘。")
                }

                if needsProxy {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: "HTTP 代理（可选）")
                        InputField(placeholder: "http://127.0.0.1:7890，留空表示直连",
                                   text: $proxy)
                        Text("这个服务器的接口、海报和播放请求都会走这个代理。")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                    }
                }

                // 和设置页的开关行同一套版式：左侧主文案 + 说明，右侧控件。
                HStack(alignment: .center, spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("为此媒体库生成海报墙")
                            .font(.system(size: Tokens.card))
                            .foregroundStyle(Theme.text)
                        Text("用库里的海报拼成一张合成封面，替换服务器自带的封面图")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: 0)
                    Toggle("", isOn: $collage.enabled)
                        .toggleStyle(DvSwitchStyle())
                        .labelsHidden()
                }

                if collage.enabled {
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("海报墙风格")
                                .font(.system(size: Tokens.card))
                                .foregroundStyle(Theme.text)
                            Text("17 款构图，按服务器分别保存")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                        Spacer(minLength: 0)
                        ThemedMenu(
                            options: LibraryCollageStyle.allCases.map {
                                ThemedMenuOption(value: $0, label: $0.label)
                            },
                            selection: $collage.style,
                            width: 150)
                    }
                }
            }

            HStack(spacing: 10) {
                Button(saving ? "保存中…" : (isExisting ? "保存" : "添加并连接")) { save() }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(saving
                        || (!usesServerName && name.trimmingCharacters(in: .whitespaces).isEmpty)
                        || currentAddressMissing
                        || (isCloud && cloudCredential.isEmpty))

                Button("取消") {
                    closeForm()
                }
                    .buttonStyle(SecondaryButtonStyle())
            }
            .padding(.top, 4)
        }
        .padding(18)
        .frame(maxWidth: 480, alignment: .leading)
        // 卡片呈现对齐选类型弹框的描边语言（发丝描边把表单立成浮在页面上
        // 的弹框）。不挂投影：靠遮罩分层、发丝描边立轮廓；外阴影会在
        // 浅色遮罩上给卡片投出一圈暗晕，看着像多裹了一层壳。
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusCard).stroke(Theme.line, lineWidth: 1)
        )
        .rotation3DEffect(.degrees(formFlip), axis: (x: 0, y: 1, z: 0),
                          perspective: 0.35)
        .opacity(formFlip > 80 ? 0 : 1)
    }

    /// 选目录或单个 ISO / 视频文件；可以一次选多个。
    private func chooseFolders() {
        let panel = NSOpenPanel()
        panel.title = "选择要加入媒体库的文件夹"
        panel.message = "可以多选；目录会整库扫描，也可以直接选 ISO 或视频文件。"
        panel.canChooseFiles = true
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true

        guard panel.runModal() == .OK, !panel.urls.isEmpty else { return }
        let picked = panel.urls.map(\.path)

        if cleanedFolderPaths.isEmpty {
            folderPaths = picked
        } else {
            folderPaths.append(contentsOf: picked)
        }
        // 同一个目录选两次不留重复行。
        var seen = Set<String>()
        folderPaths = folderPaths.filter { seen.insert($0).inserted }

        if name.isEmpty || name == defaultName {
            name = panel.urls[0].lastPathComponent
        }
    }

    private func closeForm() {
        resetPlexLogin()
        onClose()
    }

    private func save() {
        var config = editing
        // 编辑已有源时类型锁定：沿用保存前的类型，只有新增才用弹框里选的类型。
        config.kind = SourceTypeLock.effectiveKind(
            state.settings.sources.first(where: { $0.id == config.id }),
            selected: kind
        )
        config.name = name.trimmingCharacters(in: .whitespaces)
        if config.isFolderKind {
            let paths = cleanedFolderPaths
            // 只有一个目录时仍然只写 base，老版本核心/老配置都能直接读。
            config.paths = paths.count > 1 ? paths : nil
            config.base = paths.first ?? ""
            config.onlineScrape = config.kind == "strm" ? onlineScrape : nil
        } else {
            config.paths = nil
            config.base = base.trimmingCharacters(in: .whitespaces)
        }
        config.username = username
        // 用户清空密码框时沿用原密码，别因为改个名字就把源改失联。
        if password.isEmpty,
           let old = state.settings.sources.first(where: { $0.id == config.id }) {
            config.password = old.password
        } else {
            config.password = password
        }
        config.proxy = proxy.trimmingCharacters(in: .whitespaces)
        if config.kind == "p115" || config.kind == "quark" {
            config.base = ""
            config.paths = nil
            config.username = ""
            config.password = ""
            config.lines = nil
            config.lineNames = nil
            config.credential = cloudCredential.isEmpty ? nil : cloudCredential
            config.account = cloudAccount.isEmpty ? nil : cloudAccount
        }
        // 备用线路只在 HTTP 服务器源上有意义；本地 / 挂载源把地址当路径用。
        config.lines = SourcesPage.httpKinds.contains(config.kind) && !cleanedSpareLines.isEmpty
            ? cleanedSpareLines
            : nil
        // 别名以 URL 为键：切线路 / 自动换线都不会让名字错位。
        // Plex 的线路由登录带出、表单里没有别名输入：保留已有别名，别在编辑时丢掉。
        if supportsLineNames(for: config.kind) {
            config.lineNames = cleanedLineNames
        }

        saving = true
        let savedCollage = collage
        Task {
            let ok = await state.saveSource(config, collage: savedCollage)
            // 连接在后台继续（可能被慢源拖很久），这里只负责把表单收起来。
            saving = false
            // Keychain 写失败时表单留在原处，AppState 已弹了原因；
            // 只有真存进去才关表单报「已保存」。
            guard ok else { return }
            closeForm()
            state.showToast("已保存")
        }
    }
}

// MARK: - Plex 网页登录

extension ServerFormSheet {
    /// 账号行文案：登录后显示服务器数量。
    var plexAccountLine: String {
        if plexSession != nil {
            return "已打开授权页，授权后会自动带回服务器。"
        }
        if !plexServers.isEmpty {
            let lines = plexServers.reduce(0) { $0 + $1.lines.count }
            let lineNote = lines > plexServers.count ? "，共 \(lines) 条线路" : ""
            return "已登录，找到 \(plexServers.count) 台服务器\(lineNote)。"
        }
        return "登录后自动列出这个账号能访问的服务器。"
    }

    func plexServerLabel(_ server: PlexServer) -> String {
        var label = server.name
        if !server.online { label += "（离线）" }
        if !server.owned { label += "（共享）" }
        // 多条线路数：登录后核心会把本地 / 远程 / relay 一起带出来。
        if server.lines.count > 1 { label += " · \(server.lines.count) 条线路" }
        return label
    }

    /// 开始登录：核心给 PIN 与官方地址，浏览器打开后轮询到授权成功。
    func startPlexLogin() {
        plexStatus = nil
        plexStatusIsError = false
        // PlexLogin.start 是阻塞调用（向 plex.tv 申请 PIN，最长 ~15s）：
        // 挪到后台线程，回来再在主线程更新界面并开轮询。
        Task.detached(priority: .userInitiated) {
            let begun: Result<PlexLoginStart, Error>
            do {
                begun = .success(try PlexLogin.start())
            } catch {
                begun = .failure(error)
            }
            await MainActor.run {
                switch begun {
                case .success(let begun):
                    plexSession = begun.session
                    // 只打开核心给出的官方地址，不做任何改写或拼接。
                    if let url = URL(string: begun.authUrl) {
                        NSWorkspace.shared.open(url)
                    }
                    // 浏览器抢焦点后，本进程仍在轮询；授权一完成就把窗口拉回前台，
                    // 不需要用户自己切回来。
                    plexStatus = "已打开 Plex 授权页，授权后会自动完成，无需手动返回。"
                    plexStatusIsError = false
                    pollPlexLogin(session: begun.session, delayMs: max(begun.pollAfterMs, 1000))
                case .failure(let error):
                    plexStatus = "无法开始登录：\(error.localizedDescription)"
                    plexStatusIsError = true
                }
            }
        }
    }

    /// 按核心给的间隔轮询，直到授权、过期或用户取消。
    ///
    /// 整个循环跑在主 actor 上：@State 的读写和 NSApp 调用都在主线程（Swift 5
    /// 模式不强制，但后台改 @State 不严谨）；阻塞的 `PlexLogin.poll` 是同步
    /// 网络调用，跳到后台线程执行，结果回主 actor 处理。
    func pollPlexLogin(session: String, delayMs: Int) {
        plexTask?.cancel()
        plexTask = Task { @MainActor in
            var delay = delayMs
            while !Task.isCancelled, plexSession == session {
                try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000)
                if Task.isCancelled || plexSession != session { return }

                let poll: PlexLoginPoll
                do {
                    poll = try await Task.detached(priority: .userInitiated) {
                        try PlexLogin.poll(session: session)
                    }.value
                } catch {
                    // 一次网络抖动不该把整次登录作废：Plex 的 PIN 有 5 分钟，
                    // 期间继续按退避重试。只有会话失效 / 需要重新授权才结束。
                    if let plexError = error as? PlexLoginError,
                       !plexError.isFatalForLogin,
                       plexError.retryable || plexError.code == "PROVIDER_RESPONSE_INVALID" {
                        NSLog("[PlexLogin] 轮询暂时失败（将继续重试）：\(plexError.code) \(plexError.message)")
                        // 把 code 直接显示出来：卡住时用户能一次说清是超时还是别的。
                        plexStatus = "网络暂时不可用（\(plexError.code)），正在重试…"
                        plexStatusIsError = false
                        delay = min(max(delay * 2, 1500), 5000)
                        continue
                    }
                    NSLog("[PlexLogin] 致命错误，结束会话：\(error.localizedDescription)")
                    plexStatus = "登录状态读取失败：\(error.localizedDescription)"
                    plexStatusIsError = true
                    endPlexSession()
                    return
                }

                // 阻塞 poll 期间会话可能已被取消（用户关窗口 / 重新开始登录）：
                // 不再按 poll 结果走——否则主动取消会被误报成「登录已超时」，
                // 旧循环还会 endPlexSession() 误伤新一轮登录。
                if Task.isCancelled || plexSession != session { return }

                if poll.isAuthorized {
                    // 用户刚才在浏览器里点的授权：把程序自己带回前台，
                    // 等同于「验证成功后跳转回程序」。
                    NSApp.activate(ignoringOtherApps: true)
                    NSApp.windows.first(where: { $0.contentView != nil })?.makeKeyAndOrderFront(nil)
                    plexServers = poll.servers
                    plexStatus = poll.servers.isEmpty
                        ? "登录成功，但这个账号没有可见的 Plex 服务器。"
                        : nil
                    plexStatusIsError = poll.servers.isEmpty
                    let preferred = poll.servers.firstIndex { $0.online } ?? 0
                    if poll.servers.indices.contains(preferred) {
                        plexSelectedServer = poll.servers[preferred].machineId
                        applyPlexServer(poll.servers[preferred].machineId)
                    }
                    endPlexSession()
                    return
                }

                if poll.isExpired {
                    plexStatus = "登录已超时，请重新点「登录 Plex」。"
                    plexStatusIsError = true
                    endPlexSession()
                    return
                }

                delay = min(max(poll.pollAfterMs, 1000), 30_000)
            }
        }
    }

    /// 选中服务器就把地址、令牌和备用线路写进表单。
    func applyPlexServer(_ machineId: String) {
        guard let server = plexServers.first(where: { $0.machineId == machineId }) else { return }
        base = server.base
        // 令牌走密码字段：和手动填 X-Plex-Token 是同一条通路，保存逻辑不用第二份。
        password = server.token
        spareLines = server.lines.map { LineDraft(name: "", url: $0) }
        mainLineName = ""
    }

    /// 结束当前登录（保留已选服务器，用户可能还要用）。
    func endPlexSession() {
        if let session = plexSession {
            PlexLogin.cancel(session: session)
        }
        plexTask?.cancel()
        plexTask = nil
        plexSession = nil
    }

    /// 彻底复位：取消登录、清服务器列表、清状态行。
    func resetPlexLogin() {
        endPlexSession()
        plexServers = []
        plexSelectedServer = ""
        plexStatus = nil
        plexStatusIsError = false
    }
}

/// 表单里一条可命名线路的草稿。
struct LineDraft: Identifiable {
    let id = UUID()
    var name: String
    var url: String
}

struct CloudBrowserRequest: Identifiable {
    let id = UUID()
    let node: CatalogNode
}