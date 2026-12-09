import AppKit
import CoreImage
import CoreText
import DvCore

struct LibraryCollageMaterial {
    let posters: [NSImage]
    let backdrops: [NSImage]

    var isEmpty: Bool { posters.isEmpty && backdrops.isEmpty }

    func poster(_ index: Int) -> NSImage {
        let list = posters.isEmpty ? backdrops : posters
        return list[((index % list.count) + list.count) % list.count]
    }

    func backdrop(_ index: Int) -> NSImage {
        let list = backdrops.isEmpty ? posters : backdrops
        return list[((index % list.count) + list.count) % list.count]
    }
}

/// 媒体库封面合成器。布局参数按 1600x800 预览等比缩到 300x150 逻辑画布，
/// 输出 600x300；算法来源与许可证见仓库根 THIRD-PARTY-NOTICES.md。
@MainActor
enum LibraryCollageRenderer {
    static let width: CGFloat = 300
    static let height: CGFloat = 150
    static let scale: CGFloat = 2
    /// 预览 1600x800 -> 逻辑 300x150。
    static let k: CGFloat = 0.1875

    static let titleSize = height * 0.12
    static let titleLeft = width * 0.05
    static let titleBottom = height * 0.93
    static let titleTop = height * 0.055

    // MARK: - 入口

    static func compose(_ material: LibraryCollageMaterial, title: String,
                        style: LibraryCollageStyle) -> NSImage? {
        guard !material.isEmpty,
              let ctx = makeContext() else { return nil }
        let text = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let shown = text.isEmpty ? "媒体库" : text
        switch style {
        case .slice: drawSlice(ctx, material, shown)
        case .tilt: drawTilt(ctx, material, shown, lighten: true)
        case .cinemaGallery: drawCinemaGallery(ctx, material, shown)
        case .diagonalHero: drawDiagonalHero(ctx, material, shown)
        case .auroraFan: drawAuroraFan(ctx, material, shown)
        case .cinemaSlash: drawCinemaSlash(ctx, material, shown)
        case .editorialCinema: drawEditorial(ctx, material, shown)
        case .infinityWall: drawInfinityWall(ctx, material, shown)
        case .vintageFilm: drawVintageFilm(ctx, material, shown)
        case .mirrorCinema: drawMirrorCinema(ctx, material, shown)
        case .tripleScreen: drawTripleScreen(ctx, material, shown)
        case .memoryAlbum: drawMemoryAlbum(ctx, material, shown)
        case .comicPanels: drawComicPanels(ctx, material, shown)
        case .collectorStack: drawCollectorStack(ctx, material, shown)
        case .hexaMosaic: drawHexaMosaic(ctx, material, shown)
        case .orbitCinema: drawOrbitCinema(ctx, material, shown)
        case .isometricGrid: drawIsometricGrid(ctx, material, shown)
        }
        guard let cg = ctx.makeImage() else { return nil }
        let rep = NSBitmapImageRep(cgImage: cg)
        rep.size = NSSize(width: width, height: height)
        let image = NSImage(size: NSSize(width: width, height: height))
        image.addRepresentation(rep)
        return image
    }

