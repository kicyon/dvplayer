import SwiftUI
import AppKit
import DvCore

private struct ExplorerLevel: Identifiable {
    let id = UUID()
    let node: CatalogNode
    var items: [CatalogNode] = []
    var cursor: UInt64?
    var pages: [UInt64] = [0]
    var sort = "name"
    var descending = false
}

/// 网盘目录浏览器：和 Windows `CloudExplorer` 对齐，全部走 catalog `page`，
/// 不预取播放直链、不自动扫全盘。支持网格 / 列表、排序、类型筛选、当前页
/// 搜索、文件夹置顶、分页、面包屑、多选建库、固定快捷目录、扫描 / 刮削。
struct CloudFolderBrowser: View {
    @EnvironmentObject private var state: AppState

    let rootNode: CatalogNode
    private let embedded: Bool
    var onBack: (() -> Void)?
    let onOpenLibrary: (Int64, String) -> Void
    let onOpenDetail: (String) -> Void

    @State private var path: [ExplorerLevel]
    @State private var grid = true
    @State private var foldersFirst = true
    @State private var searchText = ""
    @State private var showSearch = true
    @State private var hiddenTypes: Set<String> = []
    @State private var selecting = false
    @State private var selection: [String: CatalogNode] = [:]
    @State private var home: CatalogHome?
    @State private var loading = false
    @State private var errorText: String?
    @State private var generation = 0
    @State private var createRequest: CreateLibraryRequest?
    @State private var scrapeRequest: ScrapeFolderRequest?
    @State private var directoryPicker: DirectoryPickerRequest?
    @State private var pendingDeleteShortcut: CatalogShortcut?

    init(itemId: String, title: String, onBack: @escaping () -> Void) {
        let node = CatalogNode.fromLegacyItemId(itemId, title: title)
            ?? CatalogNode(source: itemId.split(separator: ":").first.map(String.init) ?? "",
                           raw: "0", name: title, kind: "folder", itemId: itemId)
        self.rootNode = node
        self.embedded = false
        self.onBack = onBack
        self.onOpenLibrary = { _, _ in }
        self.onOpenDetail = { id in AppState.shared.homeDetailId = id }
        _path = State(initialValue: [ExplorerLevel(node: node)])
    }

    init(node: CatalogNode, title: String? = nil,
         onBack: @escaping () -> Void,
         onOpenLibrary: @escaping (Int64, String) -> Void,
         onOpenDetail: @escaping (String) -> Void,
         embedded: Bool = false) {
        var node = node
        if let title, !title.isEmpty, node.name.isEmpty || node.itemId.hasSuffix(":root") {
            node.name = title
        }
        self.rootNode = node
        self.embedded = embedded
        self.onBack = onBack
        self.onOpenLibrary = onOpenLibrary
        self.onOpenDetail = onOpenDetail
        _path = State(initialValue: [ExplorerLevel(node: node)])
    }

    private var current: ExplorerLevel { path[path.count - 1] }

    private var sourceKind: String {
        state.settings.sources.first { $0.id == current.node.source }?.kind ?? ""
    }

    private var canSortBySize: Bool { sourceKind == "p115" }

    private var pinnedShortcuts: [String: CatalogShortcut] {
        var out: [String: CatalogShortcut] = [:]
        for shortcut in home?.shortcuts ?? [] where shortcut.node.source == current.node.source {
            out[shortcut.node.raw] = shortcut
        }
        return out
    }

    private var boundLibraries: [CatalogLibrary] {
        (home?.libraries ?? []).filter { library in
            library.roots.contains { $0.source == current.node.source && $0.raw == current.node.raw }
        }
    }

