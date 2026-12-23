import SwiftUI

// MARK: - 开关

/// 开关：和 Windows 的 `Switch` 同一套（琥珀轨道 + 白色旋钮）。
///
/// 不用系统的 `.switch`：它的开启色跟着系统强调色走。系统强调色设成石墨色时，
/// 开着的开关也是灰的，看着像禁用；而且和整体的琥珀强调色不一致。
/// 尺寸走 ctrl.switch 令牌（轨 44×26 / 旋钮 20，三端已一致）。
struct DvSwitchStyle: ToggleStyle {
    /// 火车开 / 关的轨道色。IPTV 页传固定琥珀，其它页面默认跟主题强调色。
    var accent: Color = Theme.accent

    @Environment(\.controlSize) private var controlSize
    @Environment(\.isEnabled) private var isEnabled

    // 常规档尺寸走令牌（ctrl.switch，三端已一致）；small 是紧凑变体，单列。
    private var trackWidth: CGFloat { controlSize == .small ? 32 : Tokens.switchTrackWidth }
    private var trackHeight: CGFloat { controlSize == .small ? 20 : Tokens.switchTrackHeight }
    private var knobSize: CGFloat { controlSize == .small ? 14 : Tokens.switchKnob }

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 10) {
            configuration.label
            Spacer(minLength: 12)
            ZStack(alignment: configuration.isOn ? .trailing : .leading) {
                Capsule()
                    .fill(configuration.isOn ? accent : Theme.switchTrack)
                    .frame(width: trackWidth, height: trackHeight)
                // 旋钮一律白色：开关的「头」在彩色轨道上要用白点，
                // 深色圆点压在琥珀上太硬，和系统的开关观感也对不上。
                Circle()
                    .fill(Color.white)
                    .frame(width: knobSize, height: knobSize)
                    .padding((trackHeight - knobSize) / 2)
                    .shadow(color: .black.opacity(0.20), radius: 1.5, y: 0.5)
            }
            .animation(.easeOut(duration: 0.16), value: configuration.isOn)
        }
        // .disabled(true) 不会拦住 onTapGesture，这里自己判断一次。
        .opacity(isEnabled ? 1 : 0.45)
        .contentShape(Rectangle())
        .onTapGesture {
            guard isEnabled else { return }
            configuration.isOn.toggle()
        }
    }
}

// MARK: - 主题勾选框

/// 勾选框：替系统 `.checkbox` —— 系统勾选框的选中色跟系统强调色走，
/// 描边和勾色也和应用主题对不上（和 ThemedMenu 替 `Picker(.menu)`
/// 同一个原因）。
///
/// 自绘方块 18×18、圆角走 radiusBadge：未选中 surface 底 + line 描边，
/// 选中 accent 底 + accent 描边 + onAccent 对勾；和 Windows 端隐式
/// CheckBox 样式同一套尺寸与色板（三端一致）。整行（含标签）可点，
/// 禁用整块压暗 0.45，和 DvSwitchStyle 同档。
struct ThemedCheckbox: ToggleStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 7) {
            ZStack {
                RoundedRectangle(cornerRadius: Theme.radiusBadge)
                    .fill(configuration.isOn ? Theme.accent : Theme.surface)
                RoundedRectangle(cornerRadius: Theme.radiusBadge)
                    .stroke(configuration.isOn ? Theme.accent : Theme.line, lineWidth: 1)
                if configuration.isOn {
                    Image(systemName: "checkmark")
                        .font(.system(size: 10, weight: .bold))
                        .foregroundStyle(Theme.onAccent)
                        .transition(.opacity)
                }
            }
            .frame(width: 18, height: 18)
            .animation(.easeOut(duration: 0.16), value: configuration.isOn)
            configuration.label
        }
        // .disabled(true) 不会拦住 onTapGesture，这里自己判断一次。
        .opacity(isEnabled ? 1 : 0.45)
        .contentShape(Rectangle())
        .onTapGesture {
            guard isEnabled else { return }
            configuration.isOn.toggle()
        }
    }
}

// MARK: - 主题下拉

/// 下拉一项。
struct ThemedMenuOption<Value: Hashable>: Identifiable {
    let value: Value
    let label: String
    var id: Value { value }
}

/// 主题下拉：替系统 `Picker(.menu)` —— 系统菜单浅色外观是白底、
/// 勾和描边跟系统强调色走，和应用主题对不上。
///
/// 按钮文案跟 InputField 同口径（surface 底 + 发丝描边 + 同高），
/// 弹出列表自绘在 popover 里（和 LinePicker / 详情页版本菜单同一思路，
/// 不走 NSMenu）：Theme 卡片底，选中项 accentSoft 底 + accentInk 字 +
/// 主色勾，未选中 Theme.text。颜色全在 Theme 控制下，深浅外观都跟主题。
struct ThemedMenu<Value: Hashable>: View {
    let options: [ThemedMenuOption<Value>]
    @Binding var selection: Value
    /// 按钮固定宽；nil 时跟随父提案。
    var width: CGFloat? = nil
    var placeholder: String = ""
    var disabled: Bool = false

    @State private var open = false

    private var currentLabel: String {
        options.first { $0.value == selection }?.label ?? placeholder
    }

    var body: some View {
        Button {
            open.toggle()
        } label: {
            HStack(spacing: 8) {
                Text(currentLabel)
                    .font(.system(size: Tokens.control))
                    .foregroundStyle(disabled ? Theme.faint : Theme.text)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Spacer(minLength: 8)
                Image(systemName: "chevron.down")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.muted)
            }
            .padding(.horizontal, 11)
            .frame(height: Tokens.inputHeight)
            .frame(width: width)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(Theme.line, lineWidth: 1)
            )
            .contentShape(RoundedRectangle(cornerRadius: Theme.radiusControl))
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .popover(isPresented: $open, arrowEdge: .bottom) {
            list
        }
    }

    private var list: some View {
        ScrollView {
            VStack(spacing: 2) {
                ForEach(options) { option in
                    row(option)
                }
            }
            .padding(6)
        }
        .frame(width: width ?? 220, height: listHeight)
        .background(Theme.surface)
    }

    /// 列表最多约 10 行，超出滚动。
    private var listHeight: CGFloat {
        min(CGFloat(options.count) * 32 + 12, 320)
    }

    private func row(_ option: ThemedMenuOption<Value>) -> some View {
        let selected = option.value == selection
        return Button {
            selection = option.value
            open = false
        } label: {
            HStack(spacing: 8) {
                Text(option.label)
                    .font(.system(size: Tokens.control))
                    .foregroundStyle(selected ? Theme.accentInk : Theme.text)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Spacer(minLength: 8)
                if selected {
                    Image(systemName: "checkmark")
                        .font(.system(size: 10, weight: .bold))
                        .foregroundStyle(Theme.accentInk)
                }
            }
            .padding(.horizontal, 9)
            .frame(height: 30)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(selected ? Theme.accentSoft : Color.clear,
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl - 2))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        // 选中态补 isSelected 语义：自绘行系统不带勾选状态，
        // VoiceOver 读不出「当前选中的是哪一项」。
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}
