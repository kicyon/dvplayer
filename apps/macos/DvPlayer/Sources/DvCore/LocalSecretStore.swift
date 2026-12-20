import Foundation

/// macOS 本机机密文件存储（0600）。
///
/// Keychain 在 ad-hoc / 每次重签名的开发副本上会因 ACL 变化反复弹登录密码。
/// 这里把同步口令和网盘 Cookie 放到应用数据目录的独立 JSON 文件，按账号索引，
/// 权限固定 0600；首次读取时仍从旧 Keychain 项迁移，迁移后不再触发 Keychain 访问。
enum LocalSecretStore {
    private static let lock = NSLock()
    private static var cache: [String: [String: String]] = [:]

    static func load(fileName: String, account: String, legacy: () -> String?) -> String? {
        lock.lock()
        defer { lock.unlock() }
        var map = cache[fileName] ?? read(fileName)
        if let value = map[account] {
            cache[fileName] = map
            return value.isEmpty ? nil : value
        }
        let legacyValue = legacy()
        // 空串是已迁移/已删除墓碑，避免下次再回退 Keychain 读取旧凭据。
        map[account] = legacyValue ?? ""
        if write(fileName, map) {
            cache[fileName] = map
        }
        return legacyValue.flatMap { $0.isEmpty ? nil : $0 }
    }

    static func save(fileName: String, account: String, value: String) -> Bool {
        guard !value.isEmpty else { return false }
        lock.lock()
        defer { lock.unlock() }
        var map = cache[fileName] ?? read(fileName)
        map[account] = value
        guard write(fileName, map) else { return false }
        cache[fileName] = map
        return true
    }

    static func delete(fileName: String, account: String) {
        lock.lock()
        defer { lock.unlock() }
        var map = cache[fileName] ?? read(fileName)
        map[account] = ""
        guard write(fileName, map) else { return }
        cache[fileName] = map
    }

    private static func fileURL(_ fileName: String) -> URL {
        AppSettings.directory.appendingPathComponent(fileName)
    }

    private static func read(_ fileName: String) -> [String: String] {
        guard let data = try? Data(contentsOf: fileURL(fileName)),
              let map = try? JSONDecoder().decode([String: String].self, from: data) else {
            return [:]
        }
        return map
    }

    private static func write(_ fileName: String, _ map: [String: String]) -> Bool {
        do {
            try FileManager.default.createDirectory(at: AppSettings.directory,
                                                    withIntermediateDirectories: true)
            let data = try JSONEncoder().encode(map)
            let url = fileURL(fileName)
            try data.write(to: url, options: [.atomic])
            try? FileManager.default.setAttributes([.posixPermissions: 0o600],
                                                   ofItemAtPath: url.path)
            return true
        } catch {
            return false
        }
    }
}
