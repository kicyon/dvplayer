import AppKit
import Combine
import CryptoKit
import Foundation

/// 应用内更新：下载当前架构的 zip → 校验 SHA-256 / 签名 → 原子替换当前
/// `.app` → 重启。
///
/// 只替换 `Bundle.main.bundleURL` 这个包：发布版在 `/Applications` 里可直接
/// 覆盖；开发构建（不是 `.app`）会退回「自己下载」，不去猜用户的工作区。
@MainActor
final class UpdateInstaller: ObservableObject {
    enum Phase: Equatable {
        case idle
        case downloading
        case installing
        case done
        case failed(String)
    }

    static let shared = UpdateInstaller()

    @Published private(set) var phase: Phase = .idle
    /// 正在处理的版本，界面用来避免把旧状态画到新弹窗上。
    @Published private(set) var version: String?
    /// 下载进度；由 URLSession delegate 回主线程更新（每 ≥0.25 秒一次）。
    @Published private(set) var downloadedBytes: Int64 = 0
    @Published private(set) var totalBytes: Int64 = 0
    @Published private(set) var speedBytesPerSecond: Double = 0

    /// 0...1；总量未知时为 nil（UI 退回不定量进度条）。
    var fraction: Double? {
        guard totalBytes > 0 else { return nil }
        return min(1, max(0, Double(downloadedBytes) / Double(totalBytes)))
    }

    /// `45% · 12.3 / 27.1 MB · 3.2 MB/s`；总量未知时退回「已下载 12.3 MB」。
    var downloadDetail: String {
        var parts: [String] = []
        if let fraction {
            parts.append("\(Int((fraction * 100).rounded()))%")
        }
        if totalBytes > 0 {
            parts.append("\(Self.byteText(downloadedBytes)) / \(Self.byteText(totalBytes))")
        } else {
            parts.append("已下载 \(Self.byteText(downloadedBytes))")
        }
        if let speedText {
            parts.append(speedText)
        }
        return parts.joined(separator: " · ")
    }

    private var speedText: String? {
        guard speedBytesPerSecond > 0 else { return nil }
        return "\(Self.byteText(Int64(speedBytesPerSecond.rounded())))/s"
    }

    private static func byteText(_ bytes: Int64) -> String {
        guard bytes > 0 else { return "0 KB" }
        let value = Double(bytes)
        if value >= 1_000_000_000 { return String(format: "%.1f GB", value / 1_000_000_000) }
        if value >= 1_000_000 { return String(format: "%.1f MB", value / 1_000_000) }
        return String(format: "%.0f KB", value / 1_000)
    }

    private init() {}

    func reset() {
        phase = .idle
        version = nil
        downloadedBytes = 0
        totalBytes = 0
        speedBytesPerSecond = 0
    }

    func install(_ update: AvailableUpdate, proxy: String?) async {
        switch phase {
        case .downloading, .installing:
            return
        default:
            break
        }

        version = update.version

        // 开发构建换不了自己的包：先判断，别让用户白等一个完整下载。
        let target = Bundle.main.bundleURL
        guard target.pathExtension.lowercased() == "app" else {
            phase = .failed("当前是开发构建，不能自动替换；请点「自己下载」。")
            return
        }
        guard let asset = update.asset else {
            phase = .failed("这个版本没有附安装包，请点「自己下载」。")
            return
        }

        phase = .downloading
        downloadedBytes = 0
        totalBytes = 0
        speedBytesPerSecond = 0

        let fm = FileManager.default
        let zip = fm.temporaryDirectory
            .appendingPathComponent("DvPlayerUpdate-\(UUID().uuidString).zip")
        try? fm.removeItem(at: zip)
        defer { try? fm.removeItem(at: zip) }

        do {
            let url = UpdateProxy.apply(asset.url, proxy: proxy)
            NSLog("[Update] download \(url.absoluteString)")
            try await download(url, to: zip, fallbackSize: asset.size)
            try Task.checkCancellation()
            // 节流可能漏掉最后一次回调：收尾时补成 100% 并清掉速度。
            // 总量未知时别把已下载字节清零，否则文案会退回「已下载 0 KB」。
            if totalBytes > 0 { downloadedBytes = totalBytes }
            speedBytesPerSecond = 0
            NSLog("[Update] downloaded \(zip.path)")

            // 摘要来自直连的 GitHub API：代理即使换了包，这里也过不去。
            try Self.verify(zip, asset: asset)

            phase = .installing
            // ditto / codesign 会阻塞当前线程：放到后台，让「正在安装」画得出来。
            try await Task.detached(priority: .userInitiated) {
                try Self.installZip(zip, over: target)
            }.value

            phase = .done
            NSLog("[Update] installed into \(target.path)")

            // 旧 bundle 已经被换掉，别在原地多停留：立刻交给等待脚本拉起新包。
            relaunch(target)
        } catch {
            NSLog("[Update] failed: \(error.localizedDescription)")
            phase = .failed(error.localizedDescription)
        }
    }

