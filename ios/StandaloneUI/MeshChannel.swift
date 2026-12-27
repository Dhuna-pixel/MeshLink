import Foundation
import Security
import CryptoKit
import CommonCrypto

// MARK: - ChannelSubscription / ChannelEnvelope / ChannelCodec (matches Android MeshChannel.kt)

struct ChannelSubscription: Codable, Equatable, Identifiable {
    var id: String { name }
    let name: String
    var passphrase: String = ""
    var joinedAt: Int64 = Int64(Date().timeIntervalSince1970 * 1000)

    var isProtected: Bool { !passphrase.isEmpty }
    var topicId: String { ChannelCodec.topicId(name: name, passphrase: passphrase) }
}

struct ChannelEnvelope: Codable, Equatable {
    var version: Int = 1
    var topicId: String
    var channelName: String = ""
    var encrypted: Bool = false
    var iv: String = ""
    var body: String = ""
    var signature: String = ""

    init(
        version: Int = 1,
        topicId: String,
        channelName: String = "",
        encrypted: Bool = false,
        iv: String = "",
        body: String = "",
        signature: String = ""
    ) {
        self.version = version
        self.topicId = topicId
        self.channelName = channelName
        self.encrypted = encrypted
        self.iv = iv
        self.body = body
        self.signature = signature
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decodeIfPresent(Int.self, forKey: .version) ?? 1
        topicId = try c.decode(String.self, forKey: .topicId)
        channelName = try c.decodeIfPresent(String.self, forKey: .channelName) ?? ""
        encrypted = try c.decodeIfPresent(Bool.self, forKey: .encrypted) ?? false
        iv = try c.decodeIfPresent(String.self, forKey: .iv) ?? ""
        body = try c.decodeIfPresent(String.self, forKey: .body) ?? ""
        signature = try c.decodeIfPresent(String.self, forKey: .signature) ?? ""
    }

    private enum CodingKeys: String, CodingKey {
        case version, topicId, channelName, encrypted, iv, body, signature
    }
}

enum ChannelCodec {
    static let broadcastDestination = MeshProtocol.broadcastChannelDestination
    static let maxChannels = 32
    static let suggestedChannels = ["#general", "#campus", "#trail-team", "#emergency"]

