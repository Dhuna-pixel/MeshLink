import Foundation
import Security
import CryptoKit

/// Keychain-backed AES-256-GCM encrypted key-value vault (iOS counterpart to Android Vault.kt).
final class EncryptedVault {
    enum VaultError: LocalizedError {
        case keychainUnavailable(OSStatus)
        case keychainWriteFailed(OSStatus)

        var errorDescription: String? {
            switch self {
            case .keychainUnavailable(let status):
                return "Keychain key unavailable (OSStatus \(status))."
            case .keychainWriteFailed(let status):
                return "Failed to store Keychain key (OSStatus \(status))."
            }
        }
    }

    private let fileURL: URL
    private let keyTag: String
    private let lock = NSLock()
    private var cache: [String: String] = [:]
    private var loadFailed = false
    private(set) var lastError: String?
    var onError: ((String) -> Void)?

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
        if loadFailed {
            loadLocked()
        }
        return cache[key]
    }

    func put(_ key: String, _ value: String) {
        lock.lock()
        if loadFailed {
            loadLocked()
        }
        guard !loadFailed else {
            let err = lastError ?? "Encrypted storage is temporarily locked."
            lock.unlock()
            onError?(err)
            return
        }
        cache[key] = value
        let err = saveLocked()
        lock.unlock()
        if let err { onError?(err) }
    }

    func remove(_ key: String) {
        lock.lock()
        if loadFailed {
            loadLocked()
        }
        guard !loadFailed else {
            let err = lastError ?? "Encrypted storage is temporarily locked."
            lock.unlock()
            onError?(err)
            return
        }
        cache.removeValue(forKey: key)
        let err = saveLocked()
        lock.unlock()
        if let err { onError?(err) }
    }

    private func symmetricKey() throws -> SymmetricKey {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keyTag,
            kSecAttrAccount as String: "aes256",
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecSuccess, let data = result as? Data, data.count == 32 {
            return SymmetricKey(data: data)
        }
        // Only create a fresh key when no key exists yet; never wipe an existing key on transient Keychain errors.
        guard status == errSecItemNotFound else {
            throw VaultError.keychainUnavailable(status)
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
        let addStatus = SecItemAdd(add as CFDictionary, nil)
        guard addStatus == errSecSuccess else {
            // Handle rare race where another instance added the key concurrently.
            if addStatus == errSecDuplicateItem,
               SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
               let data = result as? Data, data.count == 32 {
                return SymmetricKey(data: data)
            }
            throw VaultError.keychainWriteFailed(addStatus)
        }
        return generated
    }

    private func load() {
        lock.lock()
        defer { lock.unlock() }
        loadLocked()
    }

    private func loadLocked() {
        guard FileManager.default.fileExists(atPath: fileURL.path) else {
            loadFailed = false
            lastError = nil
            return
        }
        do {
            let combined = try Data(contentsOf: fileURL)
            let key = try symmetricKey()
            let sealedBox = try AES.GCM.SealedBox(combined: combined)
            let plaintext = try AES.GCM.open(sealedBox, using: key)
            let decoded = try JSONDecoder().decode([String: String].self, from: plaintext)
            cache = decoded
            loadFailed = false
            lastError = nil
        } catch {
            // Refuse to overwrite an existing encrypted vault if decryption/Keychain failed.
            loadFailed = true
            lastError = "Could not unlock encrypted storage: \(error.localizedDescription)"
        }
    }

    private func saveLocked() -> String? {
        do {
            let key = try symmetricKey()
            let plaintext = try JSONEncoder().encode(cache)
            let sealed = try AES.GCM.seal(plaintext, using: key)
            guard let combined = sealed.combined else { return "Could not serialize encrypted vault." }
            try combined.write(to: fileURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            lastError = nil
            return nil
        } catch {
            let message = "Could not save encrypted storage: \(error.localizedDescription)"
            lastError = message
            return message
        }
    }
}
