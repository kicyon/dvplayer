import Foundation
import Security

/// 网盘凭据的存储。
///
/// `settings.json` 只存源配置；Cookie 这类凭据按源 id 单独存。
/// 正式签名构建进 Keychain；ad-hoc / 未签名开发构建回退 0600 文件，避免
/// 每次重签名开发副本反复弹钥匙串密码。旧 Keychain 项只在首次读取时迁移。
public enum CloudCredentialStore {
    private static let service = "com.dvplayer.cloud"
    private static let fileName = "cloud-credentials.json"

    public static func save(sourceId: String, credential: String) -> Bool {
        guard !credential.isEmpty else { return false }
        if LocalSecretStore.useFileFallback {
            return LocalSecretStore.save(fileName: fileName, account: sourceId, value: credential)
        }
        return LocalSecretStore.keychainSave(service: service, account: sourceId,
                                             value: credential)
    }

    public static func load(sourceId: String) -> String? {
        if LocalSecretStore.useFileFallback {
            return LocalSecretStore.load(fileName: fileName, account: sourceId) {
                legacyLoad(sourceId: sourceId)
            }
        }
        return LocalSecretStore.keychainLoad(service: service, account: sourceId)
    }

    public static func delete(sourceId: String) {
        if LocalSecretStore.useFileFallback {
            LocalSecretStore.delete(fileName: fileName, account: sourceId)
            legacyDelete(sourceId: sourceId)
            return
        }
        LocalSecretStore.keychainDelete(service: service, account: sourceId)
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
