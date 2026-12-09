import AppKit
import SwiftUI

/// 横向行里的滚轮桥：鼠标停在横向行上滚「纵向」滚轮时，把事件交给页面的
/// 纵向滚动。
///
/// AppKit 的 `NSScrollView` 会把落在自己身上的滚轮事件吃掉——横向行不用
/// 纵向滚动，但事件也不会再传给外层页面，结果就是鼠标一停在海报行上，
/// 整页就滚不动了（Windows 那版就有这个毛病）。这里在事件到达横向行之前
/// 先拦下来，纵向的转给外层的页面滚动，横向的照旧。
struct RowWheelBridge: NSViewRepresentable {
    func makeNSView(context: Context) -> NSView {
        RowWheelView(frame: .zero)
    }

    func updateNSView(_ view: NSView, context: Context) {}
}

final class RowWheelView: NSView {
    private var monitor: Any?

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window == nil {
            removeMonitor()
        } else {
            installMonitor()
        }
    }

    deinit {
        removeMonitor()
    }

    private func installMonitor() {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: .scrollWheel) { [weak self] event in
            guard let self,
                  let window = self.window,
                  event.window === window else { return event }

            // 只处理指针确实在这一行上的事件。
            let point = self.convert(event.locationInWindow, from: nil)
            guard self.bounds.contains(point) else { return event }

            // 横向手势（触控板左右滑）留给横向行自己。
            guard abs(event.scrollingDeltaY) > abs(event.scrollingDeltaX) else { return event }

            // 找外层能纵向滚的那个（横向行自己的 document 不够高，会被跳过）。
            guard let page = self.verticalScrollAncestor else { return event }
            page.scrollWheel(with: event)
            return nil
        }
    }

    private func removeMonitor() {
        if let monitor {
            NSEvent.removeMonitor(monitor)
            self.monitor = nil
        }
    }

    private var verticalScrollAncestor: NSScrollView? {
        var node: NSView? = superview
        while let current = node {
            if let scroll = current as? NSScrollView,
               let document = scroll.documentView,
               document.bounds.height > scroll.contentView.bounds.height + 1 {
                return scroll
            }
            node = current.superview
        }
        return nil
    }
}

/// 横向行「滚到第 N 项」：SwiftUI 的 `scrollTo` 在单元格刚插入时不可靠，
/// 这里直接找到行自己的 NSScrollView 设横向偏移（选集快捷段 / 1-30、31-60 用）。
struct RowJumpBridge: NSViewRepresentable {
    var targetX: CGFloat
    var token: Int

    func makeNSView(context: Context) -> NSView {
        RowJumpView(frame: .zero)
    }

    func updateNSView(_ view: NSView, context: Context) {
        (view as? RowJumpView)?.apply(targetX: targetX, token: token)
    }
}

final class RowJumpView: NSView {
    private var lastToken = Int.min

    func apply(targetX: CGFloat, token: Int) {
        guard token != lastToken else { return }
        lastToken = token
        guard token > 0 else { return }

        // 等这一轮布局落定，卡片进 HStack 后再算偏移。
        DispatchQueue.main.async { [weak self] in
            self?.scroll(to: targetX)
        }
    }

    private func scroll(to targetX: CGFloat) {
        guard let scroll = rowScroll, let document = scroll.documentView else {
            NSLog("[RowJump] no row scroll targetX=%.0f", targetX)
            return
        }

        let maxX = max(0, document.bounds.width - scroll.contentView.bounds.width)
        let x = min(max(0, targetX), maxX)
        scroll.contentView.scroll(to: NSPoint(x: x, y: scroll.contentView.bounds.origin.y))
        scroll.reflectScrolledClipView(scroll.contentView)
    }

    /// 背景视图和这一行的 `NSScrollView` 在同一个 SwiftUI 容器里，
    /// 按兄弟节点找，比顺着 superview 往上碰运气稳。
    private var rowScroll: NSScrollView? {
        var node: NSView? = superview
        while let current = node {
            if String(describing: type(of: current)).contains("PlatformGroupContainer") {
                for sibling in current.subviews {
                    if let scroll = Self.firstHorizontalScroll(in: sibling) {
                        return scroll
                    }
                }
            }
            node = current.superview
        }

        // 兜底：上一级能横向滚的那个。
        return horizontalScrollAncestor
    }

