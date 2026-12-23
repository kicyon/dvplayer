import SwiftUI
import DvCore

/// 刮削媒体库 / 目录的方式选择（补充缺失 / 仅重试失败 / 更新全部 / 仅海报 / 强制）。
struct CatalogScrapeModeSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let libraryId: Int64
    let libraryName: String
    let node: CatalogNode?
    let onDone: () -> Void

    @State private var preferences: CatalogPreferences?
    @State private var busy = false
    @State private var errorText: String?
    @State private var showPrefs = false
    @State private var confirmForce = false

    private static let modes: [(key: String, title: String, detail: String)] = [
        ("missing", "补充缺失的资料和海报", "只处理还没有资料或海报的作品"),
        ("retry", "仅重试失败项", "重新尝试上次刮削失败的项目"),
        ("update", "更新全部资料", "重新获取所有作品的资料和海报"),
        ("posters", "仅刷新海报", "只更新海报，不修改文字资料"),
        ("force", "强制重新识别并刮削", "重新匹配未锁定作品；保留锁定的匹配和海报"),
    ]

    var body: some View {
        VStack(spacing: 0) {
            header
            Rectangle().fill(Theme.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    Text(node == nil ? "整个媒体库" : (node?.name ?? "当前目录"))
                        .font(.system(size: 19, weight: .semibold))
                        .foregroundStyle(Theme.text)
                    Text("仅处理已索引的视频，不重新扫描目录。联网时会向 TMDB 发送片名、年份或作品 ID；按偏好读取网盘 NFO 和海报，不读取视频。")
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                        .fixedSize(horizontal: false, vertical: true)
                    if preferences?.home == true {
                        Text("家庭视频不参与整库联网刮削。")
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.danger)
                    }
                    ForEach(Self.modes, id: \.key) { mode in
                        Button {
                            if mode.key == "force" { confirmForce = true }
                            else { Task { await run(mode.key) } }
                        } label: {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(mode.title)
                                    .font(.system(size: Tokens.card, weight: .semibold))
                                    .foregroundStyle(Theme.text)
                                Text(mode.detail)
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.muted)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                            .background(Theme.surfaceHover.opacity(0.55),
                                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                            .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                                .stroke(Theme.line, lineWidth: 1))
                        }
                        .buttonStyle(.plain)
                        .disabled(busy || preferences?.home == true)
                    }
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
            HStack {
                Button("刮削设置") { showPrefs = true }
                    .buttonStyle(SecondaryButtonStyle())
                Spacer()
                Button("取消") { dismiss() }
                    .buttonStyle(SecondaryButtonStyle())
            }
            .padding(16)
        }
        .frame(width: 620, height: 560)
        .background(Theme.surface)
        .task {
            preferences = try? await MacCatalogClient.preferences(state: state, id: libraryId)
        }
        .sheet(isPresented: $showPrefs) {
            CatalogScrapePreferencesSheet(libraryId: libraryId) {
                preferences = try? await MacCatalogClient.preferences(state: state, id: libraryId)
            }
            .environmentObject(state)
        }
        .confirmationDialog("强制刮削", isPresented: $confirmForce) {
            Button("继续", role: .destructive) { Task { await run("force") } }
            Button("取消", role: .cancel) {}
        } message: {
            Text("将重新匹配未锁定的作品，保留锁定的匹配和海报。继续吗？")
        }
    }

    private var header: some View {
        HStack {
            Text(node == nil ? "刮削媒体库" : "刮削目录")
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

    private func run(_ mode: String) async {
        guard !busy else { return }
        busy = true
        errorText = nil
        defer { busy = false }
        do {
            _ = try await MacCatalogClient.scrape(state: state, id: libraryId, node: node, mode: mode)
            onDone()
            dismiss()
        } catch {
            errorText = error.localizedDescription
        }
    }
}

/// 自动刮削与图片偏好：全局（libraryId == nil）或单个网盘媒体库。
/// TMDB 连接统一在设置页配置，这里只保存刮削偏好。
struct CatalogScrapePreferencesSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let libraryId: Int64?
    let onSaved: () async -> Void

    @State private var prefs = ScrapePreferences()
    @State private var inherit = true
    @State private var online = false
    @State private var isHome = false
    @State private var loaded = false
    @State private var busy = false
    @State private var errorText: String?

    init(libraryId: Int64?, onSaved: @escaping () async -> Void = {}) {
        self.libraryId = libraryId
        self.onSaved = onSaved
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            Rectangle().fill(Theme.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if libraryId != nil {
                        scrapeCard("本库覆盖") {
                            Toggle("允许这个库自动联网刮削", isOn: $online)
                                .toggleStyle(DvSwitchStyle())
                                .font(.system(size: Tokens.card))
                                .foregroundStyle(Theme.text)
                                .disabled(isHome)
                            Toggle("使用全局偏好", isOn: $inherit)
                                .toggleStyle(DvSwitchStyle())
                                .font(.system(size: Tokens.card))
                                .foregroundStyle(Theme.text)
                            if isHome {
                                Text("家庭视频不启用联网刮削。")
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.danger)
                            }
                        }
                    }
                    if libraryId == nil || !inherit {
                        fields
                    }
                    if let errorText {
                        Text(errorText)
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.danger)
                    }
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 16)
            }
            // 内容区底跟设置页同用 bg，SurfaceCard（surface）才看得见分层；
            // header / footer 维持 sheet  chrome 的 surface。
            .background(Theme.bg)
            Rectangle().fill(Theme.line).frame(height: 1)
            HStack {
                Spacer()
                Button("取消") { dismiss() }
                    .buttonStyle(SecondaryButtonStyle())
                Button(busy ? "保存中…" : "保存") { Task { await save() } }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(busy || !loaded)
            }
            .padding(16)
        }
        .frame(width: 660, height: 680)
        .background(Theme.surface)
        .task { await load() }
    }

    private var header: some View {
        HStack {
            Text(libraryId == nil ? "自动刮削与图片偏好" : "媒体库刮削设置")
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

    private var fields: some View {
        VStack(alignment: .leading, spacing: 12) {
            scrapeCard("自动刮削") {
                if libraryId == nil {
                    toggleRow("新建电影、剧集或混合库时默认勾选联网刮削", $prefs.autoNew)
                }
                toggleRow("扫描后自动补充新增资源的资料", $prefs.autoAdded)
            }
            scrapeCard("刮削优先级") {
                pickerRow("保存资料的范围", $prefs.read, [
                    ("low", "只记身份，打开时再取详情"), ("full", "扫描时取详情、海报和剧照"),
                ])
                toggleRow("优先读取网盘同目录的 NFO", $prefs.nfo)
                toggleRow("优先使用同目录的海报", $prefs.localPoster)
                toggleRow("批量刮削时跳过已锁定的匹配", $prefs.skipLocked)
            }
            scrapeCard("标题和语言") {
                pickerRow("标题和简介", $prefs.language, [
                    ("zh-CN", "简体中文"), ("zh-TW", "繁体中文"), ("en-US", "英语"),
                    ("ja-JP", "日语"), ("ko-KR", "韩语"),
                ])
                let languages: [(String, String)] = [
                    ("zh", "中文"), ("en", "英语"), ("ja", "日语"), ("ko", "韩语"),
                    ("original", "作品原语言"), ("any", "不限语言"),
                ]
                pickerRow("首选海报", $prefs.posterLanguage, languages)
                pickerRow("备用海报", $prefs.fallback, languages)
                pickerRow("均无匹配时", $prefs.last, [
                    ("original", "优先作品原语言"), ("any", "不限语言"),
                ])
            }
            scrapeCard("图片质量") {
                let sizes: [(String, String)] = [
                    ("w342", "省流 · 342 px"), ("w500", "标准 · 500 px"),
                    ("w780", "高清 · 780 px"), ("original", "原图"),
                ]
                pickerRow("电影海报", $prefs.movieSize, sizes)
                pickerRow("剧集海报", $prefs.tvSize, sizes)
                pickerRow("背景图", $prefs.backdropSize, [
                    ("w780", "780 px"), ("w1280", "1280 px"), ("original", "原图"),
                ])
                pickerRow("分集缩略图", $prefs.stillSize, [
                    ("w185", "185 px"), ("w300", "300 px"), ("original", "原图"),
                ])
                Text("图片宽度取决于原图。偏好在下次刮削时生效。")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
            }
        }
    }

    /// 刮削偏好分组卡：和设置页同型——SurfaceCard + 卡内 SectionTitle；
    /// 分组语义跟手机端（本库覆盖 / 自动刮削 / 刮削优先级 / 标题和语言 / 图片质量）。
    private func scrapeCard<Content: View>(_ title: String,
                                           @ViewBuilder content: () -> Content) -> some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: title)
                content()
            }
        }
    }

    private func toggleRow(_ label: String, _ binding: Binding<Bool>) -> some View {
        Toggle(label, isOn: binding)
            .toggleStyle(DvSwitchStyle())
            // 设置行标题跟设置卡档位（type.card 14），不用控制档 13.5。
            .font(.system(size: Tokens.card))
            .foregroundStyle(Theme.text)
    }

    private func pickerRow(_ label: String, _ binding: Binding<String>,
                           _ options: [(String, String)]) -> some View {
        HStack(spacing: 12) {
            Text(label)
                .font(.system(size: Tokens.card))
                .foregroundStyle(Theme.text)
                .frame(width: 160, alignment: .leading)
            Picker("", selection: binding) {
                ForEach(options, id: \.0) { key, name in
                    Text(name).tag(key)
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
            .frame(maxWidth: 320, alignment: .leading)
            Spacer(minLength: 0)
        }
    }

    private func load() async {
        if let id = libraryId {
            do {
                let data = try await MacCatalogClient.preferences(state: state, id: id)
                prefs = data.prefs
                inherit = data.inherit
                online = data.online
                isHome = data.home
            } catch {
                errorText = error.localizedDescription
            }
        } else {
            prefs = state.settings.effectiveScrapePreferences
            inherit = false
        }
        loaded = true
    }

    private func save() async {
        guard !busy else { return }
        busy = true
        errorText = nil
        defer { busy = false }
        if let id = libraryId {
            do {
                _ = try await MacCatalogClient.savePreferences(
                    state: state, id: id, online: online, inherit: inherit, prefs: prefs)
            } catch {
                errorText = error.localizedDescription
                return
            }
        } else {
            state.settings.scrapePreferences = prefs
        }
        state.settings.save()
        SyncAutoRunner.scheduleLocalChange(state: state)
        await onSaved()
        dismiss()
    }
}
