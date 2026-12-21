import Foundation
import Security
import CryptoKit

/// Keychain-backed AES-256-GCM encrypted key-value vault (iOS counterpart to Android Vault.kt).
final class EncryptedVault {
    private let fileURL: URL
    private let keyTag: String
    private let lock = NSLock()
    private var cache: [String: String] = [:]

    init(namespace: String) {
        self.keyTag = "com.meshlink.vault.\(namespace).key"
        let dir = (try? FileManager.default.url(
            for: .applicationSupportDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )) ?? FileManager.default.temporaryDirectory
        let safe = namespace.replacingOccurrences(of: "[^A-Za-z0-9._-]", with: "_", options: .regularExpression)
        self.fileURL = dir.appendingPathComponent("vault-\(safe).enc")
        load()
    }

    func get(_ key: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return cache[key]
    }

    func put(_ key: String, _ value: String) {
        lock.lock()
        defer { lock.unlock() }
        cache[key] = value
        save()
    }

    func remove(_ key: String) {
        lock.lock()
        defer { lock.unlock() }
        cache.removeValue(forKey: key)
        save()
    }

    private func symmetricKey() -> SymmetricKey {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keyTag,
            kSecAttrAccount as String: "aes256",
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: CFTypeRef?
        if SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
           let data = result as? Data, data.count == 32 {
            return SymmetricKey(data: data)
        }
        let generated = SymmetricKey(size: .bits256)
        let keyData = generated.withUnsafeBytes { Data($0) }
        let add: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keyTag,
            kSecAttrAccount as String: "aes256",
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueData as String: keyData
        ]
        SecItemDelete([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keyTag,
            kSecAttrAccount as String: "aes256"
        ] as CFDictionary)
        SecItemAdd(add as CFDictionary, nil)
        return generated
    }

    private func load() {
        guard FileManager.default.fileExists(atPath: fileURL.path),
              let combined = try? Data(contentsOf: fileURL),
              let sealedBox = try? AES.GCM.SealedBox(combined: combined),
              let plaintext = try? AES.GCM.open(sealedBox, using: symmetricKey()),
              let decoded = try? JSONDecoder().decode([String: String].self, from: plaintext) else {
            return
        }
        cache = decoded
    }

    private func save() {
        guard let plaintext = try? JSONEncoder().encode(cache),
              let sealed = try? AES.GCM.seal(plaintext, using: symmetricKey()),
              let combined = sealed.combined else { return }
        try? combined.write(to: fileURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
