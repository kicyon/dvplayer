import SwiftUI
import DvCore

/// 网盘媒体库工作台：列表筛选 / 搜索 / 分页、剧集分组与版本、扫描与刮削
/// 状态、取消、文件夹绑定 / 解绑、重命名显示别名、移除、缺文件标注。
/// 全部数据来自 catalog `list` / `home` / `status` 等真实核心接口。
struct CatalogLibraryWorkbench: View {
    @EnvironmentObject private var state: AppState

    let libraryId: Int64
    let initialTitle: String
    let onBack: () -> Void
    let onOpenBrowser: (CatalogNode) -> Void
    let onRemoved: () -> Void

    @State private var libraryName: String
    @State private var roots: [CatalogNode] = []
    @State private var homeMode = false
    @State private var loadedHome = false
    @State private var homeError: String?

    @State private var items: [CatalogRow] = []
    @State private var counts: CatalogCounts?
    @State private var offset = 0
    @State private var more = false
    @State private var loading = false
    @State private var loadError: String?
    @State private var generation = 0

    @State private var statusFilter = "all"
    @State private var typeFilter = "all"
    @State private var searchText = ""
    @State private var searchTask: Task<Void, Never>?
    @State private var seriesGroup: String?
    @State private var seriesTitle: String = ""
    @State private var libraryOffset = 0
    @State private var libraryStatus = "all"
    @State private var libraryType = "all"
    @State private var librarySearch = ""

    @State private var scan = CatalogStatus()
    @State private var wasRunning = false
    @State private var lastScraped = -1
    @State private var scanError: String?

    @State private var rootsOpen = true
    @State private var scrapeModeOpen = false
    @State private var prefsOpen = false
    @State private var renameOpen = false
    @State private var renameText = ""
    @State private var directoryPicker: DirectoryPickerRequest?
    @State private var pendingUnbind: CatalogNode?
    @State private var confirmRemove = false
    @State private var matchRequest: MatchRequest?
    @State private var correctRequest: CorrectMatchRequest?
    @State private var stubPulled: Set<Int64> = []
    @State private var busyRemoving = false

    @State private var showMissingOnly = false

    private static let typeOptions: [(String, String)] = [
        ("all", "全部类型"), ("movie", "电影"), ("tv", "剧集"),
        ("home", "家庭视频"), ("unknown", "未识别"),
    ]

    init(libraryId: Int64, title: String,
         onBack: @escaping () -> Void,
         onOpenBrowser: @escaping (CatalogNode) -> Void,
         onRemoved: @escaping () -> Void) {
        self.libraryId = libraryId
        self.initialTitle = title
        self.onBack = onBack
        self.onOpenBrowser = onOpenBrowser
        self.onRemoved = onRemoved
        _libraryName = State(initialValue: title)
    }

    private var displayTitle: String {
        state.settings.catalogAlias(for: libraryId) ?? libraryName
    }