    /// 带进度的下载。`URLSession.shared.download(from:)` 不暴露进度，改用自定义
    /// session + delegate；取消、HTTP 检查、搬运临时文件都还在这里。
    private func download(_ url: URL, to destination: URL, fallbackSize: Int64?) async throws {
        let delegate = UpdateDownloadDelegate(destination: destination)
        delegate.onProgress = { [weak self] written, expected, speed in
            Task { @MainActor [weak self] in
                guard let self, self.phase == .downloading else { return }
                self.downloadedBytes = written
                // 服务端没给 Content-Length 时回退到 GitHub API 里的 size。
                if expected > 0 {
                    self.totalBytes = expected
                } else if self.totalBytes <= 0, let fallbackSize {
                    self.totalBytes = fallbackSize
                }
                self.speedBytesPerSecond = speed
            }
        }

        let session = URLSession(configuration: .default, delegate: delegate, delegateQueue: nil)
        // URLSession 强引用 delegate；不 invalidate 会随每次更新尝试泄漏一个会话。
        defer { session.finishTasksAndInvalidate() }
        let task = session.downloadTask(with: URLRequest(url: url))
        delegate.bind(task)

        _ = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<URL, Error>) in
                delegate.setCompletion(cont)
                task.resume()
            }
        } onCancel: {
            delegate.cancelTask()
        }

        try Task.checkCancellation()
        if let http = task.response as? HTTPURLResponse, http.statusCode != 200 {
            throw UpdateError.download("服务器返回 HTTP \(http.statusCode)")
        }
    }

    // MARK: - 后台步骤

    private nonisolated static func verify(_ zip: URL, asset: UpdateAsset) throws {
        if let expected = asset.size {
            let size = (try? FileManager.default
                .attributesOfItem(atPath: zip.path)[.size] as? NSNumber)?.int64Value
            guard size == expected else {
                throw UpdateError.download("安装包大小不对（\(size ?? -1) ≠ \(expected)）")
            }
        }

        let hash = try sha256(of: zip)
        guard hash.caseInsensitiveCompare(asset.sha256) == .orderedSame else {
            throw UpdateError.download("安装包校验失败（SHA-256 不一致）")
        }
    }

    private nonisolated static func sha256(of url: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }

        var hasher = SHA256()
        while let chunk = try handle.read(upToCount: 1 << 20), !chunk.isEmpty {
            hasher.update(data: chunk)
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    private nonisolated static func installZip(_ zip: URL, over target: URL) throws {
        let fm = FileManager.default
        let parent = target.deletingLastPathComponent()
        guard fm.isWritableFile(atPath: parent.path) else {
            throw UpdateError.install("没有写入 \(parent.path) 的权限；请点「自己下载」。")
        }

        // 解压到目标同卷的临时目录：最后一步可以原子换位，失败还留旧包。
        let staging = parent.appendingPathComponent(
            ".DvPlayerUpdate-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: staging, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: staging) }

        try run("/usr/bin/ditto", ["-x", "-k", zip.path, staging.path])
        guard let app = findApp(in: staging) else {
            throw UpdateError.install("安装包里没有找到 DV Player.app")
        }

        // 包里必须是同一个应用，签名也得完整：防止代理返回错误页面 / 半截包。
        if let identifier = Bundle.main.bundleIdentifier,
           Bundle(url: app)?.bundleIdentifier != identifier {
            throw UpdateError.install("安装包不是 DV Player，已取消。")
        }
        try run("/usr/bin/codesign", ["--verify", "--deep", "--strict", app.path])
        // 下载来的包带 quarantine，不去掉的话下次启动会被 Gatekeeper 拦。
        try? run("/usr/bin/xattr", ["-dr", "com.apple.quarantine", app.path])

        // 同卷原子替换：旧包要么完整保留，要么完整换成新包，不会半残。
        _ = try fm.replaceItemAt(target, withItemAt: app,
                                 backupItemName: nil,
                                 options: .usingNewMetadataOnly)
    }

    private nonisolated static func findApp(in root: URL) -> URL? {
        guard let enumerator = FileManager.default.enumerator(
            at: root, includingPropertiesForKeys: [.isDirectoryKey]) else {
            return nil
        }
        for case let url as URL in enumerator
        where url.pathExtension.lowercased() == "app" {
            return url
        }
        return nil
    }

    /// 先等本进程真正退出，再由脱离的 shell 拉起新包，避免两个实例同时跑。
    private func relaunch(_ target: URL) {
        let pid = ProcessInfo.processInfo.processIdentifier
        let path = target.path.replacingOccurrences(of: "'", with: "'\\''")
        let script = "while kill -0 \(pid) 2>/dev/null; do sleep 0.2; done; "
            + "/usr/bin/open -n '\(path)'"

        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/sh")
        process.arguments = ["-c", script]
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        try? process.run()
        NSApp.terminate(nil)
    }

    private nonisolated static func run(_ path: String, _ arguments: [String]) throws {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: path)
        process.arguments = arguments
        try process.run()
        process.waitUntilExit()
        guard process.terminationStatus == 0 else {
            throw UpdateError.install(
                "\(URL(fileURLWithPath: path).lastPathComponent) 失败（\(process.terminationStatus)）")
        }
    }
}

