import SwiftUI
import DvCore

private struct CloudCreateRequest: Identifiable {
    let id = UUID()
    let root: CatalogNode
    let scrape: Bool
}

/// 网盘账号首页（p115 / 夸克）：不画通用 Hero；只显示账号自己的继续观看、
/// 媒体库、快捷文件夹与「我的文件」。切源时状态随视图重建清空。
struct CloudAccountHomeView: View {
    @EnvironmentObject private var state: AppState

    let source: SourceConfig
    /// 当前源范围的继续观看（LibrariesPage 已按 scope 过滤）。
    let continueRecords: [PlayRecord]
    let onPlayRecord: (PlayRecord) -> Void
    let onOpenRecordDetail: (PlayRecord) -> Void
    let onClearRecord: (PlayRecord) -> Void
    let onOpenBrowser: (CatalogNode) -> Void
    let onOpenLibrary: (Int64, String) -> Void
    let onManageLibrary: (Int64, String) -> Void

    @State private var home: CatalogHome?
    @State private var loading = false
    @State private var errorText: String?
    @State private var creating: CloudCreateRequest?
    @State private var manageShortcuts = false
    @State private var refreshToken = 0

    private var rootNode: CatalogNode { CatalogNode.root(for: source) }

    private var libraries: [CatalogLibrary] {
        (home?.libraries ?? []).filter { library in
            library.roots.contains { $0.source == source.id }
        }
    }

    private var shortcuts: [CatalogShortcut] {
        (home?.shortcuts ?? []).filter { $0.node.source == source.id }
    }

