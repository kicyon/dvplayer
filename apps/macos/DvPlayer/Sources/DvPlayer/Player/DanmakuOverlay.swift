import SwiftUI
import QuartzCore
import DvCore

/// 单调墙钟（毫秒）：基于 mach 绝对时间，不受系统时间调整影响。
/// 弹幕插值的锚点都用它打点。
enum DanmakuClock {
    static func nowMs() -> Double { CACurrentMediaTime() * 1000 }
}

/// 一次位置采样：播放位置（秒）+ 采样那一刻的墙钟。
///
/// 覆盖层用锚点外推出更细的时间：mpv 的位置上报只有几 Hz，直接按上报值画
/// 会一跳一跳；锚点和位置必须同一次更新里落定（`PlayerSession` 在收到
/// 上报 / 暂停 / 倍速变化时重新采样），否则会出现「新位置 + 旧锚点」的帧，
/// 看着就是往前跳一帧再拽回来（卡顿加拖影）。
///
/// 上报值和锚点外推值之间总有一点时基差（上报量化、主线程排队延迟），
/// 每次上报直接重锚就等于每几百毫秒把画面拽一下；小误差改由
/// [follow] 折成渐进修正（[correctionSeconds] / [correctionDurationMs]）
/// 在数百毫秒至 2 秒内吸收，跳播 / 大幅回跳 / 倍速切换才硬重锚。小误差
/// 速率口径与 Windows `DanmakuPositionSample` 同构但放得更缓（±10% vs
/// ±50%），修正造成的速度摆幅压到感知不可辨；回跳阈值 macOS 单独放宽：
/// 位置上报经主线程队列派发，弹幕密集期派发延迟抖动可达数百毫秒，按固定
/// 小阈值硬重锚会让整个覆盖层向后瞬移再被下一条上报拽回（闪烁），
/// 上限内的回跳改为渐进吸收（吸收速度不超过播放速度，画面不会倒退）。
struct DanmakuPositionSample: Equatable, Sendable {
    /// 播放位置（秒）。
    var position: Double = 0
    /// 采样墙钟（`DanmakuClock.nowMs()`）。
    var stampedAtMs: Double = 0
    var paused: Bool = false
    var speed: Double = 1
    /// 渐进修正总量（秒）：上报值与外推值的小误差，摊在修正时长里吸收。
    var correctionSeconds: Double = 0
    /// 修正时长（毫秒）；0 = 无修正。
    var correctionDurationMs: Double = 0

    /// 小误差最多按当前速度的 ±10% 吸收。修正本身会造成速度摆幅（时快时慢），
    /// 摆幅幅度 = |delta| / horizon，速率放得越猛摆得越厉害；取 10% 让单条
    /// 上报的修正速度偏离不超过 ±0.1x，感知上不可辨。
    static let correctionRateFraction = 0.1
    /// 修正时长下限 / 上限（毫秒）。上限放宽到 2s 有两个作用：
    /// 1. 回跳硬重锚阈值 = speed × maxCorrectionMs / 1000（= 2s × 速度），
    ///    派发延迟抖动造成的回跳几乎全部落入渐进吸收，画面不会倒退；
    /// 2. 大误差摊在更长时长里吸收，速率更缓。
    static let minCorrectionMs = 100.0
    static let maxCorrectionMs = 2000.0
    /// 小于这个误差直接重锚，不值得开修正。
    static let negligibleDelta = 0.0002

    static func now(position: Double, paused: Bool, speed: Double) -> DanmakuPositionSample {
        DanmakuPositionSample(position: position, stampedAtMs: DanmakuClock.nowMs(),
                              paused: paused, speed: speed)
    }