    private static func makeContext() -> CGContext? {
        let space = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(data: nil,
                                  width: Int(width * scale), height: Int(height * scale),
                                  bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        ctx.setAllowsAntialiasing(true)
        ctx.interpolationQuality = .high
        ctx.translateBy(x: 0, y: height * scale)
        ctx.scaleBy(x: scale, y: -scale)
        ctx.clip(to: CGRect(x: 0, y: 0, width: width, height: height))
        return ctx
    }

    // MARK: - 字体

    static func registerFonts() {
        guard let url = Bundle.main.url(forResource: "SmileySans-Oblique", withExtension: "otf")
        else { return }
        CTFontManagerRegisterFontsForURL(url as CFURL, .process, nil)
    }

    private static func font(size: CGFloat) -> CTFont {
        let name = "SmileySans-Oblique"
        let created = CTFontCreateWithName(name as CFString, size, nil)
        let postScript = (CTFontCopyPostScriptName(created) as String).lowercased()
        if postScript.contains("smiley") { return created }
        let fallback = CTFontCreateWithName("PingFangSC-Semibold" as CFString, size, nil)
        return fallback
    }

    private struct TitleLayout {
        let lines: [String]
        let size: CGFloat
        let tracking: CGFloat
        let font: CTFont
    }

    private static func charWidth(_ ch: Character, _ font: CTFont) -> CGFloat {
        let string = String(ch)
        let line = CTLineCreateWithAttributedString(
            NSAttributedString(string: string, attributes: [.font: font]) as CFAttributedString)
        var ascent: CGFloat = 0, descent: CGFloat = 0, leading: CGFloat = 0
        return CGFloat(CTLineGetTypographicBounds(line, &ascent, &descent, &leading))
    }

    private static func textWidth(_ text: String, _ font: CTFont, _ tracking: CGFloat) -> CGFloat {
        var total: CGFloat = 0
        var first = true
        for ch in text {
            if !first { total += tracking }
            total += charWidth(ch, font)
            first = false
        }
        return total
    }

    private static func ellipsize(_ text: String, _ font: CTFont, _ tracking: CGFloat,
                                  _ maxWidth: CGFloat) -> String {
        if maxWidth <= 0 { return "" }
        if textWidth(text, font, tracking) <= maxWidth { return text }
        if textWidth("…", font, tracking) > maxWidth { return "" }
        let characters = Array(text)
        var low = 0, high = characters.count
        while low < high {
            let middle = (low + high + 1) / 2
            if textWidth(String(characters[0..<middle]) + "…", font, tracking) <= maxWidth {
                low = middle
            } else {
                high = middle - 1
            }
        }
        return String(characters[0..<low]) + "…"
    }

    private static func layoutTitle(_ raw: String, size: CGFloat, maxWidth: CGFloat,
                                    maxLines: Int = 2,
                                    trackingRatio: CGFloat = 0.045) -> TitleLayout {
        let text = raw.trimmingCharacters(in: .whitespaces)
        var current = floor(size)
        let minimum = floor(size * 0.72)
        while current > minimum - 1 {
            let candidateFont = font(size: current)
            let tracking = current * trackingRatio
            if textWidth(text, candidateFont, tracking) <= maxWidth {
                return TitleLayout(lines: [text], size: current, tracking: tracking,
                                   font: candidateFont)
            }
            if maxLines >= 2 {
                var candidates: [(String, String)] = []
                for separator in ["·", " · ", "／", "/", " "] {
                    if let range = text.range(of: separator), range.lowerBound != text.startIndex {
                        if separator == "·" {
                            let first = String(text[text.startIndex...range.lowerBound])
                                .trimmingCharacters(in: .whitespaces)
                            let second = String(text[range.upperBound...])
                                .trimmingCharacters(in: .whitespaces)
                            candidates.append((first, second))
                        } else {
                            let first = String(text[text.startIndex..<range.lowerBound])
                                .trimmingCharacters(in: .whitespaces)
                            let second = String(text[range.upperBound...])
                                .trimmingCharacters(in: .whitespaces)
                            candidates.append((first, second))
                        }
                    }
                }
                let characters = Array(text)
                let middle = characters.count / 2
                if middle > 0 && middle < characters.count {
                    candidates.append((String(characters[0..<middle]),
                                       String(characters[middle...])))
                }
                for (first, second) in candidates where !first.isEmpty && !second.isEmpty {
                    if textWidth(first, candidateFont, tracking) <= maxWidth &&
                        textWidth(second, candidateFont, tracking) <= maxWidth {
                        return TitleLayout(lines: [first, second], size: current,
                                           tracking: tracking, font: candidateFont)
                    }
                }
            }
            current -= 2
        }
        let fallbackSize = floor(size * 0.72)
        let fallbackFont = font(size: fallbackSize)
        let tracking = fallbackSize * trackingRatio
        let characters = Array(text)
        let middle = characters.count / 2
        if maxLines >= 2 && middle > 0 && middle < characters.count {
            return TitleLayout(lines: [
                ellipsize(String(characters[0..<middle]), fallbackFont, tracking, maxWidth),
                ellipsize(String(characters[middle...]), fallbackFont, tracking, maxWidth),
            ], size: fallbackSize, tracking: tracking, font: fallbackFont)
        }
        return TitleLayout(lines: [ellipsize(text, fallbackFont, tracking, maxWidth)],
                           size: fallbackSize, tracking: tracking, font: fallbackFont)
    }

    private static func drawLine(_ ctx: CGContext, _ text: String, x: CGFloat,
                                 baselineTop: CGFloat, layout: TitleLayout,
                                 color: CoverColor, shadow: (dx: CGFloat, dy: CGFloat,
                                                            blur: CGFloat, alpha: CGFloat)?) {
        let attributes: [NSAttributedString.Key: Any] = [
            .font: layout.font,
            .kern: layout.tracking,
            .foregroundColor: NSColor.white.withAlphaComponent(color.a),
        ]
        let line = CTLineCreateWithAttributedString(
            NSAttributedString(string: text, attributes: attributes) as CFAttributedString)
        ctx.saveGState()
        ctx.translateBy(x: x, y: baselineTop)
        ctx.scaleBy(x: 1, y: -1)
        ctx.textPosition = .zero
        if let shadow {
            ctx.setShadow(offset: CGSize(width: shadow.dx, height: -shadow.dy),
                          blur: shadow.blur,
                          color: CoverColor(0, 0, 0, shadow.alpha).cg)
        }
        CTLineDraw(line, ctx)
        ctx.restoreGState()
    }

    private static func drawTitle(_ ctx: CGContext, _ text: String, x: CGFloat, yTop: CGFloat,
                                  size: CGFloat, maxWidth: CGFloat, anchor: String = "bottom",
                                  align: String = "left", color: CoverColor = CoverColor(1, 1, 1, 0.95),
                                  shadow: (dx: CGFloat, dy: CGFloat, blur: CGFloat, alpha: CGFloat)? =
                                    (0, 0.9375, 2.8125, 0.76),
                                  maxLines: Int = 2) {
        let layout = layoutTitle(text, size: size, maxWidth: maxWidth, maxLines: maxLines)
        let lineHeight = layout.size * 1.18
        let count = layout.lines.count
        var centers: [CGFloat] = []
        switch anchor {
        case "top":
            for index in 0..<count { centers.append(yTop + lineHeight * 0.5 + CGFloat(index) * lineHeight) }
        case "center":
            for index in 0..<count {
                centers.append(yTop + (CGFloat(index) - CGFloat(count - 1) / 2) * lineHeight)
            }
        default:
            for index in 0..<count {
                centers.append(yTop - lineHeight * (CGFloat(count) - 0.5) + CGFloat(index) * lineHeight)
            }
        }
        let ascent = CTFontGetAscent(layout.font)
        let descent = CTFontGetDescent(layout.font)
        for (index, line) in layout.lines.enumerated() {
            let lineWidth = textWidth(line, layout.font, layout.tracking)
            let startX: CGFloat
            switch align {
            case "center": startX = x - lineWidth / 2
            case "right": startX = x - lineWidth
            default: startX = x
            }
            let baselineTop = centers[index] + (ascent - descent) / 2
            drawLine(ctx, line, x: startX, baselineTop: baselineTop, layout: layout,
                     color: color, shadow: shadow)
        }
    }

    // MARK: - 主题色

    private struct CoverColor {
        let r: CGFloat
        let g: CGFloat
        let b: CGFloat
        let a: CGFloat
        init(_ r: CGFloat, _ g: CGFloat, _ b: CGFloat, _ a: CGFloat = 1) {
            self.r = r; self.g = g; self.b = b; self.a = a
        }
        init(red: Int, green: Int, blue: Int, alpha: CGFloat = 1) {
            self.init(CGFloat(red) / 255, CGFloat(green) / 255, CGFloat(blue) / 255, alpha)
        }
        var cg: CGColor {
            CGColor(colorSpace: CGColorSpaceCreateDeviceRGB(),
                    components: [r, g, b, a])
                ?? CGColor(colorSpace: CGColorSpaceCreateDeviceGray(),
                           components: [0, a])
                ?? CGColor(colorSpace: CGColorSpaceCreateDeviceRGB(),
                           components: [0, 0, 0, 1])!
        }
        func withAlpha(_ value: CGFloat) -> CoverColor { CoverColor(r, g, b, value) }
        func shade(_ factor: CGFloat) -> CoverColor {
            CoverColor(min(max(r * factor, 0), 1), min(max(g * factor, 0), 1),
                       min(max(b * factor, 0), 1), a)
        }
        var hsv: (h: CGFloat, s: CGFloat, v: CGFloat) {
            let maxValue = max(r, max(g, b))
            let minValue = min(r, min(g, b))
            let delta = maxValue - minValue
            var hue: CGFloat = 0
            if delta > 0 {
                if maxValue == r { hue = ((g - b) / delta).truncatingRemainder(dividingBy: 6) }
                else if maxValue == g { hue = (b - r) / delta + 2 }
                else { hue = (r - g) / delta + 4 }
                hue /= 6
                if hue < 0 { hue += 1 }
            }
            let saturation = maxValue == 0 ? 0 : delta / maxValue
            return (hue, saturation, maxValue)
        }
        static func makeHSV(_ hue: CGFloat, _ saturation: CGFloat, _ value: CGFloat,
                        _ alpha: CGFloat = 1) -> CoverColor {
            let h = (hue.truncatingRemainder(dividingBy: 1) + 1)
                .truncatingRemainder(dividingBy: 1)
            let i = Int(h * 6)
            let f = h * 6 - CGFloat(i)
            let p = value * (1 - saturation)
            let q = value * (1 - f * saturation)
            let t = value * (1 - (1 - f) * saturation)
            switch i % 6 {
            case 0: return CoverColor(value, t, p, alpha)
            case 1: return CoverColor(q, value, p, alpha)
            case 2: return CoverColor(p, value, t, alpha)
            case 3: return CoverColor(p, q, value, alpha)
            case 4: return CoverColor(t, p, value, alpha)
            default: return CoverColor(value, p, q, alpha)
            }
        }
    }

    private static let defaultHue = CoverColor(red: 126, green: 28, blue: 32)

    private static func isColorful(_ c: CoverColor, threshold: CGFloat = 20.0 / 255.0) -> Bool {
        let r = c.r, g = c.g, b = c.b
        if (r < threshold && g < threshold && b < threshold) ||
            (r > 1 - threshold && g > 1 - threshold && b > 1 - threshold) { return false }
        if abs(r - g) < 10.0 / 255 && abs(g - b) < 10.0 / 255 &&
            abs(r - b) < 10.0 / 255 { return false }
        return true
    }

    private static func pixels(_ image: NSImage, width sampleWidth: Int,
                               height sampleHeight: Int) -> [CoverColor] {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil),
              let ctx = CGContext(data: nil, width: sampleWidth, height: sampleHeight,
                                  bitsPerComponent: 8, bytesPerRow: sampleWidth * 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return [] }
        ctx.interpolationQuality = .high
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: sampleWidth, height: sampleHeight))
        guard let data = ctx.data else { return [] }
        let bytes = data.bindMemory(to: UInt8.self, capacity: sampleWidth * sampleHeight * 4)
        var output: [CoverColor] = []
        output.reserveCapacity(sampleWidth * sampleHeight)
        for index in 0..<(sampleWidth * sampleHeight) {
            let offset = index * 4
            let alpha = CGFloat(bytes[offset + 3]) / 255
            if alpha == 0 { continue }
            output.append(CoverColor(CGFloat(bytes[offset]) / 255,
                                     CGFloat(bytes[offset + 1]) / 255,
                                     CGFloat(bytes[offset + 2]) / 255))
        }
        return output
    }

    private static func averageColor(_ images: [NSImage], sample: Int = 8) -> CoverColor {
        var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0
        var count = 0
        for image in images.prefix(4) {
            for color in pixels(image, width: sample, height: sample) {
                red += color.r; green += color.g; blue += color.b; count += 1
            }
        }
        guard count > 0 else { return defaultHue }
        return CoverColor(red / CGFloat(count), green / CGFloat(count), blue / CGFloat(count))
    }

    private static func dominantHue(_ images: [NSImage]) -> CoverColor {
        let average = averageColor(images)
        let hsv = average.hsv
        return CoverColor.makeHSV(hsv.h, max(hsv.s, 0.66), min(max(hsv.v, 0.38), 0.5))
    }

    private static func squarePixels(_ image: NSImage, sample: Int = 100) -> [CoverColor] {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil)
        else { return [] }
        // 预览取色是「先裁成 min 边长的正方形，再缩到 100」。先保留原始
        // 分辨率做一次正方形裁切，再高质量缩放；直接缩到 100 会把主色采样
        // 偏到面积最大但色相不同的区域。
        let side = min(1000, min(cg.width, cg.height))
        guard side > 0,
              let square = CGContext(data: nil, width: side, height: side,
                                     bitsPerComponent: 8, bytesPerRow: side * 4,
                                     space: CGColorSpace(name: CGColorSpace.sRGB) ??
                                       CGColorSpaceCreateDeviceRGB(),
                                     bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return [] }
        square.interpolationQuality = .high
        let squareRect = CGRect(x: 0, y: 0, width: side, height: side)
        square.translateBy(x: 0, y: CGFloat(side))
        square.scaleBy(x: 1, y: -1)
        square.draw(cg, in: coverRect(cg, squareRect))
        guard let squareImage = square.makeImage(),
              let ctx = CGContext(data: nil, width: sample, height: sample,
                                  bitsPerComponent: 8, bytesPerRow: sample * 4,
                                  space: CGColorSpace(name: CGColorSpace.sRGB) ??
                                    CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return [] }
        ctx.interpolationQuality = .high
        ctx.draw(squareImage, in: CGRect(x: 0, y: 0, width: sample, height: sample))
        guard let data = ctx.data else { return [] }
        let bytes = data.bindMemory(to: UInt8.self, capacity: sample * sample * 4)
        var output: [CoverColor] = []
        for index in 0..<(sample * sample) {
            let offset = index * 4
            output.append(CoverColor(CGFloat(bytes[offset]) / 255,
                                     CGFloat(bytes[offset + 1]) / 255,
                                     CGFloat(bytes[offset + 2]) / 255))
        }
        return output
    }

    private static func vibrantColors(_ image: NSImage, _ limit: Int = 6) -> [CoverColor] {
        let sampled = squarePixels(image)
        var counts: [Int: Int] = [:]
        var order: [Int] = []
        for color in sampled where isColorful(color) {
            let key = Int(color.r * 255) << 16 | Int(color.g * 255) << 8 | Int(color.b * 255)
            if counts[key] == nil { order.append(key) }
            counts[key, default: 0] += 1
        }
        if order.isEmpty { return [] }
        // 同票时按首次出现顺序：Swift 的 sort 不稳定，否则主色会在等价颜色间漂移。
        let sorted = order.enumerated().sorted { left, right in
            let lc = counts[left.element, default: 0]
            let rc = counts[right.element, default: 0]
            return lc == rc ? left.offset < right.offset : lc > rc
        }.map(\.element)
        var output: [CoverColor] = []
        var hues: [CGFloat] = []
        for key in sorted.prefix(limit * 4) {
            let base = CoverColor(CGFloat((key >> 16) & 0xff) / 255,
                                  CGFloat((key >> 8) & 0xff) / 255,
                                  CGFloat(key & 0xff) / 255)
            let hsv = base.hsv
            let color = CoverColor.makeHSV(hsv.h, min(max(hsv.s, 0.2), 0.7),
                                       min(max(hsv.v, 0.55), 0.85))
            let degrees = hsv.h * 360
            if hues.allSatisfy({ abs($0 - degrees) >= 15 }) {
                hues.append(degrees)
                output.append(color)
                if output.count >= limit { break }
            }
        }
        return output
    }

    // MARK: - 画布与图像

    private static func fill(_ ctx: CGContext, _ rect: CGRect, _ color: CoverColor) {
        ctx.setFillColor(color.cg)
        ctx.fill(rect)
    }

    private static func roundedPath(_ rect: CGRect, _ radius: CGFloat) -> CGPath {
        CGPath(roundedRect: rect, cornerWidth: max(0, radius), cornerHeight: max(0, radius),
               transform: nil)
    }

    private static func clip(_ ctx: CGContext, _ rect: CGRect, radius: CGFloat = 0) {
        if radius > 0 {
            ctx.addPath(roundedPath(rect, radius))
            ctx.clip()
        } else {
            ctx.clip(to: rect)
        }
    }

    private static func uprightImage(_ ctx: CGContext, _ image: CGImage, in rect: CGRect) {
        ctx.saveGState()
        ctx.translateBy(x: rect.minX, y: rect.minY + rect.height)
        ctx.scaleBy(x: 1, y: -1)
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: rect.width, height: rect.height))
        ctx.restoreGState()
    }

    private static func coverRect(_ image: CGImage, _ rect: CGRect) -> CGRect {
        let imageWidth = CGFloat(image.width)
        let imageHeight = CGFloat(image.height)
        let factor = max(rect.width / imageWidth, rect.height / imageHeight)
        let drawnWidth = imageWidth * factor
        let drawnHeight = imageHeight * factor
        return CGRect(x: rect.midX - drawnWidth / 2, y: rect.midY - drawnHeight / 2,
                      width: drawnWidth, height: drawnHeight)
    }

    private static func drawCover(_ ctx: CGContext, _ image: NSImage, _ rect: CGRect,
                                  radius: CGFloat = 0) {
        guard rect.width > 0, rect.height > 0,
              let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil)
        else { return }
        ctx.saveGState()
        clip(ctx, rect, radius: radius)
        uprightImage(ctx, cg, in: coverRect(cg, rect))
        ctx.restoreGState()
    }

    private static func drawCover(_ ctx: CGContext, cg: CGImage, _ rect: CGRect,
                                  radius: CGFloat = 0) {
        guard rect.width > 0, rect.height > 0 else { return }
        ctx.saveGState()
        clip(ctx, rect, radius: radius)
        uprightImage(ctx, cg, in: coverRect(cg, rect))
        ctx.restoreGState()
    }

    private static func drawCoverClipped(_ ctx: CGContext, _ image: NSImage,
                                         _ rect: CGRect, path: CGPath) {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil)
        else { return }
        ctx.saveGState()
        ctx.addPath(path)
        ctx.clip()
        uprightImage(ctx, cg, in: coverRect(cg, rect))
        ctx.restoreGState()
    }

    private static func shadowFill(_ ctx: CGContext, _ rect: CGRect, radius: CGFloat,
                                   offset: CGSize, blur: CGFloat, color: CGColor) {
        ctx.saveGState()
        ctx.setShadow(offset: offset, blur: blur, color: color)
        ctx.setFillColor(CoverColor(0, 0, 0, 1).cg)
        ctx.addPath(roundedPath(rect, radius))
        ctx.fillPath()
        ctx.restoreGState()
    }

    private static func verticalGradient(_ ctx: CGContext, _ rect: CGRect,
                                         _ top: CoverColor, _ bottom: CoverColor) {
        guard let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                                        colors: [top.cg, bottom.cg] as CFArray,
                                        locations: [0, 1]) else { return }
        ctx.saveGState()
        ctx.clip(to: rect)
        ctx.drawLinearGradient(gradient,
                               start: CGPoint(x: rect.midX, y: rect.minY),
                               end: CGPoint(x: rect.midX, y: rect.maxY),
                               options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
        ctx.restoreGState()
    }

    private static func horizontalGradient(_ ctx: CGContext, _ rect: CGRect,
                                           _ left: CoverColor, _ right: CoverColor) {
        guard let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                                        colors: [left.cg, right.cg] as CFArray,
                                        locations: [0, 1]) else { return }
        ctx.saveGState()
        ctx.clip(to: rect)
        ctx.drawLinearGradient(gradient,
                               start: CGPoint(x: rect.minX, y: rect.midY),
                               end: CGPoint(x: rect.maxX, y: rect.midY),
                               options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
        ctx.restoreGState()
    }

    private static func mask(_ ctx: CGContext, _ rect: CGRect, columns: Int = 48,
                             rows: Int = 24, alpha: (CGFloat, CGFloat) -> CGFloat) {
        let w = max(2, columns), h = max(2, rows)
        var bytes = [UInt8](repeating: 0, count: w * h * 4)
        for row in 0..<h {
            for column in 0..<w {
                let value = UInt8(min(max(alpha(CGFloat(column) / CGFloat(w - 1),
                                               CGFloat(row) / CGFloat(h - 1)), 0), 1) * 255)
                let offset = (row * w + column) * 4
                bytes[offset] = 0
                bytes[offset + 1] = 0
                bytes[offset + 2] = 0
                bytes[offset + 3] = value
            }
        }
        guard let provider = CGDataProvider(data: Data(bytes) as CFData),
              let image = CGImage(width: w, height: h, bitsPerComponent: 8, bitsPerPixel: 32,
                                  bytesPerRow: w * 4, space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
                                  provider: provider, decode: nil, shouldInterpolate: true,
                                  intent: .defaultIntent)
        else { return }
        uprightImage(ctx, image, in: rect)
    }

    private static func titleScrim(_ ctx: CGContext, widthRatio: CGFloat = 0.62,
                                   heightRatio: CGFloat = 0.36, alpha: CGFloat = 228.0 / 255) {
        let w = self.width * widthRatio
        let h = self.height * heightRatio
        let rect = CGRect(x: 0, y: self.height - h, width: w, height: h)
        mask(ctx, rect) { x, y in
            let fx = pow(max(0, min(1, 1 - x / 0.94)), 0.55)
            let fy = pow(max(0, min(1, (y + 0.12))), 0.85)
            return fx * fy * alpha
        }
    }

    private static func topScrim(_ ctx: CGContext) {
        let w = self.width * 0.58
        let h = self.height * 0.28
        mask(ctx, CGRect(x: 0, y: 0, width: w, height: h)) { x, y in
            let fx = pow(max(0, min(1, 1 - x / 0.92)), 0.55)
            let fy = pow(max(0, min(1, 1 - y / 0.92)), 0.75)
            return fx * fy * (190.0 / 255)
        }
    }

    private static func halo(_ ctx: CGContext, cx: CGFloat? = nil,
                             cy: CGFloat? = nil, rx: CGFloat? = nil,
                             ry: CGFloat? = nil, alpha: CGFloat? = nil) {
        let centerX = cx ?? 0.13 * width
        let centerY = cy ?? 0.90 * height
        let radiusX = rx ?? 330 * k
        let radiusY = ry ?? 190 * k
        let strength = alpha ?? 190.0 / 255
        mask(ctx, CGRect(x: 0, y: 0, width: width, height: height), columns: 64, rows: 32) { x, y in
            let px = x * width, py = y * height
            let distance = sqrt(pow((px - centerX) / radiusX, 2) +
                                pow((py - centerY) / radiusY, 2))
            return pow(max(0, min(1, 1 - distance)), 1.5) * strength
        }
    }

    private static func vignette(_ ctx: CGContext, strength: CGFloat) {
        mask(ctx, CGRect(x: 0, y: 0, width: width, height: height), columns: 64, rows: 32) { x, y in
            let px = x * width, py = y * height
            let rx = width * 0.62, ry = height * 0.62
            let distance = sqrt(pow((px - width / 2) / rx, 2) + pow((py - height / 2) / ry, 2))
            return max(0, min(1, (distance - 0.55) / 0.55)) * strength
        }
    }

    private static func bottomScrim(_ ctx: CGContext, heightRatio: CGFloat = 0.36,
                                    alpha: CGFloat = 205.0 / 255) {
        let h = height * heightRatio
        verticalGradient(ctx, CGRect(x: 0, y: height - h, width: width, height: h),
                         CoverColor(0, 0, 0, 0), CoverColor(0, 0, 0, alpha))
    }

    private static func leftScrim(_ ctx: CGContext, widthRatio: CGFloat, alpha: CGFloat) {
        let w = width * widthRatio
        horizontalGradient(ctx, CGRect(x: 0, y: 0, width: w, height: height),
                           CoverColor(0, 0, 0, alpha), CoverColor(0, 0, 0, 0))
    }

    private static let ciContext = CIContext(options: [
        .workingColorSpace: CGColorSpaceCreateDeviceRGB(),
    ])

    private static func blurred(_ image: NSImage, radius: CGFloat) -> NSImage {
        guard radius > 0.01,
              let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil),
              let filter = CIFilter(name: "CIGaussianBlur")
        else { return image }
        let input = CIImage(cgImage: cg).clampedToExtent()
        filter.setValue(input, forKey: kCIInputImageKey)
        filter.setValue(max(0.5, radius * 1.5), forKey: kCIInputRadiusKey)
        guard let output = filter.outputImage?.cropped(to: CIImage(cgImage: cg).extent),
              let blurred = ciContext.createCGImage(output, from: output.extent)
        else { return image }
        return NSImage(cgImage: blurred, size: image.size)
    }

    private static func cropped(_ image: NSImage, width targetWidth: Int,
                                height targetHeight: Int) -> NSImage? {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil),
              let ctx = CGContext(data: nil, width: targetWidth, height: targetHeight,
                                  bitsPerComponent: 8, bytesPerRow: targetWidth * 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        ctx.interpolationQuality = .high
        let rect = CGRect(x: 0, y: 0, width: targetWidth, height: targetHeight)
        ctx.translateBy(x: 0, y: CGFloat(targetHeight))
        ctx.scaleBy(x: 1, y: -1)
        ctx.draw(cg, in: coverRect(cg, rect))
        guard let output = ctx.makeImage() else { return nil }
        return NSImage(cgImage: output, size: NSSize(width: targetWidth, height: targetHeight))
    }

    private static func flipped(_ image: NSImage) -> NSImage {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil),
              let ctx = CGContext(data: nil, width: cg.width, height: cg.height,
                                  bitsPerComponent: 8, bytesPerRow: cg.width * 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return image }
        ctx.translateBy(x: 0, y: CGFloat(cg.height))
        ctx.scaleBy(x: 1, y: -1)
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard let output = ctx.makeImage() else { return image }
        return NSImage(cgImage: output, size: NSSize(width: cg.width, height: cg.height))
    }

    private static func adjusted(_ image: NSImage, brightness: CGFloat,
                                 saturation: CGFloat) -> NSImage {
        guard abs(brightness - 1) > 0.001 || abs(saturation - 1) > 0.001,
              let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil),
              let ctx = CGContext(data: nil, width: cg.width, height: cg.height,
                                  bitsPerComponent: 8, bytesPerRow: cg.width * 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return image }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard let data = ctx.data else { return image }
        let bytes = data.bindMemory(to: UInt8.self, capacity: cg.width * cg.height * 4)
        for index in stride(from: 0, to: cg.width * cg.height * 4, by: 4) {
            var r = CGFloat(bytes[index]) / 255
            var g = CGFloat(bytes[index + 1]) / 255
            var b = CGFloat(bytes[index + 2]) / 255
            let luma = 0.299 * r + 0.587 * g + 0.114 * b
            r = (luma + (r - luma) * saturation) * brightness
            g = (luma + (g - luma) * saturation) * brightness
            b = (luma + (b - luma) * saturation) * brightness
            bytes[index] = UInt8(min(max(r, 0), 1) * 255)
            bytes[index + 1] = UInt8(min(max(g, 0), 1) * 255)
            bytes[index + 2] = UInt8(min(max(b, 0), 1) * 255)
        }
        guard let output = ctx.makeImage() else { return image }
        return NSImage(cgImage: output, size: image.size)
    }

    private static func background(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                   index: Int, blur: CGFloat, dark: CGFloat) {
        let image = blurred(material.backdrop(index), radius: blur)
        drawCover(ctx, image, CGRect(x: 0, y: 0, width: width, height: height))
        if dark > 0 { fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                           CoverColor(0, 0, 0, dark)) }
    }

    private static func drawDefaultTitle(_ ctx: CGContext, _ text: String,
                                         scrim: Bool = true, maxWidth: CGFloat? = nil,
                                         scrimAlpha: CGFloat = 228.0 / 255) {
        if scrim { titleScrim(ctx, alpha: scrimAlpha) }
        drawTitle(ctx, text, x: titleLeft, yTop: titleBottom, size: titleSize,
                  maxWidth: maxWidth ?? width * 0.46, anchor: "bottom")
    }

    private static func drawTopTitle(_ ctx: CGContext, _ text: String) {
        topScrim(ctx)
        drawTitle(ctx, text, x: titleLeft, yTop: titleTop, size: titleSize,
                  maxWidth: width * 0.46, anchor: "top")
    }

    private static func drawPanelTitle(_ ctx: CGContext, _ text: String) {
        drawTitle(ctx, text, x: titleLeft, yTop: height * 0.5, size: titleSize,
                  maxWidth: width * 0.38, anchor: "center",
                  shadow: (0, 6 * k, 16 * k, 0.76))
    }

    // MARK: - 现有 slice / tilt

    private static func drawSlice(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                  _ title: String) {
        let images = (0..<9).map { material.poster($0) }
        let hue = dominantHue(images)

        verticalGradient(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                         hue.shade(1.06), hue.shade(0.62))
        let backdrop = blurred(images[0], radius: 10 * k)
        drawCover(ctx, backdrop, CGRect(x: -width * 0.08, y: -height * 0.08,
                                        width: width * 1.16, height: height * 1.16))
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height), hue.withAlpha(0.42))

        drawSliceWall(ctx, images)

        let edgeTop = width * 0.475
        let edgeBottom = width * 0.425
        let band = CGMutablePath()
        band.move(to: CGPoint(x: 0, y: 0))
        band.addLine(to: CGPoint(x: edgeTop, y: 0))
        band.addLine(to: CGPoint(x: edgeBottom, y: height))
        band.addLine(to: CGPoint(x: 0, y: height))
        band.closeSubpath()
        ctx.saveGState()
        ctx.addPath(band)
        ctx.clip()
        horizontalGradient(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                           hue.shade(0.98), hue.shade(0.55))
        ctx.restoreGState()

        let softPath = CGMutablePath()
        softPath.move(to: CGPoint(x: edgeTop - width * 0.05, y: 0))
        softPath.addLine(to: CGPoint(x: edgeTop + width * 0.05, y: 0))
        softPath.addLine(to: CGPoint(x: edgeBottom + width * 0.05, y: height))
        softPath.addLine(to: CGPoint(x: edgeBottom - width * 0.05, y: height))
        softPath.closeSubpath()
        ctx.saveGState()
        ctx.addPath(softPath)
        ctx.clip()
        horizontalGradient(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                           hue.withAlpha(0.92), hue.withAlpha(0))
        ctx.restoreGState()

        leftScrim(ctx, widthRatio: 0.5, alpha: 0.36)
        verticalGradient(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                         CoverColor(0, 0, 0, 0), CoverColor(0, 0, 0, 0.42))
        horizontalGradient(ctx, CGRect(x: width * 0.18, y: 0,
                                       width: width * 0.82, height: height),
                           CoverColor(0, 0, 0, 0), CoverColor(0, 0, 0, 0.30))

        drawPanelTitle(ctx, title)
    }

    private static func drawSliceWall(_ ctx: CGContext, _ images: [NSImage]) {
        let tilt: CGFloat = -9
        let posterHeight = height * 0.52
        let posterWidth = posterHeight * 2 / 3
        let gap = posterHeight * 0.10
        let stepX = posterWidth + gap
        let stepY = posterHeight + gap
        let drift: [CGFloat] = [0.18, 0.02, 0.11, -0.03, 0.09, -0.05]

        ctx.saveGState()
        ctx.translateBy(x: width / 2, y: height / 2)
        ctx.rotate(by: -tilt * .pi / 180)
        ctx.translateBy(x: -width / 2, y: -height / 2)

        let columns = Int(ceil(width * 0.92 / stepX)) + 2
        let rows = Int(ceil(height * 1.25 / stepY)) + 2
        let radius = posterHeight * 0.055

        for column in 0..<columns {
            let x = width * 0.33 + CGFloat(column) * stepX
            let offset = drift[column % drift.count] * height
            for row in 0..<rows {
                let y = -height * 0.30 + CGFloat(row) * stepY + offset
                let image = images[(column * 3 + row) % images.count]
                let wobble = CGFloat((column * 5 + row * 3) % 5 - 2) * 0.9
                let rect = CGRect(x: x, y: y, width: posterWidth, height: posterHeight)

                ctx.saveGState()
                ctx.translateBy(x: rect.midX, y: rect.midY)
                ctx.rotate(by: -wobble * .pi / 180)
                ctx.translateBy(x: -rect.midX, y: -rect.midY)

                let shadowRect = rect.offsetBy(dx: 0, dy: posterHeight * 0.035)
                shadowFill(ctx, shadowRect, radius: radius,
                           offset: .zero, blur: radius * 0.9,
                           color: CoverColor(0, 0, 0, 0.35).cg)
                drawCover(ctx, image, rect, radius: radius)
                ctx.setStrokeColor(CoverColor(1, 1, 1, 0.18).cg)
                ctx.setLineWidth(0.7)
                ctx.addPath(roundedPath(rect, radius))
                ctx.strokePath()
                ctx.restoreGState()
            }
        }

        ctx.restoreGState()
    }

    private static func drawTilt(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                 _ title: String, lighten: Bool) {
        var images = (0..<9).map { material.poster($0) }
        if lighten {
            images = images.map { adjusted($0, brightness: 1.12, saturation: 1.15) }
        }
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
             CoverColor(red: 12, green: 12, blue: 16))

        let tilt: CGFloat = -12
        let radians = abs(tilt) * .pi / 180
        let coverWidth = width * cos(radians) + height * sin(radians)
        let coverHeight = width * sin(radians) + height * cos(radians)
        let posterHeight = height * 0.5
        let posterWidth = posterHeight * 2 / 3
        let gap = posterHeight * 0.09
        let stepX = posterWidth + gap
        let stepY = posterHeight + gap
        let columns = Int(ceil((coverWidth + gap) / stepX)) + 1
        let rows = Int(ceil((coverHeight + gap) / stepY))
        let totalWidth = CGFloat(columns) * stepX - gap
        let totalHeight = CGFloat(rows) * stepY - gap

        ctx.saveGState()
        ctx.translateBy(x: width / 2, y: height / 2)
        ctx.rotate(by: -tilt * .pi / 180)
        ctx.translateBy(x: -width / 2, y: -height / 2)

        for row in 0..<rows {
            let shift = row % 2 == 1 ? -stepX / 2 : 0
            for column in 0..<columns {
                let image = images[(column + row * 3) % images.count]
                let x = width / 2 - totalWidth / 2 + CGFloat(column) * stepX + shift
                let y = height / 2 - totalHeight / 2 + CGFloat(row) * stepY
                drawCover(ctx, image, CGRect(x: x, y: y, width: posterWidth,
                                             height: posterHeight), radius: 2)
            }
        }
        ctx.restoreGState()

        if lighten {
            titleScrim(ctx, widthRatio: 0.62, heightRatio: 0.40, alpha: 246.0 / 255)
            halo(ctx, cx: width * 0.13, cy: height * 0.905,
                 rx: 330 * k, ry: 190 * k, alpha: 90.0 / 255)
            drawTitle(ctx, title, x: titleLeft, yTop: titleBottom, size: titleSize,
                      maxWidth: width * 0.46, anchor: "bottom",
                      shadow: (0, 6 * k, 18 * k, 0.86))
        } else {
            fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                 CoverColor(red: 6, green: 6, blue: 10, alpha: 110.0 / 255))
            leftScrim(ctx, widthRatio: 0.46, alpha: 122.0 / 255)
            verticalGradient(ctx, CGRect(x: 0, y: 0, width: width, height: height),
                             CoverColor(0, 0, 0, 0), CoverColor(0, 0, 0, 198.0 / 255))
            drawTitle(ctx, title, x: width * 0.062, yTop: height * 0.922,
                      size: height * 0.17, maxWidth: width * 0.82, anchor: "bottom")
        }
    }

    // MARK: - 02 光影长廊

    private static func drawCinemaGallery(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                          _ title: String) {
        background(ctx, material, index: 1, blur: 5 * k, dark: 0.04)
        bottomScrim(ctx, heightRatio: 0.46, alpha: 160.0 / 255)
        let posterWidth = width * 0.1456
        let posterHeight = posterWidth * 1.5
        let gap = 16.7 * k
        let top = height * 0.54
        let total = 6 * posterWidth + 5 * gap
        let startX = (width - total) / 2
        for index in 0..<6 {
            let x = startX + CGFloat(index) * (posterWidth + gap)
            let rect = CGRect(x: x, y: top, width: posterWidth, height: posterHeight)
            let radius = 15 * k
            shadowFill(ctx, rect, radius: radius,
                       offset: CGSize(width: 0, height: 7 * k), blur: 10 * k,
                       color: CoverColor(0, 0, 0, 0.5).cg)
            drawCover(ctx, material.poster(index), rect, radius: radius)
        }
        drawTopTitle(ctx, title)
    }

    // MARK: - 03 锋芒

    private static func drawDiagonalHero(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                         _ title: String) {
        let source = material.backdrop(0)
        let colors = vibrantColors(source, 6)
        let background = (colors.first ?? CoverColor(red: 126, green: 80, blue: 60)).shade(0.85)

        let blurredBackdrop = blurred(source, radius: height * 0.046)
        drawCover(ctx, blurredBackdrop, CGRect(x: 0, y: 0, width: width, height: height))
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
             background.withAlpha(0.8))

        let topX = width * 0.55
        let bottomX = width * 0.40
        let maskPath = CGMutablePath()
        maskPath.move(to: CGPoint(x: topX, y: 0))
        maskPath.addLine(to: CGPoint(x: width, y: 0))
        maskPath.addLine(to: CGPoint(x: width, y: height))
        maskPath.addLine(to: CGPoint(x: bottomX, y: height))
        maskPath.closeSubpath()

        ctx.saveGState()
        ctx.addPath(maskPath)
        ctx.clip()
        drawCover(ctx, source, CGRect(x: width * 0.40, y: 0,
                                      width: width * 0.675, height: height))
        ctx.restoreGState()

        ctx.saveGState()
        ctx.setStrokeColor(background.shade(0.5).withAlpha(0.5).cg)
        ctx.setLineWidth(4 * k)
        ctx.setShadow(offset: .zero, blur: 30 * k,
                      color: background.shade(0.5).withAlpha(0.8).cg)
        ctx.move(to: CGPoint(x: topX, y: 0))
        ctx.addLine(to: CGPoint(x: bottomX, y: height))
        ctx.strokePath()
        ctx.restoreGState()

        leftScrim(ctx, widthRatio: 0.34, alpha: 70.0 / 255)
        drawPanelTitle(ctx, title)
    }

    // MARK: - 04 流光叠影

    private static func drawAuroraFan(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                      _ title: String) {
        let source = material.backdrop(3)
        let colors = vibrantColors(source, 6)
        let background = (colors.first ??
            CoverColor(red: 120, green: 90, blue: 70)).shade(0.85)
        let cardColors = [
            colors.count > 1 ? colors[1] : CoverColor(red: 186, green: 225, blue: 255),
            colors.count > 2 ? colors[2] : CoverColor(red: 255, green: 223, blue: 186),
        ]

        let blurredBackdrop = blurred(source, radius: height * 0.05)
        drawCover(ctx, blurredBackdrop, CGRect(x: 0, y: 0, width: width, height: height))
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
             background.withAlpha(0.8))

        let cardSize = height * 0.7
        let radius = cardSize / 8
        guard let square = cropped(source, width: 320, height: 320) else { return }
        let center = CGPoint(x: width - height * 0.5, y: height * 0.5)
        let cards: [(NSImage, CGFloat, CGFloat, CGFloat, CGFloat, CGFloat)] = [
            (blurred(square, radius: 16 * k), 36, 7 * k, 12 * k, 9 * k, 0.4),
            (blurred(square, radius: 8 * k), 18, 11 * k, 16 * k, 11 * k, 0.5),
            (square, 0, 15 * k, 19 * k, 13 * k, 0.6),
        ]
        let tints = [cardColors[1], cardColors[0], nil] as [CoverColor?]
        for (index, card) in cards.enumerated() {
            let rect = CGRect(x: -cardSize / 2, y: -cardSize / 2,
                              width: cardSize, height: cardSize)
            ctx.saveGState()
            ctx.translateBy(x: center.x, y: center.y)
            ctx.rotate(by: -card.1 * .pi / 180)
            shadowFill(ctx, rect, radius: radius,
                       offset: CGSize(width: card.2, height: card.3),
                       blur: card.4, color: CoverColor(0, 0, 0, card.5).cg)
            ctx.saveGState()
            ctx.addPath(roundedPath(rect, radius))
            ctx.clip()
            drawCover(ctx, card.0, rect)
            if let tint = tints[index] {
                fill(ctx, rect, tint.withAlpha(index == 0 ? 0.6 : 0.5))
            }
            ctx.restoreGState()
            ctx.restoreGState()
        }

        halo(ctx, cx: width * 0.13, cy: height * 0.905,
             rx: 330 * k, ry: 190 * k, alpha: 190.0 / 255)
        drawTitle(ctx, title, x: titleLeft, yTop: titleBottom, size: titleSize,
                  maxWidth: width * 0.46, anchor: "bottom",
                  shadow: (0, 6 * k, 18 * k, 0.86))
    }

    // MARK: - 05 银幕裂变

    private static func drawCinemaSlash(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                        _ title: String) {
        background(ctx, material, index: 0, blur: 2 * k, dark: 0.58)
        let count = 6
        let angle = -15.0
        let spacing = 10 * k
        let radians = angle * .pi / 180
        let offset = abs(height * tan(radians))
        let totalWidth = width + offset
        let sliceWidth = (totalWidth - spacing * CGFloat(count - 1)) / CGFloat(count)
        let startX: CGFloat = angle < 0 ? 0 : -offset
        let shift = height * tan(radians)
        let safeTop = height * 0.78

        ctx.saveGState()
        ctx.clip(to: CGRect(x: 0, y: 0, width: width, height: safeTop))
        for index in 0..<count {
            let x1 = startX + CGFloat(index) * (sliceWidth + spacing)
            let x2 = x1 + sliceWidth
            let path = CGMutablePath()
            path.move(to: CGPoint(x: x1, y: 0))
            path.addLine(to: CGPoint(x: x2, y: 0))
            path.addLine(to: CGPoint(x: x2 - shift, y: height))
            path.addLine(to: CGPoint(x: x1 - shift, y: height))
            path.closeSubpath()
            let minX = min(x1, x1 - shift)
            let maxX = max(x2, x2 - shift)
            drawCoverClipped(ctx, material.poster(index),
                             CGRect(x: minX, y: 0, width: maxX - minX, height: height),
                             path: path)

            ctx.setStrokeColor(CoverColor(1, 1, 1, 150.0 / 255).cg)
            ctx.setLineWidth(2 * k)
            ctx.move(to: CGPoint(x: x1, y: 0))
            ctx.addLine(to: CGPoint(x: x1 - shift, y: height))
            ctx.strokePath()
            if index == count - 1 {
                ctx.move(to: CGPoint(x: x2, y: 0))
                ctx.addLine(to: CGPoint(x: x2 - shift, y: height))
                ctx.strokePath()
            }
        }
        ctx.restoreGState()

        // 安全带重新铺背景并压暗，海报自带片名不会再被库名压住。
        ctx.saveGState()
        ctx.clip(to: CGRect(x: 0, y: safeTop, width: width, height: height - safeTop))
        drawCover(ctx, blurred(material.backdrop(0), radius: 2 * k),
                  CGRect(x: 0, y: 0, width: width, height: height))
        fill(ctx, CGRect(x: 0, y: safeTop, width: width, height: height - safeTop),
             CoverColor(0, 0, 0, 0.72))
        ctx.restoreGState()
        ctx.setStrokeColor(CoverColor(1, 1, 1, 40.0 / 255).cg)
        ctx.setLineWidth(1)
        ctx.move(to: CGPoint(x: 0, y: safeTop))
        ctx.addLine(to: CGPoint(x: width, y: safeTop))
        ctx.strokePath()

        titleScrim(ctx, widthRatio: 0.50, heightRatio: 0.22, alpha: 210.0 / 255)
        drawTitle(ctx, title, x: titleLeft, yTop: titleBottom, size: titleSize,
                  maxWidth: width * 0.46, anchor: "bottom")
    }

    // MARK: - 06 电影杂志

    private static func drawEditorial(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                      _ title: String) {
        background(ctx, material, index: 0, blur: 2 * k, dark: 0.7)
        let split: CGFloat = 0.60
        let gap = 5 * k
        let splitX = width * split - gap / 2
        let heroRect = CGRect(x: 0, y: 0, width: splitX, height: height)
        drawCover(ctx, material.backdrop(1), heroRect)

        let gridX = splitX + gap
        let gridWidth = width - splitX - gap
        let columns = 2, rows = 2
        let cellWidth = (gridWidth - gap * CGFloat(columns - 1)) / CGFloat(columns)
        let cellHeight = (height - gap * CGFloat(rows - 1)) / CGFloat(rows)
        for index in 0..<4 {
            let column = index % columns
            let row = index / columns
            let rect = CGRect(x: gridX + CGFloat(column) * (cellWidth + gap),
                              y: CGFloat(row) * (cellHeight + gap),
                              width: cellWidth, height: cellHeight)
            drawCover(ctx, material.poster(index + 2), rect)
            ctx.setStrokeColor(CoverColor(1, 1, 1, 46.0 / 255).cg)
            ctx.setLineWidth(2 * k)
            ctx.stroke(rect)
        }

        ctx.setStrokeColor(CoverColor(1, 1, 1, 40.0 / 255).cg)
        ctx.setLineWidth(2 * k)
        ctx.move(to: CGPoint(x: splitX, y: 0))
        ctx.addLine(to: CGPoint(x: splitX, y: height))
        ctx.strokePath()

        drawDefaultTitle(ctx, title)
    }

    // MARK: - 07 无限长廊

    private static func drawInfinityWall(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                         _ title: String) {
        background(ctx, material, index: 0, blur: 4 * k, dark: 0.55)
        let count = 8
        let depth: CGFloat = 0.6
        let margin = 10 * k
        let factors = (0..<count).map { 1 - CGFloat($0) / CGFloat(count) * depth }
        let total = factors.reduce(0, +)
        let unit = (width - margin * CGFloat(count + 1)) / total
        var x = margin

        for index in 0..<count {
            let factor = factors[index]
            let slotWidth = factor * unit
            let slotHeight = height * 0.8 * factor
            let y = (height - slotHeight) / 2
            let rect = CGRect(x: x, y: y, width: slotWidth, height: slotHeight)
            let image = material.poster(index)
            drawCover(ctx, image, rect)

            let reflected = flipped(image)
            ctx.saveGState()
            ctx.setAlpha(0.3 * factor)
            drawCover(ctx, reflected, CGRect(x: x, y: y + slotHeight + 10 * k,
                                             width: slotWidth, height: slotHeight))
            ctx.restoreGState()

            shadowFill(ctx, rect, radius: 0,
                       offset: CGSize(width: -8 * k, height: 6 * k),
                       blur: 14 * k, color: CoverColor(0, 0, 0, 0.55).cg)
            drawCover(ctx, image, rect)

            let shade = CGFloat(index) / CGFloat(max(1, count)) * 0.5
            if shade > 0 {
                fill(ctx, rect, CoverColor(0, 0, 0, shade))
            }
            x += slotWidth + margin
        }

        titleScrim(ctx, widthRatio: 0.46, heightRatio: 0.34,
                   alpha: 238.0 / 255)
        drawTitle(ctx, title, x: titleLeft, yTop: titleBottom, size: titleSize,
                  maxWidth: width * 0.46, anchor: "bottom")
    }

    // MARK: - 08 胶片时代

    private static func drawVintageFilm(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                        _ title: String) {
        background(ctx, material, index: 2, blur: 4 * k, dark: 0.62)
        let count = 5
        let hole = height * 0.05
        let holeMargin = hole * 0.8
        let stripPadding = hole + holeMargin * 2
        let stripTop = height * 0.19
        let stripBottom = height - 20 * k
        let stripHeight = stripBottom - stripTop
        let spacing = 10 * k
        let frameHeight = stripHeight - stripPadding * 2
        let frameWidth = (width - spacing * CGFloat(count + 1)) / CGFloat(count)

        fill(ctx, CGRect(x: 0, y: stripTop, width: width, height: stripHeight),
             CoverColor(red: 17, green: 17, blue: 17))
        let holeWidth = hole * 0.7
        var x = holeMargin
        while x < width {
            let color = CoverColor(red: 232, green: 232, blue: 236, alpha: 58.0 / 255)
            ctx.setFillColor(color.cg)
            ctx.addPath(roundedPath(CGRect(x: x, y: stripTop + holeMargin,
                                           width: holeWidth, height: hole), 3 * k))
            ctx.fillPath()
            ctx.addPath(roundedPath(CGRect(x: x, y: stripBottom - holeMargin - hole,
                                           width: holeWidth, height: hole), 3 * k))
            ctx.fillPath()
            x += hole * 2
        }

        for index in 0..<count {
            let x = spacing + CGFloat(index) * (frameWidth + spacing)
            let y = stripTop + stripPadding
            drawCover(ctx, material.poster(index),
                      CGRect(x: x, y: y, width: frameWidth, height: frameHeight))
            ctx.setStrokeColor(CoverColor(0, 0, 0, 1).cg)
            ctx.setLineWidth(3 * k)
            ctx.stroke(CGRect(x: x, y: y, width: frameWidth, height: frameHeight))
        }

        drawTopTitle(ctx, title)
    }

    // MARK: - 09 镜面影院

    private static func drawMirrorCinema(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                         _ title: String) {
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
             CoverColor(red: 8, green: 8, blue: 12))
        let count = 6
        let slotTotal = height / 2
        let realHeight = slotTotal * 1.35
        let reflectionHeight = slotTotal * 0.68
        let slotWidth = width / CGFloat(count)
        let targetRatio = slotWidth / realHeight

        for index in 0..<count {
            let image = material.poster(index)
            guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil)
            else { continue }
            let sourceWidth = CGFloat(cg.width)
            let sourceHeight = CGFloat(cg.height)
            var cropWidth = sourceWidth
            var cropHeight = sourceHeight
            if sourceWidth / sourceHeight > targetRatio {
                cropWidth = sourceHeight * targetRatio
            } else {
                cropHeight = sourceWidth / targetRatio
            }
            let cropRect = CGRect(x: (sourceWidth - cropWidth) / 2,
                                  y: (sourceHeight - cropHeight) / 2,
                                  width: cropWidth, height: cropHeight)
            guard let cropped = cg.cropping(to: cropRect) else { continue }
            let x = CGFloat(index) * slotWidth
            let rect = CGRect(x: x + 0.6, y: 0, width: slotWidth - 1.2, height: realHeight)
            drawCover(ctx, cg: cropped, rect)

            guard let flippedCG = flipBitmap(cropped) else { continue }
            let reflection = NSImage(cgImage: flippedCG,
                                     size: NSSize(width: flippedCG.width, height: flippedCG.height))
            let reflectionRect = CGRect(x: x, y: realHeight,
                                        width: slotWidth, height: reflectionHeight)
            drawCover(ctx, blurred(reflection, radius: 3.5 * k), reflectionRect)

            verticalGradient(ctx, reflectionRect,
                             CoverColor(0, 0, 0, 0.1),
                             CoverColor(0, 0, 0, 1))
        }

        titleScrim(ctx, alpha: 244.0 / 255)
        drawTitle(ctx, title, x: titleLeft, yTop: titleBottom, size: titleSize,
                  maxWidth: width * 0.46, anchor: "bottom")
    }

    private static func flipBitmap(_ image: CGImage) -> CGImage? {
        guard let ctx = CGContext(data: nil, width: image.width, height: image.height,
                                  bitsPerComponent: 8, bytesPerRow: image.width * 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        ctx.translateBy(x: 0, y: CGFloat(image.height))
        ctx.scaleBy(x: 1, y: -1)
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        return ctx.makeImage()
    }

    // MARK: - 10 三联巨幕

    private static func drawTripleScreen(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                         _ title: String) {
        background(ctx, material, index: 0, blur: 7 * k, dark: 0)
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height),
             CoverColor(0, 0, 0, 0.6))
        let count = 3
        let margin = 40 * k
        let bottom = height * 0.24
        let gap = 20 * k
        let panelWidth = (width - margin * 2 - gap * CGFloat(count - 1)) / CGFloat(count)
        let panelHeight = height - margin - bottom

        for index in 0..<count {
            let x = margin + CGFloat(index) * (panelWidth + gap)
            let rect = CGRect(x: x, y: margin, width: panelWidth, height: panelHeight)
            shadowFill(ctx, rect, radius: 0,
                       offset: CGSize(width: 0, height: 10 * k),
                       blur: 18 * k, color: CoverColor(0, 0, 0, 0.55).cg)
            drawCover(ctx, material.poster(index), rect)
        }

        titleScrim(ctx, widthRatio: 0.64, heightRatio: 0.26,
                   alpha: 235.0 / 255)
        drawTitle(ctx, title, x: titleLeft, yTop: titleBottom, size: titleSize,
                  maxWidth: width * 0.46, anchor: "bottom")
    }

    // MARK: - 11 时光相册

    private static func drawMemoryAlbum(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                        _ title: String) {
        let backdrops = material.backdrops.isEmpty ? material.posters : material.backdrops
        var backgroundIndex = 0
        var bestLuma: CGFloat = -1
        let range = backdrops.count > 7 ? 6..<min(15, backdrops.count) : 0..<backdrops.count
        for index in range {
            let color = averageColor([backdrops[index]], sample: 6)
            let luma = 0.299 * color.r + 0.587 * color.g + 0.114 * color.b
            if luma > bestLuma { bestLuma = luma; backgroundIndex = index }
        }
        background(ctx, material, index: backgroundIndex, blur: 24 * k, dark: 0.55)

        let posterWidth = 340 * k
        let posterHeight = 401 * k
        let photoHeight = posterWidth * 0.95
        let layout: [(CGFloat, CGFloat, CGFloat)] = [
            (330 * k, 230 * k, -3), (800 * k, 210 * k, 2), (1270 * k, 235 * k, -2),
            (780 * k, 560 * k, 3), (1180 * k, 555 * k, -3),
        ]
        let preferences = [0, 3, 4, 5, 6]
        for index in 0..<5 {
            let source = material.backdrop(preferences[index])
            let (cx, cy, angle) = layout[index]
            let cardRect = CGRect(x: -posterWidth / 2, y: -posterHeight / 2,
                                  width: posterWidth, height: posterHeight)
            let jitter = sin(CGFloat(index + 1) * 1.7) * 4
            ctx.saveGState()
            ctx.translateBy(x: cx + jitter, y: cy)
            ctx.rotate(by: -(angle + jitter) * .pi / 180)

            let padding = 4 * k
            let outer = cardRect.insetBy(dx: -padding, dy: -padding)
            shadowFill(ctx, outer, radius: 2 * k,
                       offset: CGSize(width: 4 * k, height: 8 * k),
                       blur: 18 * k, color: CoverColor(0, 0, 0, 0.5).cg)
            let card = cardRect
            fill(ctx, card, CoverColor(red: 248, green: 248, blue: 248))
            let photo = CGRect(x: card.minX + posterWidth * 0.06,
                               y: card.minY + posterWidth * 0.06,
                               width: posterWidth * 0.88, height: photoHeight)
            drawCover(ctx, source, photo)
            ctx.setStrokeColor(CoverColor(0, 0, 0, 0.11).cg)
            ctx.setLineWidth(1)
            ctx.stroke(photo)

            let tapeWidth = posterWidth * 0.34
            let tapeHeight = posterWidth * 0.06
            let tapeRect = CGRect(x: -tapeWidth / 2,
                                  y: card.minY - tapeHeight * 0.25,
                                  width: tapeWidth, height: tapeHeight)
            fill(ctx, tapeRect, CoverColor(1, 0.98, 0.86, 0.43))
            ctx.restoreGState()
        }

        drawDefaultTitle(ctx, title)
    }

    // MARK: - 12 漫画分镜

    private struct SeededRandom {
        private var state: Int
        init(_ seed: Int) { state = seed * 1234 }
        mutating func next() -> CGFloat {
            state = (state * 9301 + 49297) % 233280
            return CGFloat(state) / 233280
        }
    }

    private static func drawComicPanels(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                        _ title: String) {
        fill(ctx, CGRect(x: 0, y: 0, width: width, height: height), CoverColor(1, 1, 1))
        if !material.backdrops.isEmpty {
            ctx.saveGState()
            ctx.setAlpha(0.2)
            drawCover(ctx, material.backdrops[0],
                      CGRect(x: 0, y: 0, width: width, height: height))
            ctx.restoreGState()
        }

        let images = material.backdrops.count > 1
            ? Array(material.backdrops.dropFirst()) : material.posters
        let count = min(5, images.count)
        guard count > 0 else { return }
        let margin = 20 * k
        let gutter = 8 * k
        let border = 3 * k
        var random = SeededRandom(7)

        var rows: [Int] = []
        var used = 0
        while used < count {
            let remaining = count - used
            var columns = 1 + Int(random.next() * 3)
            columns = min(columns, remaining)
            if remaining - columns == 1 && columns < 3 {
                columns += 1
            } else if remaining - columns == 1 {
                columns -= 1
            }
            rows.append(max(1, columns))
            used += columns
        }

        let availableHeight = height - margin * 2 - CGFloat(rows.count - 1) * gutter
        let rowHeight = availableHeight / CGFloat(rows.count)
        var index = 0
        var y = margin
        for columns in rows {
            let availableWidth = width - margin * 2 - CGFloat(columns - 1) * gutter
            var ratios: [CGFloat] = []
            for _ in 0..<columns { ratios.append(1 + random.next() * 0.5) }
            let total = ratios.reduce(0, +)
            var x = margin
            for column in 0..<columns {
                let cellWidth = ratios[column] / total * availableWidth
                if index >= count { break }
                let image = images[index]
                index += 1
                let rect = CGRect(x: x, y: y, width: cellWidth, height: rowHeight)
                drawCover(ctx, image, rect)
                ctx.setStrokeColor(CoverColor(0, 0, 0, 1).cg)
                ctx.setLineWidth(border)
                ctx.stroke(rect)
                x += cellWidth + gutter
            }
            y += rowHeight + gutter
        }

        drawDefaultTitle(ctx, title)
    }

    // MARK: - 13 典藏书架

    private static func drawCollectorStack(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                           _ title: String) {
        background(ctx, material, index: 1, blur: 24 * k, dark: 0.58)
        let heroWidth = 420 * k
        let heroHeight = 600 * k
        let backWidth = 400 * k
        let backHeight = 572 * k
        let center = CGPoint(x: width * 0.55, y: height * 0.5)
        let offsets: [(CGFloat, CGFloat, CGFloat)] = [
            (-78 * k, -40 * k, -7), (68 * k, -32 * k, 6), (-62 * k, 46 * k, 4),
            (66 * k, 50 * k, -5), (0, 70 * k, 2),
        ]

        mask(ctx, CGRect(x: 0, y: 0, width: width, height: height), columns: 64, rows: 32) { x, y in
            let px = x * width, py = y * height
            let distance = sqrt(pow((px - center.x) / (620 * k), 2) +
                                pow((py - center.y) / (460 * k), 2))
            return pow(max(0, min(1, 1 - distance)), 2) * (64.0 / 255)
        }

        let backIndices = [2, 4, 5, 6, 7]
        for index in 0..<5 {
            let (dx, dy, angle) = offsets[index]
            let source = material.poster(backIndices[index])
            drawStackCard(ctx, source, width: backWidth, height: backHeight,
                          center: CGPoint(x: center.x + dx, y: center.y + dy),
                          angle: angle, shadowBlur: 18 * k, shadowOffset: 10 * k)
        }
        drawStackCard(ctx, material.poster(3), width: heroWidth, height: heroHeight,
                      center: center, angle: 0, shadowBlur: 22 * k, shadowOffset: 14 * k)

        drawDefaultTitle(ctx, title)
    }

    private static func drawStackCard(_ ctx: CGContext, _ source: NSImage,
                                      width cardWidth: CGFloat, height cardHeight: CGFloat,
                                      center: CGPoint, angle: CGFloat,
                                      shadowBlur: CGFloat, shadowOffset: CGFloat) {
        let padding = 4 * k
        let rect = CGRect(x: -cardWidth / 2, y: -cardHeight / 2,
                          width: cardWidth, height: cardHeight)
        ctx.saveGState()
        ctx.translateBy(x: center.x, y: center.y)
        ctx.rotate(by: -angle * .pi / 180)
        shadowFill(ctx, rect, radius: 4 * k,
                   offset: CGSize(width: 6 * k, height: shadowOffset),
                   blur: shadowBlur, color: CoverColor(0, 0, 0, 0.55).cg)
        fill(ctx, rect, CoverColor(red: 246, green: 246, blue: 246))
        let photo = rect.insetBy(dx: padding, dy: padding)
        drawCover(ctx, source, photo)
        ctx.setStrokeColor(CoverColor(0, 0, 0, 0.14).cg)
        ctx.setLineWidth(1)
        ctx.stroke(photo)
        ctx.restoreGState()
    }

    // MARK: - 14 蜂巢万象

    private static func drawHexaMosaic(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                       _ title: String) {
        background(ctx, material, index: 2, blur: 6 * k, dark: 0.68)
        let count = 21
        let gap = 5 * k
        let columns = 7
        let rows = 3
        let radius = min(width * 0.94 / (CGFloat(columns) * sqrt(3)),
                         height * 0.75 / (2 + 1.5 * CGFloat(rows - 1)))
        let hexWidth = sqrt(3) * radius
        let hexHeight = radius * 2
        let totalHeight = radius * 2 + CGFloat(rows - 1) * 1.5 * radius
        let top = (height - totalHeight) / 2 - 56 * k

        for row in 0..<rows {
            let offset = CGFloat(row % 2) * hexWidth / 2
            let centers = (0..<columns).map { CGFloat($0) * hexWidth + offset }
            guard let first = centers.first, let last = centers.last else { continue }
            let left = first - hexWidth / 2
            let right = last + hexWidth / 2
            let shift = (width - (right - left)) / 2 - left
            let cy = top + radius + CGFloat(row) * 1.5 * radius
            for (column, baseCenter) in centers.enumerated() {
                let index = (row * columns + column) % count
                let cx = shift + baseCenter
                let path = hexPath(cx: cx, cy: cy, radius: radius - gap / 2)
                drawCoverClipped(ctx, material.poster(index),
                                 CGRect(x: cx - hexWidth / 2, y: cy - hexHeight / 2,
                                        width: hexWidth, height: hexHeight), path: path)
                ctx.setStrokeColor(CoverColor(0, 0, 0, 0.27).cg)
                ctx.setLineWidth(2 * k)
                ctx.addPath(path)
                ctx.strokePath()
            }
        }

        drawDefaultTitle(ctx, title)
    }

    private static func hexPath(cx: CGFloat, cy: CGFloat, radius: CGFloat) -> CGPath {
        let path = CGMutablePath()
        for index in 0..<6 {
            let angle = (30 + 60 * CGFloat(index)) * .pi / 180
            let point = CGPoint(x: cx + radius * cos(angle), y: cy + radius * sin(angle))
            if index == 0 { path.move(to: point) } else { path.addLine(to: point) }
        }
        path.closeSubpath()
        return path
    }

    // MARK: - 15 星环影院

    private static func drawOrbitCinema(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                        _ title: String) {
        background(ctx, material, index: 5, blur: 24 * k, dark: 0.84)
        let heroSource = material.poster(0)
        let sides: [(CGFloat, NSImage)] = [
            (-72, material.poster(1)), (-45, material.poster(2)),
            (-22, material.poster(3)), (22, material.poster(4)),
            (45, material.poster(5)), (72, material.poster(6)),
        ]
        let cx = width / 2
        let cy = height * 0.35
        let rx = width * 0.39
        let ry = height * 0.225
        let heroWidth = width * 0.2625
        let heroHeight = height * 0.75

        mask(ctx, CGRect(x: 0, y: 0, width: width, height: height), columns: 64, rows: 32) { x, y in
            let px = x * width, py = y * height
            let distance = sqrt(pow((px - cx) / (560 * k), 2) +
                                pow((py - (cy + 325 * k)) / (75 * k), 2))
            return pow(max(0, min(1, 1 - distance)), 1.5) * (120.0 / 255)
        }

        for (angle, source) in sides.sorted(by: { abs($0.0) > abs($1.0) }) {
            let radians = angle * .pi / 180
            let factor = 0.35 + 0.55 * cos(radians)
            let itemWidth = heroWidth * factor
            let itemHeight = heroHeight * factor
            let x = cx + sin(radians) * rx
            let y = cy + cos(radians) * ry
            let opacity = 0.55 + 0.45 * cos(radians)
            let border = max(2 * k, itemWidth * 0.008)
            drawOrbitCard(ctx, source, center: CGPoint(x: x, y: y),
                          width: itemWidth, height: itemHeight,
                          angle: angle * 0.14, border: border, opacity: opacity)
        }

        drawOrbitCard(ctx, heroSource, center: CGPoint(x: cx, y: cy + ry),
                      width: heroWidth, height: heroHeight,
                      angle: 0, border: 3 * k, opacity: 1)
        vignette(ctx, strength: 0.26)
        drawDefaultTitle(ctx, title)
    }

    private static func drawOrbitCard(_ ctx: CGContext, _ source: NSImage, center: CGPoint,
                                      width cardWidth: CGFloat, height cardHeight: CGFloat,
                                      angle: CGFloat, border: CGFloat, opacity: CGFloat) {
        let rect = CGRect(x: -cardWidth / 2, y: -cardHeight / 2,
                          width: cardWidth, height: cardHeight)
        ctx.saveGState()
        ctx.translateBy(x: center.x, y: center.y)
        ctx.rotate(by: -angle * .pi / 180)
        ctx.setAlpha(opacity)

        let outer = rect.insetBy(dx: -border, dy: -border)
        shadowFill(ctx, outer, radius: 2 * k,
                   offset: CGSize(width: 0, height: 7 * k),
                   blur: 16 * k, color: CoverColor(0, 0, 0, 0.5).cg)
        fill(ctx, outer, CoverColor(1, 1, 1))
        drawCover(ctx, source, rect)
        ctx.setStrokeColor(CoverColor(0, 0, 0, 0.18).cg)
        ctx.setLineWidth(1)
        ctx.stroke(rect)
        ctx.restoreGState()
    }

    // MARK: - 16 等距画廊

    private static func drawIsometricGrid(_ ctx: CGContext, _ material: LibraryCollageMaterial,
                                          _ title: String) {
        background(ctx, material, index: 1, blur: 24 * k, dark: 0.48)
        let images = (0..<20).map { material.backdrop($0) }
        let count = images.count
        let tile = height * 0.18
        let gap = 5 * k
        let isoWidth = tile * sqrt(3)
        let isoHeight = tile
        let columns = 4
        let rows = Int(ceil(Double(count) / Double(columns)))
        let gridCenterX = CGFloat(columns - 1) / 2
        let gridCenterY = CGFloat(rows - 1) / 2
        let originX = width / 2 + 100 * k
        let originY = height * 0.5

        var positions: [(CGFloat, CGFloat, NSImage)] = []
        for row in 0..<rows {
            for column in 0..<columns {
                let index = row * columns + column
                if index >= count { break }
                let ii = CGFloat(column) - gridCenterX
                let jj = CGFloat(row) - gridCenterY
                let x = originX + (ii - jj) * (isoWidth + gap) / 2
                let y = originY + (ii + jj) * (isoHeight + gap) / 2
                positions.append((x, y, images[index]))
            }
        }

        for (x, y, _) in positions {
            let path = diamondPath(cx: x, cy: y + 9 * k, width: isoWidth, height: isoHeight)
            ctx.saveGState()
            ctx.setShadow(offset: .zero, blur: 10 * k,
                          color: CoverColor(0, 0, 0, 0.37).cg)
            ctx.addPath(path)
            ctx.setFillColor(CoverColor(0, 0, 0, 0.37).cg)
            ctx.fillPath()
            ctx.restoreGState()
        }

        for (x, y, source) in positions {
            let path = diamondPath(cx: x, cy: y, width: isoWidth, height: isoHeight)
            let rect = CGRect(x: x - isoWidth / 2, y: y - isoHeight / 2,
                              width: isoWidth, height: isoHeight)
            drawCoverClipped(ctx, adjusted(source, brightness: 1.06, saturation: 1.04),
                             rect, path: path)
            ctx.setStrokeColor(CoverColor(1, 1, 1, 34.0 / 255).cg)
            ctx.setLineWidth(2 * k)
            ctx.addPath(path)
            ctx.strokePath()
        }

        drawDefaultTitle(ctx, title)
    }

    private static func diamondPath(cx: CGFloat, cy: CGFloat,
                                    width diamondWidth: CGFloat,
                                    height diamondHeight: CGFloat) -> CGPath {
        let path = CGMutablePath()
        path.move(to: CGPoint(x: cx, y: cy - diamondHeight / 2))
        path.addLine(to: CGPoint(x: cx + diamondWidth / 2, y: cy))
        path.addLine(to: CGPoint(x: cx, y: cy + diamondHeight / 2))
        path.addLine(to: CGPoint(x: cx - diamondWidth / 2, y: cy))
        path.closeSubpath()
        return path
    }
}