    private var connection: SourceConnection? {
        state.connections.first { $0.id == source.id }
    }


    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, Theme.topBarHeight + 12)

            PageScroll(showsScroller: true) {
                VStack(alignment: .leading, spacing: 24) {
                    if let note = offlineMessage {
                        offlineBanner(note)
                    }
                    if let errorText {
                        errorBanner(errorText)
                    }
                    if continueRecords.isEmpty == false {
                        continueBlock
                    }
                    librariesBlock
                    filesBlock
                    if !shortcuts.isEmpty {
                        shortcutsBlock
                    }
                    if loading && home == nil {
                        ProgressView().controlSize(.large)
                            .frame(maxWidth: .infinity)
                            .padding(.top, 36)
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 18)
                .padding(.bottom, 44)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .task(id: "\(source.id)|\(state.catalogRevision)|\(refreshToken)|\(state.homeRefreshSerial)") {
            await load()
        }
        .sheet(item: $creating) { request in
            CatalogCreateSheet(initialRoot: request.root, selectedRoots: [request.root],
                               autoScrape: request.scrape) { id, title in
                creating = nil
                onOpenLibrary(id, title)
            }
            .environmentObject(state)
        }
        .sheet(isPresented: $manageShortcuts, onDismiss: {
            Task { await load() }
        }) {
            CatalogShortcutSheet(sourceId: source.id)
                .environmentObject(state)
        }
    }

    private var offlineMessage: String? {
        if let conn = connection {
            if conn.offlineIndex { return "网盘离线，仅可浏览本机索引" }
        }
        if state.pendingConnections.contains(source.id) { return "正在连接…" }
        return nil
    }

    private var header: some View {
        HStack(alignment: .center, spacing: 10) {
            VStack(alignment: .leading, spacing: 3) {
                PageTitle(text: source.name, size: 25)
                Text(source.kind == "p115" ? "115 网盘账号" : "夸克网盘账号")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
            }
            Spacer(minLength: 8)
            Button {
                refreshToken &+= 1
            } label: {
                Image(systemName: "arrow.clockwise")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("刷新账号首页")
            Button("创建媒体库") {
                creating = CloudCreateRequest(root: rootNode, scrape: false)
            }
            .buttonStyle(PrimaryButtonStyle())
        }
    }

    private func offlineBanner(_ note: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "wifi.slash")
                .font(.system(size: 12))
            Text(note)
                .font(.system(size: Tokens.caption))
            Spacer(minLength: 0)
            Button("重新连接") { Task { await state.connectAll() } }
                .buttonStyle(SecondaryButtonStyle())
        }
        .foregroundStyle(Theme.muted)
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
            .stroke(Theme.hairline, lineWidth: 1))
    }

    private func errorBanner(_ text: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "exclamationmark.triangle")
                .font(.system(size: 12))
            Text("无法读取自建库：\(text)")
                .font(.system(size: Tokens.caption))
                .lineLimit(2)
            Spacer(minLength: 0)
            Button("重试") { refreshToken &+= 1 }
                .buttonStyle(SecondaryButtonStyle())
        }
        .foregroundStyle(Theme.danger)
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
    }

    private var continueBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "继续观看",
                         trailing: continueRecords.isEmpty ? nil : "全部 \(continueRecords.count) 个") {
                state.page = .records
            }
            HorizontalRow(items: continueRecords, itemWidth: 316) { record in
                ContinueCard(record: record, width: 300,
                             onPlay: { onPlayRecord(record) },
                             onOpenDetail: { onOpenRecordDetail(record) },
                             onClear: { onClearRecord(record) })
            }
        }
    }

    private var librariesBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "我的媒体", trailing: "\(libraries.count)")
            if libraries.isEmpty {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("还没有网盘媒体库")
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(Theme.text)
                        Text("从「我的文件」选目录创建，或点右上角「创建媒体库」。")
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.faint)
                    }
                    Spacer()
                    Button("浏览我的文件") { onOpenBrowser(rootNode) }
                        .buttonStyle(SecondaryButtonStyle())
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 14)
                .frame(maxWidth: 660, alignment: .leading)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
                .overlay(RoundedRectangle(cornerRadius: Theme.radiusCard)
                    .stroke(Theme.line, lineWidth: 1))
            } else {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 280, maximum: 300),
                                             spacing: 16, alignment: .leading)],
                          alignment: .leading, spacing: 16) {
                    ForEach(libraries) { library in
                        cloudLibraryCard(library)
                    }
                }
            }
        }
    }

    private func cloudLibraryCard(_ library: CatalogLibrary) -> some View {
        let owner = library.roots.first { $0.source == source.id }?.source
            ?? library.roots.first?.source ?? source.id
        let title = state.settings.catalogAlias(for: library.id) ?? library.name
        let posters = library.artworkPosters
        let backdrops = library.artworkBackdrops
        let artwork = (posters.isEmpty && backdrops.isEmpty)
            ? nil
            : LibraryCoverStore.ArtworkPaths(posters: posters, backdrops: backdrops)
        let arts = posters.map { Optional($0) }
        return LibraryCard(
            library: library.mediaLibrary(ownerSourceId: owner, displayTitle: title),
            arts: Array(arts.prefix(3)),
            displayTitle: title,
            sourceName: nil,
            width: 300, height: 150,
            onShuffle: nil, isShuffling: false,
            catalogArtwork: artwork,
            onTap: { onOpenLibrary(library.id, title) }
        )
        .contextMenu {
            Button("打开媒体库") { onOpenLibrary(library.id, title) }
            Button("管理媒体库") {
                onManageLibrary(library.id, title)
            }
        }
    }

    private var filesBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "我的文件")
            Button {
                onOpenBrowser(rootNode)
            } label: {
                VStack(alignment: .leading, spacing: 7) {
                    ZStack {
                        LinearGradient(colors: [Color(hex: 0x2A2340), Color(hex: 0x171226)],
                                       startPoint: .topLeading, endPoint: .bottomTrailing)
                        Image(systemName: "folder")
                            .font(.system(size: 64, weight: .medium))
                            .foregroundStyle(Color.white.opacity(0.22))
                            .frame(maxWidth: .infinity, alignment: .trailing)
                            .padding(.trailing, 26)
                        Text("我的文件")
                            .font(.system(size: 14.5, weight: .semibold))
                            .foregroundStyle(Color.white)
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                            .padding(12)
                    }
                    .frame(width: 300, height: 150)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    HStack(spacing: 6) {
                        Text("浏览目录、管理文件")
                            .font(.system(size: 12.5, weight: .medium))
                            .foregroundStyle(Theme.text)
                    }
                    Text(source.name)
                        .font(.system(size: 10.5))
                        .foregroundStyle(Theme.faint)
                }
                .frame(width: 300, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("我的文件 · 浏览目录、管理文件")
        }
    }

    private var shortcutsBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "快捷文件夹", trailing: "管理") {
                manageShortcuts = true
            }
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 240, maximum: 300),
                                         spacing: 16, alignment: .leading)],
                      alignment: .leading, spacing: 16) {
                ForEach(shortcuts.filter { !$0.hidden }) { shortcut in
                    Button {
                        onOpenBrowser(shortcut.node)
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "folder.fill")
                                .font(.system(size: 22))
                                .foregroundStyle(Theme.accentInk)
                                .frame(width: 54, height: 54)
                                .background(Theme.surfaceHover,
                                            in: RoundedRectangle(cornerRadius: Theme.radiusPoster))
                            VStack(alignment: .leading, spacing: 3) {
                                Text(shortcut.name)
                                    .font(.system(size: 13.5, weight: .semibold))
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                                Text(source.name)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.faint)
                                    .lineLimit(1)
                            }
                            Spacer(minLength: 0)
                        }
                        .padding(10)
                        .frame(width: 300, alignment: .leading)
                        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
                        .overlay(RoundedRectangle(cornerRadius: Theme.radiusCard)
                            .stroke(Theme.hairline, lineWidth: 1))
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .help(shortcut.node.name)
                }
            }
        }
    }

    private func load() async {
        if loading { return }
        loading = true
        errorText = nil
        defer { loading = false }
        do {
            let data = try await MacCatalogClient.home(state: state)
            guard !Task.isCancelled else { return }
            home = data
        } catch {
            if !Task.isCancelled { errorText = error.localizedDescription }
        }
    }
}

