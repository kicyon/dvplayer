import AppKit
import Combine
import SwiftUI
import DvCore

/// 自定义源 manifest 内嵌 `iconPng` 的共享缓存（按 SourceConfig.id 存 base64）。
/// 侧栏 / 源切换弹层用它在来源通用图标之外显示源自己的图标；读取失败保留通用图标。
final class CustomSourceIconStore: ObservableObject {
    static let shared = CustomSourceIconStore()

    @Published private(set) var iconPngs: [String: String] = [:]

    @MainActor
    func refresh(configs: [SourceConfig]) async {
        let custom = configs.filter { $0.kind == "custom" }
        guard !custom.isEmpty else {
            if !iconPngs.isEmpty { iconPngs = [:] }
            return
        }

        // listAssets 一次读一个数据目录，填 assetId → iconPng（和 SourcesPage 同源）。
        var assetsByDir: [String: [String: String]] = [:]
        for dir in Set(custom.map(Self.dataDir)) {
            guard let assets = try? await CustomSourceClient.listAssets(dataDir: dir) else { continue }
            var map: [String: String] = [:]
            for asset in assets {
                if let png = asset.iconPng, !png.isEmpty { map[asset.assetId] = png }
            }
            assetsByDir[dir] = map
        }
        if Task.isCancelled { return }

        var result: [String: String] = [:]
        for config in custom {
            let dir = Self.dataDir(config)
            if let png = assetsByDir[dir]?[config.base] {
                result[config.id] = png
                continue
            }
            if let info = try? await CustomSourceClient.instanceInfo(
                dataDir: dir, instanceId: config.id, assetId: config.base),
               let png = info.mergedManifest.iconPng, !png.isEmpty {
                result[config.id] = png
            } else if let stored = CustomLocalStore.loadManifest(dataDir: dir, assetId: config.base),
                      let png = stored.iconPng, !png.isEmpty {
                result[config.id] = png
            }
            if Task.isCancelled { return }
        }
        iconPngs = result
    }

    private static func dataDir(_ config: SourceConfig) -> String {
        if let dir = config.dataDir, !dir.isEmpty { return dir }
        return CustomSourceClient.dataDir
    }
}

/// 服务器图标：`Contents/Resources/sources/<kind>.png`，和 Windows 用同一份图
/// （`scripts/make-source-icons.py` 同时写到仓库 `assets/sources/` 与 Windows 工程）。
///
/// 飞牛 / Emby / Jellyfin / Plex / 115 / 夸克用官方标志，本地 / SMB / NFS /
/// WebDAV / STRM / 自定义 / IPTV 各有一个通用标记；不认识的种类退到本地文件夹。
struct SourceIcon: View {
    let kind: String
    var size: CGFloat = 40
    var iconPng: String? = nil

    var body: some View {
        Group {
            if let iconPng, let data = Data(base64Encoded: iconPng), let image = NSImage(data: data) {
                Image(nsImage: image)
                    .resizable()
                    .interpolation(.high)
            } else if let image = Self.image(kind) {
                Image(nsImage: image)
                    .resizable()
                    .interpolation(.high)
            } else if kind.lowercased() == "custom" {
                // 随包 PNG 缺失时（直接跑可执行文件）的兜底：主题色 + 扩展符号。
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .fill(Theme.accentSoft)
                    .overlay(
                        Image(systemName: "puzzlepiece.extension.fill")
                            .font(.system(size: size * 0.42, weight: .semibold))
                            .foregroundStyle(Theme.accent)
                    )
            } else {
                // 直接跑 Swift 可执行文件（没有 .app 资源）时的兜底。
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .fill(Theme.surfaceHover)
                    .overlay(
                        Image(systemName: "externaldrive.connected.to.line.below")
                            .font(.system(size: size * 0.4))
                            .foregroundStyle(Theme.muted)
                    )
            }
        }
        .frame(width: size, height: size)
    }

    /// 飞牛影视的几种写法都归到同一张图。
    static func name(_ kind: String) -> String {
        switch kind {
        case "feiniu": return "fnos"
        case "cifs": return "smb"
        case "fnos", "emby", "jellyfin", "plex", "local", "strm", "smb", "nfs", "webdav",
             "p115", "quark", "custom", "iptv": return kind
        default: return "local"
        }
    }

    private static var cache: [String: NSImage] = [:]

    static func image(_ kind: String) -> NSImage? {
        let name = name(kind)
        if let hit = cache[name] { return hit }

        guard let url = Bundle.main.url(forResource: name, withExtension: "png",
                                        subdirectory: "sources"),
              let image = NSImage(contentsOf: url) else { return nil }

        cache[name] = image
        return image
    }
}