    /// 当前墙钟对应的媒体位置：锚点外推 + 小误差渐进吸收；暂停冻结在锚点。
    func displayPosition(nowMs: Double) -> Double {
        if paused || stampedAtMs <= 0 {
            return position
        }
        let elapsed = DanmakuInterpolation.elapsedMs(anchorMs: stampedAtMs, frameMs: nowMs,
                                                     speed: speed) / 1000.0
        var correction = 0.0
        if correctionSeconds != 0, correctionDurationMs > 0 {
            // 修正进度与外推共用同一个过期封顶：锚点过期（主线程停摆 /
            // 回调断流）时外推冻结，修正也一起冻结，避免「外推停了、
            // 负修正还在走」把画面拽向后方。正常节奏下上报 ~165ms 一次，
            // 锚点不会过期，修正速率不受影响。
            let freshProgress = (nowMs - stampedAtMs) / correctionDurationMs
            let staleCap = elapsed / (correctionDurationMs / 1000.0 * speed)
            let progress = min(max(min(freshProgress, staleCap), 0), 1)
            correction = correctionSeconds * progress
        }
        return position + elapsed + correction
    }

    /// 位置上报到达时跟进：小误差渐进吸收；跳播 / 大幅回跳 / 暂停倍速切换 /
    /// 误差过大才硬重锚。墙钟只给测试注入，线上走 `DanmakuClock`。
    func follow(position: Double, paused: Bool, speed: Double,
                nowMs: Double? = nil) -> DanmakuPositionSample {
        let now = nowMs ?? DanmakuClock.nowMs()
        let nextSpeed = min(max(speed, 0.1), 4)
        let oldSpeed = min(max(self.speed, 0.1), 4)
        if stampedAtMs <= 0 || paused != self.paused || abs(nextSpeed - oldSpeed) > 0.000001 {
            return DanmakuPositionSample(position: position, stampedAtMs: now,
                                         paused: paused, speed: nextSpeed)
        }
        if paused {
            return DanmakuPositionSample(position: position, stampedAtMs: now,
                                         paused: true, speed: nextSpeed)
        }
        let current = displayPosition(nowMs: now)
        let delta = position - current
        // 往前偏差超过可吸收上限视为跳播，硬重锚。
        let maxCorrection = nextSpeed * Self.correctionRateFraction
            * Self.maxCorrectionMs / 1000.0
        // 回跳上限：吸收回跳的修正速度不能高于播放速度本身，否则修正期间
        // 弹幕会整体倒退；取最慢修正时长内的最大位移（speed × maxCorrectionMs）。
        // 上限内的回跳一律渐进吸收：位置上报经主线程队列派发，弹幕密集期派发
        // 延迟抖动可达数百毫秒，直接硬重锚会让整个覆盖层向后瞬移、再被下一
        // 条上报拽回（闪烁）；超过上限才视为 seek / 重播。
        let maxBackward = nextSpeed * Self.maxCorrectionMs / 1000.0
        if delta > maxCorrection || delta < -maxBackward {
            return DanmakuPositionSample(position: position, stampedAtMs: now,
                                         paused: false, speed: nextSpeed)
        }
        if abs(delta) < Self.negligibleDelta {
            return DanmakuPositionSample(position: position, stampedAtMs: now,
                                         paused: false, speed: nextSpeed)
        }
        let horizon = min(max(abs(delta) / (nextSpeed * Self.correctionRateFraction) * 1000.0,
                              Self.minCorrectionMs), Self.maxCorrectionMs)
        return DanmakuPositionSample(position: current, stampedAtMs: now, paused: false,
                                     speed: nextSpeed, correctionSeconds: delta,
                                     correctionDurationMs: horizon)
    }
}

/// 两次位置上报之间的插值。
enum DanmakuInterpolation {
    /// 插值时间（毫秒）。
    ///
    /// `anchorMs` 是位置被采样那一刻的墙钟；`frameMs` 是当前墙钟。
    /// 帧比锚点旧（刚换锚点的那一帧）夹成 0，宁可停一帧也不往前跳；
    /// 倍速播放时外推按 `speed` 放大，跟住真实时钟；`capMs` 封顶，
    /// 防锚点过期（暂停恢复 / 回调断流）后外推飞走。
    static func elapsedMs(anchorMs: Double, frameMs: Double, speed: Double,
                          capMs: Double = 400) -> Double {
        let elapsed = min(max(frameMs - anchorMs, 0), capMs)
        return elapsed * min(max(speed, 0.1), 4)
    }
}

