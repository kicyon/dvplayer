import Foundation

/// 字幕预设：只改描边 / 阴影这一组，字号、字体、透明度保持用户当前值。
public enum SubtitlePreset: String, Codable, CaseIterable, Hashable, Sendable {
    case `default`
    case outline
    case shadow

    public var label: String {
        switch self {
        case .default: return "默认"
        case .outline: return "描边"
        case .shadow: return "阴影"
        }
    }

    public var outlineSize: Double {
        switch self {
        case .default: return 1.65
        case .outline: return 2.5
        case .shadow: return 0
        }
    }

    public var outlineColor: String { "#FF000000" }

    public var shadowOffset: Double {
        switch self {
        case .default, .outline: return 0
        case .shadow: return 2.5
        }
    }

    public var shadowSize: Double {
        switch self {
        case .default, .outline: return 0
        case .shadow: return 2
        }
    }

    public var shadowColor: String {
        switch self {
        case .default, .outline: return "#80000000"
        case .shadow: return "#B3000000"
        }
    }
}

public struct SubtitleFontOption: Identifiable, Sendable, Equatable {
    public let id: String
    public let label: String
    public let family: String

    public init(id: String, label: String, family: String) {
        self.id = id
        self.label = label
        self.family = family
    }
}

/// 字幕外观。三端同名同默认值；存进 settings.json 的 `subtitleStyle` 对象。
///
/// - `size`：相对原字幕字号，0.6–1.6；
/// - `opacity`：0.2–1.0，0 会让字幕完全看不见，所以下限留 0.2；
/// - `outlineSize` / `shadowOffset` / `shadowSize` 的单位是 mpv 的 scaled pixel；
/// - `shadowSize` 是「阴影柔和度」：mpv 没有独立的阴影大小，映射到 `sub-blur`；
/// - `assOverride`：内嵌 ASS 默认尊重脚本样式，打开后强制套用用户样式。
public struct SubtitleStyle: Codable, Sendable, Equatable {
    public static let sizeRange = 0.6...1.6
    public static let opacityRange = 0.2...1.0
    public static let outlineSizeRange = 0...8.0
    public static let shadowOffsetRange = 0...10.0
    public static let shadowSizeRange = 0...10.0
    public static let positionRange = 0...100.0
    public static let secondaryRatioRange = 0.4...1.2

    public var font: String
    public var size: Double
    public var bold: Bool
    public var opacity: Double
    public var preset: SubtitlePreset
    public var outlineSize: Double
    public var outlineColor: String
    public var shadowOffset: Double
    public var shadowSize: Double
    public var shadowColor: String
    public var assOverride: Bool
    public var position: Double
    public var secondaryRatio: Double
    public var secondaryPosition: Double

    public init(font: String = "",
                size: Double = 1,
                bold: Bool = false,
                opacity: Double = 1,
                preset: SubtitlePreset = .default,
                outlineSize: Double = SubtitlePreset.default.outlineSize,
                outlineColor: String = SubtitlePreset.default.outlineColor,
                shadowOffset: Double = SubtitlePreset.default.shadowOffset,
                shadowSize: Double = SubtitlePreset.default.shadowSize,
                shadowColor: String = SubtitlePreset.default.shadowColor,
                assOverride: Bool = false,
                position: Double = 100,
                secondaryRatio: Double = 0.8,
                secondaryPosition: Double = 90) {
        self.font = font
        self.size = size
        self.bold = bold
        self.opacity = opacity
        self.preset = preset
        self.outlineSize = outlineSize
        self.outlineColor = outlineColor
        self.shadowOffset = shadowOffset
        self.shadowSize = shadowSize
        self.shadowColor = shadowColor
        self.assOverride = assOverride
        self.position = position
        self.secondaryRatio = secondaryRatio
        self.secondaryPosition = secondaryPosition
    }

    /// 老配置没有 `subtitleStyle` 时，用原来散落的四项拼一个出来，观感保持不变。
    public init(legacyScale: Double?, legacyPosition: Double?,
                legacySecondaryRatio: Double?, legacySecondaryPosition: Double?) {
        self.init(size: legacyScale ?? 1,
                  position: legacyPosition ?? 100,
                  secondaryRatio: legacySecondaryRatio ?? 0.8,
                  secondaryPosition: legacySecondaryPosition ?? 90)
    }

