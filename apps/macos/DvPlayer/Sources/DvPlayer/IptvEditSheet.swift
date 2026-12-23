import SwiftUI
import DvCore

/// 「修改配置」：字段与 APTV 对齐，视觉沿用 DvPlayer 的表单。
///
/// 文案 / 默认值 / 开关顺序三端一致（Windows `IptvEditDialog`、Android
/// `IptvEditSheet` 逐字相同）。保存和刷新分开：仅保存不清频道缓存。
///
/// 呈现为居中模态卡片（IptvPage 的浮层，与服务器页添加表单同款），
/// 不再走系统 sheet：关闭入口统一走 `onDismiss` 回调。
struct IptvEditSheet: View {
    @State private var draft: IptvSubscription
    @State private var saving = false
    @State private var error: String?

    /// 关闭入口（X 按钮 / 保存成功后），由宿主浮层收起。
    let onDismiss: () -> Void

    /// `(保存后的订阅, 是否要刷新)`。
    let onSaved: (IptvSubscription, Bool) -> Void

    private static let intervals: [Int] = [15, 30, 60, 180, 360, 720, 1440, 2880, 10080]

    init(subscription: IptvSubscription,
         onDismiss: @escaping () -> Void = {},
         onSaved: @escaping (IptvSubscription, Bool) -> Void) {
        _draft = State(initialValue: subscription)
        self.onDismiss = onDismiss
        self.onSaved = onSaved
    }

    private var isNew: Bool { draft.id.isEmpty }

