import SwiftUI
import DvCore

/// 库 / 季 / 目录的网格视图：类别、排序、风格筛选 + 海报网格。
struct BrowseView: View {
    let scopeId: String
    let title: String
    var isLibrary: Bool = true
    let onBack: () -> Void
    let onOpen: (String) -> Void
    /// 目录卡片：有回调时进下一层；没有时保持旧行为（当普通条目打开）。
    var onOpenFolder: ((MediaItem) -> Void)?
    /// 详情页关掉后 +1：重新拉一遍已加载的页（观看进度、收藏状态会变），
    /// 但不重置分类 / 排序 / 分页和滚动位置。
    var refreshToken: Int = 0

    @EnvironmentObject private var state: AppState

    @State private var items: [MediaItem] = []
    @State private var total = 0
    /// 还能继续翻页：以核心的 hasMore 为准（自定义源可能没有总数）。
    @State private var hasMore = false
    @State private var page = 1
    @State private var loading = false
    @State private var category = "全部"
    @State private var sort = "added"
    @State private var descending = true
    @State private var genres: [Genre] = []
    @State private var genre: String?
    /// 列表请求的世代号：切排序 / 分类后，旧请求晚到的结果不能落到界面上。
    @State private var loadVersion = 0
    /// 上次第一页实际条数：从详情回来刷新时按它替换，第一页变短不留旧尾巴。
    @State private var firstPageCount = 0

    private let pageSize = 60

    init(library: MediaLibrary, onBack: @escaping () -> Void,
         onOpen: @escaping (String) -> Void,
         onOpenFolder: ((MediaItem) -> Void)? = nil) {
        scopeId = library.id
        title = MediaText.clean(library.title)
        isLibrary = true
        self.onBack = onBack
        self.onOpen = onOpen
        self.onOpenFolder = onOpenFolder
    }