/// 下载进度代理：每次写入的字节数先在这里算好速度（0.25 秒节流），
/// 再交回 `UpdateInstaller` 切主线程写 `@Published`。
private final class UpdateDownloadDelegate: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    private let destination: URL
    private let lock = NSLock()
    private var completion: CheckedContinuation<URL, Error>?
    private var task: URLSessionDownloadTask?
    private var finished = false

    /// (已写字节, 期望总字节：-1 表示未知, 平滑后的每秒字节数)。
    var onProgress: (@Sendable (Int64, Int64, Double) -> Void)?

    private var lastBytes: Int64 = 0
    private var lastTime: TimeInterval = 0
    private var lastReport: TimeInterval = 0
    private var smoothedSpeed: Double = 0

    init(destination: URL) { self.destination = destination }

    func bind(_ task: URLSessionDownloadTask) {
        lock.lock(); self.task = task; lock.unlock()
    }

    func cancelTask() {
        lock.lock(); let task = self.task; lock.unlock()
        task?.cancel()
    }

    func setCompletion(_ completion: CheckedContinuation<URL, Error>) {
        lock.lock()
        guard !finished else {
            lock.unlock()
            completion.resume(throwing: UpdateError.download("下载已结束"))
            return
        }
        self.completion = completion
        lock.unlock()
    }

    // MARK: - URLSessionDownloadDelegate

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                    didWriteData bytesWritten: Int64, totalBytesWritten: Int64,
                    totalBytesExpectedToWrite: Int64) {
        let now = ProcessInfo.processInfo.systemUptime
        // 采样点只在真正计算速度时推进：高速下载时 didWriteData 间隔常 <50ms，
        // 每次回调都重置 lastTime 会让瞬时速度永远算不出来。
        if lastTime == 0 {
            lastTime = now
            lastBytes = totalBytesWritten
        } else if now - lastTime >= 0.05 {
            let elapsed = now - lastTime
            let instant = Double(totalBytesWritten - lastBytes) / elapsed
            smoothedSpeed = smoothedSpeed <= 0 ? instant : smoothedSpeed * 0.7 + instant * 0.3
            lastTime = now
            lastBytes = totalBytesWritten
        }

        // 高频写 @Published 会把主线程刷爆；0.25 秒报一次足够顺滑。
        guard now - lastReport >= 0.25 else { return }
        lastReport = now
        onProgress?(totalBytesWritten, totalBytesExpectedToWrite, smoothedSpeed)
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                    didFinishDownloadingTo location: URL) {
        do {
            // URLSession 的临时文件在代理返回后就被删掉，必须先搬到自己的路径。
            try FileManager.default.moveItem(at: location, to: destination)
            onProgress?(downloadTask.countOfBytesReceived,
                        downloadTask.countOfBytesExpectedToReceive, smoothedSpeed)
            finish(.success(destination))
        } catch {
            finish(.failure(error))
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    didCompleteWithError error: Error?) {
        if let error {
            finish(.failure(error))
        } else {
            // 成功路径在 didFinishDownloadingTo 里已经结束；能走到这里说明
            // 服务端没给文件（比如 204），按失败处理。
            finish(.failure(UpdateError.download("下载没有返回文件")))
        }
    }

    private func finish(_ result: Result<URL, Error>) {
        lock.lock()
        guard !finished else { lock.unlock(); return }
        finished = true
        let continuation = self.completion
        self.completion = nil
        self.task = nil
        lock.unlock()
        continuation?.resume(with: result)
    }
}

private enum UpdateError: LocalizedError {
    case download(String)
    case install(String)

    var errorDescription: String? {
        switch self {
        case .download(let message): return "下载失败：\(message)"
        case .install(let message): return "安装失败：\(message)"
        }
    }
}
