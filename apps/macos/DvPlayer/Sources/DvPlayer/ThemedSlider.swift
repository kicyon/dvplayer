import AppKit
import SwiftUI

/// 设置页 / 播放页字幕面板用的滑块：左段主题色、右段中性轨道，旋钮保留系统外观。
///
/// 用 `NSSlider` 而不是自绘的 SwiftUI Slider：PlayerWindow 的方向键转发依赖
/// `responder is NSSlider`（见 PlayerWindow.isTextOrSlider），原生点击 / 拖动 /
/// 键盘 / 无障碍也都能照常工作。
struct ThemedSlider: NSViewRepresentable {
    let value: Binding<Double>
    var range: ClosedRange<Double>
    var step: Double? = nil
    var onEditingChanged: ((Bool) -> Void)? = nil
    var isEnabled: Bool = true
    var controlSize: NSControl.ControlSize = .regular

    init(value: Binding<Double>, in range: ClosedRange<Double>,
         step: Double? = nil, onEditingChanged: ((Bool) -> Void)? = nil,
         isEnabled: Bool = true, controlSize: NSControl.ControlSize = .regular) {
        self.value = value
        self.range = range
        self.step = step
        self.onEditingChanged = onEditingChanged
        self.isEnabled = isEnabled
        self.controlSize = controlSize
    }

    func makeNSView(context: Context) -> ThemedSliderControl {
        let slider = ThemedSliderControl()
        // 必须在设其它 cell 属性之前换：换 cell 会重置状态。
        slider.cell = ThemedSliderCell()
        slider.isContinuous = true
        slider.target = context.coordinator
        slider.action = #selector(Coordinator.valueChanged(_:))
        return slider
    }

    func updateNSView(_ slider: ThemedSliderControl, context: Context) {
        context.coordinator.parent = self
        slider.minValue = range.lowerBound
        slider.maxValue = range.upperBound
        slider.isEnabled = isEnabled
        slider.controlSize = controlSize
        slider.onEditingChanged = onEditingChanged
        let clamped = min(max(value.wrappedValue, range.lowerBound), range.upperBound)
        if abs(slider.doubleValue - clamped) > 0.000_001 {
            slider.doubleValue = clamped
        }
    }

    /// NSSlider 的 intrinsic width 比可用空间小；撑满外层给的宽度。
    ///
    /// 高度**永远**用 intrinsic：播放页浮层是 `maxHeight: .infinity` 的叠层，
    /// 会把「剩下的整块高度」当 proposal 递进来；跟着 proposal 走的话滑杆会被
    /// 拉成几十 pt 的高柱、轨道悬在中间，面板看起来松得离谱（字幕 / 弹幕面板都中过）。
    /// 留 4pt 余量只是让拖拽好点一点，轨道依旧画在视图正中。
    func sizeThatFits(_ proposal: ProposedViewSize,
                      nsView: ThemedSliderControl,
                      context: Context) -> CGSize? {
        let height = max(nsView.intrinsicContentSize.height, 18)
        return CGSize(width: proposal.width ?? nsView.intrinsicContentSize.width,
                      height: height)
    }

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    final class Coordinator: NSObject {
        var parent: ThemedSlider

        init(parent: ThemedSlider) { self.parent = parent }

        @objc func valueChanged(_ sender: ThemedSliderControl) {
            var next = sender.doubleValue
            if let step = parent.step, step > 0 {
                let lower = parent.range.lowerBound
                next = lower + ((next - lower) / step).rounded() * step
                next = min(max(next, lower), parent.range.upperBound)
                if abs(sender.doubleValue - next) > 0.000_001 {
                    sender.doubleValue = next
                }
            }
            parent.value.wrappedValue = next
        }
    }
}

/// 原生 NSSlider + 编辑起止通知。`super.mouseDown` 内部跑完整拖拽循环，
/// 返回时就是松手了；键盘也包一层，让 `onEditingChanged` 和 SwiftUI Slider 同语义。
final class ThemedSliderControl: NSSlider {
    var onEditingChanged: ((Bool) -> Void)?

    override func mouseDown(with event: NSEvent) {
        onEditingChanged?(true)
        super.mouseDown(with: event)
        onEditingChanged?(false)
    }

    override func keyDown(with event: NSEvent) {
        onEditingChanged?(true)
        super.keyDown(with: event)
        onEditingChanged?(false)
    }
}

final class ThemedSliderCell: NSSliderCell {
    override func draw(withFrame cellFrame: NSRect, in controlView: NSView) {
        // 自己算轨道几何：AppKit 的 trackRect / knobRect 依赖 cell.controlView，
        // 而自定义绘制时不一定设好；knobThickness 跟着 controlSize 走。
        let thickness = max(1, knobThickness)
        let trackHeight = min(cellFrame.height, thickness * 0.55)
        let sideInset = thickness / 2
        let track = NSRect(x: cellFrame.minX + sideInset,
                           y: cellFrame.midY - trackHeight / 2,
                           width: max(0, cellFrame.width - 2 * sideInset),
                           height: trackHeight)
        guard !track.width.isZero, !track.height.isZero else { return }
        let radius = track.height / 2
        let alpha: CGFloat = (controlView as? NSControl)?.isEnabled == false ? 0.5 : 1

        let trackPath = NSBezierPath(roundedRect: track, xRadius: radius, yRadius: radius)
        Self.neutralTrack.withAlphaComponent(alpha).setFill()
        trackPath.fill()

        let span = maxValue - minValue
        let fraction = span > 0 ? (doubleValue - minValue) / span : 0
        let filled = min(max(fraction, 0), 1)
        if filled > 0 {
            let rect = NSRect(x: track.minX, y: track.minY,
                              width: track.width * CGFloat(filled), height: track.height)
            let path = NSBezierPath(roundedRect: rect, xRadius: radius, yRadius: radius)
            // 换主题后 Theme.refreshWindows() 触发重绘，这里读到的是新主色。
            AccentSettings.effectiveFill.withAlphaComponent(alpha).setFill()
            path.fill()
        }

        // 旋钮走 AppKit 原生绘制：白色 / 系统外观、深浅色、缩放都跟着系统走。
        let knobX = track.minX + track.width * CGFloat(filled) - thickness / 2
        let knob = NSRect(x: knobX, y: cellFrame.midY - thickness / 2,
                          width: thickness, height: thickness)
        super.drawKnob(knob)
    }

    /// 右段中性轨道：和 Theme.switchTrack 同一套值，深浅切换由 AppKit 动态色解析。
    private static let neutralTrack = NSColor(name: nil) { appearance in
        appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
            ? NSColor(hex: 0x3A3A46)
            : NSColor(hex: 0xCDD2DA)
    }
}
