import AppKit
import CoreText
import DvCore

actor LibraryCoverStore {
    static let shared = LibraryCoverStore()

    struct Key: Hashable {
        let sourceID: String
        let libraryID: String
        let title: String
        let style: LibraryCollageStyle
        let connection: Int
        let refresh: Int
    }

    private struct Cached {
        let image: NSImage
        let expires: Date
        var used: Date
    }
    private struct Flight {
        let token: UUID
        let task: Task<NSImage?, Never>
    }

    private var cache: [Key: Cached] = [:]
    private var inflight: [Key: Flight] = [:]
    private var activeLoads = 0
    private let imageNamespace = UUID().uuidString
    private let maximumCached = 32
    private let maximumLoads = 3

    func cover(key: Key, core: Core) async -> NSImage? {
        let now = Date()
        cache = cache.filter { $0.value.expires > now }
        if var cached = cache[key] {
            cached.used = now
            cache[key] = cached
            return cached.image
        }
        if let running = inflight[key] { return await running.task.value }

        let token = UUID()
        let task = Task<NSImage?, Never> { await self.load(key: key, core: core) }
        inflight[key] = Flight(token: token, task: task)
        let result = await task.value
        // Invalidation may already have started a replacement with the same key.
        guard inflight[key]?.token == token else { return nil }
        inflight[key] = nil
        if let result, !task.isCancelled {
            while cache.count >= maximumCached,
                  let oldest = cache.min(by: { $0.value.used < $1.value.used })?.key {
                cache[oldest] = nil
            }
            cache[key] = Cached(image: result, expires: Date().addingTimeInterval(600), used: Date())
        }
        return result
    }

    func invalidate(sourceID: String) {
        cache = cache.filter { $0.key.sourceID != sourceID }
        for key in Array(inflight.keys) where key.sourceID == sourceID {
            inflight.removeValue(forKey: key)?.task.cancel()
        }
    }

    private func load(key: Key, core: Core) async -> NSImage? {
        while activeLoads >= maximumLoads {
            do { try await Task.sleep(nanoseconds: 100_000_000) }
            catch { return nil }
        }
        guard !Task.isCancelled else { return nil }
        activeLoads += 1
        defer { activeLoads -= 1 }

        let paths = await LibraryCollageClient(core: core).recentPosterPaths(libraryID: key.libraryID)
        guard !Task.isCancelled else { return nil }
        var images: [NSImage] = []
        // A new connection or manual refresh must not reuse images from an old account/line.
        let namespace = "\(imageNamespace):\(key.sourceID):\(key.connection):\(key.refresh)"
        for path in paths.prefix(8) {
            guard !Task.isCancelled else { return nil }
            if let image = await PosterStore.shared.image(path: path, core: core, width: 400,
                                                           cacheNamespace: namespace, persist: false) {
                images.append(image)
            }
        }
        guard !Task.isCancelled, !images.isEmpty else { return nil }
        // One usable poster repeats; zero posters retain the existing cover/placeholder.
        return await LibraryCollageRenderer.compose(images: images, title: key.title, style: key.style)
    }

    static func baseTitle(_ title: String, servers: [String]) -> String {
        guard let range = title.range(of: " · ", options: .backwards) else { return title }
        let suffix = title[range.upperBound...].trimmingCharacters(in: .whitespaces)
        guard !suffix.isEmpty,
              servers.contains(where: { $0.compare(suffix, options: .caseInsensitive) == .orderedSame })
        else { return title }
        return String(title[..<range.lowerBound]).trimmingCharacters(in: .whitespaces)
    }

    @MainActor static func registerFonts() { LibraryCollageRenderer.registerFonts() }

    /// 离线自检（`DVPLAYER_COVER_TEST`）：用几张本地海报渲一张封面写盘，
    /// 不开界面也能核对构图和字体。
    @MainActor @discardableResult
    static func renderTest(imagePaths: [String], title: String, style: String,
                           to path: String) -> Bool {
        registerFonts()
        let images = imagePaths.compactMap { NSImage(contentsOfFile: $0) }
        guard !images.isEmpty,
              let image = LibraryCollageRenderer.compose(
                  images: images, title: title,
                  style: LibraryCollageStyle(rawValue: style) ?? .slice),
              let tiff = image.tiffRepresentation,
              let rep = NSBitmapImageRep(data: tiff),
              let png = rep.representation(using: .png, properties: [:])
        else { return false }
        return (try? png.write(to: URL(fileURLWithPath: path))) != nil
    }
}