    static func normalizeName(_ raw: String) throws -> String {
        let cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "\\s+", with: "-", options: .regularExpression)
        let prefixed = cleaned.hasPrefix("#") ? cleaned : "#\(cleaned)"
        let pattern = "^#[a-z0-9][a-z0-9_-]{0,30}$"
        guard prefixed.range(of: pattern, options: .regularExpression) != nil else {
            throw NSError(domain: "Channel", code: 1, userInfo: [NSLocalizedDescriptionKey: "Channel name must be 2–32 chars (a–z, 0–9, '-', '_')"])
        }
        return prefixed
    }

    static func topicId(name: String, passphrase: String) -> String {
        let normalized = (try? normalizeName(name)) ?? name.lowercased()
        if passphrase.isEmpty { return "open:\(normalized)" }
        let digest = Data("MeshLink/ChannelTopic/1|\(normalized)|\(passphrase)".utf8).sha256()
        return "enc:" + digest.prefix(16).hexString
    }

    private static func deriveKey(channelName: String, passphrase: String) -> SymmetricKey {
        let salt = Data("MeshLink/ChannelKey/1|\(channelName)".utf8)
        let passwordData = Data(passphrase.utf8)
        var derived = Data(count: 32)
        derived.withUnsafeMutableBytes { outPtr in
            salt.withUnsafeBytes { saltPtr in
                passwordData.withUnsafeBytes { passPtr in
                    _ = CCKeyDerivationPBKDF(
                        CCPBKDFAlgorithm(kCCPBKDF2),
                        passPtr.bindMemory(to: Int8.self).baseAddress,
                        passwordData.count,
                        saltPtr.bindMemory(to: UInt8.self).baseAddress,
                        salt.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256),
                        10_000,
                        outPtr.bindMemory(to: UInt8.self).baseAddress,
                        32
                    )
                }
            }
        }
        return SymmetricKey(data: derived)
    }

    private static func header(_ p: MessagePacket, topicId: String, encrypted: Bool) -> Data {
        let items = [
            "MeshLink/Channel/1",
            topicId,
            encrypted ? "true" : "false",
            p.messageId,
            p.sourceId,
            p.sourceName,
            String(p.timestamp)
        ]
        return Data(CanonicalJson.stringArray(items).utf8)
    }

    private static func signatureInput(_ hdr: Data, env: ChannelEnvelope) -> Data {
        let items = [hdr.b64, env.topicId, env.channelName, env.encrypted ? "true" : "false", env.iv, env.body]
        return Data(CanonicalJson.stringArray(items).utf8)
    }

    static func seal(_ packet: MessagePacket, subscription: ChannelSubscription, signingKey: SecKey) throws -> MessagePacket {
        let normalized = try normalizeName(subscription.name)
        let plainBytes = Data(packet.payload.utf8)
        guard (1...2000).contains(plainBytes.count) else {
            throw NSError(domain: "Channel", code: 2, userInfo: [NSLocalizedDescriptionKey: "Channel message must be 1–2000 UTF-8 bytes"])
        }
        let topic = topicId(name: normalized, passphrase: subscription.passphrase)
        let hdr = header(packet, topicId: topic, encrypted: subscription.isProtected)

        var unsigned: ChannelEnvelope
        if subscription.isProtected {
            var iv = Data(count: 12)
            _ = iv.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 12, $0.baseAddress!) }
            let sealed = try AES.GCM.seal(plainBytes, using: deriveKey(channelName: normalized, passphrase: subscription.passphrase), nonce: AES.GCM.Nonce(data: iv), authenticating: hdr)
            let body = (sealed.ciphertext + sealed.tag).b64
            unsigned = ChannelEnvelope(version: 1, topicId: topic, channelName: "", encrypted: true, iv: iv.b64, body: body)
        } else {
            unsigned = ChannelEnvelope(version: 1, topicId: topic, channelName: normalized, encrypted: false, iv: "", body: plainBytes.b64)
        }

        var error: Unmanaged<CFError>?
        guard let sig = SecKeyCreateSignature(signingKey, .ecdsaSignatureMessageX962SHA256, signatureInput(hdr, env: unsigned) as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "Channel", code: 3, userInfo: [NSLocalizedDescriptionKey: "Channel sign failed"])
        }
        unsigned.signature = sig.b64

        var out = packet
        out.destinationId = broadcastDestination
        out.destinationName = subscription.isProtected ? "" : normalized
        out.payload = ""
        out.channel = unsigned
        return out
    }

    static func verifyWireSignature(_ packet: MessagePacket, senderKey: SecKey, nowMs: Int64) -> Bool {
        guard let env = packet.channel,
              packet.control == nil,
              packet.group == nil,
              packet.destinationId == broadcastDestination,
              env.version == 1,
              env.body.count <= 8_000,
              !env.signature.isEmpty,
              packet.timestamp >= nowMs - MeshProtocol.e2eLifetimeMs,
              packet.timestamp <= nowMs + 30_000,
              let sigBytes = Data(b64: env.signature) else { return false }
        let hdr = header(packet, topicId: env.topicId, encrypted: env.encrypted)
        return SecKeyVerifySignature(senderKey, .ecdsaSignatureMessageX962SHA256, signatureInput(hdr, env: env) as CFData, sigBytes as CFData, nil)
    }

    static func open(_ packet: MessagePacket, subscriptions: [ChannelSubscription], senderKey: SecKey, nowMs: Int64) throws -> (ChannelSubscription, MessagePacket)? {
        guard let env = packet.channel,
              let sub = subscriptions.first(where: { $0.topicId == env.topicId }) else { return nil }
        guard env.encrypted == sub.isProtected,
              verifyWireSignature(packet, senderKey: senderKey, nowMs: nowMs) else {
            throw NSError(domain: "Channel", code: 4, userInfo: [NSLocalizedDescriptionKey: "Invalid channel signature"])
        }
        let hdr = header(packet, topicId: env.topicId, encrypted: env.encrypted)
        let plain: Data
        if env.encrypted {
            guard let iv = Data(b64: env.iv),
                  let body = Data(b64: env.body),
                  body.count >= 16 else {
                throw NSError(domain: "Channel", code: 5, userInfo: [NSLocalizedDescriptionKey: "Corrupt channel ciphertext"])
            }
            let ct = body.prefix(body.count - 16)
            let tag = body.suffix(16)
            let sealed = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: iv), ciphertext: ct, tag: tag)
            plain = try AES.GCM.open(sealed, using: deriveKey(channelName: sub.name, passphrase: sub.passphrase), authenticating: hdr)
        } else {
            guard env.channelName == sub.name, let decoded = Data(b64: env.body) else {
                throw NSError(domain: "Channel", code: 6, userInfo: [NSLocalizedDescriptionKey: "Open channel mismatch"])
            }
            plain = decoded
        }
        guard (1...2000).contains(plain.count), let text = String(data: plain, encoding: .utf8) else {
            throw NSError(domain: "Channel", code: 7, userInfo: [NSLocalizedDescriptionKey: "Channel text invalid"])
        }
        var opened = packet
        opened.payload = text
        opened.destinationName = sub.name
        opened.senderProfile = nil
        opened.channel = ChannelEnvelope(version: 1, topicId: env.topicId, channelName: sub.name, encrypted: env.encrypted, iv: "", body: "", signature: env.signature)
        return (sub, opened)
    }
}

final class ChannelStore {
    private let storage: EncryptedVault
    private let owner: String
    private let lock = NSLock()
    private var subscriptions: [ChannelSubscription]

    init(storage: EncryptedVault, owner: String) {
        self.storage = storage
        self.owner = owner
        let raw = storage.get(owner) ?? "[]"
        self.subscriptions = (try? JSONDecoder().decode([ChannelSubscription].self, from: Data(raw.utf8))) ?? []
    }

    func channels() -> [ChannelSubscription] { lock.lock(); defer { lock.unlock() }; return subscriptions }

    func join(rawName: String, passphrase: String = "") throws -> ChannelSubscription {
        let name = try ChannelCodec.normalizeName(rawName)
        let cleanPass = String(passphrase.trimmingCharacters(in: .whitespacesAndNewlines).prefix(128))
        lock.lock(); defer { lock.unlock() }
        if let idx = subscriptions.firstIndex(where: { $0.name == name }) {
            let updated = ChannelSubscription(name: name, passphrase: cleanPass, joinedAt: subscriptions[idx].joinedAt)
            subscriptions[idx] = updated
            save()
            return updated
        }
        guard subscriptions.count < ChannelCodec.maxChannels else {
            throw NSError(domain: "Channel", code: 10, userInfo: [NSLocalizedDescriptionKey: "Channel limit reached"])
        }
        let sub = ChannelSubscription(name: name, passphrase: cleanPass)
        subscriptions.append(sub)
        save()
        return sub
    }

    func leave(name: String) {
        let normalized = (try? ChannelCodec.normalizeName(name)) ?? name
        lock.lock(); defer { lock.unlock() }
        subscriptions.removeAll { $0.name == normalized }
        save()
    }

    private func save() {
        storage.put(owner, CanonicalJson.encodeString(subscriptions))
    }
}