/// 视频内容矩形（不含黑边），纯数值便于测试。
struct DanmakuContentRect: Equatable, Sendable {
    var width: Double
    var height: Double
    var offsetX: Double
    var offsetY: Double
}

/// mpv 按 `aspect` 在整窗里画内容：fit / 强制比例留黑边，fill（panscan）
/// 放大裁切，stretch 拉伸铺满。返回弹幕应该使用的矩形和相对窗口左上角的偏移。
/// 口径与 Android `danmakuContentRect` 一致。
func danmakuContentRect(boxWidth: Double, boxHeight: Double,
                        aspect: PlayerAspect, videoAspect: Double) -> DanmakuContentRect {
    guard boxWidth > 1, boxHeight > 1 else {
        return DanmakuContentRect(width: 0, height: 0, offsetX: 0, offsetY: 0)
    }
    let a: Double
    switch aspect {
        case .ratio16x9: a = 16.0 / 9.0
        case .ratio4x3: a = 4.0 / 3.0
        default: a = videoAspect > 0.1 ? videoAspect : 16.0 / 9.0
    }
    let boxAspect = boxWidth / boxHeight
    let w: Double
    let h: Double
    switch aspect {
        case .stretch:
            w = boxWidth
            h = boxHeight
        case .fill:
            // panscan 裁切填满：内容矩形是不裁切时的完整尺寸，可能超出窗口。
            if a > boxAspect {
                w = boxHeight * a
                h = boxHeight
            } else {
                w = boxWidth
                h = boxWidth / a
            }
        default:
            if a > boxAspect {
                w = boxWidth
                h = boxWidth / a
            } else {
                w = boxHeight * a
                h = boxHeight
            }
    }
    return DanmakuContentRect(width: w, height: h,
                              offsetX: (boxWidth - w) / 2, offsetY: (boxHeight - h) / 2)
}

/// 弹幕字形路径缓存：CoreText 把一串字转成 CGPath（文本坐标系：y 向上、
/// 基线在 y=0、笔从 x=0 起）。生成贴图时转一次路径；字号跟着窗口尺寸连续变，
/// 按 0.25pt 取整做缓存键。
enum DanmakuGlyphs {
    private static let lock = NSLock()
    private static var fontCache: [String: CTFont] = [:]
    private static var pathCache: [String: CGPath] = [:]
    private static let cacheLimit = 2048

    static func font(name: String, size: Double) -> CTFont? {
        guard size > 1, size.isFinite else { return nil }
        let key = "\(name)|\(String(format: "%.2f", size))"
        lock.lock()
        defer { lock.unlock() }
        if let cached = fontCache[key] { return cached }
        let font = CTFontCreateWithName(name as CFString, CGFloat(size), nil)
        if fontCache.count >= cacheLimit { fontCache.removeAll(keepingCapacity: true) }
        fontCache[key] = font
        return font
    }

    /// 一串字的字形路径；空串返回 nil。
    static func path(_ text: String, font: CTFont, name: String, size: Double) -> CGPath? {
        guard !text.isEmpty else { return nil }
        let key = "\(name)|\(String(format: "%.2f", size))|\(text)"
        lock.lock()
        defer { lock.unlock() }
        if let cached = pathCache[key] { return cached }
        let made = build(text, font: font)
        if pathCache.count >= cacheLimit { pathCache.removeAll(keepingCapacity: true) }
        pathCache[key] = made
        return made
    }

