import SwiftUI
import DvCore

/// 网盘媒体库的标准海报墙：复用现有海报卡比例与详情页，不把管理动作混进
/// 普通浏览；管理媒体库 / 刮削走右上角入口进入工作台。
struct CatalogBrowseView: View {
    @EnvironmentObject private var state: AppState
    let libraryId: Int64
    let title: String
    let onBack: () -> Void
    let onManage: () -> Void
    let onOpenDetail: (String) -> Void

    @State private var items: [MediaItem] = []
    @State private var offset = 0
    @State private var loading = false
    @State private var more = false
    @State private var errorText: String?
    @State private var statusText: String?
    @State private var scan = CatalogStatus()
    @State private var generation = 0
    @State private var lastRunning = false
    @State private var lastScraped = -1

    private var displayTitle: String {
        state.settings.catalogAlias(for: libraryId) ?? title
    }

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 160, maximum: 240), spacing: 16, alignment: .top)]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, Theme.topBarHeight + 12)

            statusArea
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 12)

            PageScroll(showsScroller: true) {
                VStack(alignment: .leading, spacing: 16) {
                    if items.isEmpty {
                        if loading {
                            ProgressView().controlSize(.large)
                                .frame(maxWidth: .infinity)
                                .padding(.top, 80)
                        } else if let errorText {
                            emptyState(icon: "exclamationmark.triangle", title: "媒体库读取失败",
                                       hint: errorText)
                        } else {
                            emptyState(icon: "rectangle.stack.badge.play", title: "这个库里还没有作品",
                                       hint: "重新扫描来源目录，或到「管理媒体库」检查来源账号。")
                        }
                    } else {
                        LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                            ForEach(items) { item in
                                PosterCard(item: item, width: 168, showsWatchedBadge: true) {
                                    onOpenDetail(item.id)
                                }
                            }
                        }
                        if more {
                            Button(loading ? "加载中…" : "加载更多") {
                                Task { await load(reset: false) }
                            }
                            .buttonStyle(SecondaryButtonStyle())
                            .disabled(loading)
                            .frame(maxWidth: .infinity)
                        }
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 18)
                .padding(.bottom, 40)
            }
        }
        .task(id: "\(libraryId)|\(state.catalogRevision)") {
            await load(reset: true)
        }
        .task(id: libraryId) {
            await pollStatus()
        }
    }

    private var header: some View {
        HStack(spacing: 10) {
            Button(action: onBack) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("返回")
            PageTitle(text: displayTitle, size: 21)
            Spacer(minLength: 8)
            Button("管理媒体库") { onManage() }
                .buttonStyle(SecondaryButtonStyle())
        }
    }

    @ViewBuilder
    private var statusArea: some View {
        VStack(alignment: .leading, spacing: 8) {
            if scan.running {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(scan.statusText())
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(2)
                    Spacer()
                    Button("停止") {
                        Task { await cancelScan() }
                    }
                    .buttonStyle(SecondaryButtonStyle())
                    .help("停止扫描或刮削")
                }
            } else if let statusText, !statusText.isEmpty {
                Text(statusText)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
                    .lineLimit(2)
            }
            if scan.running {
                ProgressView().progressViewStyle(.linear)
            }
        }
    }

    private func emptyState(icon: String, title: String, hint: String) -> some View {
        VStack(spacing: 10) {
            Image(systemName: icon)
                .font(.system(size: 28))
                .foregroundStyle(Theme.faint)
            Text(title)
                .font(.system(size: Tokens.section, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text(hint)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
                .multilineTextAlignment(.center)
                .frame(maxWidth: 420)
            Button("重新扫描") { Task { await startScan() } }
                .buttonStyle(SecondaryButtonStyle())
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 80)
    }

    private func load(reset: Bool) async {
        guard !loading || reset else { return }
        guard state.core != nil else {
            errorText = "共享核心未连接"
            return
        }
        generation += 1
        let token = generation
        loading = true
        if reset {
            offset = 0
            more = false
            errorText = nil
        }
        defer { if token == generation { loading = false } }
        do {
            let page = try await state.core!.discover(
                query: "", sources: [], libraries: ["catalog:\(libraryId)"],
                offset: reset ? 0 : offset, limit: 60)
            guard token == generation, !Task.isCancelled else { return }
            if reset { items = [] }
            let existing = Set(items.map(\.id))
            for item in page.items where !existing.contains(item.id) {
                items.append(item)
            }
            offset = (existing.isEmpty ? 0 : offset) + page.items.count
            more = page.more
            statusText = page.errors.isEmpty ? nil : page.errors.joined(separator: " · ")
            if page.items.isEmpty && page.errors.isEmpty && items.isEmpty {
                statusText = nil
            }
        } catch {
            guard token == generation else { return }
            errorText = error.localizedDescription
        }
    }

    private func pollStatus() async {
        while !Task.isCancelled {
            do {
                let info = try await MacCatalogClient.status(state: state, id: libraryId)
                guard !Task.isCancelled else { return }
                let wasRunning = scan.running
                scan = info
                if info.running {
                    lastRunning = true
                    lastScraped = info.scraped
                } else if lastRunning {
                    lastRunning = false
                    lastScraped = -1
                    await load(reset: true)
                    SyncAutoRunner.scheduleLocalChange(state: state)
                } else if wasRunning != info.running {
                    await load(reset: true)
                }
                if !info.running && !wasRunning { statusText = info.message.isEmpty ? nil : info.message }
            } catch {
                // 状态读取失败不应打断浏览；下一轮继续试。
            }
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
    }

    private func startScan() async {
        do {
            _ = try await MacCatalogClient.scan(state: state, id: libraryId)
            scan = try await MacCatalogClient.status(state: state, id: libraryId)
            await load(reset: true)
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func cancelScan() async {
        do {
            scan = try await MacCatalogClient.cancel(state: state, id: libraryId)
        } catch {
            statusText = error.localizedDescription
        }
    }
}
