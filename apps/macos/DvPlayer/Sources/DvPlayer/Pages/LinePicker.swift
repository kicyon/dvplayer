import SwiftUI
import DvCore

/// 服务器卡上的线路选择器。
///
/// 点卡片上的「当前线路」胶囊弹出：线路类型、地址、协议 / 端口、延迟都在
/// 这里一次看清；当前线路打勾，一键测速 + 自动择优。线路怎么分类、测速和
/// 选最快都在共享核心（`core/media/src/lines.rs`）里做，这里只负责画。
struct LinePicker: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var scheme

    let config: SourceConfig

    @State private var lines: [LineInfo]
    @State private var probed: [String: ProbedLine] = [:]
    @State private var best: String?
    @State private var loading: Bool
    @State private var probing = false
    @State private var switching = false

    init(config: SourceConfig, initialLines: [LineInfo] = []) {
        self.config = config
        _lines = State(initialValue: initialLines)
        _loading = State(initialValue: initialLines.isEmpty)
    }

    private var dark: Bool { scheme == .dark }

    /// 列表最多 420（约 7.5 行），超出后滚动 + 底部渐隐 + 下箭头；
    /// Android 同为 420dp；Windows 行高略矮，用 400 DIP 得到相同的可见行数。
    private var listHeight: CGFloat {
        let count = CGFloat(max(lines.count, 1))
        return min(count * 52 + max(0, count - 1) * 4, 420)
    }

    /// popover 的固定高度：标题 20 + 分隔线 25 + 列表 + 底部 50 + 外层留白 32。
    private var panelHeight: CGFloat {
        32 + 20 + 25 + listHeight + 50 + (lines.count > 7 ? 16 : 0)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
            Divider().overlay(Theme.hairline).padding(.vertical, 12)

            if loading {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text("正在读取线路…")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.vertical, 18)
            } else {
                ScrollView(.vertical, showsIndicators: false) {
                    VStack(spacing: 4) {
                        ForEach(lines) { line in
                            row(line)
                        }
                        if lines.count > 7 {
                            // 最后一行能滚到渐隐上方，不被按钮栏挡住。
                            Color.clear.frame(height: 20)
                        }
                    }
                    .frame(maxWidth: .infinity)
                }
                .frame(height: listHeight)
                .overlay(alignment: .bottom) {
                    if lines.count > 7 {
                        LinearGradient(
                            colors: [Theme.surface.opacity(0), Theme.surface.opacity(0.96)],
                            startPoint: .top,
                            endPoint: .bottom
                        )
                        .frame(height: 20)
                        .allowsHitTesting(false)
                    }
                }
                if lines.count > 7 {
                    Image(systemName: "chevron.down")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(Theme.faint)
                        .frame(maxWidth: .infinity)
                        .frame(height: 16)
                }
            }

            footer
        }
        .padding(16)
        .frame(width: 372, height: panelHeight)
        .background(.ultraThinMaterial)
        .task { await load() }
    }

    // MARK: - 头部

    private var header: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text("线路")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text(config.name)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .lineLimit(1)
            Spacer(minLength: 8)
            if probing {
                HStack(spacing: 5) {
                    ProgressView().controlSize(.mini)
                    Text("测速中…")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
            }
        }
    }

    // MARK: - 线路行

    private func row(_ line: LineInfo) -> some View {
        let probedLine = probed[line.url]
        let selected = line.current

        return Button {
            switchTo(line.url)
        } label: {
            HStack(spacing: 10) {
                kindGlyph(line)

                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text(line.kindLabel)
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(kindTint(line))
                            .lineLimit(1)
                            .fixedSize()
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(kindTint(line).opacity(0.14),
                                        in: Capsule())
                        // 地址中间省略，端口单独固定显示：长 plex.direct 域名
                        // 截断时也不会把端口一起吃掉。
                        HStack(spacing: 0) {
                            Text(verbatim: line.host.contains(":")
                                 ? "[\(line.host)]" : line.host)
                                .lineLimit(1)
                                .truncationMode(.middle)
                            Text(verbatim: ":\(line.port)")
                                .fixedSize()
                        }
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(Theme.text)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    Text(verbatim: "\(line.scheme) · 端口 \(line.port)")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                latency(probedLine)
                    .frame(width: 64, alignment: .trailing)

                if selected {
                    ZStack {
                        Circle().fill(LineColors.accent)
                        Image(systemName: "checkmark")
                            .font(.system(size: 9, weight: .bold))
                            .foregroundStyle(LineColors.onAccent)
                    }
                    .frame(width: 15, height: 15)
                } else {
                    Circle()
                        .stroke(LineColors.circle(dark), lineWidth: 1.5)
                        .frame(width: 15, height: 15)
                }
            }
            .padding(.horizontal, 10)
            .frame(height: 52)
            .background(selected ? LineColors.selectedBackground(dark) : Color.clear,
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .contentShape(RoundedRectangle(cornerRadius: Theme.radiusControl))
        }
        .buttonStyle(.plain)
        .disabled(switching)
    }

    private func kindGlyph(_ line: LineInfo) -> some View {
        Canvas { context, _ in
            context.stroke(
                Self.kindPath(for: line.kind),
                with: .color(kindTint(line)),
                style: StrokeStyle(lineWidth: 1.4, lineCap: .round, lineJoin: .round)
            )
        }
        .frame(width: 14, height: 14)
        .frame(width: 26, height: 26)
        .background(kindTint(line).opacity(0.12),
                    in: RoundedRectangle(cornerRadius: 8))
    }

    private func kindTint(_ line: LineInfo) -> Color {
        switch line.kind {
        case "local": return LineColors.local
        case "relay": return LineColors.accent
        default: return LineColors.remote(dark)
        }
    }

    /// 三端共用的 14×14 线性图标（房子 / 地球 / 环形箭头）。
    /// 坐标和 Android 的 Canvas、Windows 的 Path 完全相同。
    private static func kindPath(for kind: String) -> Path {
        var path = Path()
        switch kind {
        case "local":
            path.move(to: CGPoint(x: 2.2, y: 6.4))
            path.addLine(to: CGPoint(x: 7.0, y: 2.0))
            path.addLine(to: CGPoint(x: 11.8, y: 6.4))
            path.move(to: CGPoint(x: 3.4, y: 5.8))
            path.addLine(to: CGPoint(x: 3.4, y: 11.8))
            path.addLine(to: CGPoint(x: 10.6, y: 11.8))
            path.addLine(to: CGPoint(x: 10.6, y: 5.8))
        case "relay":
            path.move(to: CGPoint(x: 10.8, y: 3.2))
            path.addCurve(to: CGPoint(x: 3.7, y: 3.4),
                          control1: CGPoint(x: 8.6, y: 1.6),
                          control2: CGPoint(x: 5.5, y: 1.7))
            path.addCurve(to: CGPoint(x: 3.7, y: 10.6),
                          control1: CGPoint(x: 1.7, y: 5.3),
                          control2: CGPoint(x: 1.7, y: 8.7))
            path.addCurve(to: CGPoint(x: 10.8, y: 10.8),
                          control1: CGPoint(x: 5.6, y: 12.4),
                          control2: CGPoint(x: 8.9, y: 12.4))
            path.move(to: CGPoint(x: 8.5, y: 1.2))
            path.addLine(to: CGPoint(x: 11.3, y: 2.1))
            path.addLine(to: CGPoint(x: 10.4, y: 4.8))
        default:
            path.addEllipse(in: CGRect(x: 2.2, y: 2.2, width: 9.6, height: 9.6))
            path.move(to: CGPoint(x: 2.2, y: 7.0))
            path.addLine(to: CGPoint(x: 11.8, y: 7.0))
            path.move(to: CGPoint(x: 7.0, y: 2.2))
            path.addCurve(to: CGPoint(x: 7.0, y: 11.8),
                          control1: CGPoint(x: 4.2, y: 4.2),
                          control2: CGPoint(x: 4.2, y: 9.8))
            path.addCurve(to: CGPoint(x: 7.0, y: 2.2),
                          control1: CGPoint(x: 9.8, y: 9.8),
                          control2: CGPoint(x: 9.8, y: 4.2))
        }
        return path
    }

    @ViewBuilder
    private func latency(_ line: ProbedLine?) -> some View {
        if let line {
            if let ms = line.latencyMs {
                Text(ms < 1 ? "<1 ms" : "\(ms) ms")
                    .font(.system(size: 11.5, weight: .medium))
                    .monospacedDigit()
                    .foregroundStyle(line.latencyTone == "good"
                                     ? LineColors.local : LineColors.remote(dark))
            } else {
                Text("不可达")
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundStyle(LineColors.unreachable(dark))
            }
        } else if probing {
            Text("检测中…")
                .font(.system(size: 11.5))
                .foregroundStyle(Theme.faint)
        } else {
            Text("未测速")
                .font(.system(size: 11.5))
                .foregroundStyle(Theme.faint)
        }
    }

    // MARK: - 底部操作

    private var footer: some View {
        HStack(spacing: 8) {
            Button {
                Task { await runProbe() }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 11, weight: .semibold))
                    Text("一键测速")
                }
            }
            .buttonStyle(LineActionButtonStyle(primary: false, dark: dark))
            .disabled(probing || loading)

            Spacer(minLength: 6)

            Button {
                Task { await autoSelect() }
            } label: {
                Text("自动选择最快")
            }
            .buttonStyle(LineActionButtonStyle(primary: true, dark: dark))
            .disabled(probing || loading || switching)
        }
        .padding(.top, 14)
    }

    // MARK: - 数据

    private func load() async {
        if lines.isEmpty {
            lines = await state.inspectLines(config)
        }
        loading = false
        // 打开就顺手测一轮：延迟是线路选择里最有用的一列。
        if lines.count > 1 {
            await runProbe()
        }
    }

    private func runProbe() async {
        guard !probing else { return }
        probing = true
        let report = await state.probeLines(config)
        probing = false
        guard let report else { return }
        probed = Dictionary(uniqueKeysWithValues: report.lines.map { ($0.url, $0) })
        best = report.best
    }

    private func autoSelect() async {
        if best == nil {
            await runProbe()
        }
        guard let best else { return }
        switchTo(best)
    }

    private func switchTo(_ url: String) {
        guard !switching, url != config.base else {
            if url == config.base { dismiss() }
            return
        }
        switching = true
        Task {
            await state.switchLine(config.id, to: url)
            dismiss()
        }
    }
}


