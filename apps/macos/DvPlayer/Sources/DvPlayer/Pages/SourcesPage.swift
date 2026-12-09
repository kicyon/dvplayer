import AppKit
import SwiftUI
import DvCore

/// 「服务器」页：已配置的源 + 添加 / 编辑表单。布局和 Windows 的 SourcesPage 一致。
struct SourcesPage: View {
    @EnvironmentObject private var state: AppState

    @State private var editing: SourceConfig?
    @State private var kind = "fnos"
    /// 留空 = 用服务器自己的名字（Emby / Jellyfin 从 /System/Info/Public 读）。
    /// 不预填「飞牛影视」：切换类型时它会被当成用户取的名字存下来，
    /// 之后清空名称也拿不回真名。
    @State private var name = ""
    @State private var base = ""
    /// 本地文件夹可以加多个目录；非本地类型不用。
    @State private var folderPaths: [String] = [""]
    @State private var username = ""
    @State private var password = ""
    @State private var proxy = ""
    /// HTTP 服务器源的备用线路：当前地址连不上时按顺序自动试。
    @State private var spareLines: [String] = []
    @State private var collage = LibraryCollageOptions()
    @State private var saving = false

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

    /// 拖动时鼠标下的目标源，用来画落点高亮。
    @State private var dropTargetId: String?
    /// 正在拖的源。经过别的卡片时就让它让位（不是松手才换）。
    @State private var draggingId: String?
    /// 鼠标停在哪个源上：底色变亮 + 手型光标，提示整张卡片都能点进去。
    @State private var hoveredId: String?
    /// 正在展开线路选择器的源 id（同一时刻只开一个 popover）。
    @State private var linePickerId: String?
    /// 打开前先取好的线路；popover 首帧就按最终行数定高，避免 NSPopover
    /// 先按「加载中」的短内容定尺寸、之后不再扩展导致内容被裁。
    @State private var linePickerLines: [LineInfo] = []

    private var isEditing: Bool { editing != nil }

    /// 线路选择器的唯一入口：先把线路取回来，再呈现 popover。
    ///
    /// 不能先弹出再异步加载：NSPopover 会按「加载中」那一帧的短内容定高，
    /// 列表到达后窗口高度不一定会跟着长，结果就是内容被裁、无法滚动。
    private func openLinePicker(_ config: SourceConfig) {
        Task {
            let lines = await state.inspectLines(config)
            linePickerLines = lines
            linePickerId = config.id
        }
    }

    /// 截图巡检：`DVPLAYER_SHOT_LINES=1` 时由 App 发通知，自动开第一个多线路源的
    /// 线路选择器（和点卡片胶囊走同一个 popover）。
    private func openLinePickerForScreenshot() {
        guard linePickerId == nil,
              let config = state.settings.sources.first(where: { $0.allLines.count > 1 })
        else { return }
        openLinePicker(config)
    }

    /// 本地源去掉空行后的路径；其它类型不用。
    private var cleanedFolderPaths: [String] {
        folderPaths
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }

    private var currentAddressMissing: Bool {
        if needsPlexLogin { return false }  // 地址由登录回填，未登录时点击保存会给出提示
        return isFolder ? cleanedFolderPaths.isEmpty : base.trimmingCharacters(in: .whitespaces).isEmpty
    }

