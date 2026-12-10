import CoreGraphics
import XCTest
@testable import DvCore

final class CollageBitmapTests: XCTestCase {
    /// 上红下蓝的测试图，经过 cover 裁切后仍应保持上红下蓝。
    func testCroppedImageKeepsTopRedBottomBlueWhenDrawnUpright() throws {
        let source = try makeRedBlueImage(width: 100, height: 100)
        let cropped = try XCTUnwrap(CollageBitmap.cropped(source, width: 100, height: 100))
        let canvas = try makeCanvas(width: 100, height: 100)
        CollageBitmap.drawUpright(cropped, in: CGRect(x: 0, y: 0, width: 100, height: 100),
                                  context: canvas)

        let top = pixel(canvas, x: 50, y: 10)
        let bottom = pixel(canvas, x: 50, y: 90)
        XCTAssertGreaterThan(top.red, top.blue, "裁切图顶部应为红色")
        XCTAssertGreaterThan(bottom.blue, bottom.red, "裁切图底部应为蓝色")
    }

    private func makeRedBlueImage(width: Int, height: Int) throws -> CGImage {
        let ctx = try makeContext(width: width, height: height)
        let half = CGFloat(height) / 2
        ctx.setFillColor(CGColor(red: 1, green: 0, blue: 0, alpha: 1))
        ctx.fill(CGRect(x: 0, y: half, width: CGFloat(width), height: half))
        ctx.setFillColor(CGColor(red: 0, green: 0, blue: 1, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: CGFloat(width), height: half))
        return try XCTUnwrap(ctx.makeImage())
    }

    /// 与渲染器 makeContext 相同的左上原点画布。
    private func makeCanvas(width: Int, height: Int) throws -> CGContext {
        let ctx = try makeContext(width: width, height: height)
        ctx.translateBy(x: 0, y: CGFloat(height))
        ctx.scaleBy(x: 1, y: -1)
        return ctx
    }

    private func makeContext(width: Int, height: Int) throws -> CGContext {
        try XCTUnwrap(CGContext(data: nil, width: width, height: height,
                                bitsPerComponent: 8, bytesPerRow: width * 4,
                                space: CGColorSpaceCreateDeviceRGB(),
                                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    }

    private func pixel(_ ctx: CGContext, x: Int, y: Int) -> (red: UInt8, green: UInt8, blue: UInt8) {
        let bytes = ctx.data!.assumingMemoryBound(to: UInt8.self)
        let offset = (y * ctx.bytesPerRow) + x * 4
        return (bytes[offset], bytes[offset + 1], bytes[offset + 2])
    }
}