/// 线路选择器的固定配色。
///
/// 不跟各端主题色走：mac / Android / Windows 都用这一套琥珀色，用户换主题色
/// 只影响应用其它地方，线路选择器的视觉在三端保持同一张脸。
private enum LineColors {
    static let accent = Color(hex: 0xFFB020)
    static let onAccent = Color(hex: 0x1A1200)
    static let local = Color(hex: 0x4ADE80)

    static func selectedBackground(_ dark: Bool) -> Color {
        dark ? Color(hex: 0x392A0E) : Color(hex: 0xFDF5E7)
    }

    static func circle(_ dark: Bool) -> Color {
        dark ? Color(hex: 0x3B3B49) : Color(hex: 0xD7DBE2)
    }

    static func remote(_ dark: Bool) -> Color {
        dark ? Color(hex: 0xBDBDCB) : Color(hex: 0x4B5361)
    }

    static func unreachable(_ dark: Bool) -> Color {
        dark ? Color(hex: 0xFF6B6B) : Color(hex: 0xC8261B)
    }
}

/// 三端统一的操作按钮：高 36、圆角 9、字号 12.5；主按钮琥珀底深字。
private struct LineActionButtonStyle: ButtonStyle {
    let primary: Bool
    let dark: Bool

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 12.5, weight: primary ? .semibold : .regular))
            .foregroundStyle(primary ? LineColors.onAccent : (dark ? Color(hex: 0xF5F5F8) : Color(hex: 0x171A20)))
            .padding(.horizontal, 12)
            .frame(height: 36)
            .background(
                primary
                    ? LineColors.accent.opacity(configuration.isPressed ? 0.82 : 1)
                    : (dark ? Color.white.opacity(0.06) : Color.black.opacity(0.04)),
                in: RoundedRectangle(cornerRadius: 9)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 9)
                    .stroke(primary ? Color.clear : (dark ? Color.white.opacity(0.10) : Color.black.opacity(0.08)),
                            lineWidth: 1)
            )
    }
}
