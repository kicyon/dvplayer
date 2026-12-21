import SwiftUI
import DvCore

/// 多版本默认播放偏好：自动选择 / 优先指定来源 / 每次询问。
/// 只写本机 `version-prefs.json`，不参与 WebDAV 同步。
struct VersionPrefsSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    @State private var mode = VersionPrefs.mode
    @State private var preferred = VersionPrefs.preferredSourceId

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("版本选择偏好")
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

            VStack(alignment: .leading, spacing: 6) {
                modeRow("自动选择", "当前来源 / 上次选过的版本优先。", .auto)
                modeRow("优先指定来源", "有多个版本时先选下面指定的来源。", .source)
                modeRow("每次询问", "有多个候选时先打开版本菜单再播放。", .ask)
            }

            VStack(alignment: .leading, spacing: 6) {
                Text("优先来源")
                    .font(.system(size: Tokens.caption, weight: .semibold))
                    .foregroundStyle(Theme.faint)
                let sources = state.settings.sources.filter { $0.kind != "local" && $0.kind != "strm" }
                if sources.isEmpty {
                    Text("还没有可选的媒体源")
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.faint)
                } else {
                    ForEach(sources) { source in
                        Button {
                            preferred = source.id
                            VersionPrefs.preferredSourceId = source.id
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: preferred == source.id ? "checkmark.circle.fill" : "circle")
                                    .font(.system(size: 12))
                                    .foregroundStyle(preferred == source.id ? Theme.accentInk : Theme.muted)
                                Text(source.name)
                                    .font(.system(size: Tokens.control))
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                                Spacer()
                            }
                            .padding(.horizontal, 8)
                            .padding(.vertical, 5)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                Text("只影响多版本有多个可用条目时的默认挑选，不改条目本身。")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }

            HStack {
                Spacer()
                Button("完成") { dismiss() }
                    .buttonStyle(PrimaryButtonStyle())
            }
        }
        .padding(20)
        .frame(width: 440)
        .background(Theme.surface)
        .onChange(of: mode) { value in
            VersionPrefs.mode = value
        }
    }

    private func modeRow(_ title: String, _ hint: String, _ value: VersionMode) -> some View {
        Button {
            mode = value
        } label: {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: mode == value ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 12))
                    .foregroundStyle(mode == value ? Theme.accentInk : Theme.muted)
                    .padding(.top, 2)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: Tokens.control, weight: .medium))
                        .foregroundStyle(Theme.text)
                    Text(hint)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                }
                Spacer()
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .background(mode == value ? Theme.accentSoft.opacity(0.5) : Color.clear,
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}