@MainActor
private enum LibraryCollageRenderer {
    private static let scale: CGFloat = 2
    // 2:1、和「继续观看」卡同宽的合集卡（参考图：卡宽 431 / 高 206）。
    private static let width: CGFloat = 300
    private static let height: CGFloat = 150

    static func compose(images: [NSImage], title: String, style: LibraryCollageStyle) -> NSImage? {
        let pixelWidth = width * scale
        let pixelHeight = height * scale
        guard !Task.isCancelled, !images.isEmpty,
              let bitmap = NSBitmapImageRep(bitmapDataPlanes: nil,
                  pixelsWide: Int(pixelWidth), pixelsHigh: Int(pixelHeight),
                  bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true,
                  isPlanar: false, colorSpaceName: .deviceRGB,
                  bytesPerRow: 0, bitsPerPixel: 0),
              let context = NSGraphicsContext(bitmapImageRep: bitmap) else { return nil }
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = context
        defer { NSGraphicsContext.restoreGraphicsState() }
        let image = NSImage(size: NSSize(width: width, height: height))
        image.addRepresentation(bitmap)

        if style == .tilt {
            drawTilt(images, title, pixelWidth, pixelHeight)
        } else {
            drawSlice(images, title, pixelWidth, pixelHeight)
        }
        return image
    }

    // MARK: - 斜切海报墙

    private static func drawSlice(_ images: [NSImage], _ title: String,
                                  _ width: CGFloat, _ height: CGFloat) {
        let hue = dominantColor(images)

        let base = NSGradient(starting: shade(hue, 1.06), ending: shade(hue, 0.62))
        base?.draw(in: NSRect(x: 0, y: 0, width: width, height: height), angle: -90)

        drawBlurredBackdrop(images[0], width, height)
        hue.withAlphaComponent(0.42).setFill()
        NSRect(x: 0, y: 0, width: width, height: height).fill()

        drawSliceWall(images, width, height)

        // 左侧主色板：右边缘上宽下窄，就是「斜切」的那一刀。
        // 海报墙先画，色板盖在上面，那一刀才看得见；反过来海报会糊满整张卡。
        let edgeTop = width * 0.475
        let edgeBottom = width * 0.425
        let band = NSBezierPath()
        band.move(to: NSPoint(x: 0, y: height))
        band.line(to: NSPoint(x: edgeTop, y: height))
        band.line(to: NSPoint(x: edgeBottom, y: 0))
        band.line(to: NSPoint(x: 0, y: 0))
        band.close()
        NSGradient(starting: shade(hue, 0.98), ending: shade(hue, 0.55))?.draw(in: band, angle: 0)

        // 斜边软过渡：一条由主色渐隐的粗线，避免硬裁切边。
        let soft = NSBezierPath()
        soft.move(to: NSPoint(x: edgeTop - width * 0.05, y: height))
        soft.line(to: NSPoint(x: edgeTop + width * 0.05, y: height))
        soft.line(to: NSPoint(x: edgeBottom + width * 0.05, y: 0))
        soft.line(to: NSPoint(x: edgeBottom - width * 0.05, y: 0))
        soft.close()
        NSGradient(starting: hue.withAlphaComponent(0.92),
                   ending: hue.withAlphaComponent(0))?.draw(in: soft, angle: 0)

        // 左侧压暗：白字在任何海报上都立得住。
        NSGradient(starting: NSColor.black.withAlphaComponent(0.36),
                   ending: NSColor.black.withAlphaComponent(0))?.draw(
            in: NSRect(x: 0, y: 0, width: width * 0.5, height: height), angle: 0)

        // 铺满整高的竖向渐变：只画底部一条会在条顶留下一条硬边。
        NSGradient(starting: NSColor.black.withAlphaComponent(0),
                   ending: NSColor.black.withAlphaComponent(0.42))?.draw(
            in: NSRect(x: 0, y: 0, width: width, height: height), angle: 270)

        // 海报墙整体再压一层：参考图里海报是往后退的，标题才是主角。
        NSGradient(starting: NSColor.black.withAlphaComponent(0),
                   ending: NSColor.black.withAlphaComponent(0.30))?.draw(
            in: NSRect(x: width * 0.18, y: 0, width: width * 0.82, height: height), angle: 0)

        drawSliceTitle(title, width, height)
    }