/// 快捷文件夹管理：改名、上移 / 下移、隐藏 / 显示、重新绑定、取消固定。
struct CatalogShortcutSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let sourceId: String
    @State private var shortcuts: [CatalogShortcut] = []
    @State private var names: [Int64: String] = [:]
    @State private var editingId: Int64?
    @State private var picker: DirectoryPickerRequest?
    @State private var loading = false
    @State private var errorText: String?
    @State private var busy = false

    var body: some View {
        VStack(spacing: 0) {
            header
            Rectangle().fill(Theme.line).frame(height: 1)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 10) {
                    if shortcuts.isEmpty && !loading {
                        Text("还没有固定的快捷文件夹。在目录浏览器里右键 / 菜单选「固定到首页」。")
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.faint)
                            .padding(.vertical, 24)
                    }
                    ForEach(shortcuts) { shortcut in
                        shortcutCard(shortcut)
                    }
                    if let errorText {
                        Text(errorText)
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.danger)
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 14)
            }
            .frame(maxHeight: 420)
            HStack {
                Spacer()
                Button("完成") { dismiss() }
                    .buttonStyle(PrimaryButtonStyle())
            }
            .padding(16)
        }
        .frame(width: 620, height: 520)
        .background(Theme.surface)
        .task { await reload() }
        .sheet(item: $picker) { request in
            CatalogDirectoryPicker(request: request).environmentObject(state)
        }
    }

    private var header: some View {
        HStack {
            Text("管理快捷文件夹")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Spacer()
            if loading { ProgressView().controlSize(.small) }
            Button(action: { dismiss() }) {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 26, height: 26)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("关闭")
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 14)
    }

    private func shortcutCard(_ shortcut: CatalogShortcut) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "folder")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.muted)
                TextField("", text: Binding(
                    get: { names[shortcut.id] ?? shortcut.name },
                    set: { names[shortcut.id] = $0 }))
                    .textFieldStyle(.plain)
                    .font(.system(size: Tokens.control))
                    .foregroundStyle(Theme.text)
                    .padding(.horizontal, 9)
                    .frame(height: 30)
                    .background(Theme.surfaceHover.opacity(0.5),
                                in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                    .overlay(RoundedRectangle(cornerRadius: Theme.radiusBadge)
                        .stroke(Theme.line, lineWidth: 1))
                Text(shortcut.node.name)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                    .lineLimit(1)
            }
            HStack(spacing: 6) {
                actionButton("改名") {
                    await run(action: "rename", id: shortcut.id,
                              name: (names[shortcut.id] ?? shortcut.name).trimmingCharacters(in: .whitespaces))
                }
                actionButton("上移") { await run(action: "up", id: shortcut.id) }
                actionButton("下移") { await run(action: "down", id: shortcut.id) }
                actionButton(shortcut.hidden ? "显示" : "隐藏") {
                    await run(action: shortcut.hidden ? "show" : "hide", id: shortcut.id)
                }
                actionButton("重新绑定…") {
                    picker = DirectoryPickerRequest(
                        title: "重新绑定快捷目录", onlySource: shortcut.node.source,
                        onPick: { node in
                            Task { await run(action: "rebind", id: shortcut.id, node: node) }
                        })
                }
                actionButton("取消固定") {
                    await run(action: "remove", id: shortcut.id)
                }
                Spacer()
            }
        }
        .padding(12)
        .background(Theme.surfaceHover.opacity(0.35),
                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
            .stroke(Theme.hairline, lineWidth: 1))
    }

    private func actionButton(_ label: String, action: @escaping () async -> Void) -> some View {
        Button(label) { Task { await action() } }
            .buttonStyle(.plain)
            .font(.system(size: 12.5))
            .foregroundStyle(Theme.muted)
            .padding(.horizontal, 9)
            .padding(.vertical, 5)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
            .overlay(RoundedRectangle(cornerRadius: Theme.radiusBadge)
                .stroke(Theme.line, lineWidth: 1))
            .disabled(busy)
    }

    private func run(action: String, id: Int64, name: String? = nil, node: CatalogNode? = nil) async {
        guard !busy else { return }
        busy = true
        errorText = nil
        defer { busy = false }
        do {
            try await MacCatalogClient.shortcut(state: state, id: id, action: action,
                                                name: name, node: node)
            await reload()
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func reload() async {
        loading = true
        defer { loading = false }
        do {
            let home = try await MacCatalogClient.home(state: state)
            shortcuts = home.shortcuts.filter { $0.node.source == sourceId }
            names = Dictionary(uniqueKeysWithValues: shortcuts.map { ($0.id, $0.name) })
            errorText = nil
        } catch {
            errorText = error.localizedDescription
        }
    }
}
