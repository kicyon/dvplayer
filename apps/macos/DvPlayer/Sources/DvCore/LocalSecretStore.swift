import Foundation
import Security

/// macOS 本机机密存储辅助。
///
/// 正式签名构建使用 Keychain；仅 ad-hoc / 未签名开发构建回退到应用数据目录的
/// 0600 JSON 文件（Keychain 在每次重签名的开发副本上会反复弹登录密码）。
/// 文件写入先落到同目录 0600 临时文件，再原子替换，权限设置失败会显式返回失败。
enum LocalSecretStore {
    private static let lock = NSLock()
    private static var cache: [String: [String: String]] = [:]

    /// ad-hoc / 未签名构建才启用文件回退；Developer ID 签名仍走 Keychain。
    static let useFileFallback: Bool = {
        var code: SecCode?
        guard SecCodeCopySelf(SecCSFlags(rawValue: 0), &code) == errSecSuccess,
              let code else { return true }
        var staticCode: SecStaticCode?
        guard SecCodeCopyStaticCode(code, SecCSFlags(rawValue: 0), &staticCode) == errSecSuccess,
              let staticCode else { return true }
        var info: CFDictionary?
        guard SecCodeCopySigningInformation(
            staticCode, SecCSFlags(rawValue: kSecCSSigningInformation), &info
        ) == errSecSuccess, let dict = info as? [String: Any] else { return true }
        let flags = (dict[kSecCodeInfoFlags as String] as? NSNumber)?.uint32Value ?? 0
        // kSecCodeSignatureAdhoc = 0x0002; CSCommon's C constant isn't imported as a Swift symbol.
        return (flags & 0x0002) != 0
    }()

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

    static func keychainLoad(service: String, account: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func keychainSave(service: String, account: String, value: String) -> Bool {
        guard !value.isEmpty, let data = value.data(using: .utf8) else { return false }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
        var attributes = query
        attributes[kSecValueData as String] = data
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        return SecItemAdd(attributes as CFDictionary, nil) == errSecSuccess
    }

    @discardableResult
    static func keychainDelete(service: String, account: String) -> OSStatus {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        return SecItemDelete(query as CFDictionary)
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
            let tmp = AppSettings.directory
                .appendingPathComponent(".\(fileName).\(UUID().uuidString).tmp")
            do {
                guard FileManager.default.createFile(
                    atPath: tmp.path, contents: nil,
                    attributes: [.posixPermissions: 0o600]
                ) else { throw CocoaError(.fileWriteUnknown) }
                try data.write(to: tmp, options: [])
                try FileManager.default.setAttributes(
                    [.posixPermissions: 0o600], ofItemAtPath: tmp.path
                )
                if FileManager.default.fileExists(atPath: url.path) {
                    _ = try FileManager.default.replaceItemAt(url, withItemAt: tmp)
                } else {
                    try FileManager.default.moveItem(at: tmp, to: url)
                }
                try FileManager.default.setAttributes(
                    [.posixPermissions: 0o600], ofItemAtPath: url.path
                )
            } catch {
                try? FileManager.default.removeItem(at: tmp)
                throw error
            }
            return true
        } catch {
            return false
        }
    }
}