    private static func build(_ text: String, font: CTFont) -> CGPath {
        let path = CGMutablePath()
        let attributed = NSAttributedString(string: text, attributes: [.font: font])
        let line = CTLineCreateWithAttributedString(attributed)
        guard let runs = CTLineGetGlyphRuns(line) as? [CTRun] else { return path }
        for run in runs {
            let count = CTRunGetGlyphCount(run)
            guard count > 0 else { continue }
            let stringRange = CTRunGetStringRange(run)
            let runOffset = CTLineGetOffsetForStringIndex(line, stringRange.location, nil)
            var glyphs = [CGGlyph](repeating: 0, count: count)
            var positions = [CGPoint](repeating: .zero, count: count)
            CTRunGetGlyphs(run, CFRange(location: 0, length: count), &glyphs)
            CTRunGetPositions(run, CFRange(location: 0, length: count), &positions)
            // 弹幕基本是 CJK，fallback 极少；统一用主字体取字形路径，
            // 字体里没有的字形 CTFontCreatePathForGlyph 会返回 nil，跳过即可。
            for i in 0..<count {
                let glyph = glyphs[i]
                guard let glyphPath = CTFontCreatePathForGlyph(font, glyph, nil) else {
                    continue
                }
                let transform = CGAffineTransform(translationX: runOffset + positions[i].x,
                                                  y: positions[i].y)
                path.addPath(glyphPath, transform: transform)
            }
        }
        return path
    }
}

/// 一条弹幕的位图贴图：描边 + 填充一次性Rasterize 成 CGImage，每帧只算落点
/// 贴图。中文字形轮廓每帧做矢量变换 + 描边填充在主线程太贵（掉帧就是卡顿
/// 瞬移感），Windows 端同因早已改走缓存贴图。
struct DanmakuSprite {
    /// 绘制载体；scale 与贴图栅格一致，Canvas 上 1:1 落像素。
    let image: Image
    /// 逻辑尺寸（点）。
    let width: Double
    let height: Double
    /// 字形路径原点 (0, 0)（基线起笔处）在贴图内的偏移（点，y 向下）。
    let originX: Double
    let originY: Double
    /// 字形 bbox 的水平中心（固定弹幕水平居中用）。
    let centerBias: Double
    let ascent: CGFloat
    let descent: CGFloat
    /// 位图占用字节（缓存淘汰预算用）。
    let bytes: Int
}

/// 贴图缓存：键是（文本, 字体, 字号 0.25pt 档, 颜色, 描边 0.25pt 档, 不透明度,
/// 栅格倍率 0.25 档）；字节 / 条数双上限，超出按先进先出淘汰。
enum DanmakuSprites {
    struct Key: Hashable {
        let text: String
        let fontName: String
        let fontSize: Int
        let color: Int
        let outline: Int
        let opacity: Int
        let scale: Int
    }

    private static let lock = NSLock()
    private static var cache: [Key: DanmakuSprite] = [:]
    private static var order: [Key] = []
    private static var bytes = 0
    private static let cacheLimit = 2048
    private static let byteBudget = 64 * 1024 * 1024
    /// 单张贴图上限（像素）：异常超长弹幕不生成超大位图，超了就不画。
    private static let spritePixelLimit = 16 * 1024 * 1024

    /// 取贴图；没有就生成并缓存。返回 nil 表示这条不画（超长 / 字形缺失）。
    static func sprite(text: String, fontName: String, fontSize: Double, color: Int,
                       outlineWidth: Double, opacity: Double,
                       backing: Double) -> DanmakuSprite? {
        let key = quantizedKey(text: text, fontName: fontName, fontSize: fontSize,
                               color: color, outlineWidth: outlineWidth, opacity: opacity,
                               backing: backing)
        return getOrCreate(key: key)
    }

    /// 查缓存，未命中就生成并写入。绘制循环与预热共用：预热生成的贴图必须
    /// 真正入缓存，否则同一条弹幕在整个预热窗口内每帧都被重复栅格化再丢弃
    /// （实测一次播放 96% 的栅格化是这种重复；爆发期主线程被无用功占满，
    /// 覆盖层掉帧到 ~17fps，弹幕看着卡住不动，而 mpv 视频走自己的线程不受影响）。
    private static func getOrCreate(key: Key) -> DanmakuSprite? {
        lock.lock()
        let cached = cache[key]
        lock.unlock()
        if let cached { return cached }
        let made = build(key: key)
        guard let made else { return nil }
        lock.lock()
        cache[key] = made
        order.append(key)
        bytes += made.bytes
        trimLocked()
        lock.unlock()
        return made
    }

