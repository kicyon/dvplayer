import SwiftUI
import AppKit
import DvCore

private struct CatalogPreviewThumb: View {
    @EnvironmentObject private var state: AppState
    let libraryId: Int64
    let asset: Int64
    let path: String
    var width: CGFloat = 64
    var height: CGFloat = 96

    @State private var image: NSImage?
    @State private var failed = false

    var body: some View {
        ZStack {
            Palette.gradient(for: path.isEmpty ? "thumb" : path)
            if let image {
                Image(nsImage: image)
                    .resizable()
                    .scaledToFill()
            } else {
                Image(systemName: failed ? "photo.badge.exclamationmark" : "photo")
                    .font(.system(size: 18))
                    .foregroundStyle(Theme.onImageSecondary)
            }
        }
        .frame(width: width, height: height)
        .clipShape(RoundedRectangle(cornerRadius: Theme.radiusBadge))
        .task(id: path) {
            image = nil
            failed = false
            guard !path.isEmpty else { failed = true; return }
            do {
                let local = try await MacCatalogClient.preview(
                    state: state, id: libraryId, path: path, asset: asset)
                guard !Task.isCancelled else { return }
                if let loaded = NSImage(contentsOfFile: local) {
                    image = loaded
                } else {
                    failed = true
                }
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
    }
}

/// 手动匹配 / 更换海报对话框：片名、年份、TMDB ID、类型、候选选择、
/// 应用到所有版本 / 整部剧、锁定匹配 / 海报解锁。
struct CatalogMatchSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let libraryId: Int64
    let row: CatalogRow
    let postersOnly: Bool
    let onApplied: () -> Void

    @State private var name: String
    @State private var year: String
    @State private var code: String
    @State private var kindIndex: Int
    @State private var showOptions = false
    @State private var candidates: [TmdbCandidate] = []
    @State private var posters: [PosterCandidate] = []
    @State private var chosenTmdb: Int64?
    @State private var chosenPosterPath: String?
    @State private var searched = false
    @State private var busy = false
    @State private var statusText: String
    @State private var statusError = false
    @State private var generation = 0
    @State private var wholeGroup = true
    @State private var lockMatch = true
    @State private var artwork = true
    @State private var retryVisible = false

    init(libraryId: Int64, row: CatalogRow, postersOnly: Bool,
         onApplied: @escaping () -> Void) {
        self.libraryId = libraryId
        self.row = row
        self.postersOnly = postersOnly
        self.onApplied = onApplied
        _name = State(initialValue: row.title.isEmpty ? row.node.name : row.title)
        _year = State(initialValue: row.year.map(String.init) ?? "")
        _code = State(initialValue: row.matchedId.map(String.init) ?? "")
        _kindIndex = State(initialValue: row.kind == "tv" ? 1 : 0)
        _statusText = State(initialValue: postersOnly
            ? "输入 TMDB ID 后查询海报。"
            : "输入片名搜索，或直接在搜索选项中填写 TMDB ID。")
    }

    private var multiple: Bool { row.count > 1 }
    private var kind: String { kindIndex == 1 ? "tv" : "movie" }

    var body: some View {
        VStack(spacing: 0) {
            header
            Rectangle().fill(Theme.line).frame(height: 1)
            fileBlock
                .padding(.horizontal, 24)
                .padding(.top, 12)
            searchRow
                .padding(.horizontal, 24)
                .padding(.top, 12)
            if !postersOnly && showOptions {
                optionsRow
                    .padding(.horizontal, 24)
                    .padding(.top, 8)
            }
            statusRow
                .padding(.horizontal, 24)
                .padding(.top, 12)
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    if !searched && !busy {
                        emptyState("搜索并选择匹配的作品",
                                   postersOnly ? "输入 TMDB ID 后查询海报。" : "输入片名、年份或 TMDB ID 后搜索。")
                    } else if postersOnly {
                        posterResults
                    } else {
                        candidateResults
                    }
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 8)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            Rectangle().fill(Theme.line).frame(height: 1)
            footer
                .padding(.horizontal, 24)
                .padding(.vertical, 12)
        }
        .frame(width: 760, height: 760)
        .background(Theme.surface)
        .task {
            if postersOnly, let matched = row.matchedId {
                code = String(matched)
                await search()
            }
        }
        .onChange(of: name) { _ in resetSelection() }
        .onChange(of: year) { _ in resetSelection() }
        .onChange(of: code) { _ in resetSelection() }
        .onChange(of: kindIndex) { _ in resetSelection() }
    }