    private static func drawSliceWall(_ images: [NSImage], _ width: CGFloat, _ height: CGFloat) {
        let tilt: CGFloat = -9
        let posterHeight = height * 0.52
        let posterWidth = posterHeight * 2 / 3
        let gap = posterHeight * 0.10
        let stepX = posterWidth + gap
        let stepY = posterHeight + gap
        let drift: [CGFloat] = [0.18, 0.02, 0.11, -0.03, 0.09, -0.05]

        NSGraphicsContext.current?.saveGraphicsState()
        let transform = NSAffineTransform()
        transform.translateX(by: width / 2, yBy: height / 2)
        transform.rotate(byDegrees: tilt)
        transform.translateX(by: -width / 2, yBy: -height / 2)
        transform.concat()

        let columns = Int(ceil(width * 0.92 / stepX)) + 2
        let rows = Int(ceil(height * 1.25 / stepY)) + 2
        for column in 0..<columns {
            let x = width * 0.33 + CGFloat(column) * stepX
            let offset = drift[column % drift.count] * height
            for row in 0..<rows {
                let y = -height * 0.30 + CGFloat(row) * stepY + offset
                let source = images[(column * 3 + row) % images.count]
                let wobble = CGFloat((column * 5 + row * 3) % 5 - 2) * 0.9
                let rect = NSRect(x: x, y: y, width: posterWidth, height: posterHeight)
                let radius = posterHeight * 0.055

                NSGraphicsContext.current?.saveGraphicsState()
                let spin = NSAffineTransform()
                spin.translateX(by: rect.midX, yBy: rect.midY)
                spin.rotate(byDegrees: wobble)
                spin.translateX(by: -rect.midX, yBy: -rect.midY)
                spin.concat()

                NSColor.black.withAlphaComponent(0.35).setFill()
                NSBezierPath(roundedRect: rect.offsetBy(dx: 0, dy: -posterHeight * 0.035),
                             xRadius: radius, yRadius: radius).fill()
                drawTile(source, rect, radius: radius)
                NSColor.white.withAlphaComponent(0.18).setStroke()
                let rim = NSBezierPath(roundedRect: rect, xRadius: radius, yRadius: radius)
                rim.lineWidth = 0.7 * scale
                rim.stroke()
                NSGraphicsContext.current?.restoreGraphicsState()
            }
        }

        NSGraphicsContext.current?.restoreGraphicsState()
    }

    private static func drawSliceTitle(_ title: String, _ width: CGFloat, _ height: CGFloat) {
        let text = title.trimmingCharacters(in: .whitespaces)
        let shown = text.isEmpty ? "媒体库" : text
        // 一行、统一的字号层级：只跟卡高走，永不随字数变化（参考图 em ≈ 0.19H）。
        let size = height * 0.19
        let maxWidth = width * 0.44

        let style = NSMutableParagraphStyle()
        style.lineBreakMode = .byTruncatingTail
        let shadow = NSShadow()
        shadow.shadowColor = NSColor.black.withAlphaComponent(0.59)
        shadow.shadowBlurRadius = 6
        shadow.shadowOffset = NSSize(width: 0, height: -size * 0.06)
        let attributes: [NSAttributedString.Key: Any] = [
            .font: coverFont(size: size),
            .foregroundColor: NSColor.white,
            .paragraphStyle: style,
            .shadow: shadow,
            .kern: size * 0.085,
        ]
        (shown as NSString).draw(
            in: NSRect(x: width * 0.055, y: height * 0.5 - size * 0.62,
                       width: maxWidth, height: size * 1.4),
            withAttributes: attributes)
    }

    /// 按字符边界截断，省略号参与测量。
    private static func truncate(_ text: String, width: CGFloat,
                                 measure: (String) -> CGFloat) -> String {
        if width <= 0 { return "" }
        if measure(text) <= width { return text }
        if measure("…") > width { return "" }
        var low = 0
        var high = text.count
        let chars = Array(text)
        while low < high {
            let middle = (low + high + 1) / 2
            if measure(String(chars[0..<middle]) + "…") <= width { low = middle } else { high = middle - 1 }
        }
        return String(chars[0..<low]) + "…"
    }

    // MARK: - 斜铺海报墙

    private static func drawTilt(_ images: [NSImage], _ title: String,
                                 _ width: CGFloat, _ height: CGFloat) {
        NSColor(calibratedRed: 12 / 255, green: 12 / 255, blue: 16 / 255, alpha: 1).setFill()
        NSRect(x: 0, y: 0, width: width, height: height).fill()

        drawTiltedWall(images, width, height)
        drawScrim(width, height)
        drawTitle(title, width, height)
    }