    /// 提前准备未来一小段时间内要进画面的贴图：每帧最多 2 张 / 3ms，
    /// 避免新弹幕成批出现的那一帧同步Rasterize 卡一下。
    static func prewarm(plan: DanmakuPlan, seconds: Double, fontName: String,
                        scale: Double, outlineWidth: Double, opacity: Double,
                        backing: Double) {
        let horizon = seconds + 0.8
        let started = CACurrentMediaTime()
        var made = 0
        for event in plan.events {
            guard event.start > seconds, event.start <= horizon else { continue }
            let fontSize = Double(event.size) * scale
            let key = quantizedKey(text: event.text, fontName: fontName, fontSize: fontSize,
                                   color: event.color, outlineWidth: outlineWidth,
                                   opacity: opacity, backing: backing)
            lock.lock()
            let hit = cache[key] != nil
            lock.unlock()
            if hit { continue }
            if getOrCreate(key: key) != nil { made += 1 }
            if made >= 2 || (CACurrentMediaTime() - started) * 1000 > 3 { break }
        }
    }

    private static func quantizedKey(text: String, fontName: String, fontSize: Double,
                                     color: Int, outlineWidth: Double, opacity: Double,
                                     backing: Double) -> Key {
        Key(text: text, fontName: fontName,
            fontSize: Int((fontSize * 4).rounded()),
            color: color,
            outline: Int((outlineWidth * 4).rounded()),
            opacity: Int((opacity * 1000).rounded()),
            scale: Int((backing * 4).rounded()))
    }

    private static func build(key: Key) -> DanmakuSprite? {
        let size = Double(key.fontSize) / 4.0
        let outlineWidth = Double(key.outline) / 4.0
        let opacity = Double(key.opacity) / 1000.0
        let backing = Double(key.scale) / 4.0
        guard let font = DanmakuGlyphs.font(name: key.fontName, size: size),
              let path = DanmakuGlyphs.path(key.text, font: font, name: key.fontName,
                                            size: size) else { return nil }
        let bbox = path.boundingBox
        guard bbox.width > 0.5, bbox.height > 0.5 else { return nil }
        // 描边以字形轮廓为中心，可见外描边是宽度的一半；贴图四周留出描边余量。
        let pad = outlineWidth / 2.0 + 1.0
        let w = bbox.width + pad * 2
        let h = bbox.height + pad * 2
        let pxW = Int((w * backing).rounded())
        let pxH = Int((h * backing).rounded())
        guard pxW > 0, pxH > 0, pxW * pxH <= spritePixelLimit else { return nil }
        // 字形坐标（y 向上、基线 0）→ 贴图逻辑坐标（y 向下、顶左上）：
        //   sx = gx - bboxX + pad ; sy = (bboxY + bboxH) - gy + pad
        // 上下文原生 y 向上，d 取 +backing 即得正立贴图（探针实测）。
        let transform = CGAffineTransform(a: CGFloat(backing), b: 0, c: 0,
                                          d: CGFloat(backing),
                                          tx: CGFloat((pad - bbox.origin.x) * backing),
                                          ty: CGFloat((pad - bbox.origin.y) * backing))
        guard let ctx = CGContext(data: nil, width: pxW, height: pxH, bitsPerComponent: 8,
                                  bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        ctx.concatenate(transform)
        if outlineWidth > 0 {
            ctx.setStrokeColor(red: 0, green: 0, blue: 0, alpha: opacity)
            ctx.setLineWidth(CGFloat(outlineWidth))
            ctx.addPath(path)
            ctx.strokePath()
        }
        ctx.setFillColor(red: CGFloat((key.color >> 16) & 0xFF) / 255.0,
                         green: CGFloat((key.color >> 8) & 0xFF) / 255.0,
                         blue: CGFloat(key.color & 0xFF) / 255.0,
                         alpha: opacity)
        ctx.addPath(path)
        ctx.fillPath()
        guard let finalImage = ctx.makeImage() else { return nil }

        return DanmakuSprite(image: Image(decorative: finalImage, scale: backing,
                                          orientation: .up),
                             width: w, height: h,
                             originX: pad - bbox.origin.x,
                             originY: bbox.height + pad + bbox.origin.y,
                             centerBias: bbox.origin.x + bbox.width / 2.0,
                             ascent: CTFontGetAscent(font),
                             descent: CTFontGetDescent(font),
                             bytes: pxW * pxH * 4)
    }

    private static func trimLocked() {
        while order.count > 1,
              bytes > byteBudget || cache.count > cacheLimit,
              let oldest = order.first {
            order.removeFirst()
            if let gone = cache.removeValue(forKey: oldest) {
                bytes -= gone.bytes
            }
        }
    }

#if DEBUG
    /// 测试钩子：当前缓存条数。回归测试用它断言预热的栅格化结果真正入了缓存。
    static var debugCacheCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return cache.count
    }
#endif
}

