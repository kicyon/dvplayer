import SwiftUI
import DvCore

/// 设置页「弹幕」卡：开关、显示设置、匹配选项、搜索记录、自定义 API、关键词。
///
/// 和播放页的弹幕面板共用 `DanmakuSettings`：这里改任何一项，正在播放的那一集
/// 都只重排、不重新联网（源 / 简繁除外）。桌面端没有画中画弹幕这一项。
struct DanmakuSettingsCard: View {
    @EnvironmentObject private var state: AppState

    @State private var addingSource = false
    @State private var sourceName = ""
    @State private var sourceURL = ""
    @State private var sourceError: String?
    @State private var keyword = ""
    /// 检测结果按地址存：Key 是地址，值是给用户看的文字。
    @State private var checks: [String: String] = [:]
    @State private var checking: Set<String> = []

    private var settings: DanmakuSettings { state.settings.effectiveDanmaku }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            SectionTitle(text: "弹幕（弹弹play）")
            Text(danmakuHint)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.top, 8)

            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 3) {
                    Text("启用弹幕")
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.text)
                    Text("总开关；关闭后播放器不显示弹幕按钮，也不会加载弹幕")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.faint)
                }
                Spacer()
                Toggle("", isOn: Binding(
                    get: { settings.enabled },
                    set: { update(settings.with(\.enabled, $0)) }))
                    .labelsHidden()
                    .toggleStyle(DvSwitchStyle())
            }
            .padding(.top, 16)

            Divider().overlay(Theme.line).padding(.vertical, 14)

            DanmakuDisplayEditor(settings: settings, onChange: update)

            Divider().overlay(Theme.line).padding(.vertical, 12)

            SwitchLine(title: "匹配时带年份", on: settings.matchYear) {
                update(settings.with(\.matchYear, $0))
            }
            SwitchLine(title: "短视频（< 10 分钟）不自动加载", on: settings.skipShortVideos) {
                update(settings.with(\.skipShortVideos, $0))
            }
            SwitchLine(title: "固定弹幕转浮动", on: settings.fixedToScroll) {
                update(settings.with(\.fixedToScroll, $0))
            }
            SwitchLine(title: "保存搜索记录", on: settings.saveHistory) {
                update(settings.with(\.saveHistory, $0))
            }

            HStack(spacing: 12) {
                Text("简繁转换")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                Spacer()
                ForEach(DanmakuConvert.allCases, id: \.self) { convert in
                    let selected = settings.convert == convert
                    Button {
                        update(settings.with(\.convert, convert))
                    } label: {
                        Text(convert.label)
                            .font(.system(size: 11.5))
                            .padding(.horizontal, 9)
                            .padding(.vertical, 5)
                            .background(
                                RoundedRectangle(cornerRadius: 6)
                                    .fill(Color.white.opacity(selected ? 0.16 : 0.06))
                            )
                            .foregroundStyle(selected ? Theme.accentInk : Theme.text)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.top, 8)

            Divider().overlay(Theme.line).padding(.vertical, 12)

            HStack {
                Text("搜索记录")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                Spacer()
                if !settings.searchHistory.isEmpty {
                    Button("清除") {
                        update(settings.with(\.searchHistory, []))
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.accentInk)
                }
            }
            if settings.searchHistory.isEmpty {
                Text("还没有搜索记录；播放页「弹幕 → 搜索」里搜过的片会记在这里。")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.faint)
                    .padding(.top, 4)
            } else {
                ForEach(settings.searchHistory.indices, id: \.self) { index in
                    let entry = settings.searchHistory[index]
                    HStack(spacing: 8) {
                        Text(historyLabel(entry))
                            .font(.system(size: 12))
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                        Spacer()
                        Button("×") {
                            var next = settings
                            next.searchHistory.remove(at: index)
                            update(next)
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.faint)
                    }
                    .padding(.top, 4)
                }
            }

            Divider().overlay(Theme.line).padding(.vertical, 12)

            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("自定义弹幕 API")
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.text)
                    Text("填弹弹play 兼容地址；内置源始终保留。")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.faint)
                }
                Spacer()
                Button(addingSource ? "收起" : "添加") {
                    addingSource.toggle()
                    sourceError = nil
                }
                .buttonStyle(.plain)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.accentInk)
            }
            .padding(.top, 2)

            if addingSource {
                HStack(spacing: 8) {
                    InputField(placeholder: "名称", text: $sourceName)
                        .frame(width: 110)
                        .onChange(of: sourceName) { value in
                            if value.count > 40 { sourceName = String(value.prefix(40)) }
                        }
                    InputField(placeholder: "https://…", text: $sourceURL)
                        .onChange(of: sourceURL) { value in
                            if value.count > 200 { sourceURL = String(value.prefix(200)) }
                        }
                    Button("添加") { addSource() }
                        .buttonStyle(.plain)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.accentInk)
                }
                .padding(.top, 8)
                if let sourceError {
                    Text(sourceError)
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.faint)
                        .padding(.top, 4)
                }
            }

            ForEach(settings.customSources) { source in
                HStack(alignment: .top, spacing: 10) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(source.name)
                            .font(.system(size: 13))
                            .foregroundStyle(source.enabled ? Theme.text : Theme.faint)
                        Text(source.url)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .lineLimit(1)
                            .truncationMode(.middle)
                        if let status = checks[source.url] {
                            Text(status)
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.text.opacity(0.7))
                        } else if checking.contains(source.url) {
                            Text("检测中…")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.text.opacity(0.7))
                        }
                    }
                    Spacer()
                    Button(checking.contains(source.url) ? "…" : "检测") {
                        check(source.url)
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.accentInk)
                    .disabled(checking.contains(source.url))
                    Toggle("", isOn: Binding(
                        get: { source.enabled },
                        set: { on in
                            var next = settings
                            if let index = next.customSources.firstIndex(where: {
                                $0.url == source.url
                            }) {
                                next.customSources[index].enabled = on
                            }
                            update(next)
                        }))
                        .labelsHidden()
                        .toggleStyle(DvSwitchStyle())
                        .controlSize(.mini)
                    Button("×") {
                        var next = settings
                        next.customSources.removeAll { $0.url == source.url }
                        if next.sourceUrl == source.url { next.sourceUrl = DanmakuSource.builtInURL }
                        update(next)
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.faint)
                }
                .padding(.top, 8)
            }

            Divider().overlay(Theme.line).padding(.vertical, 12)

            HStack {
                Text("关键词屏蔽")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                Spacer()
                Text("\(settings.blockKeywords.count)/\(DanmakuSettings.maxKeywords)")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
            }
            HStack(spacing: 8) {
                InputField(placeholder: "输入要屏蔽的词", text: $keyword)
                    .onChange(of: keyword) { value in
                        if value.count > DanmakuSettings.maxKeywordLength {
                            keyword = String(value.prefix(DanmakuSettings.maxKeywordLength))
                        }
                    }
                Button("添加") {
                    let next = settings.addingKeyword(keyword)
                    if next != settings { update(next) }
                    keyword = ""
                }
                .buttonStyle(.plain)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.accentInk)
            }
            .padding(.top, 6)
            if !settings.blockKeywords.isEmpty {
                DanmakuFlowLayout(spacing: 6) {
                    ForEach(settings.blockKeywords, id: \.self) { word in
                        Button {
                            var next = settings
                            next.blockKeywords.removeAll { $0 == word }
                            update(next)
                        } label: {
                            HStack(spacing: 4) {
                                Text(word)
                                Text("×")
                            }
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.text)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(
                                RoundedRectangle(cornerRadius: 6)
                                    .fill(Color.white.opacity(0.06))
                            )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.top, 8)
            }

            Button("恢复默认") {
                let reset = DanmakuSettings()
                state.settings.danmaku = reset
                state.settings.save()
                PlayerLauncher.shared.current?.updateDanmakuSettings(reset, persist: false)
            }
            .buttonStyle(.plain)
            .font(.system(size: 12.5))
            .foregroundStyle(Theme.accentInk)
            .frame(maxWidth: .infinity, alignment: .trailing)
            .padding(.top, 12)
        }
    }

    private var danmakuHint: String {
        DanmakuCredential.isConfigured
            ? "已内置：内置源会按「剧名 + 集号」自动匹配。"
            : "这个构建没有内置弹幕凭据（开发版）：内置源不会联网；自定义源不受影响。"
    }

    /// 写设置：设置页先落盘，播放窗开着就同步过去（内部防抖 350ms 重排）。
    private func update(_ next: DanmakuSettings) {
        let normalized = next.normalized()
        guard normalized != settings else { return }
        state.settings.danmaku = normalized
        state.settings.save()
        PlayerLauncher.shared.current?.updateDanmakuSettings(normalized, persist: false)
    }

    private func historyLabel(_ entry: DanmakuHistoryEntry) -> String {
        var parts = [entry.title]
        if let year = entry.year { parts.append("· \(year)") }
        if let episode = entry.episode { parts.append("第 \(episode) 集") }
        return parts.joined(separator: " ")
    }

    private func addSource() {
        guard let source = DanmakuSource(name: sourceName, url: sourceURL).normalized() else {
            sourceError = "名称不能为空，地址要以 http(s):// 开头"
            return
        }
        guard settings.customSources.count < DanmakuSettings.maxSources else {
            // 判满提示：normalized() 会把超出的源静默截掉，先在这里挡住并说明。
            sourceError = "最多添加 \(DanmakuSettings.maxSources) 个自定义源"
            return
        }
        guard !settings.customSources.contains(where: { $0.url == source.url }) else {
            sourceError = "这个地址已经加过了"
            return
        }
        var next = settings
        next.customSources.append(source)
        update(next)
        sourceName = ""
        sourceURL = ""
        addingSource = false
        sourceError = nil
    }

    /// 检测连通：在后台跑，结果只存在界面状态里，不落盘、不写日志。
    private func check(_ url: String) {
        guard !checking.contains(url) else { return }
        checking.insert(url)
        Task {
            let result = await DanmakuService.shared.ping(url: url)
            await MainActor.run {
                checks[url] = result
                checking.remove(url)
            }
        }
    }
}