    /// 备用线路：去空、去重，也不重复当前地址。
    private var cleanedSpareLines: [String] {
        let primary = base.trimmingCharacters(in: .whitespaces)
        var seen = Set<String>()
        return spareLines
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && $0 != primary }
            .filter { seen.insert($0).inserted }
    }

    /// 表单里的源已经在设置里（编辑）；新增时 `editing` 也非空，但那是草稿。
    private var isExisting: Bool {
        guard let editing else { return false }
        return state.settings.sources.contains { $0.id == editing.id }
    }

    /// 本地文件夹源：地址是一个目录（或单个视频 / ISO），没有账号密码。
    private var isFolder: Bool { kind == "local" }

    /// Plex 登录后由核心回报服务器名称；Emby / Jellyfin 也是如此。
    /// 留空名称无需阻塞添加或编辑。
    private var usesServerName: Bool {
        kind == "plex" || kind == "emby" || kind == "jellyfin"
    }

    /// 卡片上的一行地址：多目录时显示数量 + 第一个路径；多线路时显示线路数。
    private func addressSummary(_ config: SourceConfig) -> String {
        let paths = config.paths?.filter { !$0.isEmpty } ?? []
        if config.kind == "local", paths.count > 1 {
            return "\(paths.count) 个文件夹 · \(paths.first ?? "")"
        }
        if config.allLines.count > 1 {
            return "\(config.base) · \(config.allLines.count) 条线路"
        }
        return config.base
    }

    /// 需要「用户名 / 密码」的类型（飞牛影视也要，别只把文件协议算进来）。
    /// Plex 例外：它没有账号密码，走官方网页登录，表单换成登录面板。
    private var needsCredentials: Bool {
        ["fnos", "feiniu", "emby", "jellyfin", "smb", "cifs", "webdav"].contains(kind)
    }

    /// Plex 走官方网页授权，登录后由核心列服务器。
    private var needsPlexLogin: Bool { kind == "plex" }

    /// 走 HTTP 的服务器才有代理；本地目录、SMB / NFS / WebDAV 是系统挂载。
    private var needsProxy: Bool {
        ["fnos", "feiniu", "emby", "jellyfin", "plex"].contains(kind)
    }

    private static func typeNoun(_ kind: String) -> String {
        switch kind {
        case "local": return "本地文件夹"
        case "smb", "cifs": return "SMB"
        case "nfs": return "NFS"
        case "webdav": return "WebDAV"
        case "plex": return "Plex"
        default: return "服务器"
        }
    }

    /// 新增时 `editing` 也有值（拿着表单的临时配置），别把标题写成「编辑」。
    private var addressLabel: String {
        switch kind {
        case "local": return "文件夹 / ISO"
        case "smb", "cifs": return "SMB 地址"
        case "nfs": return "NFS 地址"
        case "webdav": return "WebDAV 地址"
        default: return "服务器地址"
        }
    }

    private var addressPlaceholder: String {
        switch kind {
        case "local": return "/Volumes/Media 或 /path/to/movie.iso"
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
        default:
            return "飞牛影视用账号密码登录。"
        }
    }

    private var formTitle: String {
        let exists = editing.map { draft in
            state.settings.sources.contains { $0.id == draft.id }
        } ?? false
        return (exists ? "编辑" : "添加") + Self.typeNoun(kind)
    }

    var body: some View {
        PageScroll {
            VStack(alignment: .leading, spacing: 18) {
                header

                if state.settings.sources.isEmpty && !isEditing {
                    emptyState
                } else {
                    // 卡片宽度跟着列宽走：窗口越宽列越多（每列最少 300），
                    // 不写死 320 / 2 列。拖到另一张上仍然直接换位（不是松手才换）。
                    LazyVGrid(
                        columns: [GridItem(.adaptive(minimum: 300), spacing: 16,
                                           alignment: .topLeading)],
                        alignment: .leading,
                        spacing: 16
                    ) {
                        ForEach(state.settings.sources) { config in
                            // 拖到另一个源上就占它的位置，顺序写回设置。
                            let isTarget = dropTargetId == config.id
                            sourceCard(config)
                                .scaleEffect(isTarget ? 1.015 : 1)
                                .animation(.easeOut(duration: 0.12), value: isTarget)
                                .overlay {
                                    RoundedRectangle(cornerRadius: Theme.radiusCard)
                                        .stroke(Theme.accent, lineWidth: isTarget ? 1.5 : 0)
                                }
                                .onDrag {
                                    draggingId = config.id
                                    return NSItemProvider(object: config.id as NSString)
                                }
                                .onDrop(
                                    of: [.text],
                                    delegate: SourceDropDelegate(
                                        targetId: config.id,
                                        draggingId: $draggingId,
                                        dropTargetId: $dropTargetId,
                                        move: { id, target in state.moveSource(id, to: target) }
                                    )
                                )
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }

                if isEditing {
                    form
                }

                if let error = state.coreError {
                    Text(error)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.danger)
                }

                Spacer(minLength: 20)
            }
            .padding(.leading, state.contentLeading)
            .padding(.trailing, 32)
            .padding(.top, 18)
            .padding(.bottom, 32)
            // 内容铺满窗口宽度：卡片按可用宽度自动分列，不再收在 900 里。
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // 截图巡检：直接把确认卡片弹出来看样式。
        .task {
            // 截图巡检：`DVPLAYER_ADD=1` 启动就展开添加表单，`DVPLAYER_ADD_KIND=local` 切到本地文件夹。
            let env = ProcessInfo.processInfo.environment
            if env["DVPLAYER_ADD"] == "1" {
                beginAdd()
                if let wanted = env["DVPLAYER_ADD_KIND"], !wanted.isEmpty {
                    kind = wanted
                    name = Self.defaultName(for: wanted)
                }
            }

            if env["DVPLAYER_CONFIRM"] == "1" {
                state.askConfirm(
                    title: "删除服务器",
                    message: "删除服务器「飞牛影视」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
                    confirmTitle: "删除"
                ) {}
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .dvOpenLinePicker)) { _ in
            openLinePickerForScreenshot()
        }
    }

    private var header: some View {
        HStack(alignment: .center) {
            PageTitle(text: "服务器")

            Spacer()

            if state.connecting {
                ProgressView()
                    .controlSize(.small)
                    .padding(.trailing, 4)
                Caption(text: "正在连接…", size: 12)
            }

            // 和 Windows 一样：工具条右侧一个「重新连接全部」，再是「添加服务器」。
            Button {
                Task { await state.connectAll() }
            } label: {
                Image(systemName: "arrow.clockwise")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surfaceHover,
                                in: RoundedRectangle(cornerRadius: 9))
            }
            .buttonStyle(.plain)
            .disabled(state.connecting)
            .help("重新连接全部")

            if !isEditing {
                Button("添加服务器") { beginAdd() }
                    .buttonStyle(PrimaryButtonStyle())
            }
        }
    }

    private var emptyState: some View {
        VStack(spacing: 10) {
            Image(systemName: "server.rack")
                .font(.system(size: 28))
                .foregroundStyle(Theme.line)
            Text("还没有服务器")
                .font(.system(size: 14))
                .foregroundStyle(Theme.muted)
            Text("支持飞牛影视、Emby 与 Jellyfin")
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
            Button("添加服务器") { beginAdd() }
                .buttonStyle(PrimaryButtonStyle())
                .padding(.top, 6)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 56)
        .background(Theme.surface.opacity(0.5),
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
    }

    private func sourceCard(_ config: SourceConfig) -> some View {
        let connection = state.connections.first { $0.id == config.id }

        return VStack(alignment: .leading, spacing: 0) {
            HStack(alignment: .top, spacing: 12) {
                // 按种类给品牌图标：飞牛牛头 / Emby 绿三角 / Jellyfin 紫三角 /
                // 本地文件夹 / SMB 共享 / NFS 硬盘 / WebDAV 云。
                SourceIcon(kind: config.kind, size: 42)

                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 7) {
                        Circle()
                            .fill(dotColor(config, connection))
                            .frame(width: 6, height: 6)
                        Text(config.name)
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                    }
                    Text(MediaText.sourceKindLabel(config.kind))
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                }

                Spacer(minLength: 4)

                HStack(spacing: 2) {
                    Button {
                        beginEdit(config)
                    } label: {
                        Image(systemName: "pencil")
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 30, height: 30)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: 9))
                    }
                    .buttonStyle(.plain)
                    .help("编辑这个源")

                    Button {
                        // 删除会重连整库，误触代价不小，先弹确认卡片。
                        state.askConfirm(
                            title: "删除服务器",
                            message: "删除服务器「\(config.name)」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
                            confirmTitle: "删除"
                        ) {
                            Task { await state.removeSource(config.id) }
                        }
                    } label: {
                        Image(systemName: "trash")
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.danger)
                            .frame(width: 30, height: 30)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: 9))
                    }
                    .buttonStyle(.plain)
                    .help("删除这个源")
                }
            }

            if config.allLines.count > 1 && Self.httpKinds.contains(config.kind) {
                // 多线路：当前线路做成可点的胶囊，点开就是线路选择器。
                lineChip(config)
                    .padding(.top, 14)
            } else {
                Text(addressSummary(config))
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.muted)
                    .lineLimit(1)
                    .padding(.top, 14)
            }

            Text(statusText(config, connection))
                .font(.system(size: 12.5))
                .foregroundStyle(connection?.ok == true ? Theme.muted : Theme.faint)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.top, 6)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(hoveredId == config.id ? Theme.surfaceHover : Theme.surface,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        // 整张卡片都能点：进这个源的媒体首页。编辑 / 删除是 Button，
        // 子视图自己吃掉点击，不会连带打开。
        .contentShape(RoundedRectangle(cornerRadius: Theme.radiusCard))
        .onTapGesture { state.openSource(config.id) }
        .onHover { inside in
            if inside {
                hoveredId = config.id
                NSCursor.pointingHand.push()
            } else {
                if hoveredId == config.id { hoveredId = nil }
                NSCursor.pop()
            }
        }
        .animation(.easeOut(duration: 0.12), value: hoveredId)
        .help("打开「\(config.name)」")
    }

    /// 只有走 HTTP 的服务器有线路；挂载类源的 `base` 是路径，不能切。
    private static let httpKinds: Set<String> = ["fnos", "feiniu", "emby", "jellyfin", "plex"]

    /// 当前线路胶囊：点开线路选择器。类型 / 延迟等细节在核心解析，卡片上
    /// 只显示当前地址和线路数，避免和列表里的信息重复。
    private func lineChip(_ config: SourceConfig) -> some View {
        Button {
            openLinePicker(config)
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "network")
                    .font(.system(size: 10, weight: .semibold))
                Text(shortAddress(config.base))
                    .font(.system(size: 12.5, weight: .medium))
                    .lineLimit(1)
                    .truncationMode(.middle)
                Text("· \(config.allLines.count) 条线路")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                Image(systemName: "chevron.down")
                    .font(.system(size: 8, weight: .semibold))
                    .foregroundStyle(Theme.faint)
            }
            .foregroundStyle(Theme.muted)
            .padding(.horizontal, 9)
            .padding(.vertical, 5)
            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 7))
            .overlay(
                RoundedRectangle(cornerRadius: 7)
                    .stroke(Theme.hairline, lineWidth: 1)
            )
        }
        .buttonStyle(.plain)
        .help("切换线路")
        .popover(
            isPresented: Binding(
                get: { linePickerId == config.id },
                set: {
                    if !$0 {
                        linePickerId = nil
                        linePickerLines = []
                    }
                }
            ),
            arrowEdge: .bottom
        ) {
            LinePicker(config: config, initialLines: linePickerLines)
                .environmentObject(state)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// `https://host:port` → `host:port`；卡片上省掉重复的协议。
    private func shortAddress(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: .whitespaces)
        for prefix in ["https://", "http://"] where text.hasPrefix(prefix) {
            text.removeFirst(prefix.count)
        }
        return text.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    /// 连上绿点、失败红点、还在连灰点、没试过灰点。
    private func dotColor(_ config: SourceConfig, _ connection: SourceConnection?) -> Color {
        if state.pendingConnections.contains(config.id) { return Theme.faint }
        guard let connection else { return Theme.faint }
        return connection.ok ? Theme.success : Theme.danger
    }

    private func statusText(_ config: SourceConfig, _ connection: SourceConnection?) -> String {
        guard let connection else {
            return "未连接"
        }
        if state.pendingConnections.contains(config.id) {
            return "正在连接…"
        }
        if connection.ok {
            var parts = ["已连接"]
            let libraries = state.libraryCount(of: config.id)
            if libraries > 0 {
                parts.append("\(libraries) 个媒体库")
            }
            if let latency = connection.latencyMs {
                parts.append(latency < 1 ? "延迟 <1 ms" : "延迟 \(latency) ms")
            }
            return parts.joined(separator: " · ")
        }
        return connection.error ?? "连接失败"
    }

    /// 服务器类型：和 Windows 一样分两行（媒体服务器在前，文件协议在后）。
    private static let kindOptions: [(id: String, label: String)] = [
        (id: "fnos", label: "飞牛影视"),
        (id: "emby", label: "Emby"),
        (id: "jellyfin", label: "Jellyfin"),
        (id: "plex", label: "Plex"),
        (id: "local", label: "本地文件夹"),
        (id: "smb", label: "SMB"),
        (id: "nfs", label: "NFS"),
        (id: "webdav", label: "WebDAV"),
    ]

    private func kindButton(_ value: String, _ label: String) -> some View {
        let active = kind == value

        return Button {
            kind = value
            // 名称留空 = 用服务器自己的名字（Emby / Jellyfin 读 /System/Info/Public）。
            // 以前切类型会填入「飞牛影视」/「Emby」，那会被当成用户取的名字存下来，
            // 之后清空名称也拿不回真名。只有本地目录需要默认名（路径末段更好认）。
            if value == "local", name.isEmpty {
                name = Self.defaultName(for: "local")
            } else if Self.defaultNames.contains(name) {
                name = ""
            }
        } label: {
            Text(label)
                .font(.system(size: 12.5))
                .foregroundStyle(active ? Theme.accentInk : Theme.muted)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(active ? Theme.accentSoft : Theme.surfaceHover,
                            in: RoundedRectangle(cornerRadius: 7))
        }
        .buttonStyle(.plain)
    }

    /// 编辑已有源时类型只读：图标 + 名称，和卡片用同一套标识。
    private var lockedKindRow: some View {
        HStack(spacing: 8) {
            SourceIcon(kind: kind, size: 18)
            Text(MediaText.sourceKindLabel(SourceIcon.name(kind)))
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(Theme.text)
            Spacer(minLength: 8)
            Text("类型不可修改")
                .font(.system(size: 11.5))
                .foregroundStyle(Theme.faint)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 7))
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

            VStack(alignment: .leading, spacing: 6) {
                FieldLabel(text: "类型")
                if isExisting {
                    lockedKindRow
                } else {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack(spacing: 2) {
                            ForEach(Self.kindOptions.prefix(4), id: \.id) { option in
                                kindButton(option.id, option.label)
                            }
                        }
                        HStack(spacing: 2) {
                            ForEach(Self.kindOptions.dropFirst(4), id: \.id) { option in
                                kindButton(option.id, option.label)
                            }
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                FieldLabel(text: "名称")
                InputField(placeholder: usesServerName ? "留空使用服务器名称" : "名称", text: $name)
            }

            // Plex 的地址与线路由登录后自动带出，不再让用户手填。
            if !needsPlexLogin {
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
                    }
                } else {
                    HStack(spacing: 10) {
                        InputField(placeholder: addressPlaceholder, text: $base)
                    }
                }
            }
            }

            if needsPlexLogin {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Plex 账号")
                                .font(.system(size: 13))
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
                            Picker("", selection: $plexSelectedServer) {
                                ForEach(plexServers) { server in
                                    Text(plexServerLabel(server)).tag(server.machineId)
                                }
                            }
                            .labelsHidden()
                            .pickerStyle(.menu)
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

            if needsProxy && !needsPlexLogin {
                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "备用线路（可选）")
                    ForEach(spareLines.indices, id: \.self) { index in
                        HStack(spacing: 8) {
                            InputField(placeholder: addressPlaceholder, text: $spareLines[index])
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
                    Button("+ 添加线路") { spareLines.append("") }
                        .buttonStyle(SecondaryButtonStyle())
                        .padding(.top, 2)
                    Text("当前地址连不上时会按顺序自动尝试；也可以点源卡片上的线路按钮手动切换。")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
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
                        InputField(placeholder: isExisting ? "留空表示不修改" : passwordLabel,
                                   text: $password, secure: true)
                    }
                }
            }

            if needsProxy {
                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "HTTP 代理（可选）")
                    InputField(placeholder: "http://127.0.0.1:7890，留空表示直连", text: $proxy)
                    Text("这个服务器的接口、海报和播放请求都会走这个代理。")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
            }

            // 和设置页的开关行同一套版式：左侧主文案 + 说明，右侧控件。
            HStack(alignment: .center, spacing: 12) {
                VStack(alignment: .leading, spacing: 3) {
                    Text("为此媒体库生成海报墙")
                        .font(.system(size: 13))
                        .foregroundStyle(Theme.text)
                    Text("用库里的海报拼成一张合成封面，替换服务器自带的封面图")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
                Toggle("", isOn: $collage.enabled)
                    .toggleStyle(.switch)
                    .labelsHidden()
            }

            if collage.enabled {
                HStack(alignment: .center, spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("海报墙风格")
                            .font(.system(size: 13))
                            .foregroundStyle(Theme.text)
                        Text("斜切是横条斜切；斜铺是整屏倾斜铺排")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                    }
                    Spacer(minLength: 0)
                    Picker("", selection: $collage.style) {
                        ForEach(LibraryCollageStyle.allCases, id: \.self) { style in
                            Text(style.label).tag(style)
                        }
                    }
                    .labelsHidden()
                    .pickerStyle(.menu)
                    .frame(width: 150)
                }
            }

            HStack(spacing: 10) {
                Button(saving ? "保存中…" : (isExisting ? "保存" : "添加并连接")) { save() }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(saving || (!usesServerName && name.trimmingCharacters(in: .whitespaces).isEmpty) || currentAddressMissing)

                Button("取消") {
                    resetPlexLogin()
                    editing = nil
                }
                    .buttonStyle(SecondaryButtonStyle())
            }
            .padding(.top, 4)
        }
        .padding(18)
        .frame(maxWidth: 480, alignment: .leading)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
    }

    private func beginAdd() {
        editing = SourceConfig(name: "", kind: "fnos", base: "")
        kind = "fnos"
        name = ""
        base = ""
        folderPaths = [""]
        username = ""
        password = ""
        proxy = ""
        spareLines = []
        collage = LibraryCollageOptions()
    }

    private static func defaultName(for kind: String) -> String {
        switch kind {
        case "local": return "本地文件"
        case "smb", "cifs": return "SMB"
        case "nfs": return "NFS"
        case "webdav": return "WebDAV"
        default: return MediaText.sourceKindLabel(kind)
        }
    }

    private var defaultName: String { Self.defaultName(for: kind) }

    /// 表单曾经的默认名：用户没真的取过名字的迹象（与核心 has_placeholder_name 对齐）。
    private static let defaultNames: Set<String> = [
        "飞牛影视", "Emby", "Jellyfin", "Plex", "SMB", "NFS", "WebDAV", "本地文件夹", "本地文件", "服务器",
    ]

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

        if name.isEmpty || name == defaultName || name == "飞牛影视" {
            name = panel.urls[0].lastPathComponent
        }
    }

    private func beginEdit(_ config: SourceConfig) {
        editing = config
        kind = config.kind
        name = config.name
        base = config.base
        let saved = config.paths?.filter { !$0.isEmpty } ?? []
        folderPaths = saved.isEmpty ? [config.base] : saved
        username = config.username
        password = config.password
        proxy = config.proxy ?? ""
        spareLines = (config.lines ?? []).filter { !$0.isEmpty }
        collage = state.settings.libraryCollages[config.id] ?? LibraryCollageOptions()
    }

    private func save() {
        guard var config = editing else { return }
        // 编辑已有源时类型锁定：界面已只读，这里再兜一层，沿用保存前的类型。
        config.kind = SourceTypeLock.effectiveKind(
            state.settings.sources.first(where: { $0.id == config.id }),
            selected: kind
        )
        config.name = name.trimmingCharacters(in: .whitespaces)
        if config.kind == "local" {
            let paths = cleanedFolderPaths
            // 只有一个目录时仍然只写 base，老版本核心/老配置都能直接读。
            config.paths = paths.count > 1 ? paths : nil
            config.base = paths.first ?? ""
        } else {
            config.paths = nil
            config.base = base.trimmingCharacters(in: .whitespaces)
        }
        config.username = username
        // 编辑时密码框是空的：沿用原来的密码，别因为改个名字就把源改失联。
        if password.isEmpty,
           let old = state.settings.sources.first(where: { $0.id == config.id }) {
            config.password = old.password
        } else {
            config.password = password
        }
        config.proxy = proxy.trimmingCharacters(in: .whitespaces)
        // 备用线路只在 HTTP 服务器源上有意义；本地 / 挂载源把地址当路径用。
        config.lines = Self.httpKinds.contains(config.kind) && !cleanedSpareLines.isEmpty
            ? cleanedSpareLines
            : nil

        saving = true
        let savedCollage = collage
        Task {
            await state.saveSource(config, collage: savedCollage)
            // 连接在后台继续（可能被慢源拖很久），这里只负责把表单收起来。
            saving = false
            resetPlexLogin()
            editing = nil
            state.showToast("已保存")
        }
    }
}

// MARK: - Plex 网页登录

extension SourcesPage {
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
        spareLines = server.lines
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

/// 拖动经过某个源时就让它让位，带动画；松手后高亮消失。
struct SourceDropDelegate: DropDelegate {
    let targetId: String
    @Binding var draggingId: String?
    @Binding var dropTargetId: String?
    let move: (String, String) -> Void

    func dropEntered(info: DropInfo) {
        guard let dragging = draggingId, dragging != targetId else { return }
        dropTargetId = targetId
        move(dragging, targetId)
    }

    func dropExited(info: DropInfo) {
        if dropTargetId == targetId {
            dropTargetId = nil
        }
    }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        DropProposal(operation: .move)
    }

    func performDrop(info: DropInfo) -> Bool {
        draggingId = nil
        dropTargetId = nil
        return true
    }
}


extension Notification.Name {
    /// 截图巡检用：App 截完主窗口后让服务器页打开线路选择器。
    static let dvOpenLinePicker = Notification.Name("dv.openLinePicker")
}
