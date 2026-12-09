import CoreGraphics

/// 封面合成器的位图坐标约定。
///
/// 合成画布使用左上原点；所有 CGImage 只通过 `drawUpright` 翻转一次。
/// 任何中间图（裁切、调色）都必须保持与源图相同的像素方向，不能再翻转，
/// 否则经过 `drawUpright` 后会上下颠倒。
public enum CollageBitmap {
    /// 在目标矩形内按 cover 方式计算源图的绘制区域（居中裁切）。
    public static func coverRect(_ image: CGImage, in rect: CGRect) -> CGRect {
        let imageWidth = CGFloat(image.width)
        let imageHeight = CGFloat(image.height)
        guard imageWidth > 0, imageHeight > 0 else { return rect }
        let factor = max(rect.width / imageWidth, rect.height / imageHeight)
        let drawnWidth = imageWidth * factor
        let drawnHeight = imageHeight * factor
        return CGRect(x: rect.midX - drawnWidth / 2, y: rect.midY - drawnHeight / 2,
                      width: drawnWidth, height: drawnHeight)
    }

    /// 在左上原点的画布上把 CGImage 画正。这是出图路径唯一的翻转点。
    public static func drawUpright(_ image: CGImage, in rect: CGRect,
                                   context: CGContext) {
        context.saveGState()
        context.translateBy(x: rect.minX, y: rect.minY + rect.height)
        context.scaleBy(x: 1, y: -1)
        context.draw(image, in: CGRect(x: 0, y: 0, width: rect.width, height: rect.height))
        context.restoreGState()
    }

    /// 生成居中的 cover 裁切图。输出保持源图像素方向，交给 `drawUpright` 绘制。
    public static func cropped(_ image: CGImage, width: Int, height: Int) -> CGImage? {
        guard width > 0, height > 0,
              let ctx = CGContext(data: nil, width: width, height: height,
                                  bitsPerComponent: 8, bytesPerRow: width * 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        ctx.interpolationQuality = .high
        let rect = CGRect(x: 0, y: 0, width: width, height: height)
        ctx.draw(image, in: coverRect(image, in: rect))
        return ctx.makeImage()
    }
}