/// 显示设置：设置页与播放页面板共用。每项可加减、可单独重置，改完立即生效。
struct DanmakuDisplayEditor: View {
    let settings: DanmakuSettings
    let onChange: (DanmakuSettings) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
    StepperRow(title: "延迟", value: settings.delaySeconds,
               range: DanmakuSettings.minDelay...DanmakuSettings.maxDelay,
               step: DanmakuSettings.stepDelay, defaultValue: 0,
               text: "\(settings.delaySeconds) 秒") {
        onChange(settings.with(\.delaySeconds, $0))
    }
    StepperRow(title: "字号", value: settings.fontPercent,
               range: DanmakuSettings.minFont...DanmakuSettings.maxFont,
               step: DanmakuSettings.stepFont, defaultValue: 100,
               text: "\(settings.fontPercent)%") {
        onChange(settings.with(\.fontPercent, $0))
    }
    StepperRow(title: "描边", value: settings.strokeWidth,
               range: DanmakuSettings.minStroke...DanmakuSettings.maxStroke,
               step: DanmakuSettings.stepStroke, defaultValue: 2,
               text: settings.strokeWidth == 0 ? "无" : "\(settings.strokeWidth)") {
        onChange(settings.with(\.strokeWidth, $0))
    }
    StepperRow(title: "行距", value: settings.lineSpacingPercent,
               range: DanmakuSettings.minLineSpacing...DanmakuSettings.maxLineSpacing,
               step: DanmakuSettings.stepLineSpacing, defaultValue: 100,
               text: "\(settings.lineSpacingPercent)%") {
        onChange(settings.with(\.lineSpacingPercent, $0))
    }
    StepperRow(title: "速度", value: settings.speedPercent,
               range: DanmakuSettings.minSpeed...DanmakuSettings.maxSpeed,
               step: DanmakuSettings.stepSpeed, defaultValue: 100,
               text: "\(settings.speedPercent)%") {
        onChange(settings.with(\.speedPercent, $0))
    }
    StepperRow(title: "不透明度", value: settings.opacityPercent,
               range: DanmakuSettings.minOpacity...DanmakuSettings.maxOpacity,
               step: DanmakuSettings.stepOpacity, defaultValue: 100,
               text: "\(settings.opacityPercent)%") {
        onChange(settings.with(\.opacityPercent, $0))
    }
    StepperRow(title: "显示区域", value: settings.areaPercent,
               range: DanmakuSettings.minArea...DanmakuSettings.maxArea,
               step: DanmakuSettings.stepArea, defaultValue: 50,
               text: settings.areaPercent == 100 ? "全屏" : "\(settings.areaPercent)%") {
        onChange(settings.with(\.areaPercent, $0))
    }
    StepperRow(title: "行数", value: settings.lanes, range: 0...DanmakuSettings.maxLanes,
               step: DanmakuSettings.stepLanes, defaultValue: 0,
               text: settings.lanes == 0 ? "自动" : "\(settings.lanes) 行") {
        onChange(settings.with(\.lanes, $0))
    }

