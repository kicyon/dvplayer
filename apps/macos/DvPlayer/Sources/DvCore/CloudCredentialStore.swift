import Foundation
import Security

/// 网盘凭据的本机存储。
///
/// `settings.json` 只存源配置；Cookie 这类凭据按源 id 单独存 0600 文件，
/// 不进普通配置、不进日志。旧版本的 Keychain 项只在首次读取时迁移，
/// 避免 ad-hoc 开发副本重签名后反复要求输入钥匙串密码。
public enum CloudCredentialStore {
    private static let service = "com.dvplayer.cloud"
    private static let fileName = "cloud-credentials.json"

    public static func save(sourceId: String, credential: String) -> Bool {
        guard !credential.isEmpty else { return false }
        return LocalSecretStore.save(fileName: fileName, account: sourceId, value: credential)
    }

    public static func load(sourceId: String) -> String? {
        LocalSecretStore.load(fileName: fileName, account: sourceId) {
            legacyLoad(sourceId: sourceId)
        }
    }

    public static func delete(sourceId: String) {
        LocalSecretStore.delete(fileName: fileName, account: sourceId)
        legacyDelete(sourceId: sourceId)
    }

    private static func legacyLoad(sourceId: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: sourceId,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    private static func legacyDelete(sourceId: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: sourceId,
            kSecUseAuthenticationUI as String: kSecUseAuthenticationUIFail,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