    private static func drawTiltedWall(_ images: [NSImage], _ width: CGFloat, _ height: CGFloat) {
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

        NSGraphicsContext.current?.saveGraphicsState()
        let transform = NSAffineTransform()
        transform.translateX(by: width / 2, yBy: height / 2)
        transform.rotate(byDegrees: tilt)
        transform.translateX(by: -width / 2, yBy: -height / 2)
        transform.concat()

        for row in 0..<rows {
            let shift = row % 2 == 1 ? -stepX / 2 : 0
            for column in 0..<columns {
                let source = images[(column + row * 3) % images.count]
                let x = width / 2 - totalWidth / 2 + CGFloat(column) * stepX + shift
                let y = height / 2 - totalHeight / 2 + CGFloat(row) * stepY
                drawTile(source, NSRect(x: x, y: y, width: posterWidth, height: posterHeight))
            }
        }
        NSGraphicsContext.current?.restoreGraphicsState()
    }

    /// 整体压暗 + 左侧再深一档（标题那一侧）+ 底部渐变。
    private static func drawScrim(_ width: CGFloat, _ height: CGFloat) {
        NSColor.black.withAlphaComponent(0.43).setFill()
        NSRect(x: 0, y: 0, width: width, height: height).fill()

        NSGradient(colors: [
            NSColor(calibratedRed: 4 / 255, green: 4 / 255, blue: 8 / 255, alpha: 0.48),
            NSColor(calibratedRed: 4 / 255, green: 4 / 255, blue: 8 / 255, alpha: 0),
        ])?.draw(in: NSRect(x: 0, y: 0, width: width * 0.46, height: height), angle: 0)

        // 铺满整高的竖向渐变：只画底部一条会在条顶留下一条硬边（角度 270 = 上暗下亮，
        // AppKit 原点在左下，angle 90 是自下而上，暗部会跑到这条带的顶边）。
        NSGradient(colors: [
            NSColor.black.withAlphaComponent(0),
            NSColor.black.withAlphaComponent(0.78),
        ])?.draw(in: NSRect(x: 0, y: 0, width: width, height: height), angle: 270)
    }

    /// 左下角一行库名：参考图只有这一级文字。
    private static func drawTitle(_ title: String, _ width: CGFloat, _ height: CGFloat) {
        let text = title.trimmingCharacters(in: .whitespaces)
        let shown = text.isEmpty ? "媒体库" : text
        let size = height * 0.17

        let style = NSMutableParagraphStyle()
        style.lineBreakMode = .byTruncatingTail
        let shadow = NSShadow()
        shadow.shadowColor = NSColor.black.withAlphaComponent(0.66)
        shadow.shadowBlurRadius = 4 * scale
        shadow.shadowOffset = NSSize(width: 0, height: -2 * scale)
        let attributes: [NSAttributedString.Key: Any] = [
            .font: coverFont(size: size),
            .foregroundColor: NSColor.white,
            .paragraphStyle: style,
            .shadow: shadow,
        ]
        (shown as NSString).draw(
            in: NSRect(x: width * 0.062, y: height * 0.078,
                       width: width * 0.82, height: size * 1.5),
            withAttributes: attributes)
    }

    /// 把海报缩到 56px 再放大铺满：便宜的背景虚化。
    private static func drawBlurredBackdrop(_ image: NSImage, _ width: CGFloat, _ height: CGFloat) {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return }
        let small = NSImage(size: NSSize(width: 56, height: 56))
        small.lockFocus()
        NSColor.black.setFill()
        NSRect(x: 0, y: 0, width: 56, height: 56).fill()
        NSGraphicsContext.current?.imageInterpolation = .high
        NSImage(cgImage: cg, size: .zero).draw(in: NSRect(x: 0, y: 0, width: 56, height: 56))
        small.unlockFocus()