    private var currentStatus: String { seriesGroup == nil ? statusFilter : "all" }
    private var currentType: String { seriesGroup == nil ? typeFilter : "all" }
    private var currentSearch: String { seriesGroup == nil ? searchText : "" }

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: seriesGroup == nil ? 170 : 220,
                            maximum: seriesGroup == nil ? 210 : 300),
                  spacing: 16, alignment: .top)]
    }

    private var subtitleText: String {
        if let counts {
            return "\(counts.all) 部作品 · \(counts.unmatched) 部待匹配"
        }
        return loadedHome ? "正在读取…" : ""
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, Theme.topBarHeight + 12)
            metaStrip
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 8)
            if let homeError {
                Text(homeError)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
                    .padding(.leading, state.contentLeading)
                    .padding(.top, 8)
            }
            if seriesGroup == nil {
                filterBar
                    .padding(.leading, state.contentLeading)
                    .padding(.trailing, Theme.pageMargin)
                    .padding(.top, 12)
            } else {
                seriesBar
                    .padding(.leading, state.contentLeading)
                    .padding(.trailing, Theme.pageMargin)
                    .padding(.top, 12)
            }
            pagerBar
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 8)
            Rectangle().fill(Theme.line).frame(height: 1)
                .padding(.top, 8)

            PageScroll(showsScroller: true) {
                content
                    .padding(.leading, state.contentLeading)
                    .padding(.trailing, Theme.pageMargin)
                    .padding(.top, 16)
                    .padding(.bottom, 36)
            }
            .overlay {
                if loading && items.isEmpty {
                    ProgressView().controlSize(.large)
                }
            }
        }
        .task(id: "\(libraryId)|\(state.catalogRevision)") {
            await reloadLibrary(resetList: true)
        }
        .task(id: libraryId) {
            await pollStatusLoop()
        }
        .onChange(of: searchText) { _ in
            guard loadedHome else { return }
            searchTask?.cancel()
            searchTask = Task { @MainActor in
                try? await Task.sleep(nanoseconds: 320_000_000)
                guard !Task.isCancelled, seriesGroup == nil else { return }
                await loadPage(0, resetScroll: true)
            }
        }
        .sheet(isPresented: $scrapeModeOpen) {
            CatalogScrapeModeSheet(libraryId: libraryId, libraryName: displayTitle,
                                   node: nil,
                                   onDone: { scrapeModeOpen = false; Task { await reloadLibrary(resetList: false) } })
            .environmentObject(state)
        }
        .sheet(isPresented: $prefsOpen) {
            CatalogScrapePreferencesSheet(libraryId: libraryId) {
                await reloadLibrary(resetList: false)
            }
            .environmentObject(state)
        }
        .sheet(item: $directoryPicker) { request in
            CatalogDirectoryPicker(request: request).environmentObject(state)
        }
        .sheet(item: $matchRequest) { request in
            CatalogMatchSheet(libraryId: libraryId, row: request.row,
                              postersOnly: request.postersOnly,
                              onApplied: {
                                  matchRequest = nil
                                  if request.postersOnly {
                                      Task { await loadPage(offset, resetScroll: false) }
                                  } else {
                                      exitSeriesIfNeeded()
                                      Task { await loadPage(0, resetScroll: true) }
                                  }
                              })
            .environmentObject(state)
        }
        .sheet(item: $correctRequest) { request in
            CatalogCorrectMatchSheet(libraryId: libraryId, row: request.row) {
                correctRequest = nil
                Task { await loadPage(0, resetScroll: true) }
            }
            .environmentObject(state)
        }
        .sheet(isPresented: $renameOpen) { renameSheet }
        .confirmationDialog("移除媒体库？", isPresented: $confirmRemove) {
            Button("移除", role: .destructive) { Task { await removeLibrary() } }
            Button("取消", role: .cancel) {}
        } message: {
            Text("移除本地媒体库？网盘文件和观看记录不会被删除。")
        }
        .confirmationDialog("解除目录关联？", isPresented: Binding(
            get: { pendingUnbind != nil },
            set: { if !$0 { pendingUnbind = nil } })) {
            Button("解绑", role: .destructive) {
                if let node = pendingUnbind { Task { await unbind(node) } }
            }
            Button("取消", role: .cancel) { pendingUnbind = nil }
        } message: {
            Text("解除此目录的本地关联？不会删除网盘文件。")
        }
    }

    // MARK: - 顶栏

    private var header: some View {
        HStack(alignment: .top, spacing: 10) {
            Button {
                if seriesGroup != nil { exitSeries() } else { onBack() }
            } label: {
                Image(systemName: "chevron.left")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help(seriesGroup != nil ? "返回媒体库" : "返回")
            VStack(alignment: .leading, spacing: 3) {
                PageTitle(text: displayTitle, size: 25)
                Text(subtitleText)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
            }
            Spacer(minLength: 8)
            HStack(spacing: 8) {
                Button("刮削") { scrapeModeOpen = true }
                    .buttonStyle(PrimaryButtonStyle())
                    .help("选择刮削方式")
                Button {
                    Task { await startScan() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 32, height: 32)
                        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("重新扫描")
                Menu {
                    Button("刮削设置…") { prefsOpen = true }
                    Button("重新扫描") { Task { await startScan() } }
                    Button("绑定来源目录…") { openBindPicker() }
                    Button("重命名媒体库…") {
                        renameText = displayTitle
                        renameOpen = true
                    }
                    Divider()
                    Button("移除媒体库", role: .destructive) { confirmRemove = true }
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
                .help("更多操作")
            }
        }
    }

    private var metaStrip: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                Button {
                    rootsOpen.toggle()
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "folder")
                            .font(.system(size: 12))
                        Text(roots.isEmpty ? "来源目录" : "\(roots.count) 个来源目录")
                            .font(.system(size: Tokens.caption))
                        Image(systemName: rootsOpen ? "chevron.up" : "chevron.down")
                            .font(.system(size: 8, weight: .semibold))
                    }
                    .foregroundStyle(Theme.muted)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 5)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                    .overlay(RoundedRectangle(cornerRadius: Theme.radiusBadge)
                        .stroke(Theme.hairline, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .help("查看来源目录")
                Spacer()
                if scan.running {
                    HStack(spacing: 6) {
                        ProgressView().controlSize(.small)
                        Text(scan.statusText())
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.muted)
                            .lineLimit(1)
                        Button("停止") { Task { await cancelScan() } }
                            .buttonStyle(SecondaryButtonStyle())
                            .help("停止扫描或刮削")
                    }
                } else if let scanError {
                    Text(scanError)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.danger)
                        .lineLimit(2)
                } else if !scan.message.isEmpty {
                    Text(scan.message)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                }
            }
            if scan.running {
                ProgressView().progressViewStyle(.linear)
            }
            if rootsOpen && !roots.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(roots) { node in
                        HStack(spacing: 8) {
                            Image(systemName: "folder")
                                .font(.system(size: 12))
                                .foregroundStyle(Theme.muted)
                            Text(rootLabel(node))
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.text)
                                .lineLimit(1)
                            Spacer(minLength: 0)
                            if seriesGroup == nil {
                                Button("打开文件夹") { onOpenBrowser(node) }
                                    .buttonStyle(.plain)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.accentInk)
                            }
                            if roots.count > 1 {
                                Button("解绑") { pendingUnbind = node }
                                    .buttonStyle(.plain)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.muted)
                            }
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Theme.surfaceHover.opacity(0.35),
                                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                }
            }
        }
    }

    private var filterBar: some View {
        HStack(spacing: 10) {
            HStack(spacing: 2) {
                ForEach([("all", "全部"), ("unmatched", "待匹配"),
                         ("failed", "失败"), ("noPoster", "缺海报")], id: \.0) { key, label in
                    Button {
                        guard statusFilter != key else { return }
                        statusFilter = key
                        Task { await loadPage(0, resetScroll: true) }
                    } label: {
                        HStack(spacing: 4) {
                            Text(label)
                            if let counts {
                                Text("\(counts.value(for: key))")
                                    .font(.system(size: 11.5))
                                    .opacity(0.7)
                            }
                        }
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(statusFilter == key ? Theme.accentInk : Theme.muted)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(statusFilter == key ? Theme.accentSoft : Color.clear,
                                    in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(2)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))

            Spacer(minLength: 6)
            SearchField(placeholder: "搜索本媒体库", text: $searchText, width: 200)
            Menu {
                ForEach(Self.typeOptions, id: \.0) { key, label in
                    Button {
                        guard typeFilter != key else { return }
                        typeFilter = key
                        Task { await loadPage(0, resetScroll: true) }
                    } label: {
                        Label(label, systemImage: typeFilter == key ? "checkmark" : "circle")
                    }
                }
                Divider()
                Button {
                    showMissingOnly.toggle()
                    Task { await loadPage(0, resetScroll: true) }
                } label: {
                    Label("只看文件缺失", systemImage: showMissingOnly ? "checkmark.square" : "square")
                }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: "line.3.horizontal.decrease.circle")
                        .font(.system(size: 12))
                    Text(typeFilter == "all" ? "全部类型" : (Self.typeOptions.first { $0.0 == typeFilter }?.1 ?? "类型"))
                        .font(.system(size: Tokens.caption))
                }
                .foregroundStyle(typeFilter == "all" ? Theme.muted : Theme.accentInk)
                .padding(.horizontal, 9)
                .frame(height: Tokens.inputHeight)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(Theme.line, lineWidth: 1))
            }
            .menuStyle(.borderlessButton)
            .fixedSize()
            .help("筛选媒体类型")
        }
    }

    private var seriesBar: some View {
        HStack(spacing: 10) {
            Button {
                exitSeries()
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 9, weight: .semibold))
                    Text("返回媒体库")
                        .font(.system(size: Tokens.caption))
                }
                .foregroundStyle(Theme.muted)
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
            }
            .buttonStyle(.plain)
            Text(seriesTitle)
                .font(.system(size: Tokens.section, weight: .semibold))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
            Spacer()
        }
    }

    private var pagerBar: some View {
        HStack(spacing: 8) {
            if let loadError {
                Text(loadError)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
                    .lineLimit(2)
            } else {
                Text(items.isEmpty ? "" : "第 \(offset / 60 + 1) 页")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
            }
            Spacer()
            if offset > 0 {
                Button("上一页") { Task { await loadPage(max(0, offset - 60), resetScroll: true) } }
                    .buttonStyle(SecondaryButtonStyle())
            }
            if more {
                Button(loading ? "读取中…" : "下一页") {
                    Task { await loadPage(offset + 60, resetScroll: true) }
                }
                .buttonStyle(SecondaryButtonStyle())
                .disabled(loading)
            }
        }
    }

    // MARK: - 内容

    @ViewBuilder
    private var content: some View {
        if items.isEmpty {
            if loading {
                EmptyView()
            } else if let loadError {
                emptyState(icon: "exclamationmark.triangle", title: "读取媒体库失败",
                           hint: loadError, actionTitle: "重试") {
                    Task { await loadPage(offset, resetScroll: true) }
                }
            } else {
                emptyStateForContext()
            }
        } else {
            LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                ForEach(items) { row in
                    card(row)
                }
            }
        }
    }

    private func emptyStateForContext() -> some View {
        if seriesGroup != nil {
            return emptyState(icon: "list.number", title: "没有可显示的选集",
                              hint: "返回媒体库换一个作品或重新扫描。") {
                exitSeries()
            }
        }
        let filterText = searchText.trimmingCharacters(in: .whitespaces)
        if !filterText.isEmpty {
            return emptyState(icon: "magnifyingglass", title: "没有找到「\(filterText)」",
                              hint: "试试其他关键词，或清除搜索。", actionTitle: "清除搜索") {
                searchText = ""
                Task { await loadPage(0, resetScroll: true) }
            }
        }
        if statusFilter != "all" || typeFilter != "all" || showMissingOnly {
            return emptyState(icon: "line.3.horizontal.decrease.circle", title: "没有符合条件的内容",
                              hint: "调整筛选条件，或查看全部作品。", actionTitle: "查看全部") {
                Task { await resetFilters() }
            }
        }
        return emptyState(icon: "folder", title: "媒体库还没有内容",
                          hint: "重新扫描来源目录后，作品会显示在这里。", actionTitle: "重新扫描") {
            Task { await startScan() }
        }
    }

    private func emptyState(icon: String, title: String, hint: String,
                            actionTitle: String? = nil,
                            action: @escaping () -> Void) -> some View {
        VStack(spacing: 10) {
            Image(systemName: icon)
                .font(.system(size: 28))
                .foregroundStyle(Theme.faint)
            Text(title)
                .font(.system(size: Tokens.section, weight: .semibold))
                .foregroundStyle(Theme.text)
                .multilineTextAlignment(.center)
            Text(hint)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
                .multilineTextAlignment(.center)
                .frame(maxWidth: 420)
            if let actionTitle {
                Button(actionTitle, action: action)
                    .buttonStyle(SecondaryButtonStyle())
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 64)
    }

    private func card(_ row: CatalogRow) -> some View {
        let title = row.displayTitle(inSeries: seriesGroup != nil)
        let inSeries = seriesGroup != nil
        let cardWidth: CGFloat = inSeries ? 220 : 170
        let coverHeight: CGFloat = inSeries ? 124 : 255
        let poster = posterPath(row, inSeries: inSeries)
        let group = seriesGroup == nil && (!isMovie(row) || row.count > 1) ? row.group : nil
        let actionText = isMovie(row) ? "选择版本" : "选集"
        let pending = row.kind == "unknown" || row.state == "unmatched" || row.state == "ambiguous"
        let failed = row.state == "failed"
        let missing = row.missing
        let hasPoster = !poster.isEmpty

        return VStack(alignment: .leading, spacing: 0) {
            Button {
                if missing { return }
                if let group {
                    libraryOffset = offset
                    libraryStatus = statusFilter
                    libraryType = typeFilter
                    librarySearch = searchText
                    seriesGroup = group
                    seriesTitle = title + " · " + actionText
                    Task { await loadPage(0, resetScroll: true) }
                } else {
                    PlayerLauncher.shared.play(itemId: row.node.itemId, startSeconds: nil,
                                               hintTitle: title)
                }
            } label: {
                ZStack {
                    if hasPoster {
                        PosterImage(path: poster, title: title)
                    } else {
                        Palette.gradient(for: "\(row.asset)-\(title)")
                        VStack(spacing: 5) {
                            Image(systemName: pending ? "questionmark.circle" : "photo")
                                .font(.system(size: 26))
                                .foregroundStyle(Color.white.opacity(0.35))
                            Text(pending ? "待匹配" : "暂无海报")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Color.white.opacity(0.55))
                        }
                    }
                }
                .frame(width: cardWidth, height: coverHeight)
                .clipShape(RoundedRectangle(cornerRadius: Theme.radiusPoster))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(missing)
            .opacity(missing ? 0.55 : 1)
            .overlay(alignment: .bottomLeading) {
                if inSeries {
                    Text(row.node.name)
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.onImageSecondary)
                        .lineLimit(2)
                        .padding(6)
                        .frame(width: cardWidth, alignment: .leading)
                        .background(LinearGradient(colors: [.clear, Color.black.opacity(0.72)],
                                                   startPoint: .top, endPoint: .bottom))
                        .allowsHitTesting(false)
                }
            }
            .overlay(alignment: .topTrailing) {
                Menu {
                    Button("匹配影片") {
                        matchRequest = MatchRequest(row: row, postersOnly: false)
                    }
                    Button(row.posterLocked ? "更换或解锁海报" : "更换海报") {
                        matchRequest = MatchRequest(row: row, postersOnly: true)
                    }
                    if group == nil {
                        Button("本地修正") {
                            correctRequest = CorrectMatchRequest(row: row)
                        }
                    }
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.onImageText)
                        .frame(width: 26, height: 26)
                        .background(Theme.onImageBadgeBg, in: Circle())
                }
                .menuStyle(.borderlessButton)
                .fixedSize()
                .padding(6)
                .help("管理")
            }
            .contextMenu {
                Button("匹配影片") { matchRequest = MatchRequest(row: row, postersOnly: false) }
                Button(row.posterLocked ? "更换或解锁海报" : "更换海报") {
                    matchRequest = MatchRequest(row: row, postersOnly: true)
                }
                if group == nil {
                    Button("本地修正") { correctRequest = CorrectMatchRequest(row: row) }
                }
            }

            Text(title)
                .font(.system(size: Tokens.card, weight: .semibold))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .padding(.top, 9)
                .help(title)

            let meta = metaParts(row, group: group, inSeries: inSeries)
            HStack(spacing: 4) {
                Text(meta.text)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
                    .lineLimit(2)
                    .help(failed && !row.message.isEmpty ? row.message : meta.text)
                if row.locked || row.posterLocked {
                    Image(systemName: "lock.fill")
                        .font(.system(size: 9))
                        .foregroundStyle(Theme.faint)
                        .help(row.locked && row.posterLocked ? "匹配和海报已锁定"
                              : row.locked ? "匹配已锁定" : "海报已锁定")
                }
            }
            .padding(.top, 4)
        }
        .frame(width: cardWidth, alignment: .leading)
    }

    private func metaParts(_ row: CatalogRow, group: String?, inSeries: Bool) -> (text: String, missing: Bool) {
        var parts: [String] = []
        if let year = row.year { parts.append("\(year)") }
        if inSeries {
            if let episode = row.episode {
                parts.append(row.season.map { String(format: "S%02d E%02d", $0, episode) }
                             ?? "第 \(episode) 集")
            }
        } else if let group {
            parts.append(isMovie(row) ? "\(row.count) 个版本" : "\(row.count) 集")
        }
        if row.missing { parts.append("文件缺失") }
        let status: String? = row.state == "failed" ? "刮削失败"
            : (row.kind == "unknown" || row.state == "unmatched" || row.state == "ambiguous")
                ? "待匹配"
                : (row.poster.isEmpty ? "缺海报" : nil)
        if let status { parts.append(status) }
        return (parts.joined(separator: " · "), row.missing)
    }

    private var renameSheet: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("重命名媒体库")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            InputField(placeholder: libraryName, text: $renameText)
            Text("只改这台设备上的显示名，不影响网盘或其它设备。")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.faint)
            HStack {
                Button("恢复原名") {
                    state.settings.catalogAliases.removeValue(forKey: "catalog:\(libraryId)")
                    state.settings.save()
                    libraryName = loadedName
                    renameOpen = false
                }
                .buttonStyle(.plain)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
                Spacer()
                Button("取消") { renameOpen = false }
                    .buttonStyle(SecondaryButtonStyle())
                Button("保存") {
                    let trimmed = renameText.trimmingCharacters(in: .whitespacesAndNewlines)
                    if trimmed.isEmpty {
                        state.settings.catalogAliases.removeValue(forKey: "catalog:\(libraryId)")
                    } else {
                        state.settings.catalogAliases["catalog:\(libraryId)"] = trimmed
                    }
                    state.settings.save()
                    renameOpen = false
                }
                .buttonStyle(PrimaryButtonStyle())
            }
        }
        .padding(20)
        .frame(width: 400)
        .background(Theme.surface)
    }

    @State private var loadedName = ""

    // MARK: - 数据

    private func rootLabel(_ node: CatalogNode) -> String {
        let account = state.settings.sources.first { $0.id == node.source }?.name ?? node.source
        return node.itemId == "\(node.source):root"
            ? "\(account) / 根目录" : "\(account) / \(node.name)"
    }

    private func isMovie(_ row: CatalogRow) -> Bool { row.kind == "movie" }

    private func posterPath(_ row: CatalogRow, inSeries: Bool) -> String {
        let raw: String
        if inSeries, let still = row.details?.still, !still.isEmpty {
            raw = still
        } else if inSeries,
                  let object = row.details?.stillObject?.objectId, !object.isEmpty {
            raw = "syncobj:\(object)"
        } else if let object = row.details?.posterObject?.objectId, !object.isEmpty {
            raw = row.poster.isEmpty ? "syncobj:\(object)" : row.poster
        } else {
            raw = row.poster
        }
        guard !raw.isEmpty else { return "" }
        if raw.hasPrefix("/") || raw.hasPrefix("file://") || raw.hasPrefix("http://")
            || raw.hasPrefix("https://") { return raw }
        if raw.hasPrefix("catalog/") || raw.hasPrefix("catalogb/")
            || raw.hasPrefix("catalog-still/") {
            return "\(row.node.source):\(raw)"
        }
        if raw.hasPrefix("syncobj:") {
            return raw
        }
        // 相对数据目录的缓存路径：拼到 Application Support 下。
        if raw.hasPrefix("scrape-cache/") {
            return AppSettings.directory.appendingPathComponent(raw).path
        }
        return raw
    }

    private func reloadLibrary(resetList: Bool) async {
        do {
            let home = try await MacCatalogClient.home(state: state)
            guard let library = home.libraries.first(where: { $0.id == libraryId }) else {
                homeError = "媒体库不可用，请检查来源账号"
                return
            }
            libraryName = library.name
            loadedName = library.name
            roots = library.roots
            homeMode = library.mode == "home"
            loadedHome = true
            homeError = nil
            if resetList {
                offset = 0
                items = []
                counts = nil
                await loadPage(0, resetScroll: true)
            } else {
                await loadPage(offset, resetScroll: false)
            }
        } catch {
            homeError = error.localizedDescription
            loadedHome = true
        }
    }

    private func loadPage(_ newOffset: Int, resetScroll: Bool) async {
        generation += 1
        let token = generation
        loading = true
        loadError = nil
        defer { if token == generation { loading = false } }
        do {
            let result = try await MacCatalogClient.list(
                state: state, id: libraryId,
                kind: currentType, status: currentStatus,
                search: currentSearch.trimmingCharacters(in: .whitespaces),
                group: seriesGroup, offset: max(0, newOffset), limit: 60)
            guard token == generation, !Task.isCancelled else { return }
            if let counts = result.counts { self.counts = counts }
            offset = max(0, newOffset)
            let rows = showMissingOnly ? result.items.filter(\.missing) : result.items
            items = rows
            more = result.more
            let stubs = rows.filter {
                !$0.missing && $0.details?.stub == true && stubPulled.insert($0.asset).inserted
            }.prefix(12).map(\.asset)
            if !stubs.isEmpty {
                Task { await pullStubs(Array(stubs), token: token) }
            }
        } catch {
            guard token == generation else { return }
            loadError = error.localizedDescription
            if newOffset == 0 { items = [] }
        }
    }

    private func pullStubs(_ assets: [Int64], token: Int) async {
        var changed = false
        for asset in assets {
            if Task.isCancelled || token != generation { return }
            do {
                _ = try await MacCatalogClient.readWork(state: state, id: libraryId, asset: asset)
                changed = true
            } catch {
                stubPulled.remove(asset)
            }
        }
        if changed && token == generation {
            await loadPage(offset, resetScroll: false)
        }
    }

    private func pollStatusLoop() async {
        while !Task.isCancelled {
            do {
                let info = try await MacCatalogClient.status(state: state, id: libraryId)
                guard !Task.isCancelled else { return }
                scanError = nil
                let reload = (info.running && info.scraped != lastScraped) || (wasRunning && !info.running)
                if wasRunning && !info.running {
                    reloadLibrarySoon()
                    SyncAutoRunner.scheduleLocalChange(state: state)
                }
                wasRunning = info.running
                lastScraped = info.running ? info.scraped : -1
                scan = info
                if reload && loadedHome {
                    await loadPage(offset, resetScroll: false)
                }
            } catch {
                scanError = error.localizedDescription
            }
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
    }

    private func reloadLibrarySoon() {
        Task { await reloadLibrary(resetList: false) }
    }

    private func startScan() async {
        do {
            _ = try await MacCatalogClient.scan(state: state, id: libraryId)
            scan = try await MacCatalogClient.status(state: state, id: libraryId)
            await loadPage(offset, resetScroll: false)
        } catch {
            scanError = error.localizedDescription
        }
    }

    private func cancelScan() async {
        do {
            scan = try await MacCatalogClient.cancel(state: state, id: libraryId)
        } catch {
            scanError = error.localizedDescription
        }
    }

    private func exitSeries() {
        seriesGroup = nil
        seriesTitle = ""
        statusFilter = libraryStatus
        typeFilter = libraryType
        searchText = librarySearch
        Task { await loadPage(libraryOffset, resetScroll: false) }
    }

    private func exitSeriesIfNeeded() {
        if seriesGroup != nil {
            seriesGroup = nil
            seriesTitle = ""
            statusFilter = libraryStatus
            typeFilter = libraryType
            searchText = librarySearch
        }
    }

    private func resetFilters() async {
        statusFilter = "all"
        typeFilter = "all"
        showMissingOnly = false
        searchText = ""
        await loadPage(0, resetScroll: true)
    }

    private func openBindPicker() {
        directoryPicker = DirectoryPickerRequest(
            title: "选择要绑定的来源目录", onlySource: nil,
            onPick: { node in
                Task {
                    do {
                        try await MacCatalogClient.bind(state: state, id: libraryId, node: node)
                        await reloadLibrary(resetList: false)
                    } catch {
                        homeError = error.localizedDescription
                    }
                }
            })
    }

    private func unbind(_ node: CatalogNode) async {
        do {
            try await MacCatalogClient.unbind(state: state, id: libraryId, node: node)
            pendingUnbind = nil
            await reloadLibrary(resetList: true)
        } catch {
            pendingUnbind = nil
            homeError = error.localizedDescription
        }
    }

    private func removeLibrary() async {
        guard !busyRemoving else { return }
        busyRemoving = true
        defer { busyRemoving = false }
        do {
            try await MacCatalogClient.remove(state: state, id: libraryId)
            onRemoved()
        } catch {
            homeError = error.localizedDescription
        }
    }

    private func openMatch(_ row: CatalogRow, postersOnly: Bool) {
        matchRequest = MatchRequest(row: row, postersOnly: postersOnly)
    }
}