/// Canvas 重绘驱动：按显示刷新率发视图更新。
///
/// 实测（macOS 26）：`TimelineView(.animation)` 的 schedule 自身按 60Hz
/// 触发，但不会驱动 Canvas 重绘——SwiftUI 只在视图被状态变化更新时才重画
/// Canvas，于是覆盖层只在位置上报到达时重绘（~6Hz），弹幕每 ~165ms 跳一
/// 步，看着卡顿。这里用主 RunLoop 的 Timer 驱动节拍，Canvas 视图每帧更新
/// 并重画，两次上报之间的位置由锚点外推。暂停时不需要重画，脉冲停摆。
final class DanmakuFramePulse: ObservableObject {
    /// 每帧 +1；Canvas 视图在 body 里读取并捕获它，保证重绘。
    @Published private(set) var beat = 0

    /// 60Hz 目标刷新率；Timer 挂在主 RunLoop 的 common 模式，菜单跟踪等
    /// 交互期间也不停摆。
    private let interval = 1.0 / 60.0
    private var timer: Timer?

    func start(paused: Bool) {
        guard !paused else { return }
        schedule()
    }

    func setPaused(_ paused: Bool) {
        if paused {
            stop()
        } else {
            schedule()
        }
    }

    func stop() {
        timer?.invalidate()
        timer = nil
    }

    private func schedule() {
        guard timer == nil else { return }
        let timer = Timer(timeInterval: interval, repeats: true) { [weak self] _ in
            self?.beat += 1
        }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    deinit {
        timer?.invalidate()
    }
}

/// 弹幕画布：由 [DanmakuFramePulse] 按显示刷新率驱动重绘。
///
/// beat 在 body 里读取、Canvas 闭包捕获：视图每帧更新、闭包捕获值每帧变
/// 化，Canvas 必然重绘。绘制内部按锚点单调墙钟外推位置。
private struct DanmakuCanvasView: View {
    let plan: DanmakuPlan
    let sample: DanmakuPositionSample
    let rect: DanmakuContentRect

    @StateObject private var pulse = DanmakuFramePulse()

    var body: some View {
        let beat = pulse.beat
        Canvas { context, size in
            _ = beat
            DanmakuOverlayView.draw(plan: plan, sample: sample,
                                    in: context, size: size)
        }
        .frame(width: rect.width, height: rect.height)
        .offset(x: rect.offsetX, y: rect.offsetY)
        .clipped()
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .onAppear { pulse.start(paused: sample.paused) }
        .onDisappear { pulse.stop() }
        .onChange(of: sample.paused) { paused in
            pulse.setPaused(paused)
        }
    }
}

/// 弹幕覆盖层：按 [DanmakuPlan] 在视频上层直接画，显示帧率刷新，
/// 两次位置上报之间按锚点外推 + 小误差渐进吸收（口径与 Android `DanmakuOverlay`
/// 一致）。
///
/// 不再交给 libass 合成进视频帧：节奏跟显示刷新走，暂停 / seek / 倍速
/// 都不跳。只画在内容矩形里，超出部分裁掉（滚动弹幕从矩形外进出）。
struct DanmakuOverlayView: View {
    let plan: DanmakuPlan?
    let sample: DanmakuPositionSample
    let aspect: PlayerAspect
    let videoAspect: Double