    HStack(spacing: 12) {
        Text("字体")
            .font(.system(size: 14))
            .foregroundStyle(Theme.text)
        Spacer()
        ForEach(DanmakuFont.allCases, id: \.self) { font in
            let selected = settings.font == font
            Button {
                onChange(settings.with(\.font, font))
            } label: {
                Text(font.label)
                    .font(.system(size: 11.5))
                    .padding(.horizontal, 9)
                    .padding(.vertical, 5)
                    .background(
                        RoundedRectangle(cornerRadius: 6)
                            .fill(Color.white.opacity(selected ? 0.16 : 0.06))
                    )
                    .foregroundStyle(selected ? Theme.accentInk : Theme.text)
            }
            .buttonStyle(.plain)
        }
    }
    .padding(.top, 8)

    HStack(spacing: 12) {
        Text("类型")
            .font(.system(size: 14))
            .foregroundStyle(Theme.text)
        Spacer()
        TypeToggle(label: "浮动", on: settings.showFloating) {
            onChange(settings.with(\.showFloating, $0))
        }
        TypeToggle(label: "顶部", on: settings.showTop) {
            onChange(settings.with(\.showTop, $0))
        }
        TypeToggle(label: "底部", on: settings.showBottom) {
            onChange(settings.with(\.showBottom, $0))
        }
    }
    .padding(.top, 8)

