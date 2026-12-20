import Foundation
import Security

/// WebDAV 同步的密码与同步口令的本机存储。
///
/// `settings.json` 不落这些机密；密码与同步口令只在本机使用，不随同步上传。
/// 旧 Keychain 项首次读取时一次性迁移到 0600 文件，避免每次开发副本重签名
/// 后都要重新输入钥匙串密码。
public enum SyncCredentialStore {
    private static let service = "com.dvplayer.sync"
    private static let fileName = "sync-credentials.json"

    private static func legacyQuery(account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }

    public static func load(account: String) -> String? {
        LocalSecretStore.load(fileName: fileName, account: account) {
            var query = legacyQuery(account: account)
            query[kSecReturnData as String] = true
            query[kSecMatchLimit as String] = kSecMatchLimitOne
            var result: AnyObject?
            guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
                  let data = result as? Data else { return nil }
            return String(data: data, encoding: .utf8)
        }
    }

    public static func save(account: String, value: String) -> Bool {
        guard !value.isEmpty else { return false }
        return LocalSecretStore.save(fileName: fileName, account: account, value: value)
    }

    @discardableResult
    public static func delete(account: String) -> Bool {
        LocalSecretStore.delete(fileName: fileName, account: account)
        var query = legacyQuery(account: account)
        query[kSecUseAuthenticationUI as String] = kSecUseAuthenticationUIFail
        let status = SecItemDelete(query as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }
}
