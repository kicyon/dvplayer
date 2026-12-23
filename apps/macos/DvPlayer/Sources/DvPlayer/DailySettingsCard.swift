import SwiftUI
import DvCore

/// 设置页「内容与同步 → 每日推荐」卡片：MoviePilot 地址 / Token。
///
/// 两项都是可选的：没填 MoviePilot 时媒体源里没有的条目只能看，不能订阅。
/// TMDB 连接（API Key / 代理）在同分组的「刮削设置」卡片里。
struct DailySettingsCard: View {
    @EnvironmentObject private var state: AppState

    @State private var testing = false
    @State private var testStatus: String?
    @State private var testOK = false

    var body: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "每日推荐")
                Text("打开应用时取 TMDB 和豆瓣的热门。媒体源里有的点开直接进详情，"
                     + "没有的可以一键推到 MoviePilot 订阅。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "MoviePilot 地址")
                    InputField(placeholder: "https://moviepilot.example.com",
                               text: binding(\.moviePilotUrl))
                }

                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "MoviePilot API Token")
                    SecretInputField(placeholder: "MoviePilot 设置 → API 里的 Token",
                                     text: binding(\.moviePilotToken))
                }

                HStack(spacing: 10) {
                    Button(testing ? "测试中…" : "测试连接") { test() }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(testing)

                    if let testStatus {
                        Text(testStatus)
                            .font(.system(size: 12.5))
                            .foregroundStyle(testOK ? Theme.success : Theme.danger)
                            .lineLimit(2)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }

                Text("订阅时会优先用 TMDB id；豆瓣条目没有 id，MoviePilot 按标题识别，识别不到时会提示。")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    // MARK: - 绑定与动作

    /// 边输入边写回设置，清空就当作没填。
    private func binding(_ keyPath: WritableKeyPath<AppSettings, String?>) -> Binding<String> {
        Binding(
            get: { state.settings[keyPath: keyPath] ?? "" },
            set: { value in
                let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
                state.settings[keyPath: keyPath] = trimmed.isEmpty ? nil : trimmed
                state.settings.save()
                SyncAutoRunner.scheduleLocalChange(state: state)
                testStatus = nil
            })
    }

    private func test() {
        let base = state.settings.moviePilotUrl ?? ""
        let token = state.settings.moviePilotToken ?? ""
        testing = true
        testStatus = nil
        Task {
            do {
                let message = try await DailyAPI.checkPilot(base: base, token: token)
                await MainActor.run {
                    testOK = true
                    testStatus = message
                    testing = false
                }
            } catch {
                await MainActor.run {
                    testOK = false
                    testStatus = error.localizedDescription
                    testing = false
                }
            }
        }
    }
}
