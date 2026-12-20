import SwiftUI
import DvCore

private struct LibraryRuleDraft: Identifiable {
    let id = UUID()
    let node: CatalogNode
    var include = true
    var modeIndex = 0 // 0 = 继承上级
    var isPrivate = false
}

/// 创建网盘媒体库：名称、类型、联网刮削、多个来源目录、每目录的包含 / 排除 /
/// 识别类型 / 不联网规则、递归与拆库。提交后按分组真实调用 catalog `create` +
/// `scan`（initial），不修改网盘文件。
struct CatalogCreateSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let initialRoot: CatalogNode
    let selectedRoots: [CatalogNode]
    let autoScrape: Bool
    let onCreated: (Int64, String) -> Void

    @State private var name: String
    @State private var modeIndex = 0
    @State private var online: Bool
    @State private var roots: [CatalogNode]
    @State private var recursive = true
    @State private var split = false
    @State private var advancedOpen = false
    @State private var rules: [LibraryRuleDraft] = []
    @State private var rulesCursor: UInt64? = 0
    @State private var rulesLoading = false
    @State private var rulesLoaded = false
    @State private var rulesError: String?
    @State private var directoryPicker: DirectoryPickerRequest?
    @State private var busy = false
    @State private var errorText: String?

    private static let modes = ["auto", "movie", "tv", "anime", "home"]
    private static let modeLabels = ["自动识别", "电影", "电视剧", "动漫", "家庭视频（不联网）"]

    init(initialRoot: CatalogNode, selectedRoots: [CatalogNode], autoScrape: Bool,
         onCreated: @escaping (Int64, String) -> Void) {
        self.initialRoot = initialRoot
        self.selectedRoots = selectedRoots
        self.autoScrape = autoScrape
        self.onCreated = onCreated
        let initial = selectedRoots.isEmpty ? [initialRoot] : selectedRoots
        _roots = State(initialValue: initial)
        _name = State(initialValue: initialRoot.name)
        _online = State(initialValue: autoScrape)
    }

    private var selectedMode: String { Self.modes[modeIndex] }
    private var chosenName: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? initialRoot.name : trimmed
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            Rectangle().fill(Theme.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if autoScrape {
                        Text("先建立本地索引，再刮削海报。不修改网盘文件。")
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.muted)
                    }
                    FieldLabel(text: "媒体库名称")
                    InputField(placeholder: "媒体库名称", text: $name)
                        .disabled(split)

                    FieldLabel(text: "内容类型")
                    Picker("", selection: $modeIndex) {
                        ForEach(Self.modeLabels.indices, id: \.self) { index in
                            Text(Self.modeLabels[index]).tag(index)
                        }
                    }
                    .labelsHidden()
                    .pickerStyle(.menu)
                    .disabled(split)

                    Toggle("联网刮削（将片名、年份或作品 ID 发送到 TMDB）", isOn: $online)
                        .toggleStyle(DvSwitchStyle())
                        .font(.system(size: Tokens.control))
                        .foregroundStyle(Theme.text)
                        .disabled(modeIndex == 4)
                        .onChange(of: modeIndex) { _ in
                            if modeIndex == 4 { online = false }
                        }

                    FieldLabel(text: "来源目录")
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(roots) { node in
                            HStack(spacing: 8) {
                                Image(systemName: "folder")
                                    .font(.system(size: 12))
                                    .foregroundStyle(Theme.muted)
                                Text(rootLabel(node))
                                    .font(.system(size: Tokens.control))
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                                Spacer(minLength: 0)
                                if roots.count > 1 && node.raw != initialRoot.raw {
                                    Button("移除") {
                                        roots.removeAll { $0.raw == node.raw && $0.source == node.source }
                                    }
                                    .buttonStyle(.plain)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.muted)
                                }
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 7)
                            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                            .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                                .stroke(Theme.line, lineWidth: 1))
                        }
                    }
                    Button("添加其他目录") {
                        directoryPicker = DirectoryPickerRequest(
                            title: "选择来源目录", onlySource: nil,
                            onPick: { node in
                                if !roots.contains(where: { $0.source == node.source && $0.raw == node.raw }) {
                                    roots.append(node)
                                }
                            })
                    }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(split)

                    disclosure
                    if let errorText {
                        Text(errorText)
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.danger)
                    }
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 16)
            }
            Rectangle().fill(Theme.line).frame(height: 1)
            footer
        }
        .frame(width: 640, height: 620)
        .background(Theme.surface)
        .sheet(item: $directoryPicker) { request in
            CatalogDirectoryPicker(request: request).environmentObject(state)
        }
    }

    private var header: some View {
        HStack {
            Text("创建媒体库")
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

    private var disclosure: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button {
                advancedOpen.toggle()
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: advancedOpen ? "chevron.down" : "chevron.right")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                    Text("高级选项")
                        .font(.system(size: Tokens.control))
                        .foregroundStyle(Theme.text)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if advancedOpen {
                VStack(alignment: .leading, spacing: 8) {
                    Toggle("包含子目录", isOn: $recursive)
                        .toggleStyle(DvSwitchStyle())
                        .font(.system(size: Tokens.control))
                        .foregroundStyle(Theme.text)
                    Toggle("按选中的一级子目录分别建库", isOn: $split)
                        .toggleStyle(DvSwitchStyle())
                        .font(.system(size: Tokens.control))
                        .foregroundStyle(Theme.text)
                        .onChange(of: split) { value in
                            if value { loadRules(reset: true) }
                        }
                    Text("取消勾选可排除目录。拆库时仅为勾选项建库。")
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.faint)
                    if split {
                        rulesList
                        Button(rulesLoading ? "读取中…" : (rulesLoaded ? "继续读取子目录" : "选择子目录 / 设置识别规则")) {
                            loadRules(reset: !rulesLoaded)
                        }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(rulesLoading || rulesCursor == nil)
                        if let rulesError {
                            Text(rulesError)
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.danger)
                        }
                        if rulesLoaded && rules.isEmpty && rulesError == nil {
                            Text("此目录下没有子文件夹")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.faint)
                        }
                    }
                }
                .padding(12)
                .background(Theme.surfaceHover.opacity(0.45),
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            }
        }
    }

    private var rulesList: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach($rules) { $rule in
                HStack(spacing: 8) {
                    Toggle("", isOn: $rule.include)
                        .labelsHidden()
                        .toggleStyle(.checkbox)
                    Text(rule.node.name)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .help(rule.node.name)
                    Picker("", selection: $rule.modeIndex) {
                        Text("继承上级").tag(0)
                        ForEach(Self.modeLabels.indices, id: \.self) { index in
                            Text(Self.modeLabels[index]).tag(index + 1)
                        }
                    }
                    .labelsHidden()
                    .pickerStyle(.menu)
                    .frame(width: 136)
                    Toggle("不联网", isOn: $rule.isPrivate)
                        .toggleStyle(.checkbox)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                }
            }
        }
    }

    private var footer: some View {
        HStack(spacing: 8) {
            Spacer()
            Button("取消") { dismiss() }
                .buttonStyle(SecondaryButtonStyle())
            Button(busy ? "创建中…" : "创建并扫描") { Task { await create() } }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(busy)
        }
        .padding(16)
    }

    private func rootLabel(_ node: CatalogNode) -> String {
        let account = state.settings.sources.first { $0.id == node.source }?.name ?? node.source
        return node.itemId == "\(node.source):root"
            ? "\(account) / 根目录" : "\(account) / \(node.name)"
    }

    private func loadRules(reset: Bool) {
        guard !rulesLoading else { return }
        guard let cursor = reset ? UInt64(0) : rulesCursor else { return }
        rulesLoading = true
        rulesError = nil
        Task {
            do {
                let page = try await MacCatalogClient.page(
                    state: state, node: initialRoot, cursor: cursor, limit: 100, sort: "name")
                let folders = page.nodes.filter { $0.kind == "folder" }
                if reset { rules = [] }
                for folder in folders
                where !rules.contains(where: { $0.node.source == folder.source && $0.node.raw == folder.raw }) {
                    rules.append(LibraryRuleDraft(node: folder))
                }
                rulesCursor = page.next
                rulesLoaded = true
            } catch {
                rulesError = error.localizedDescription
            }
            rulesLoading = false
        }
    }

    private func create() async {
        guard !busy else { return }
        busy = true
        errorText = nil
        defer { busy = false }
        if split && (roots.count != 1 || rules.allSatisfy({ !$0.include })) {
            errorText = "拆库时请保留一个来源目录，并读取、勾选要建库的子目录。"
            return
        }
        let selected = selectedMode
        let allow = online && selected != "home"
        let mode = split ? selected : selected
        var overrides: [CatalogRule] = rules.map { rule in
            CatalogRule(node: rule.node,
                        excluded: !rule.include,
                        mode: rule.modeIndex <= 0 ? selected : Self.modes[rule.modeIndex - 1],
                        online: !rule.isPrivate,
                        isPrivate: rule.isPrivate,
                        recursive: split ? recursive : true)
        }
        if !split {
            overrides.append(contentsOf: roots.map {
                CatalogRule(node: $0, excluded: false, mode: selected,
                            online: true, isPrivate: false, recursive: recursive)
            })
        }
        let groups: [[CatalogNode]]
        if split {
            groups = rules.filter(\.include).map { [$0.node] }
        } else {
            groups = [roots]
        }
        var firstId: Int64?
        var firstName: String?
        do {
            for group in groups {
                guard let root = group.first else { continue }
                let libraryName = split ? root.name : chosenName
                let rulesForGroup = split
                    ? overrides.filter { $0.node.source == root.source && $0.node.raw == root.raw }
                    : overrides
                let result = try await MacCatalogClient.create(
                    state: state, name: libraryName, mode: mode, roots: group,
                    online: allow, rules: rulesForGroup)
                guard let id = result.id else { throw ApiError("创建媒体库失败") }
                if firstId == nil {
                    firstId = id
                    firstName = libraryName
                }
                _ = try await MacCatalogClient.scan(state: state, id: id, initial: true)
            }
            if let firstId {
                onCreated(firstId, firstName ?? chosenName)
                dismiss()
            }
        } catch {
            errorText = error.localizedDescription
        }
    }
}