    private var sourceName: String {
        state.settings.sources.first { $0.id == current.node.source }?.name
            ?? current.node.source
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
                .padding(.leading, embedded ? state.contentLeading : 24)
                .padding(.trailing, embedded ? Theme.pageMargin : 24)
                .padding(.top, embedded ? 12 : 14)
            footer
                .padding(.leading, embedded ? state.contentLeading : 24)
                .padding(.trailing, embedded ? Theme.pageMargin : 24)
                .padding(.bottom, 14)
            ScrollView {
                content
                    .padding(.leading, embedded ? state.contentLeading : 24)
                    .padding(.trailing, embedded ? Theme.pageMargin : 24)
                    .padding(.top, 6)
                    .padding(.bottom, 28)
            }
            .overlay {
                if loading && current.items.isEmpty {
                    ProgressView().controlSize(.large)
                }
            }
        }
        .padding(.top, embedded ? Theme.topBarHeight : 0)
        .background(Theme.bg)
        .task { await load(reset: true); await refreshMarks() }
        .onChange(of: state.catalogRevision) { _ in
            Task { await load(reset: true); await refreshMarks() }
        }
        .sheet(item: $createRequest) { request in
            CatalogCreateSheet(initialRoot: request.root,
                               selectedRoots: request.roots,
                               autoScrape: request.scrape,
                               onCreated: { id, title in
                                   createRequest = nil
                                   onOpenLibrary(id, title)
                               })
            .environmentObject(state)
        }
        .sheet(item: $scrapeRequest) { request in
            CatalogScrapeModeSheet(libraryId: request.libraryId,
                                   libraryName: request.libraryName,
                                   node: request.node,
                                   onDone: { scrapeRequest = nil; onOpenLibrary(request.libraryId, request.libraryName) })
            .environmentObject(state)
        }
        .sheet(item: $directoryPicker) { request in
            CatalogDirectoryPicker(request: request)
                .environmentObject(state)
        }
        .confirmationDialog("取消固定快捷文件夹？", isPresented: Binding(
            get: { pendingDeleteShortcut != nil },
            set: { if !$0 { pendingDeleteShortcut = nil } })) {
            Button("取消固定", role: .destructive) {
                if let shortcut = pendingDeleteShortcut {
                    Task {
                        try? await MacCatalogClient.shortcut(state: state, id: shortcut.id, action: "remove")
                        pendingDeleteShortcut = nil
                        await refreshMarks()
                    }
                }
            }
            Button("取消", role: .cancel) { pendingDeleteShortcut = nil }
        }
    }

    // MARK: - 顶栏

    private var header: some View {
        HStack(spacing: 10) {
            Button { goBack() } label: {
                Image(systemName: "chevron.left")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("返回")

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 4) {
                    ForEach(Array(path.enumerated()), id: \.element.id) { index, level in
                        if index == path.count - 1 {
                            Text(level.node.name)
                                .font(.system(size: 21, weight: .semibold))
                                .foregroundStyle(Theme.text)
                                .lineLimit(1)
                                .padding(.horizontal, 4)
                        } else {
                            Button(level.node.name) { go(depth: index) }
                                .buttonStyle(.plain)
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.muted)
                                .lineLimit(1)
                                .frame(maxWidth: 150, alignment: .leading)
                            Image(systemName: "chevron.right")
                                .font(.system(size: 9, weight: .semibold))
                                .foregroundStyle(Theme.faint)
                        }
                    }
                }
            }

            Spacer(minLength: 6)

            if selecting {
                Button("创建媒体库（\(selection.count)）") {
                    let roots = orderedSelection()
                    guard let first = roots.first else { return }
                    createRequest = CreateLibraryRequest(root: first, roots: roots,
                                                          scrape: false, initialTitle: first.name)
                }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(selection.isEmpty)
                if !(home?.libraries.isEmpty ?? true) {
                    Menu("添加到已有媒体库") {
                        ForEach(home?.libraries ?? []) { library in
                            Button(displayTitle(library)) {
                                Task { await appendSelection(to: library) }
                            }
                        }
                    }
                    .menuStyle(.borderlessButton)
                    .fixedSize()
                    .disabled(selection.isEmpty)
                }
                Button("取消") {
                    endSelection()
                }
                .buttonStyle(SecondaryButtonStyle())
            } else {
                if showSearch {
                    SearchField(placeholder: "筛选当前文件夹", text: $searchText, width: 200)
                }
                Button { Task { await load(reset: true) } } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 32, height: 32)
                        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("刷新")
                folderMenu(current.node, isToolbar: true)
            }
        }
    }

    private var footer: some View {
        HStack(spacing: 8) {
            if let errorText {
                Text(errorText)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
                    .lineLimit(2)
            } else {
                Text(statusText)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
            }
            Spacer(minLength: 8)
            if current.pages.count > 1 {
                Button("上一页") { Task { await load(reset: false, previous: true) } }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(loading)
            }
            if current.cursor != nil {
                Button(loading ? "读取中…" : "下一页") { Task { await load(reset: false) } }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(loading)
            }
        }
        .padding(.top, 10)
    }

    private var statusText: String {
        if selecting {
            return "已选 \(selection.count) 个文件夹 · 点击文件夹切换选择"
        }
        let shown = filteredNodes().count
        let filter = !searchText.trimmingCharacters(in: .whitespaces).isEmpty || !hiddenTypes.isEmpty
        let count = filter ? "本页匹配 \(shown) 项" : "\(shown) 项"
        let page = current.pages.count > 1 || current.cursor != nil ? "第 \(current.pages.count) 页 · " : ""
        let field = current.sort == "modified" ? "修改时间" : current.sort == "size" ? "大小" : "名称"
        return "\(page)\(count) · 按\(field)\(current.descending ? "降序" : "升序")"
    }

    // MARK: - 内容

    @ViewBuilder
    private var content: some View {
        let nodes = filteredNodes()
        if nodes.isEmpty {
            emptyState
        } else if grid {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 168, maximum: 224), spacing: 16)],
                      alignment: .leading, spacing: 20) {
                ForEach(nodes) { node in
                    gridCard(node)
                }
            }
        } else {
            LazyVStack(alignment: .leading, spacing: 6) {
                ForEach(nodes) { node in listRow(node) }
            }
        }
    }

    private var emptyState: some View {
        let filtering = !searchText.trimmingCharacters(in: .whitespaces).isEmpty || !hiddenTypes.isEmpty
        return VStack(spacing: 10) {
            Image(systemName: filtering ? "magnifyingglass" : "folder")
                .font(.system(size: 28))
                .foregroundStyle(Theme.faint)
            Text(filtering ? "没有找到匹配的文件" : "这个文件夹是空的")
                .font(.system(size: Tokens.section, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text(filtering ? "试试其他关键词，或清除当前筛选。" : "这个目录里没有可显示的文件。")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
            if filtering {
                Button("清除筛选") {
                    hiddenTypes.removeAll()
                    searchText = ""
                }
                .buttonStyle(SecondaryButtonStyle())
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 64)
    }

    private func gridCard(_ node: CatalogNode) -> some View {
        let folder = node.kind == "folder"
        let selected = folder && selection[node.raw] != nil
        return VStack(alignment: .leading, spacing: 0) {
            Button {
                open(node)
            } label: {
                VStack(spacing: 0) {
                    ZStack(alignment: .topLeading) {
                        fileFace(node)
                            .frame(maxWidth: .infinity)
                            .frame(height: 96)
                        if folder && (isPinned(node) || isBound(node)) {
                            badges(node)
                        }
                        if selecting && folder && selected {
                            RoundedRectangle(cornerRadius: Theme.radiusPoster)
                                .stroke(Theme.accent, lineWidth: 1.5)
                        }
                    }
                    Text(node.name)
                        .font(.system(size: Tokens.control, weight: .semibold))
                        .foregroundStyle(Theme.text)
                        .lineLimit(2)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 4)
                        .padding(.top, 9)
                    let info = CatalogFormat.nodeInfo(node)
                    if !info.isEmpty {
                        Text(info)
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.muted)
                            .lineLimit(1)
                            .padding(.top, 3)
                    }
                }
                .padding(8)
                .frame(maxWidth: .infinity)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
                .overlay(alignment: .topTrailing) {
                    if folder && selecting && selected {
                        Image(systemName: "checkmark.circle.fill")
                            .font(.system(size: 17))
                            .foregroundStyle(Theme.accentInk)
                            .padding(8)
                    }
                }
                .contentShape(RoundedRectangle(cornerRadius: Theme.radiusCard))
            }
            .buttonStyle(.plain)
            .disabled(!folder && (selecting || category(node) != "video"))
            .contextMenu { if folder && !selecting { folderMenuItems(node) } }
        }
        .help([node.name, CatalogFormat.nodeInfo(node)].filter { !$0.isEmpty }.joined(separator: "\n"))
    }

    private func listRow(_ node: CatalogNode) -> some View {
        let folder = node.kind == "folder"
        let selected = folder && selection[node.raw] != nil
        return Button {
            open(node)
        } label: {
            HStack(spacing: 14) {
                if folder && selecting {
                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 16))
                        .foregroundStyle(selected ? Theme.accentInk : Theme.muted)
                }
                fileFace(node)
                    .frame(width: 96, height: 54)
                    .overlay(alignment: .topLeading) {
                        if folder && (isPinned(node) || isBound(node)) {
                            badges(node)
                        }
                    }
                VStack(alignment: .leading, spacing: 4) {
                    Text(node.name)
                        .font(.system(size: Tokens.card))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                    Text(CatalogFormat.nodeInfo(node))
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                }
                Spacer(minLength: 0)
                if folder && !selecting, node.raw != current.node.raw {
                    Image(systemName: "chevron.right")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(Theme.faint)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                .stroke(selected ? Theme.accent : Theme.hairline, lineWidth: selected ? 1.5 : 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!folder && (selecting || category(node) != "video"))
        .contextMenu { if folder && !selecting { folderMenuItems(node) } }
    }

    private func fileFace(_ node: CatalogNode) -> some View {
        let cat = category(node)
        return ZStack {
            RoundedRectangle(cornerRadius: Theme.radiusPoster)
                .fill(cat == "folder" ? Theme.surfaceHover : Theme.surfaceHover.opacity(0.7))
            Image(systemName: icon(cat))
                .font(.system(size: 24, weight: .medium))
                .foregroundStyle(cat == "folder" ? Theme.accentInk : Theme.muted)
        }
    }

    private func badges(_ node: CatalogNode) -> some View {
        HStack(spacing: 4) {
            if isPinned(node) { badgeTag("已固定") }
            if isBound(node) { badgeTag("已入库") }
        }
        .padding(6)
    }

    private func badgeTag(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 10, weight: .medium))
            .foregroundStyle(Theme.accentInk)
            .padding(.horizontal, 5)
            .padding(.vertical, 2)
            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
    }

    // MARK: - 菜单

    private func folderMenu(_ node: CatalogNode, isToolbar: Bool = false) -> some View {
        Menu {
            if isToolbar {
                viewOptionsMenu
                Divider()
            }
            if node != current.node {
                Button("打开文件夹") { Task { await enter(node) } }
            } else if !selecting {
                Button("选择文件夹") { startSelection() }
            }
            pinMenu(node)
            Divider()
            scrapeAndLibraryMenu(node)
        } label: {
            Image(systemName: "ellipsis")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(Theme.muted)
                .frame(width: 32, height: 32)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                .contentShape(Rectangle())
        }
        .menuStyle(.borderlessButton)
        .fixedSize()
        .help("目录操作")
    }

    @ViewBuilder
    private func folderMenuItems(_ node: CatalogNode) -> some View {
        if node != current.node {
            Button("打开文件夹") { Task { await enter(node) } }
        }
        pinMenu(node)
        Divider()
        scrapeAndLibraryMenu(node)
    }

    @ViewBuilder
    private func pinMenu(_ node: CatalogNode) -> some View {
        if let shortcut = pinnedShortcuts[node.raw] {
            Button("取消固定") {
                Task {
                    try? await MacCatalogClient.shortcut(state: state, id: shortcut.id, action: "remove")
                    await refreshMarks()
                }
            }
        } else {
            Button("固定到首页") {
                Task {
                    try? await MacCatalogClient.pin(state: state, node: node)
                    await refreshMarks()
                }
            }
        }
    }

    @ViewBuilder
    private func scrapeAndLibraryMenu(_ node: CatalogNode) -> some View {
        let bound = boundLibraries
        if bound.isEmpty {
            Button("刮削此目录 · 先建库") {
                createRequest = CreateLibraryRequest(root: node, roots: [node],
                                                      scrape: true, initialTitle: node.name)
            }
        }
        ForEach(bound) { library in
            Button(bound.count == 1 ? "刮削此目录" : "刮削此目录 · \(library.name)") {
                scrapeRequest = ScrapeFolderRequest(libraryId: library.id,
                                                    libraryName: displayTitle(library),
                                                    node: node)
            }
        }
        Button("创建媒体库") {
            createRequest = CreateLibraryRequest(root: node, roots: [node],
                                                  scrape: false, initialTitle: node.name)
        }
        ForEach(home?.libraries ?? []) { library in
            if library.roots.contains(where: { $0.source == node.source && $0.raw == node.raw }) {
                Button("打开媒体库 · \(displayTitle(library))") {
                    onOpenLibrary(library.id, displayTitle(library))
                }
                Button("扫描此目录 · \(displayTitle(library))") {
                    Task {
                        _ = try? await MacCatalogClient.scan(state: state, id: library.id, node: node)
                        onOpenLibrary(library.id, displayTitle(library))
                    }
                }
            } else {
                Button("添加到 · \(displayTitle(library))") {
                    Task {
                        do {
                            try await MacCatalogClient.bind(state: state, id: library.id, node: node)
                            _ = try await MacCatalogClient.scan(state: state, id: library.id, node: node)
                            onOpenLibrary(library.id, displayTitle(library))
                        } catch {
                            errorText = error.localizedDescription
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var viewOptionsMenu: some View {
        Button(grid ? "列表视图" : "网格视图") { grid.toggle() }
        Menu("排序") {
            sortButton("名称", key: "name")
            if canSortBySize { sortButton("大小", key: "size") }
            sortButton("日期", key: "modified")
        }
        Menu("类型筛选") {
            ForEach([("video", "视频"), ("audio", "音乐"), ("image", "图片"),
                     ("subtitle", "字幕"), ("other", "其他")], id: \.0) { key, label in
                Button {
                    if hiddenTypes.contains(key) { hiddenTypes.remove(key) }
                    else { hiddenTypes.insert(key) }
                } label: {
                    Label(label, systemImage: hiddenTypes.contains(key) ? "square" : "checkmark.square")
                }
            }
        }
        Button {
            showSearch.toggle()
            if !showSearch { searchText = "" }
        } label: {
            Label("显示搜索栏", systemImage: showSearch ? "checkmark.square" : "square")
        }
        Button {
            foldersFirst.toggle()
        } label: {
            Label("文件夹置顶", systemImage: foldersFirst ? "checkmark.square" : "square")
        }
    }

    private func sortButton(_ label: String, key: String) -> some View {
        let active = current.sort == key
        let arrow = active ? (current.descending ? " ↓" : " ↑") : ""
        return Button {
            let nextDescending = active ? !current.descending : false
            Task { await load(reset: true, sort: key, descending: nextDescending) }
        } label: {
            Label(label + arrow, systemImage: active ? "checkmark" : "circle")
        }
    }

    // MARK: - 数据

    private func filteredNodes() -> [CatalogNode] {
        var nodes = current.items
        if foldersFirst {
            nodes = nodes.enumerated().sorted { lhs, rhs in
                let lf = lhs.element.kind == "folder"
                let rf = rhs.element.kind == "folder"
                if lf != rf { return lf }
                return lhs.offset < rhs.offset
            }.map(\.element)
        }
        let filter = searchText.trimmingCharacters(in: .whitespaces)
        return nodes.filter { node in
            if !filter.isEmpty,
               !node.name.localizedCaseInsensitiveContains(filter) { return false }
            if node.kind != "folder" && hiddenTypes.contains(category(node)) { return false }
            return true
        }
    }

    private func category(_ node: CatalogNode) -> String {
        if node.kind == "folder" { return "folder" }
        if ["video", "audio", "image", "subtitle"].contains(node.kind) { return node.kind }
        let ext = (node.name as NSString).pathExtension.lowercased()
        if ["mp3", "aac", "m4a", "wav", "flac", "ogg", "opus", "ape"].contains(ext) { return "audio" }
        if ["bmp", "gif", "heic", "avif"].contains(ext) { return "image" }
        return "other"
    }

    private func icon(_ category: String) -> String {
        switch category {
        case "folder": return "folder.fill"
        case "video": return "film"
        case "audio": return "music.note"
        case "image": return "photo"
        case "subtitle": return "captions.bubble"
        default: return "doc"
        }
    }

    private func isPinned(_ node: CatalogNode) -> Bool {
        pinnedShortcuts[node.raw] != nil
    }

    private func isBound(_ node: CatalogNode) -> Bool {
        boundLibraries.contains { library in
            library.roots.contains { $0.source == node.source && $0.raw == node.raw }
        }
    }

    private func displayTitle(_ library: CatalogLibrary) -> String {
        state.settings.catalogAlias(for: library.id) ?? library.name
    }

    private func appendSelection(to library: CatalogLibrary) async {
        let roots = orderedSelection()
        guard !roots.isEmpty else { return }
        for node in roots {
            do { try await MacCatalogClient.bind(state: state, id: library.id, node: node) }
            catch { break }
        }
        let _ = try? await MacCatalogClient.scan(state: state, id: library.id)
        endSelection()
        onOpenLibrary(library.id, displayTitle(library))
    }

    private func orderedSelection() -> [CatalogNode] {
        var ordered: [CatalogNode] = []
        for node in filteredNodes() where node.kind == "folder" && selection[node.raw] != nil {
            ordered.append(node)
        }
        for (raw, node) in selection where !ordered.contains(where: { $0.raw == raw }) {
            ordered.append(node)
        }
        return ordered
    }

    private func open(_ node: CatalogNode) {
        if selecting {
            if node.kind == "folder" {
                if selection.removeValue(forKey: node.raw) == nil {
                    selection[node.raw] = node
                }
            }
            return
        }
        if node.kind == "folder" {
            Task { await enter(node) }
        } else if category(node) == "video" {
            onOpenDetail(node.itemId)
        }
    }

    private func startSelection() {
        selecting = true
        selection = [:]
    }

    private func endSelection() {
        selecting = false
        selection = [:]
    }

    private func goBack() {
        if selecting {
            endSelection()
            return
        }
        if path.count > 1 {
            path.removeLast()
            errorText = nil
            Task { await load(reset: true) }
        } else {
            onBack?()
        }
    }

    private func go(depth: Int) {
        guard depth < path.count else { return }
        if selecting { endSelection() }
        if depth == path.count - 1 { return }
        path.removeSubrange((depth + 1)...)
        searchText = ""
        errorText = nil
        Task { await load(reset: true) }
    }

    private func enter(_ node: CatalogNode) async {
        if selecting { endSelection() }
        path.append(ExplorerLevel(node: node))
        searchText = ""
        errorText = nil
        await load(reset: true)
        await refreshMarks()
    }

    private func load(reset: Bool, previous: Bool = false,
                      sort: String? = nil, descending: Bool? = nil) async {
        guard !path.isEmpty else { return }
        let index = path.count - 1
        generation += 1
        let token = generation
        var level = path[index]
        let nextSort = sort ?? level.sort
        let nextDescending = descending ?? (sort == nil ? level.descending
            : (sort == level.sort ? !level.descending : false))
        let cursor: UInt64?
        if reset {
            cursor = 0
            level.pages = [0]
        } else if previous {
            guard level.pages.count > 1 else { return }
            level.pages.removeLast()
            cursor = level.pages.last
        } else {
            guard let next = level.cursor else { return }
            cursor = next
        }
        guard let cursor else { return }
        loading = true
        errorText = nil
        defer { if token == generation { loading = false } }

        do {
            let page = try await MacCatalogClient.page(
                state: state, node: level.node, cursor: cursor, limit: 100,
                sort: nextSort, descending: nextDescending, refresh: reset)
            guard token == generation, path.count > index else { return }
            level.items = page.nodes
            level.cursor = page.next
            level.sort = nextSort
            level.descending = nextDescending
            if !reset && !previous { level.pages.append(cursor) }
            if reset { level.pages = [0] }
            path[index] = level
        } catch {
            guard token == generation else { return }
            errorText = error.localizedDescription + (reset ? " · 请刷新重试" : " · 可重试翻页")
        }
    }

    private func refreshMarks() async {
        do {
            home = try await MacCatalogClient.home(state: state)
        } catch {
            // 标记读取失败不应该挡住目录浏览；菜单仍可创建 / 打开媒体库。
            if home == nil { home = CatalogHome() }
        }
    }
}

/// 新建 / 刮削前建库的请求包装。
private struct CreateLibraryRequest: Identifiable {
    let id = UUID()
    let root: CatalogNode
    let roots: [CatalogNode]
    let scrape: Bool
    let initialTitle: String
}

private struct ScrapeFolderRequest: Identifiable {
    let id = UUID()
    let libraryId: Int64
    let libraryName: String
    let node: CatalogNode
}