    private static func firstHorizontalScroll(in view: NSView) -> NSScrollView? {
        if let scroll = view as? NSScrollView,
           let document = scroll.documentView,
           document.bounds.width > scroll.contentView.bounds.width + 1 {
            return scroll
        }

        for child in view.subviews {
            if let found = firstHorizontalScroll(in: child) {
                return found
            }
        }

        return nil
    }

    private var horizontalScrollAncestor: NSScrollView? {
        var node: NSView? = superview
        while let current = node {
            if let scroll = current as? NSScrollView,
               let document = scroll.documentView,
               document.bounds.width > scroll.contentView.bounds.width + 1 {
                return scroll
            }
            node = current.superview
        }
        return nil
    }
}

/// 横向行滚动偏移桥：把行当前的横向偏移报回 SwiftUI。
///
/// 触控板滚动不走箭头的 `move()`，`index` 不会动——不同步偏移的话，
/// 滚走了再点箭头会从起点翻回去。
struct RowOffsetBridge: NSViewRepresentable {
    var onScroll: (CGFloat, CGFloat) -> Void

    func makeNSView(context: Context) -> NSView {
        RowOffsetView(frame: .zero)
    }

    func updateNSView(_ view: NSView, context: Context) {
        (view as? RowOffsetView)?.onScroll = onScroll
    }
}

final class RowOffsetView: NSView {
    var onScroll: ((CGFloat, CGFloat) -> Void)?

    private var observation: NSKeyValueObservation?
    private var lastX: CGFloat = -1
    private var hasReported = false
    private var attachTries = 0

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        observation?.invalidate()
        observation = nil
        lastX = -1
        hasReported = false
        guard window != nil else { return }
        // 等这一轮布局落定，行自己的 NSScrollView 才在层级里。
        DispatchQueue.main.async { [weak self] in self?.attach() }
    }

    deinit {
        observation?.invalidate()
    }

    private func attach() {
        guard observation == nil, window != nil else { return }
        attachTries += 1
        guard let scroll = Self.rowScroll(for: self) else {
            // 还没就位：隔 0.1s 再找。同一帧里密集重试会在布局落定前
            // 就把次数烧完（20 次全在 2ms 内）。视图销毁了 weak self 会停。
            if attachTries < 50 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    self?.attach()
                }
            }
            return
        }
        observation = scroll.contentView.observe(\.bounds, options: [.new, .initial]) { [weak self] _, _ in
            self?.report(scroll)
        }
    }

    private func report(_ scroll: NSScrollView) {
        guard let document = scroll.documentView else { return }
        let x = scroll.contentView.bounds.origin.x
        let maxX = max(0, document.bounds.width - scroll.contentView.bounds.width)
        // 第一报无条件送出去（挂载时偏移 0，index 也要同步）；
        // 之后差不到 2 点不重报，省得空刷。
        guard !hasReported || abs(x - lastX) >= 2 else { return }
        hasReported = true
        lastX = x
        onScroll?(x, maxX)
    }

    /// 和 `RowJumpView` 同一套找法：按兄弟节点找这一行的横向 NSScrollView。
    /// 先认 SwiftUI 放背景视图的容器（按类型名 PlatformGroupContainer）；类型名
    /// 是 SwiftUI 的内部实现，哪天改名就认不出来了——所以同时逐级往上记一个
    /// 不依赖类型名的候选：祖先子树里第一个横向可滚的视图。背景视图就贴在行的
    /// NSScrollView 旁边，往上第一个命中的通常就是这一行的；更高一级真出现
    /// 类型名容器时仍以它为准。
    private static func rowScroll(for view: NSView) -> NSScrollView? {
        var node: NSView? = view.superview
        var fallback: NSScrollView?
        while let current = node {
            if String(describing: type(of: current)).contains("PlatformGroupContainer") {
                for sibling in current.subviews {
                    if let scroll = firstHorizontalScroll(in: sibling) {
                        return scroll
                    }
                }
            } else if fallback == nil {
                fallback = firstHorizontalScroll(in: current)
            }
            node = current.superview
        }

        // 兜底：类型名没认出来时，用逐级记下的候选（含「上一级自己能横向滚」
        // 的情形：firstHorizontalScroll 先查自身再查子树）。
        return fallback
    }

    private static func firstHorizontalScroll(in view: NSView) -> NSScrollView? {
        if let scroll = view as? NSScrollView,
           let document = scroll.documentView,
           document.bounds.width > scroll.contentView.bounds.width + 1 {
            return scroll
        }

        for child in view.subviews {
            if let found = firstHorizontalScroll(in: child) {
                return found
            }
        }

        return nil
    }
}