    init(scopeId: String, title: String, isLibrary: Bool,
         refreshToken: Int = 0,
         onBack: @escaping () -> Void, onOpen: @escaping (String) -> Void,
         onOpenFolder: ((MediaItem) -> Void)? = nil) {
        self.scopeId = scopeId
        self.title = title
        self.isLibrary = isLibrary
        self.refreshToken = refreshToken
        self.onBack = onBack
        self.onOpen = onOpen
        self.onOpenFolder = onOpenFolder
    }

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 160, maximum: 240), spacing: 16, alignment: .top)]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                // 网格叠层保留全局顶栏（源胶囊 / 刷新 / 右侧搜索同一条，
                // y 0–52）：返回钮和标题不能挤进顶栏带——收起态 ☰ 胶囊
                // （x 14–132，y 8–44）和源胶囊 / 刷新（x 144 起）都在这条带里，
                // 以前 header 从 y=12 起排，返回钮整个埋进胶囊玻璃里点不到。
                // 整行下移到顶栏（52）+ 首页行距 12 之下，顶栏带上的控件
                // 自然全部让开；展开态左缘 264 也照旧躲 224 面板。
                .padding(.top, Theme.topBarHeight + 12)

            controls
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 14)

            // 网格页要能看出「还能往下滚」，这里把纵向滚动条常显出来。
            PageScroll(showsScroller: true) {
                LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                    ForEach(items) { item in
                        // 库内 Grid 开「已看」角标。
                        PosterCard(item: item, width: 168, showsWatchedBadge: true) {
                            if item.kind == "folder", let onOpenFolder {
                                onOpenFolder(item)
                            } else {
                                onOpen(item.id)
                            }
                        }
                            .onAppear { autoLoadMore(after: item) }
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 18)
                .padding(.bottom, 20)

                if hasMore {
                    Button(loading ? "加载中…" : "加载更多") { Task { await load(reset: false) } }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(loading)
                        .padding(.bottom, 36)
                }
            }
            .overlay {
                if loading && items.isEmpty {
                    ProgressView().controlSize(.large)
                } else if !loading && items.isEmpty {
                    EmptyState(icon: "rectangle.on.rectangle.slash",
                               title: "没有内容",
                               hint: "换个类别看看")
                }
            }
        }
        .task(id: reloadKey) { await load(reset: true) }
        .onChange(of: refreshToken) { _ in
            Task { await refreshLoadedPages() }
        }
        // 截图巡检：`DVPLAYER_CAT=电影` 直接落到某个类别。
        .onAppear {
            if let cat = ProcessInfo.processInfo.environment["DVPLAYER_CAT"],
               !cat.isEmpty, cat != category {
                category = cat
            }
        }
    }

    private var reloadKey: String {
        "\(scopeId)|\(category)|\(genre ?? "")|\(sort)|\(descending)"
    }

    private var header: some View {
        HStack(spacing: 10) {
            Button(action: onBack) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))
                    // 裸 SF Symbol 的命中区只有字形那一小块：不加 contentShape
                    // 时整颗按钮几乎点不中（用户报「点返回没反应」即此）。
                    .contentShape(RoundedRectangle(cornerRadius: 9))
            }
            .buttonStyle(.plain)

            PageTitle(text: title, size: 21)

            Spacer(minLength: 0)
        }
    }

    private var controls: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                HStack(spacing: 2) {
                    ForEach(["全部", "剧集", "电影", "风格", "文件夹"], id: \.self) { name in
                        Button {
                            category = name
                            genre = nil
                        } label: {
                            Text(name)
                                .font(.system(size: 13.5))
                                .foregroundStyle(category == name ? Theme.accentInk : Theme.muted)
                                .padding(.horizontal, 15)
                                .padding(.vertical, 6)
                                .background(
                                    RoundedRectangle(cornerRadius: 9)
                                        .fill(category == name ? Theme.accentSoft : .clear)
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(2)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))

                Spacer()

                ThemedMenu(
                    options: [
                        ThemedMenuOption(value: "added", label: "添加日期"),
                        ThemedMenuOption(value: "name", label: "名称"),
                        ThemedMenuOption(value: "release", label: "发行日期"),
                        ThemedMenuOption(value: "rating", label: "评分"),
                    ],
                    selection: $sort,
                    width: 130)

                Button {
                    descending.toggle()
                } label: {
                    Image(systemName: descending ? "arrow.down" : "arrow.up")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 30, height: 28)
                        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))
                        .contentShape(RoundedRectangle(cornerRadius: 9))
                }
                .buttonStyle(.plain)

                if !items.isEmpty {
                    Caption(text: total > 0 ? "共 \(total) 条" : "已加载 \(items.count) 条")
                }
            }

            if category == "风格" && !genres.isEmpty {
                FlowChips(items: genres.map { ($0.id, $0.title) }, active: genre) { id in
                    genre = (genre == id) ? nil : id
                }
            }
        }
    }

    private var kinds: [String] {
        switch category {
        case "剧集": return ["tv", "series"]
        case "电影": return ["movie"]
        case "文件夹": return ["folder"]
        default: return []
        }
    }

    /// 从详情页回来：只重拉第一页并原地替换。筛选条件、分页和滚动位置都不动；
    /// 卡片 id 没变，ForEach 只更新进度这类字段，不会跳回顶部。
    ///
    /// 以前把已加载的每一页都重拉一遍：飞牛一页 1.3 秒，翻过 3 页就要等 4 秒。
    /// 更深页的进度晚一点刷新没关系，滚到那儿会重新取。
    private func refreshLoadedPages() async {
        guard let core = state.core, !items.isEmpty else { return }

        loadVersion &+= 1
        let version = loadVersion
        let query = ListQuery(kinds: kinds, genre: genre, sort: sort, descending: descending)
        loading = true
        defer {
            if version == loadVersion {
                loading = false
            }
        }

        do {
            let first = isLibrary
                ? try await core.items(scopeId, page: 1, pageSize: pageSize, query: query)
                : try await core.children(scopeId, page: 1, pageSize: pageSize, query: query)
            guard version == loadVersion else { return }

            // 第一页变短时只替换上次第一页那一段，多出来的旧尾巴一起删掉，
            // 否则旧第一页末尾的条目会留在列表里成幽灵卡。
            if items.count <= first.items.count {
                items = first.items
            } else {
                items.replaceSubrange(0..<min(firstPageCount, items.count),
                                      with: first.items)
            }
            firstPageCount = first.items.count
            total = first.total
            hasMore = first.more
        } catch {
            // 后台刷新失败就保持原样：返回详情不该弹错。
        }
    }

    /// 滚到「剩 6 条」就自动续页，不用等真的滚到最后一条（飞牛一页要 1 秒多）。
    private func autoLoadMore(after item: MediaItem) {
        guard !loading, hasMore,
              let index = items.firstIndex(where: { $0.id == item.id }),
              index >= items.count - 6 else { return }
        Task { await load(reset: false) }
    }

    private func load(reset: Bool) async {
        guard let core = state.core else { return }
        // 自动续页和「加载更多」按钮可能同时触发：已经在加载就不再拉一页。
        if !reset && loading { return }

        // 切排序 / 切分类时 .task(id:) 会重跑，但旧请求还不能取消；
        // 用世代号保证只有最后一次的结果能落到界面上。
        loadVersion &+= 1
        let version = loadVersion

        if reset {
            page = 1
            items = []
            hasMore = false
        }

        let pageToLoad = page
        loading = true
        defer {
            if version == loadVersion {
                loading = false
            }
        }

        if category == "风格" && genres.isEmpty {
            let loaded = (try? await core.genres(scopeId)) ?? []
            guard version == loadVersion else { return }
            genres = loaded
        }

        let query = ListQuery(kinds: kinds, genre: genre, sort: sort, descending: descending)
        do {
            let result = isLibrary
                ? try await core.items(scopeId, page: pageToLoad, pageSize: pageSize, query: query)
                : try await core.children(scopeId, page: pageToLoad, pageSize: pageSize, query: query)

            // 等待期间换了排序 / 分类：这一页属于旧条件，直接丢掉。
            guard version == loadVersion else { return }

            items = reset ? result.items : items + result.items
            if pageToLoad == 1 {
                firstPageCount = result.items.count
            }
            total = result.total
            hasMore = result.more
            page = pageToLoad + 1
        } catch {
            guard version == loadVersion else { return }
            if reset { items = [] }
            state.showToast("读取失败：\(error.localizedDescription)")
        }
    }
}