private struct MatchRequest: Identifiable {
    let id = UUID()
    let row: CatalogRow
    let postersOnly: Bool
}

private struct CorrectMatchRequest: Identifiable {
    let id = UUID()
    let row: CatalogRow
}

/// 本地修正（不联网）：改片名 / 类型 / TMDB ID（仅本库分组）或恢复自动识别。
private struct CatalogCorrectMatchSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let libraryId: Int64
    let row: CatalogRow
    let onDone: () -> Void

    @State private var name: String
    @State private var kindIndex: Int
    @State private var tmdbText: String
    @State private var busy = false
    @State private var errorText: String?

    private static let kinds = ["movie", "tv", "home", "unknown"]
    private static let labels = ["电影", "剧集", "家庭视频", "未识别"]

    init(libraryId: Int64, row: CatalogRow, onDone: @escaping () -> Void) {
        self.libraryId = libraryId
        self.row = row
        self.onDone = onDone
        _name = State(initialValue: row.title)
        _kindIndex = State(initialValue: Self.kinds.firstIndex(of: row.kind) ?? 0)
        _tmdbText = State(initialValue: row.tmdb.map(String.init) ?? "")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("本地修正")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text("原始文件")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
            Text(row.node.name)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
                .lineLimit(2)
            FieldLabel(text: "片名")
            InputField(placeholder: row.node.name, text: $name)
            FieldLabel(text: "内容类型")
            Picker("", selection: $kindIndex) {
                ForEach(Self.labels.indices, id: \.self) { index in
                    Text(Self.labels[index]).tag(index)
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
            .onChange(of: kindIndex) { value in
                if value > 1 { tmdbText = "" }
            }
            FieldLabel(text: "TMDB ID（可选，仅用于本库分组，不联网）")
            InputField(placeholder: "留空不指定", text: $tmdbText)
                .disabled(kindIndex > 1)
            Text("只修改本库的这个文件，不改网盘文件名。")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.faint)
            if let errorText {
                Text(errorText)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
            }
            HStack(spacing: 8) {
                if row.locked {
                    Button("恢复自动识别") { Task { await save(unlock: true) } }
                        .buttonStyle(SecondaryButtonStyle())
                }
                Spacer()
                Button("取消") { dismiss() }
                    .buttonStyle(SecondaryButtonStyle())
                Button("保存并锁定") { Task { await save(unlock: false) } }
                    .buttonStyle(PrimaryButtonStyle())
            }
            .disabled(busy)
        }
        .padding(20)
        .frame(width: 560)
        .background(Theme.surface)
    }

    private func save(unlock: Bool) async {
        guard !busy else { return }
        busy = true
        errorText = nil
        defer { busy = false }
        var tmdb: Int64?
        if !unlock, !tmdbText.trimmingCharacters(in: .whitespaces).isEmpty {
            guard let parsed = Int64(tmdbText.trimmingCharacters(in: .whitespaces)), parsed > 0 else {
                errorText = "TMDB ID 必须是正整数"
                return
            }
            tmdb = parsed
        }
        do {
            if unlock {
                try await MacCatalogClient.unlock(state: state, id: libraryId,
                                                 asset: row.asset, revision: row.revision)
            } else {
                try await MacCatalogClient.match(
                    state: state, id: libraryId, asset: row.asset, revision: row.revision,
                    name: name.trimmingCharacters(in: .whitespaces),
                    kind: Self.kinds[kindIndex], tmdb: tmdb)
            }
            onDone()
            dismiss()
        } catch {
            errorText = error.localizedDescription
        }
    }
}
