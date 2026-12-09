import AppKit
import CryptoKit
import DvCore

/// 海报加载：内存 → 磁盘 → 核心取地址再下载。
///
/// 图片接口要带鉴权头，`AsyncImage` 用不了，所以自己下载并按路径缓存。
/// 同一个路径并发请求只会真正下载一次。
actor PosterStore {
    static let shared = PosterStore()

    private var memory = NSCache<NSString, NSImage>()
    private var inflight: [String: Task<NSImage?, Never>] = [:]
    private var sessions: [String: URLSession] = [:]
    private let directory: URL

    init() {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        directory = base.appendingPathComponent("DvPlayer/posters", isDirectory: true)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        memory.countLimit = 400

        // 磁盘缓存没有上限会一直涨：启动时按最旧清一次。
        Task.detached(priority: .utility) { [directory] in
            Self.trimDirectory(directory, limitBytes: 512 * 1024 * 1024)
        }
    }

    /// 目录超过上限就按修改时间从旧到新删，直到回到上限以内。
    private static func trimDirectory(_ directory: URL, limitBytes: Int64) {
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey]
        guard let files = try? FileManager.default.contentsOfDirectory(
            at: directory, includingPropertiesForKeys: keys) else {
            return
        }

        var total: Int64 = 0
        var entries: [(url: URL, size: Int64, date: Date)] = []
        for file in files {
            guard let values = try? file.resourceValues(forKeys: Set(keys)),
                  let size = values.fileSize,
                  let date = values.contentModificationDate else {
                continue
            }
            total += Int64(size)
            entries.append((file, Int64(size), date))
        }

        guard total > limitBytes else { return }
        for entry in entries.sorted(by: { $0.date < $1.date }) {
            if total <= limitBytes { break }
            try? FileManager.default.removeItem(at: entry.url)
            total -= entry.size
        }
    }

    /// `width` 是显示宽度（像素，0 = 按用途默认）。缓存键带宽度：
    /// 同一张海报的网格缩略图和详情大图各存一份，不会互相顶掉。
    func image(path: String?, core: Core?, proxy: String? = nil,
               width: Int = 0, cacheNamespace: String = "", persist: Bool = true) async -> NSImage? {
        guard let path, !path.isEmpty else { return nil }
        let imageKey = width > 0 ? "\(width):\(path)" : path
        let key = cacheNamespace.isEmpty ? imageKey : "\(cacheNamespace)|\(imageKey)"

        if let cached = memory.object(forKey: key as NSString) {
            return cached
        }

        if let task = inflight[key] {
            return await task.value
        }

        let task = Task<NSImage?, Never> { [directory] in
            if persist, let disk = NSImage(contentsOf: directory.appendingPathComponent(Self.fileName(key))) {
                return disk
            }

            // 完整 URL（每日推荐的 TMDB 图）：不经核心寻址，直接下载，
            // 代理用设置里的 TMDB 代理（对齐 Windows 的 DailyService.LoadImageAsync）。
            let direct = path.hasPrefix("https://") || path.hasPrefix("http://")
            // 豆瓣封面是 s_ratio 小图（约 140px 宽），16:9 卡上主体糊：
            // 换同路径的 l 大图（约 1080px），没有 l 时回退原地址
            // （与 Windows DailyService.LoadImageAsync 一致）。
            var candidates = [path]
            if direct, path.contains("/view/photo/s_ratio_poster/") {
                candidates.insert(path.replacingOccurrences(
                    of: "/view/photo/s_ratio_poster/", with: "/view/photo/l/"), at: 0)
            }
            for candidate in candidates {
                do {
                    let request: URLRequest
                    var proxyAddress: String?
                    if direct {
                        guard let url = URL(string: candidate) else { continue }
                        var req = URLRequest(url: url)
                        // 豆瓣图有防盗链：UA + Referer 才拿得到（头与 DailyImageCache 一致）。
                        req.setValue(DailyAPI.userAgent, forHTTPHeaderField: "User-Agent")
                        if url.host?.contains("douban") == true {
                            req.setValue("https://movie.douban.com/", forHTTPHeaderField: "Referer")
                        }
                        request = req
                        proxyAddress = proxy
                    } else {
                        guard let core,
                              let source = try? await core.imageSource(path, width: width),
                              var req = URL(string: source.url).map({ URLRequest(url: $0) }) else {
                            return nil
                        }
                        for header in source.headers {
                            req.setValue(header.value, forHTTPHeaderField: header.name)
                        }
                        request = req
                        proxyAddress = source.proxy
                    }
                    let (data, response) = try await session(for: proxyAddress).data(for: request)
                    guard (response as? HTTPURLResponse)?.statusCode ?? 200 < 300,
                          let image = NSImage(data: data) else {
                        continue
                    }
                    // 先写临时文件再改名：下载中断不会留下半张坏图（一直空白）。
                    if persist {
                        try? data.write(to: directory.appendingPathComponent(Self.fileName(key)),
                                        options: .atomic)
                    }
                    return image
                } catch {
                    NSLog("[DvPlayer] 海报加载失败 \(path)：\(error.localizedDescription)")
                }
            }
            return nil
        }

        inflight[key] = task
        let image = await task.value
        inflight[key] = nil
        if let image {
            memory.setObject(image, forKey: key as NSString)
        }
        return image
    }

    /// 按服务器的代理设置挑 URLSession：海报和播放走同一个代理。
    /// 没设代理就用 shared，别为每张图新建会话。
    private func session(for proxy: String?) -> URLSession {
        guard var address = proxy?.trimmingCharacters(in: .whitespaces), !address.isEmpty else {
            return .shared
        }
        if !address.contains("://") {
            address = "http://" + address
        }
        if let cached = sessions[address] {
            return cached
        }

        guard let url = URL(string: address), let host = url.host else {
            return .shared
        }

        let port = url.port ?? 8080
        let configuration = URLSessionConfiguration.default
        configuration.connectionProxyDictionary = [
            "HTTPEnable": true,
            "HTTPProxy": host,
            "HTTPPort": port,
            "HTTPSEnable": true,
            "HTTPSProxy": host,
            "HTTPSPort": port,
        ]
        let built = URLSession(configuration: configuration)
        sessions[address] = built
        return built
    }

    private static func fileName(_ path: String) -> String {
        let digest = SHA256.hash(data: Data(path.utf8))
        return digest.map { String(format: "%02x", $0) }.joined() + ".img"
    }
}