        let factor = max(width / max(1, image.size.width),
                         height / max(1, image.size.height)) * 1.16
        let drawWidth = max(1, image.size.width) * factor
        let drawHeight = max(1, image.size.height) * factor
        NSGraphicsContext.current?.imageInterpolation = .default
        small.draw(in: NSRect(x: (width - drawWidth) / 2, y: (height - drawHeight) / 2,
                              width: drawWidth, height: drawHeight))
        NSColor.black.withAlphaComponent(0.10).setFill()
        NSRect(x: 0, y: 0, width: width, height: height).fill()
    }

    /// 海报主色：取前几张各缩到 8×8 平均，饱和度不够就提上去。
    private static func dominantColor(_ images: [NSImage]) -> NSColor {
        var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0
        var count: CGFloat = 0
        for image in images.prefix(4) {
            guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else { continue }
            let tiny = NSImage(size: NSSize(width: 8, height: 8))
            tiny.lockFocus()
            NSGraphicsContext.current?.imageInterpolation = .high
            NSImage(cgImage: cg, size: .zero).draw(in: NSRect(x: 0, y: 0, width: 8, height: 8))
            tiny.unlockFocus()
            guard let rep = NSBitmapImageRep(data: tiny.tiffRepresentation ?? Data())
            else { continue }
            for y in 0..<8 {
                for x in 0..<8 {
                    guard let color = rep.colorAt(x: x, y: y)?
                        .usingColorSpace(.deviceRGB) else { continue }
                    red += color.redComponent
                    green += color.greenComponent
                    blue += color.blueComponent
                    count += 1
                }
            }
        }

        guard count > 0 else {
            return NSColor(calibratedRed: 126 / 255, green: 28 / 255, blue: 32 / 255, alpha: 1)
        }
        var hue: CGFloat = 0, saturation: CGFloat = 0, brightness: CGFloat = 0, alpha: CGFloat = 0
        NSColor(calibratedRed: red / count, green: green / count, blue: blue / count, alpha: 1)
            .getHue(&hue, saturation: &saturation, brightness: &brightness, alpha: &alpha)
        return NSColor(calibratedHue: hue,
                       saturation: max(saturation, 0.66),
                       brightness: min(max(brightness, 0.38), 0.5),
                       alpha: 1)
    }

    private static func shade(_ color: NSColor, _ factor: CGFloat) -> NSColor {
        color.blended(withFraction: min(max(1 - factor, 0), 1), of: .black) ?? color
    }

    /// 标题字体：随 App 包发布的抖音美好体（OFL 1.1），取不到退回系统粗体。
    static func coverFont(size: CGFloat) -> NSFont {
        if let font = NSFont(name: "DOUYINSANSBOLD-GB", size: size) { return font }
        return NSFont.systemFont(ofSize: size, weight: .bold)
    }

    /// 包里的字体要在第一次画字之前注册进进程，否则按名字取不到。
    static func registerFonts() {
        guard let url = Bundle.main.url(forResource: "DouyinSansBold", withExtension: "ttf")
        else { return }
        CTFontManagerRegisterFontsForURL(url as CFURL, .process, nil)
    }

    private static func drawTile(_ image: NSImage, _ rect: NSRect) {
        drawTile(image, rect, radius: 3 * scale)
    }

    private static func drawTile(_ image: NSImage, _ rect: NSRect, radius: CGFloat) {
        guard let source = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
            image.draw(in: rect, from: .zero, operation: .sourceOver, fraction: 1)
            return
        }
        let imageSize = NSSize(width: source.width, height: source.height)
        let scale = max(rect.width / imageSize.width, rect.height / imageSize.height)
        let drawWidth = imageSize.width * scale
        let drawHeight = imageSize.height * scale
        let target = NSRect(
            x: rect.minX + (rect.width - drawWidth) / 2,
            y: rect.minY + (rect.height - drawHeight) / 2,
            width: drawWidth, height: drawHeight)
        NSGraphicsContext.current?.saveGraphicsState()
        NSBezierPath(roundedRect: rect, xRadius: radius, yRadius: radius).addClip()
        image.draw(in: target, from: .zero, operation: .sourceOver, fraction: 1)
        NSGraphicsContext.current?.restoreGraphicsState()
    }
}

private struct LibraryCollageClient {
    let core: Core

    private static func art(_ item: MediaItem) -> String? {
        if let poster = item.posterPath, !poster.isEmpty { return poster }
        if let backdrop = item.backdropPath, !backdrop.isEmpty { return backdrop }
        return nil
    }

    func recentPosterPaths(libraryID: String) async -> [String] {
        let query = ListQuery(sort: "added", descending: true)
        var paths: [String] = []
        var seen = Set<String>()
        // Series and movie libraries both work; do not first query movie-only contents.
        if let page = try? await core.items(libraryID, page: 1, pageSize: 16, query: query) {
            paths = page.items.compactMap(Self.art).filter { seen.insert($0).inserted }
        }
        if paths.isEmpty, !Task.isCancelled,
           let page = try? await core.items(libraryID, page: 1, pageSize: 16) {
            paths = page.items.compactMap(Self.art).filter { seen.insert($0).inserted }
        }
        return Array(paths.prefix(8))
    }
}