    var body: some View {
        GeometryReader { geo in
            if let plan {
                let rect = danmakuContentRect(boxWidth: geo.size.width,
                                              boxHeight: geo.size.height,
                                              aspect: aspect, videoAspect: videoAspect)
                if rect.width > 1, rect.height > 1 {
                    DanmakuCanvasView(plan: plan, sample: sample, rect: rect)
                }
            }
        }
        .allowsHitTesting(false)
    }

    /// 一帧的绘制：脚本坐标（1920×1080）→ 内容矩形，字号和位置用同一比例。
    fileprivate static func draw(plan: DanmakuPlan, sample: DanmakuPositionSample,
                             in context: GraphicsContext, size: CGSize) {
        let scale = size.height / DanmakuAss.height
        guard scale > 0, size.width > 1 else { return }
        // 锚点还没打点（刚起播 / 刚换集）：不外推，按上报位置画。
        let seconds = sample.displayPosition(nowMs: DanmakuClock.nowMs())

        let contentWidth = size.width
        let opacity = min(max(plan.opacity, 0), 1)
        let fontName = plan.font == .serif ? "Songti SC" : "PingFang SC"
        // 描边以字形轮廓为中心，可见外描边是宽度的一半；和 Android 同口径。
        let outlineWidth = 2.0 * Double(plan.strokeWidth) * scale
        let backing = NSScreen.main?.backingScaleFactor ?? 2.0

        DanmakuSprites.prewarm(plan: plan, seconds: seconds, fontName: fontName,
                               scale: scale, outlineWidth: outlineWidth, opacity: opacity,
                               backing: backing)

        for event in plan.events where seconds >= event.start && seconds <= event.end {
            let fontSize = Double(event.size) * scale
            guard let sprite = DanmakuSprites.sprite(text: event.text, fontName: fontName,
                                                     fontSize: fontSize, color: event.color,
                                                     outlineWidth: outlineWidth,
                                                     opacity: opacity, backing: backing) else {
                continue
            }

            // 基线落点（内容矩形坐标，y 向下）+ 字形路径原点的 x。
            let anchorX: CGFloat
            let baseline: CGFloat
            switch event.mode {
                case 5:
                    // 顶部：文本顶边贴轨道顶边，水平按实际字宽居中（同 \an8）。
                    baseline = CGFloat(event.y) * scale + sprite.ascent
                    anchorX = CGFloat(contentWidth / 2) - sprite.centerBias
                case 4:
                    // 底部：文本底边贴轨道底边（同 \an2），水平居中。
                    baseline = (CGFloat(event.y) + CGFloat(plan.lineHeight)) * scale
                        + sprite.descent
                    anchorX = CGFloat(contentWidth / 2) - sprite.centerBias
                default:
                    // 滚动：沿用排版的估算宽度做终点；顶边贴轨道顶边。
                    let textWidth = event.textWidth * scale
                    let progress = min(max((seconds - event.start)
                        / max(event.end - event.start, 0.001), 0), 1)
                    anchorX = CGFloat(contentWidth - (contentWidth + textWidth) * progress)
                    baseline = CGFloat(event.y) * scale + sprite.ascent
            }

            // 贴图原点 = 字形路径原点 (0, 0) 的落点；贴图左上角 = 落点减贴图内偏移。
            let left = anchorX - CGFloat(sprite.originX)
            let top = baseline - CGFloat(sprite.originY)
            context.draw(sprite.image, at: CGPoint(x: left, y: top), anchor: .topLeading)
        }
    }
}