    Button("恢复显示默认") {
        var next = settings
        next.areaPercent = 50
        next.fontPercent = 100
        next.speedPercent = 100
        next.opacityPercent = 100
        next.strokeWidth = 2
        next.lineSpacingPercent = 100
        next.delaySeconds = 0
        next.lanes = 0
        next.font = .system
        next.showFloating = true
        next.showTop = true
        next.showBottom = true
        next.fixedToScroll = false
        onChange(next)
    }
    .buttonStyle(.plain)
    .font(.system(size: 12.5))
    .foregroundStyle(Theme.accentInk)
    .frame(maxWidth: .infinity, alignment: .trailing)
    .padding(.top, 10)
        }
    }
}

// MARK: - 小控件

/// 一行「名称 − 值 +」；值不为默认时右侧出现重置按钮。
private struct StepperRow: View {
    let title: String
    let value: Int
    let range: ClosedRange<Int>
    let step: Int
    let defaultValue: Int
    let text: String
    let onChange: (Int) -> Void

    var body: some View {
        HStack(spacing: 8) {
            Text(title)
                .font(.system(size: 14))
                .foregroundStyle(Theme.text)
            Spacer()
            StepButton(label: "−", enabled: value > range.lowerBound) {
                onChange(max(range.lowerBound, value - step))
            }
            Text(text)
                .font(.system(size: 12, design: .monospaced))
                .foregroundStyle(Theme.faint)
                .frame(width: 62, alignment: .center)
            StepButton(label: "+", enabled: value < range.upperBound) {
                onChange(min(range.upperBound, value + step))
            }
            Group {
                if value != defaultValue {
                    Button {
                        onChange(defaultValue)
                    } label: {
                        Image(systemName: "arrow.counterclockwise")
                            .font(.system(size: 10.5))
                            .foregroundStyle(Theme.faint)
                    }
                    .buttonStyle(.plain)
                } else {
                    Color.clear
                }
            }
            .frame(width: 18)
        }
        .padding(.vertical, 3)
    }
}

private struct StepButton: View {
    let label: String
    let enabled: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(label)
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(enabled ? Theme.text : Theme.faint)
                .frame(width: 24, height: 24)
                .background(
                    RoundedRectangle(cornerRadius: 6)
                        .fill(Color.white.opacity(enabled ? 0.08 : 0.03))
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 6)
                        .stroke(Color.white.opacity(0.12), lineWidth: 0.5)
                )
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
    }
}

private struct TypeToggle: View {
    let label: String
    let on: Bool
    let onChange: (Bool) -> Void

    var body: some View {
        Button {
            onChange(!on)
        } label: {
            Text(label)
                .font(.system(size: 11.5))
                .padding(.horizontal, 9)
                .padding(.vertical, 5)
                .background(
                    RoundedRectangle(cornerRadius: 6)
                        .fill(Color.white.opacity(on ? 0.16 : 0.06))
                )
                .foregroundStyle(on ? Theme.accentInk : Theme.text)
        }
        .buttonStyle(.plain)
    }
}

private struct SwitchLine: View {
    let title: String
    let on: Bool
    let onChange: (Bool) -> Void

    var body: some View {
        HStack {
            Text(title)
                .font(.system(size: 14))
                .foregroundStyle(Theme.text)
            Spacer()
            Toggle("", isOn: Binding(get: { on }, set: { onChange($0) }))
                .labelsHidden()
                .toggleStyle(DvSwitchStyle())
        }
        .padding(.vertical, 2)
    }
}

/// 简单的流式布局：关键词多时自动换行，不挤成一条。
private struct DanmakuFlowLayout: Layout {
    var spacing: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews,
                      cache: inout ()) -> CGSize {
        let width = proposal.width ?? 0
        var x: CGFloat = 0
        var y: CGFloat = 0
        var rowHeight: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x + size.width > width, x > 0 {
                x = 0
                y += rowHeight + spacing
                rowHeight = 0
            }
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
        return CGSize(width: width, height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize,
                       subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        var y = bounds.minY
        var rowHeight: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x + size.width > bounds.maxX, x > bounds.minX {
                x = bounds.minX
                y += rowHeight + spacing
                rowHeight = 0
            }
            subview.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
    }
}

private extension DanmakuSettings {
    /// 用可写键路径复制一份再改：字段多，省掉每处都写 `var next = ...`。
    func with<T>(_ keyPath: WritableKeyPath<DanmakuSettings, T>, _ value: T) -> DanmakuSettings {
        var copy = self
        copy[keyPath: keyPath] = value
        return copy
    }
}