/// 一行会自动换行的标签（风格）。
struct FlowChips: View {
    let items: [(id: String, title: String)]
    let active: String?
    let onTap: (String) -> Void

    var body: some View {
        FlowLayout(spacing: 8) {
            ForEach(items, id: \.id) { item in
                Button {
                    onTap(item.id)
                } label: {
                    Text(item.title)
                        .font(.system(size: 13.5))
                        .foregroundStyle(active == item.id ? Theme.accentInk : Theme.muted)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(active == item.id ? Theme.accentSoft : Theme.surface,
                                    in: RoundedRectangle(cornerRadius: 9))
                }
                .buttonStyle(.plain)
            }
        }
    }
}

/// 最简的自动换行布局：macOS 13 没有自带 Layout，自己算行。
struct FlowLayout: Layout {
    var spacing: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 800
        var x: CGFloat = 0
        var y: CGFloat = 0
        var lineHeight: CGFloat = 0

        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x + size.width > width && x > 0 {
                x = 0
                y += lineHeight + spacing
                lineHeight = 0
            }
            x += size.width + spacing
            lineHeight = max(lineHeight, size.height)
        }

        return CGSize(width: width, height: y + lineHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize,
                       subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        var y = bounds.minY
        var lineHeight: CGFloat = 0

        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x + size.width > bounds.maxX && x > bounds.minX {
                x = bounds.minX
                y += lineHeight + spacing
                lineHeight = 0
            }
            view.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            lineHeight = max(lineHeight, size.height)
        }
    }
}