    /// 坏字段只回退自己，不让整份字幕样式 / 设置解码失败。
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let fallback = SubtitleStyle()
        font = (try? c.decodeIfPresent(String.self, forKey: .font)) ?? fallback.font
        size = (try? c.decodeIfPresent(Double.self, forKey: .size)) ?? fallback.size
        bold = (try? c.decodeIfPresent(Bool.self, forKey: .bold)) ?? fallback.bold
        opacity = (try? c.decodeIfPresent(Double.self, forKey: .opacity)) ?? fallback.opacity
        preset = (try? c.decodeIfPresent(SubtitlePreset.self, forKey: .preset)) ?? fallback.preset
        outlineSize = (try? c.decodeIfPresent(Double.self, forKey: .outlineSize)) ?? fallback.outlineSize
        outlineColor = (try? c.decodeIfPresent(String.self, forKey: .outlineColor)) ?? fallback.outlineColor
        shadowOffset = (try? c.decodeIfPresent(Double.self, forKey: .shadowOffset)) ?? fallback.shadowOffset
        shadowSize = (try? c.decodeIfPresent(Double.self, forKey: .shadowSize)) ?? fallback.shadowSize
        shadowColor = (try? c.decodeIfPresent(String.self, forKey: .shadowColor)) ?? fallback.shadowColor
        assOverride = (try? c.decodeIfPresent(Bool.self, forKey: .assOverride)) ?? fallback.assOverride
        position = (try? c.decodeIfPresent(Double.self, forKey: .position)) ?? fallback.position
        secondaryRatio = (try? c.decodeIfPresent(Double.self, forKey: .secondaryRatio)) ?? fallback.secondaryRatio
        secondaryPosition = (try? c.decodeIfPresent(Double.self, forKey: .secondaryPosition))
            ?? fallback.secondaryPosition
        self = normalized()
    }

    public func normalized() -> SubtitleStyle {
        var copy = self
        copy.font = Self.fontOptions.contains { $0.id == font } ? font : ""
        copy.size = Self.clamp(size, Self.sizeRange, fallback: 1)
        copy.opacity = Self.clamp(opacity, Self.opacityRange, fallback: 1)
        copy.outlineSize = Self.clamp(outlineSize, Self.outlineSizeRange, fallback: 1.65)
        copy.outlineColor = SubtitleColor.isValid(outlineColor)
            ? outlineColor : SubtitlePreset.default.outlineColor
        copy.shadowOffset = Self.clamp(shadowOffset, Self.shadowOffsetRange, fallback: 0)
        copy.shadowSize = Self.clamp(shadowSize, Self.shadowSizeRange, fallback: 0)
        copy.shadowColor = SubtitleColor.isValid(shadowColor)
            ? shadowColor : SubtitlePreset.default.shadowColor
        copy.position = Self.clamp(position, Self.positionRange, fallback: 100)
        copy.secondaryRatio = Self.clamp(secondaryRatio, Self.secondaryRatioRange, fallback: 0.8)
        copy.secondaryPosition = Self.clamp(secondaryPosition, Self.positionRange, fallback: 90)
        return copy
    }

    /// 选预设：只改描边 / 阴影，用户调好的字号、字体、透明度保留。
    public func applying(_ preset: SubtitlePreset) -> SubtitleStyle {
        var copy = self
        copy.preset = preset
        copy.outlineSize = preset.outlineSize
        copy.outlineColor = preset.outlineColor
        copy.shadowOffset = preset.shadowOffset
        copy.shadowSize = preset.shadowSize
        copy.shadowColor = preset.shadowColor
        return copy.normalized()
    }

    public var resolvedFontFamily: String {
        Self.fontOptions.first { $0.id == font }?.family ?? ""
    }

    public static let fontOptions: [SubtitleFontOption] = [
        SubtitleFontOption(id: "", label: "系统默认", family: ""),
        SubtitleFontOption(id: "rounded", label: "圆体", family: "Yuanti SC"),
        SubtitleFontOption(id: "serif", label: "衬线", family: "Songti SC"),
        SubtitleFontOption(id: "mono", label: "等宽", family: "Menlo"),
    ]

    private static func clamp(_ value: Double, _ range: ClosedRange<Double>,
                              fallback: Double) -> Double {
        guard value.isFinite else { return fallback }
        return Swift.min(range.upperBound, Swift.max(range.lowerBound, value))
    }
}

/// `#RRGGBB` / `#AARRGGBB`（mpv 的颜色语法，alpha 在前）。
public struct SubtitleColor: Sendable, Equatable {
    public var red: Double
    public var green: Double
    public var blue: Double
    public var alpha: Double

    public init?(hex: String) {
        let raw = hex.hasPrefix("#") ? String(hex.dropFirst()) : hex
        guard raw.count == 6 || raw.count == 8,
              let value = UInt32(raw, radix: 16) else { return nil }
        if raw.count == 6 {
            alpha = 1
            red = Double((value >> 16) & 0xFF) / 255
            green = Double((value >> 8) & 0xFF) / 255
            blue = Double(value & 0xFF) / 255
        } else {
            alpha = Double((value >> 24) & 0xFF) / 255
            red = Double((value >> 16) & 0xFF) / 255
            green = Double((value >> 8) & 0xFF) / 255
            blue = Double(value & 0xFF) / 255
        }
    }

    public init(red: Double, green: Double, blue: Double, alpha: Double = 1) {
        self.red = red
        self.green = green
        self.blue = blue
        self.alpha = alpha
    }

    public static func isValid(_ hex: String) -> Bool { SubtitleColor(hex: hex) != nil }

    public var hex: String {
        let a = Int((alpha * 255).rounded())
        let r = Int((red * 255).rounded())
        let g = Int((green * 255).rounded())
        let b = Int((blue * 255).rounded())
        return String(format: "#%02X%02X%02X%02X", a, r, g, b)
    }

    /// 给「不透明度」用：白色文字，只换 alpha。
    public static func white(alpha: Double) -> String {
        SubtitleColor(red: 1, green: 1, blue: 1, alpha: alpha).hex
    }
}

/// 三端同一套精选色板，避免每个平台各写一份颜色。
public enum SubtitlePalette {
    public static let outline = [
        "#FF000000", "#FFFFFFFF", "#FF8E8E93",
        "#FFFFD60A", "#FF0A84FF", "#FFFF453A",
    ]

    public static let shadow = [
        "#80000000", "#B3000000", "#FF000000",
        "#998E8E93", "#99FFFFFF",
    ]
}
