import Foundation

public enum LibraryCollageStyle: String, Codable, CaseIterable, Hashable, Sendable {
    case slice
    case tilt

    public var label: String {
        switch self {
        case .slice: return "斜切海报墙"
        case .tilt: return "斜铺海报墙"
        }
    }

    public init(from decoder: Decoder) throws {
        let value = try? decoder.singleValueContainer().decode(String.self)
        self = value.flatMap(Self.init(rawValue:)) ?? .slice
    }
}

/// Device-local appearance, keyed by the stable SourceConfig.id in AppSettings.
public struct LibraryCollageOptions: Codable, Equatable, Sendable {
    public var enabled: Bool
    public var style: LibraryCollageStyle

    /// 默认开启：参考图就是「左侧色块 + 库名 + 右侧斜切海报拼贴」，
    /// 关掉只能退回三格海报。用户显式设过 false 仍然生效。
    public init(enabled: Bool = true, style: LibraryCollageStyle = .slice) {
        self.enabled = enabled
        self.style = style
    }

    public init(from decoder: Decoder) throws {
        guard let c = try? decoder.container(keyedBy: CodingKeys.self) else {
            self.init()
            return
        }
        self.init(
            enabled: (try? c.decode(Bool.self, forKey: .enabled)) ?? true,
            style: (try? c.decode(LibraryCollageStyle.self, forKey: .style)) ?? .slice
        )
    }
}
