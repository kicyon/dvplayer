import XCTest
import DvCore
@testable import DvPlayer

/// 覆盖层的纯函数口径：插值（夹零 / 封顶 / 倍速）与内容矩形（黑边映射）。
/// 与 Android `DanmakuAssTest` 的插值断言同一套数。
final class DanmakuOverlayTests: XCTestCase {

    func testElapsedClampsZeroWhenFrameOlderThanAnchor() {
        // 位置刚更新、帧时钟还没跟上：夹 0，不许往前跳。
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 999.5,
                                                      speed: 1), 0)
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 1000,
                                                      speed: 1), 0)
    }

    func testElapsedNormalExtrapolation() {
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 1200,
                                                      speed: 1), 200, accuracy: 0.001)
    }

    func testElapsedCapsAtAnchorStaleness() {
        // 锚点过期（暂停恢复 / 回调断流）：封顶 400ms，不飞走。
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 6000,
                                                      speed: 1), 400, accuracy: 0.001)
    }

    func testElapsedScalesWithSpeed() {
        // 倍速播放：外推按倍速放大，跟住真实时钟。
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 1200,
                                                      speed: 2), 400, accuracy: 0.001)
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 1200,
                                                      speed: 0.5), 100, accuracy: 0.001)
        // 倍速也吃封顶：先夹 400 再乘倍速。
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 6000,
                                                      speed: 2), 800, accuracy: 0.001)
        // 离谱倍速夹进 0.1–4。
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 1100,
                                                      speed: 100), 400, accuracy: 0.001)
        XCTAssertEqual(DanmakuInterpolation.elapsedMs(anchorMs: 1000, frameMs: 1100,
                                                      speed: 0), 10, accuracy: 0.001)
    }

    func testContentRectFitLetterboxes() {
        // 4:3 窗口放 16:9：左右铺满，上下留黑边。
        let rect = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                      aspect: .fit, videoAspect: 16.0 / 9.0)
        XCTAssertEqual(rect.width, 1440, accuracy: 0.001)
        XCTAssertEqual(rect.height, 810, accuracy: 0.01)
        XCTAssertEqual(rect.offsetX, 0, accuracy: 0.001)
        XCTAssertEqual(rect.offsetY, 135, accuracy: 0.01)

        // 16:9 窗口放 4:3：上下铺满，左右留黑边。
        let tall = danmakuContentRect(boxWidth: 1920, boxHeight: 1080,
                                      aspect: .fit, videoAspect: 4.0 / 3.0)
        XCTAssertEqual(tall.width, 1440, accuracy: 0.01)
        XCTAssertEqual(tall.height, 1080, accuracy: 0.001)
        XCTAssertEqual(tall.offsetX, 240, accuracy: 0.01)
        XCTAssertEqual(tall.offsetY, 0, accuracy: 0.001)
    }

    func testContentRectFillCrops() {
        // 填充（panscan）：内容矩形是不裁切时的完整尺寸，居中后超出窗口。
        let rect = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                      aspect: .fill, videoAspect: 16.0 / 9.0)
        // 16:9 视频放进 4:3 窗口：按高度铺满，宽度超出。
        XCTAssertEqual(rect.height, 1080, accuracy: 0.001)
        XCTAssertEqual(rect.width, 1080 * 16.0 / 9.0, accuracy: 0.01)
        XCTAssertLessThan(rect.offsetX, 0)
        XCTAssertEqual(rect.offsetY, 0, accuracy: 0.001)
    }

    func testContentRectStretchAndForcedRatios() {
        let stretch = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                         aspect: .stretch, videoAspect: 16.0 / 9.0)
        XCTAssertEqual(stretch.width, 1440, accuracy: 0.001)
        XCTAssertEqual(stretch.height, 1080, accuracy: 0.001)

        let ratio = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                       aspect: .ratio4x3, videoAspect: 16.0 / 9.0)
        // 强制 4:3 不看视频本身比例。
        XCTAssertEqual(ratio.width, 1440, accuracy: 0.001)
        XCTAssertEqual(ratio.height, 1080, accuracy: 0.001)

        // 视频比例未知时退回 16:9。
        let unknown = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                         aspect: .fit, videoAspect: 0)
        XCTAssertEqual(unknown.height, 810, accuracy: 0.01)
    }

    func testContentRectDegenerateBox() {
        let rect = danmakuContentRect(boxWidth: 0, boxHeight: 0,
                                      aspect: .fit, videoAspect: 16.0 / 9.0)
        XCTAssertEqual(rect.width, 0)
        XCTAssertEqual(rect.height, 0)
    }

    func testPositionSampleDefaults() {
        let sample = DanmakuPositionSample()
        XCTAssertEqual(sample.position, 0)
        XCTAssertEqual(sample.stampedAtMs, 0)
        XCTAssertFalse(sample.paused)
        XCTAssertEqual(sample.speed, 1)
    }

    // MARK: - 上报跟进（小误差渐进吸收，seek / 跳播硬重锚）

    func testFollowAbsorbsSmallErrorSmoothly() {
        // t=1200 预测位置 10.2；上报 10.23 只产生 30ms 小误差，不能当帧直接跳。
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 1)
        let followed = base.follow(position: 10.23, paused: false, speed: 1, nowMs: 1200)
        XCTAssertEqual(followed.displayPosition(nowMs: 1200), 10.2, accuracy: 0.0005)
        XCTAssertGreaterThan(followed.correctionSeconds, 0.029)
        XCTAssertLessThan(followed.correctionSeconds, 0.031)
        // 修正摊在 300ms 里吸收（速率不超过 ±10% 播放速度），轨迹连续，
        // 不出现单帧前跳。
        XCTAssertEqual(followed.displayPosition(nowMs: 1250), 10.255, accuracy: 0.002)
        XCTAssertEqual(followed.displayPosition(nowMs: 1400), 10.42, accuracy: 0.002)
    }

    func testFollowHardReanchorsOnSeekAndJump() {
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 1)
        let followed = base.follow(position: 10.23, paused: false, speed: 1, nowMs: 1200)
        // 回跳超过阈值视为 seek / 重播：用新上报位置硬重锚，不折进旧外推。
        let seek = followed.follow(position: 2, paused: false, speed: 1, nowMs: 1400)
        XCTAssertEqual(seek.position, 2)
        XCTAssertEqual(seek.correctionSeconds, 0)
        // 往前偏差超过可吸收上限（1x 速度下 200ms）视为跳播：硬重锚。
        let jump = base.follow(position: 10.5, paused: false, speed: 1, nowMs: 1200)
        XCTAssertEqual(jump.position, 10.5)
        XCTAssertEqual(jump.correctionSeconds, 0)
    }

    func testFollowAbsorbsBackwardJitterWithoutSnapping() {
        // 模拟派发延迟抖动：上报只前进 0.13s 而墙钟走了 0.3s（delta≈-0.17）。
        // 不能向后硬重锚（整个覆盖层瞬移倒退），要渐进吸收且画面不回退。
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 1)
        let followed = base.follow(position: 10.13, paused: false, speed: 1, nowMs: 1300)
        XCTAssertEqual(followed.correctionSeconds, -0.17, accuracy: 0.002)
        XCTAssertGreaterThan(followed.position, 10.13)  // 锚在旧外推上，不直接跳上报值
        var prev = followed.displayPosition(nowMs: 1300)
        for t in stride(from: 1350, through: 3100, by: 50) {
            let cur = followed.displayPosition(nowMs: Double(t))
            XCTAssertGreaterThanOrEqual(cur, prev - 0.0005)  // 单调不减，绝不倒退
            prev = cur
        }
        // 修正速率 -10%：400ms 内吸收 0.04（10.3 锚 + 0.4 外推 - 0.04）。
        // 锚点过期（t>1700）后外推与修正一起冻结在 10.66——生产上报
        // ~165ms 一次会重新锚定，吸收照常推进；这里不重锚只验证「绝不倒退」。
        XCTAssertEqual(followed.displayPosition(nowMs: 1700), 10.66, accuracy: 0.002)
        XCTAssertEqual(followed.displayPosition(nowMs: 3100), 10.66, accuracy: 0.002)
    }

    func testFollowBackwardHardReanchorOnlyBeyondAbsorbableCap() {
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 1)
        // delta=-0.39 在上限内（1x 速度上限 2.0s）：渐进吸收，不瞬移。
        let absorbed = base.follow(position: 9.91, paused: false, speed: 1, nowMs: 1300)
        XCTAssertEqual(absorbed.position, 10.3, accuracy: 0.0005)
        XCTAssertLessThan(absorbed.correctionSeconds, -0.38)
        // delta=-2.1 超上限：视为 seek / 重播，硬重锚。
        let seeked = base.follow(position: 8.2, paused: false, speed: 1, nowMs: 1300)
        XCTAssertEqual(seeked.position, 8.2)
        XCTAssertEqual(seeked.correctionSeconds, 0)
    }

    func testFollowBackwardCapScalesWithSpeed() {
        // 2x 速度下回跳上限翻倍（4.0s）：派发抖动造成的 -0.7 回退仍渐进吸收，
        // 且吸收速率不超过播放速度（画面不回退）。
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 2)
        let followed = base.follow(position: 9.9, paused: false, speed: 2, nowMs: 1300)
        XCTAssertEqual(followed.correctionSeconds, -0.7, accuracy: 0.002)
        var prev = followed.displayPosition(nowMs: 1300)
        for t in stride(from: 1350, through: 1750, by: 50) {
            let cur = followed.displayPosition(nowMs: Double(t))
            XCTAssertGreaterThanOrEqual(cur, prev - 0.0005)
            prev = cur
        }
    }

    func testFollowFreezesOnPauseAndResumesFromFrozen() {
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 1)
        let paused = base.follow(position: 10.1, paused: true, speed: 1, nowMs: 1200)
        XCTAssertTrue(paused.paused)
        // 暂停冻结在上报位置，墙钟再走也不外推。
        XCTAssertEqual(paused.displayPosition(nowMs: 9000), 10.1, accuracy: 0.0005)
        let resumed = paused.follow(position: 10.1, paused: false, speed: 1, nowMs: 1300)
        XCTAssertFalse(resumed.paused)
        XCTAssertEqual(resumed.displayPosition(nowMs: 1400), 10.2, accuracy: 0.002)
    }

    func testFollowHardReanchorsOnSpeedChange() {
        let base = DanmakuPositionSample(position: 10, stampedAtMs: 1000,
                                         paused: false, speed: 1)
        let sped = base.follow(position: 10.24, paused: false, speed: 2, nowMs: 1200)
        XCTAssertEqual(sped.position, 10.24)
        XCTAssertEqual(sped.speed, 2)
        XCTAssertEqual(sped.correctionSeconds, 0)
    }

    func testFollowFirstReportAnchorsWithoutCorrection() {
        // 还没打点（刚起播 / 刚换集）：第一次上报直接锚定，不开修正。
        let fresh = DanmakuPositionSample()
        let anchored = fresh.follow(position: 42.5, paused: false, speed: 1, nowMs: 500)
        XCTAssertEqual(anchored.position, 42.5)
        XCTAssertEqual(anchored.stampedAtMs, 500)
        XCTAssertEqual(anchored.correctionSeconds, 0)
        XCTAssertEqual(anchored.displayPosition(nowMs: 700), 42.7, accuracy: 0.0005)
    }

    func testPrewarmWritesSpritesIntoCache() {
        // 回归保护：prewarm 的栅格化结果必须真正写入缓存。否则同一条弹幕
        // 在整个预热窗口内每帧都被重复栅格化再丢弃（实测一次播放 96% 的
        // 栅格化是这种重复；爆发期主线程被无用功占满，覆盖层掉帧、弹幕冻住）。
        let event = DanmakuPlanEvent(start: 10.0, end: 19.0, mode: 1, text: "测",
                                     color: 0xFFFFFF, size: 20, y: 100, textWidth: 40)
        let plan = DanmakuPlan(usableHeight: 1080, laneCount: 18, lineHeight: 60,
                               events: [event], opacity: 1, strokeWidth: 2, font: .system)
        let before = DanmakuSprites.debugCacheCount
        // 弹幕 0.4s 后入场，落在 0.8s 预热视野内。
        DanmakuSprites.prewarm(plan: plan, seconds: 9.6, fontName: "PingFang SC",
                               scale: 1, outlineWidth: 2, opacity: 1, backing: 1)
        XCTAssertEqual(DanmakuSprites.debugCacheCount, before + 1,
                       "预热应把贴图写入缓存")
        // 再预热一次：应命中缓存，不再产生新条目。
        DanmakuSprites.prewarm(plan: plan, seconds: 9.6, fontName: "PingFang SC",
                               scale: 1, outlineWidth: 2, opacity: 1, backing: 1)
        XCTAssertEqual(DanmakuSprites.debugCacheCount, before + 1,
                       "第二次预热应命中缓存、不再重建")
    }

    func testDefaultFontSizeBaseline() {
        // 默认字号基准 25（≈屏高 2.3%）的回归保护：无字号弹幕 100% 档就是
        // 25；自带字号的按 nominal × 25/48 归一（源文件最常见的 25 → 26）。
        // 基准调大调小都只应动 defaultFontSize，这里的数是观感验收线。
        let comments = [
            DanmakuComment(time: 1, mode: 1, size: 0, color: 0xFFFFFF, text: "无字号"),
            DanmakuComment(time: 2, mode: 1, size: 25, color: 0xFFFFFF, text: "带字号"),
        ]
        let sizes = DanmakuAss.plan(comments, settings: DanmakuSettings())
            .events.map(\.size).sorted()
        XCTAssertEqual(sizes, [25, 26])
    }

    func testFontPercentScalesAroundBaseline() {
        // 70–150% 微调围绕基准缩放：150% 时无字号 → 38（25×1.5），
        // 自带字号 25 → nominal 50 × 1.5 × 25/48 ≈ 39。
        var settings = DanmakuSettings()
        settings.fontPercent = 150
        let comments = [
            DanmakuComment(time: 1, mode: 1, size: 0, color: 0xFFFFFF, text: "无字号"),
            DanmakuComment(time: 2, mode: 1, size: 25, color: 0xFFFFFF, text: "带字号"),
        ]
        let sizes = DanmakuAss.plan(comments, settings: settings)
            .events.map(\.size).sorted()
        XCTAssertEqual(sizes, [38, 39])
    }
}