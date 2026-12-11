import Foundation

public enum LibraryCollageStyle: String, Codable, CaseIterable, Hashable, Sendable {
    /// 现有默认风格：斜切色幕。
    case slice
    /// 现有 tilt：经典斜影（01），渲染已取消整墙压暗。
    case tilt
    case cinemaGallery
    case diagonalHero
    case auroraFan
    case cinemaSlash
    case editorialCinema
    case infinityWall
    case vintageFilm
    case mirrorCinema
    case tripleScreen
    case memoryAlbum
    case comicPanels
    case collectorStack
    case hexaMosaic
    case orbitCinema
    case isometricGrid

    public var label: String {
        switch self {
        case .slice: return "斜切色幕"
        case .tilt: return "经典斜影"
        case .cinemaGallery: return "光影长廊"
        case .diagonalHero: return "锋芒"
        case .auroraFan: return "流光叠影"
        case .cinemaSlash: return "银幕裂变"
        case .editorialCinema: return "电影杂志"
        case .infinityWall: return "无限长廊"
        case .vintageFilm: return "胶片时代"
        case .mirrorCinema: return "镜面影院"
        case .tripleScreen: return "三联巨幕"
        case .memoryAlbum: return "时光相册"
        case .comicPanels: return "漫画分镜"
        case .collectorStack: return "典藏书架"
        case .hexaMosaic: return "蜂巢万象"
        case .orbitCinema: return "星环影院"
        case .isometricGrid: return "等距画廊"
        }
    }

    /// 每款风格需要的竖版海报 / 横版剧照数量，取最近素材时按此裁剪。
    public var artworkNeeds: (posters: Int, backdrops: Int) {
        switch self {
        case .slice, .tilt: return (9, 0)
        case .cinemaGallery: return (6, 2)
        case .diagonalHero: return (1, 1)
        case .auroraFan: return (0, 4)
        case .cinemaSlash: return (6, 0)
        case .editorialCinema: return (6, 2)
        case .infinityWall: return (8, 0)
        case .vintageFilm: return (5, 3)
        case .mirrorCinema: return (6, 0)
        case .tripleScreen: return (3, 1)
        case .memoryAlbum: return (0, 7)
        case .comicPanels: return (1, 6)
        case .collectorStack: return (8, 2)
        case .hexaMosaic: return (21, 3)
        case .orbitCinema: return (7, 6)
        case .isometricGrid: return (0, 20)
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