    private var intervalOptions: [Int] {
        Self.intervals.contains(draft.refreshMinutes)
            ? Self.intervals
            : (Self.intervals + [draft.refreshMinutes]).sorted()
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 3) {
                    Text(isNew ? "添加订阅" : "修改配置")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(Theme.text)
                    Text("管理订阅信息，以及频道的更新与显示方式。")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                }
                Spacer()
                Button {
                    onDismiss()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 28, height: 28)
                        .background(Theme.surfaceHover, in: Circle())
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 22)
            .padding(.top, 20)
            .padding(.bottom, 14)

            Divider().overlay(Theme.hairline)

            ScrollViewReader { scroll in
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    section("订阅信息") {
                        field("配置链接 · 必填",
                              placeholder: "https://example.com/live.m3u",
                              text: $draft.url)
                        Text("先填写直播源地址，再填写配置名称。支持 M3U / M3U8 / TXT。")
                            .hint()
                        field("配置名称",
                              placeholder: "留空使用「直播订阅」",
                              text: $draft.name)
                        field("节目单地址",
                              placeholder: "支持 XML 和 DIYP 接口（可选）",
                              text: $draft.epgUrl)
                        Text("优先使用此处地址，其次是源文件中的 url-tvg，最后使用全局默认。")
                            .hint()
                    }

                    section("更新与显示") {
                        toggleRow("自动刷新配置", isOn: $draft.autoRefresh)
                        if draft.autoRefresh {
                            HStack {
                                Text("刷新间隔")
                                    .font(.system(size: Tokens.caption))
                                    .foregroundStyle(Theme.text)
                                Spacer()
                                ThemedMenu(
                                    options: intervalOptions.map {
                                        ThemedMenuOption(value: $0,
                                                         label: IptvFormat.refreshLabel(minutes: $0))
                                    },
                                    selection: $draft.refreshMinutes,
                                    width: 150)
                            }
                        }
                        divider
                        toggleRow("关闭预览图", isOn: $draft.hidePreview)
                        toggleRow("关闭延迟检测", isOn: $draft.hideLatency)
                        toggleRow("关闭内置台标", isOn: $draft.hideLogo)
                        toggleRow("不显示分组", isOn: $draft.hideGroups)
                    }

                    section("高级设置") {
                        HStack(spacing: 12) {
                            field("User-Agent", placeholder: "例如 qqlive", text: $draft.userAgent)
                            field("Referer", placeholder: "https://example.com", text: $draft.referer)
                        }
                        VStack(alignment: .leading, spacing: 6) {
                            FieldLabel(text: "自定义 Header")
                            TextEditor(text: $draft.headers)
                                .font(.system(size: 12.5, design: .monospaced))
                                .foregroundStyle(Theme.text)
                                .scrollContentBackground(.hidden)
                                .padding(8)
                                .frame(height: 84)
                                .background(Theme.surface,
                                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                                .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                                    .stroke(Theme.line, lineWidth: 1))
                            Text("Header-Name=HeaderValue，多个请换行输入")
                                .hint()
                        }
                        field("代理", placeholder: "跟随全局（留空）", text: $draft.proxy)
                        Text("用于此配置的播放、延迟检测、预览图和节目单等请求。不影响配置本身的获取与刷新。")
                            .hint()
                        divider
                        toggleRow("将以上请求头用于添加配置", isOn: $draft.headersForSource)
                    }
                    .id("advanced")

                    if let error {
                        Text(error)
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.danger)
                    }
                }
                .padding(22)
            }
            .task {
                // 截图巡检：`DVPLAYER_IPTV_EDIT_SCROLL=advanced` 滚到高级设置，
                // 让 UA / Referer / Header / 代理和「将请求头用于添加配置」进画面。
                guard ProcessInfo.processInfo.environment["DVPLAYER_IPTV_EDIT_SCROLL"] == "advanced" else { return }
                try? await Task.sleep(nanoseconds: 500_000_000)
                scroll.scrollTo("advanced", anchor: .top)
            }
            }

            Divider().overlay(Theme.hairline)

            HStack(spacing: 10) {
                Text("仅保存将保留现有频道列表")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                Spacer()
                Button("仅保存") { save(refresh: false) }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(saving)
                Button("保存并刷新") { save(refresh: true) }
                    .buttonStyle(IptvAccentButtonStyle())
                    .disabled(saving)
            }
            .padding(.horizontal, 22)
            .padding(.vertical, 14)
        }
        // 高度弹性：居中浮层按窗口给上限（宿主的 frame(height:) 提案），
        // 中间 ScrollView 吸收余量；默认窗口下仍是 760 一档。
        .frame(width: 680)
        .frame(maxHeight: 760)
        .background(Theme.bg)
    }

    // MARK: - 组件

    private func section<Content: View>(_ title: String,
                                        @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(title)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(Theme.text)
            content()
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.surface.opacity(0.55),
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay(RoundedRectangle(cornerRadius: Theme.radiusCard)
            .stroke(Theme.hairline, lineWidth: 1))
    }

    private func field(_ label: String, placeholder: String, text: Binding<String>) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            FieldLabel(text: label)
            InputField(placeholder: placeholder, text: text)
        }
    }

    private func toggleRow(_ title: String, isOn: Binding<Bool>) -> some View {
        HStack {
            Text(title)
                .font(.system(size: Tokens.card))
                .foregroundStyle(Theme.text)
            Spacer()
            Toggle("", isOn: isOn)
                .labelsHidden()
                .toggleStyle(DvSwitchStyle(accent: IptvColors.accent))
        }
    }

    private var divider: some View {
        Rectangle().fill(Theme.hairline).frame(height: 1)
    }

    // MARK: - 保存

    private func save(refresh: Bool) {
        let url = draft.url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !url.isEmpty else {
            error = "请填写配置链接。"
            return
        }
        guard let scheme = URL(string: url)?.scheme?.lowercased(),
              ["http", "https"].contains(scheme) else {
            error = "配置链接必须是 HTTP(S) 地址。"
            return
        }
        saving = true
        error = nil
        var payload = draft
        payload.url = url
        Task {
            do {
                let saved = try await IptvCore.shared.save(payload)
                saving = false
                onSaved(saved, refresh)
                onDismiss()
            } catch {
                saving = false
                self.error = error.localizedDescription
            }
        }
    }
}

private extension View {
    func hint() -> some View {
        font(.system(size: 11.5))
            .foregroundStyle(Theme.faint)
            .fixedSize(horizontal: false, vertical: true)
    }
}