    private var header: some View {
        HStack {
            Text(postersOnly ? "更换海报" : "匹配影片")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Spacer()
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
        .padding(.horizontal, 24)
        .padding(.vertical, 14)
    }

    private var fileBlock: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("原始文件")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
            HStack(spacing: 8) {
                Text(row.node.name)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
                    .lineLimit(2)
                Spacer(minLength: 8)
                Button {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(row.node.name, forType: .string)
                } label: {
                    Image(systemName: "doc.on.doc")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 28, height: 28)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("复制文件名")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var searchRow: some View {
        HStack(spacing: 8) {
            SearchField(placeholder: postersOnly ? "TMDB ID" : "搜索片名或关键词",
                        text: postersOnly ? $code : $name, width: postersOnly ? 170 : nil)
            if !postersOnly {
                Button("搜索") { Task { await search() } }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(busy)
                Button {
                    showOptions.toggle()
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "line.3.horizontal.decrease.circle")
                            .font(.system(size: 12))
                        Text("搜索选项")
                            .font(.system(size: Tokens.caption))
                        Image(systemName: showOptions ? "chevron.up" : "chevron.down")
                            .font(.system(size: 8, weight: .semibold))
                    }
                    .foregroundStyle(Theme.muted)
                    .padding(.horizontal, 10)
                    .frame(height: Tokens.inputHeight)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                        .stroke(Theme.line, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .help("年份、类型和 TMDB ID")
            } else {
                Button("查询海报") { Task { await search() } }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(busy)
            }
        }
    }

    private var optionsRow: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                VStack(alignment: .leading, spacing: 4) {
                    FieldLabel(text: "年份")
                    InputField(placeholder: "2024", text: $year)
                        .frame(width: 82)
                }
                VStack(alignment: .leading, spacing: 4) {
                    FieldLabel(text: "TMDB ID")
                    InputField(placeholder: "可选", text: $code)
                        .frame(width: 140)
                }
                VStack(alignment: .leading, spacing: 4) {
                    FieldLabel(text: "类型")
                    ThemedMenu(
                        options: [
                            ThemedMenuOption(value: 0, label: "电影"),
                            ThemedMenuOption(value: 1, label: "剧集"),
                        ],
                        selection: $kindIndex,
                        width: 110)
                }
                Spacer()
            }
            Text("填写 TMDB ID 会优先按作品 ID 查询。")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.faint)
        }
        .padding(12)
        .background(Theme.surfaceHover.opacity(0.45),
                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
    }

    private var statusRow: some View {
        HStack(spacing: 8) {
            Text(statusText)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(statusError ? Theme.danger : Theme.muted)
                .lineLimit(2)
            Spacer()
            if retryVisible {
                Button("重新搜索") { Task { await search() } }
                    .buttonStyle(SecondaryButtonStyle())
            }
        }
    }

    @ViewBuilder
    private var candidateResults: some View {
        if candidates.isEmpty {
            emptyState("没有找到匹配结果", "试试调整片名、年份，或在搜索选项中填写 TMDB ID。")
        } else {
            ForEach(candidates) { candidate in
                let selected = chosenTmdb == candidate.id
                Button {
                    chosenTmdb = candidate.id
                    chosenPosterPath = candidate.posterPath
                    resetApplyState()
                } label: {
                    HStack(alignment: .top, spacing: 14) {
                        CatalogPreviewThumb(libraryId: libraryId, asset: row.asset,
                                            path: candidate.posterPath ?? "")
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 8) {
                                Text(candidate.title ?? "未命名")
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                                if selected {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(Theme.accentInk)
                                }
                            }
                            if let original = candidate.originalTitle, !original.isEmpty {
                                Text(original)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.muted)
                                    .lineLimit(1)
                            }
                            let metaParts = [
                                candidate.year.map(String.init),
                                candidate.rating.map { String(format: "%.1f 分", $0) },
                                "TMDB \(candidate.id)",
                            ].compactMap { $0 }
                            Text(metaParts.joined(separator: " · "))
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.muted)
                            if let overview = candidate.overview, !overview.isEmpty {
                                Text(overview)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.muted)
                                    .lineLimit(2)
                                    .help(overview)
                            }
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(12)
                    .background(selected ? Theme.accentSoft.opacity(0.5) : Theme.surfaceHover.opacity(0.4),
                                in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                        .stroke(selected ? Theme.accent : Theme.hairline, lineWidth: selected ? 1.5 : 1))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
    }

    @ViewBuilder
    private var posterResults: some View {
        if posters.isEmpty {
            emptyState("没有找到海报", "换个 TMDB ID 或稍后重试。")
        } else {
            ForEach(posters) { poster in
                let selected = chosenPosterPath == poster.path
                Button {
                    chosenPosterPath = poster.path
                    if let parsed = Int64(code.trimmingCharacters(in: .whitespaces)), parsed > 0 {
                        chosenTmdb = parsed
                    } else {
                        chosenTmdb = row.matchedId
                    }
                    resetApplyState()
                } label: {
                    HStack(alignment: .top, spacing: 14) {
                        CatalogPreviewThumb(libraryId: libraryId, asset: row.asset, path: poster.path)
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 8) {
                                Text(languageName(poster.language))
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundStyle(Theme.text)
                                if selected {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(Theme.accentInk)
                                }
                            }
                            Text("\(poster.width ?? 0) × \(poster.height ?? 0) px")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.muted)
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(12)
                    .background(selected ? Theme.accentSoft.opacity(0.5) : Theme.surfaceHover.opacity(0.4),
                                in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                        .stroke(selected ? Theme.accent : Theme.hairline, lineWidth: selected ? 1.5 : 1))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func emptyState(_ title: String, _ hint: String) -> some View {
        VStack(spacing: 8) {
            Image(systemName: statusError ? "exclamationmark.triangle" : "magnifyingglass")
                .font(.system(size: 24))
                .foregroundStyle(statusError ? Theme.danger : Theme.faint)
            Text(title)
                .font(.system(size: Tokens.card, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text(hint)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
                .multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 28)
    }

    private var footer: some View {
        VStack(alignment: .leading, spacing: 8) {
            if multiple {
                Toggle(kindIndex == 1 ? "应用到整部剧" : "应用到所有版本", isOn: $wholeGroup)
                    .toggleStyle(ThemedCheckbox())
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.text)
            }
            if !postersOnly {
                HStack(spacing: 14) {
                    Toggle("锁定匹配结果", isOn: $lockMatch)
                        .toggleStyle(ThemedCheckbox())
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.text)
                    Toggle("同时更新海报和背景图", isOn: $artwork)
                        .toggleStyle(ThemedCheckbox())
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.text)
                }
            }
            HStack(spacing: 8) {
                if postersOnly && row.posterLocked {
                    Button("解除海报锁定") { Task { await apply(unlock: true) } }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(busy)
                }
                Spacer()
                Button("取消") { dismiss() }
                    .buttonStyle(SecondaryButtonStyle())
                Button(postersOnly ? "使用并锁定海报" : "确认匹配") {
                    Task { await apply(unlock: false) }
                }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(busy || (postersOnly ? chosenPosterPath == nil : chosenTmdb == nil))
            }
        }
    }

    private func languageName(_ code: String?) -> String {
        switch code?.lowercased() ?? "" {
        case "zh": return "中文"
        case "en": return "英语"
        case "ja": return "日语"
        case "": return "无语言标记"
        case let other: return other
        }
    }

    private func resetSelection() {
        generation += 1
        candidates = []
        posters = []
        chosenTmdb = nil
        chosenPosterPath = nil
        searched = false
        retryVisible = false
        statusError = false
        statusText = postersOnly ? "输入 TMDB ID 后查询海报。" : "输入片名搜索，或直接在搜索选项中填写 TMDB ID。"
    }

    private func resetApplyState() {
        statusError = false
        statusText = postersOnly ? "已选择海报" : "已选择匹配作品"
    }

    private func search() async {
        guard !busy else { return }
        generation += 1
        let token = generation
        let codeText = code.trimmingCharacters(in: .whitespaces)
        var enteredTmdb: Int64?
        if !codeText.isEmpty {
            guard let parsed = Int64(codeText), parsed > 0 else {
                statusError = true
                statusText = "TMDB ID 必须是正整数"
                return
            }
            enteredTmdb = parsed
        }
        if postersOnly && enteredTmdb == nil && row.matchedId == nil {
            statusError = true
            statusText = "请先匹配作品，或填写 TMDB ID"
            return
        }
        if !postersOnly && enteredTmdb == nil && name.trimmingCharacters(in: .whitespaces).isEmpty {
            statusError = true
            statusText = "请输入片名或 TMDB ID"
            return
        }
        busy = true
        retryVisible = false
        statusError = false
        statusText = "正在搜索 TMDB…"
        defer { if token == generation { busy = false } }
        do {
            if postersOnly {
                let tmdb = enteredTmdb ?? row.matchedId ?? 0
                let rows = try await MacCatalogClient.posters(
                    state: state, id: libraryId, asset: row.asset, kind: kind, tmdb: tmdb)
                guard token == generation else { return }
                chosenTmdb = tmdb
                chosenPosterPath = nil
                posters = rows
                candidates = []
                searched = true
                statusError = false
                statusText = "匹配结果 · \(rows.count) 项"
            } else {
                let rows = try await MacCatalogClient.searchTmdb(
                    state: state, id: libraryId, asset: row.asset, kind: kind,
                    title: name.trimmingCharacters(in: .whitespacesAndNewlines),
                    year: year.trimmingCharacters(in: .whitespaces).isEmpty
                        ? nil : Int(year.trimmingCharacters(in: .whitespaces)),
                    tmdb: enteredTmdb)
                guard token == generation else { return }
                chosenTmdb = nil
                chosenPosterPath = nil
                candidates = rows
                posters = []
                searched = true
                statusError = false
                statusText = "匹配结果 · \(rows.count) 项"
            }
        } catch {
            guard token == generation else { return }
            statusError = true
            statusText = error.localizedDescription
            retryVisible = true
            searched = true
            candidates = []
            posters = []
        }
    }

    private func apply(unlock: Bool) async {
        guard !busy else { return }
        if !unlock {
            if postersOnly {
                guard chosenPosterPath != nil else { return }
            } else {
                guard chosenTmdb != nil else { return }
            }
        }
        busy = true
        statusError = false
        defer { busy = false }
        do {
            if postersOnly {
                let tmdb = chosenTmdb
                    ?? Int64(code.trimmingCharacters(in: .whitespaces))
                    ?? row.matchedId ?? 0
                try await MacCatalogClient.applyPoster(
                    state: state, id: libraryId, asset: row.asset, revision: row.revision,
                    kind: kind, tmdb: tmdb, path: unlock ? nil : chosenPosterPath,
                    wholeGroup: multiple && wholeGroup)
            } else {
                guard let tmdb = chosenTmdb else { return }
                try await MacCatalogClient.applyMatch(
                    state: state, id: libraryId, asset: row.asset, revision: row.revision,
                    kind: kind, tmdb: tmdb, artwork: artwork,
                    lockMatch: lockMatch, wholeGroup: multiple && wholeGroup)
            }
            onApplied()
            dismiss()
        } catch {
            statusError = true
            statusText = error.localizedDescription
        }
    }
}
