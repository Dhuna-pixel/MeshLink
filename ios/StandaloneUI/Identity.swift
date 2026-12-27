import Foundation
import Security
import CryptoKit

// MARK: - PeerCard (matches Identity.kt)

struct PeerCard: Codable, Equatable, Identifiable {
    let version: Int
    let id: String
    let name: String
    let certificate: String // Base64 DER X.509 EC P-256 cert
    let encryption: String  // Base64 DER X.509 SubjectPublicKeyInfo RSA >= 2048

    func canonicalJson() -> String {
        "{\"version\":\(version),\"id\":\(CanonicalJson.quote(id)),\"name\":\(CanonicalJson.quote(name)),\"certificate\":\(CanonicalJson.quote(certificate)),\"encryption\":\(CanonicalJson.quote(encryption))}"
    }

    func export() -> String {
        canonicalJson()
    }

    func fingerprint() -> String {
        Data(canonicalJson().utf8).sha256().upperHexGrouped
    }

    func sameKeys(_ other: PeerCard) -> Bool {
        id == other.id && certificate == other.certificate && encryption == other.encryption
    }

    func secCertificate() -> SecCertificate? {
        guard let der = Data(b64: certificate) else { return nil }
        return SecCertificateCreateWithData(nil, der as CFData)
    }

    func signingPublicKey() -> SecKey? {
        guard let cert = secCertificate() else { return nil }
        return SecCertificateCopyKey(cert)
    }

    func wrappingPublicKey() -> SecKey? {
        guard let spki = Data(b64: encryption),
              let pkcs1 = Asn1Der.unwrapSpkiPublicKey(spki) else { return nil }
        let attrs: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeRSA,
            kSecAttrKeyClass as String: kSecAttrKeyClassPublic
        ]
        return SecKeyCreateWithData(pkcs1 as CFData, attrs as CFDictionary, nil)
    }

    static func parse(_ text: String) throws -> PeerCard {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (1...6000).contains(trimmed.count),
              let data = trimmed.data(using: .utf8) else {
            throw NSError(domain: "PeerCard", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid pairing card size"])
        }
        let card = try JSONDecoder().decode(PeerCard.self, from: data)
        guard card.version == 2,
              (1...80).contains(card.id.count),
              card.name.count <= 64 else {
            throw NSError(domain: "PeerCard", code: 2, userInfo: [NSLocalizedDescriptionKey: "Unsupported pairing card fields"])
        }
        guard let sigKey = card.signingPublicKey(),
              let sigAttrs = SecKeyCopyAttributes(sigKey) as? [String: Any],
              (sigAttrs[kSecAttrKeyType as String] as? String) == (kSecAttrKeyTypeECSECPrimeRandom as String),
              (sigAttrs[kSecAttrKeySizeInBits as String] as? Int) == 256 else {
            throw NSError(domain: "PeerCard", code: 3, userInfo: [NSLocalizedDescriptionKey: "Pairing card must use an EC P-256 certificate"])
        }
        guard let wrapKey = card.wrappingPublicKey(),
              let wrapAttrs = SecKeyCopyAttributes(wrapKey) as? [String: Any],
              (wrapAttrs[kSecAttrKeySizeInBits as String] as? Int ?? 0) >= 2048 else {
            throw NSError(domain: "PeerCard", code: 4, userInfo: [NSLocalizedDescriptionKey: "Pairing card must use RSA >= 2048"])
        }
        return card
    }
}

// MARK: - ParticipantProfile & SignedProfile (matches ParticipantProfile.kt)

struct ParticipantProfile: Codable, Equatable {
    let card: PeerCard
    let about: String
    let updated: Int64

    func canonicalJson() -> String {
        "{\"card\":\(card.canonicalJson()),\"about\":\(CanonicalJson.quote(about)),\"updated\":\(updated)}"
    }

    private func signingBytes() -> Data {
        Data(("MeshLink/Profile/1\n" + canonicalJson()).utf8)
    }

    func sign(with privateKey: SecKey) throws -> SignedProfile {
        var error: Unmanaged<CFError>?
        guard let sig = SecKeyCreateSignature(privateKey, .ecdsaSignatureMessageX962SHA256, signingBytes() as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "Profile", code: 1, userInfo: [NSLocalizedDescriptionKey: "Profile signing failed"])
        }
        return SignedProfile(profile: self, signature: sig.b64)
    }

    func verify(signature: String) throws {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        guard about.count <= 160, updated >= 1, updated <= nowMs + 30_000 else {
            throw NSError(domain: "Profile", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid profile metadata"])
        }
        _ = try PeerCard.parse(card.export())
        guard let certDer = Data(b64: card.certificate),
              let cert = card.secCertificate(),
              (SecCertificateCopyData(cert) as Data) == certDer,
              Asn1Der.checkCertificateValidity(certDer),
              let pubKey = SecCertificateCopyKey(cert),
              let sigBytes = Data(b64: signature) else {
            throw NSError(domain: "Profile", code: 3, userInfo: [NSLocalizedDescriptionKey: "Invalid or expired profile certificate or signature"])
        }
        var error: Unmanaged<CFError>?
        let ok = SecKeyVerifySignature(pubKey, .ecdsaSignatureMessageX962SHA256, signingBytes() as CFData, sigBytes as CFData, &error)
        guard ok else {
            throw NSError(domain: "Profile", code: 4, userInfo: [NSLocalizedDescriptionKey: "Invalid profile signature"])
        }
    }
}

struct SignedProfile: Codable, Equatable {
    let profile: ParticipantProfile
    let signature: String

    func canonicalJson() -> String {
        "{\"profile\":\(profile.canonicalJson()),\"signature\":\(CanonicalJson.quote(signature))}"
    }

    func export() -> String {
        canonicalJson()
    }

    static func parse(_ text: String) throws -> SignedProfile {
        guard (1...8000).contains(text.count), let data = text.data(using: .utf8) else {
            throw NSError(domain: "SignedProfile", code: 1, userInfo: [NSLocalizedDescriptionKey: "Signed profile size out of bounds"])
        }
        return try JSONDecoder().decode(SignedProfile.self, from: data)
    }
}

// MARK: - Keychain-backed MeshIdentity (matches Android Identity.kt)

final class MeshIdentity {
    private let namespace: String
    private let signTag: Data
    private let wrapTag: Data
    private let certLabel: String
    private let storage: EncryptedVault
    private let lock = NSLock()

    private var cachedPeers: [PeerCard]?
    private var cachedRejected: [PeerCard]?
    private var cachedProfiles: [String: SignedProfile]?
    private var cachedBlocked: Set<String>?
    private var localProfile: SignedProfile?

    init(namespace: String = "MeshLink.v2") {
        self.namespace = namespace
        self.signTag = Data("\(namespace).sign".utf8)
        self.wrapTag = Data("\(namespace).wrap".utf8)
        self.certLabel = "\(namespace).sign.cert"
        self.storage = EncryptedVault(namespace: "\(namespace).pins")
    }

    private func loadPrivateKey(tag: Data) -> SecKey? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassKey,
            kSecAttrApplicationTag as String: tag,
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
            kSecReturnRef as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let key = item else { return nil }
        return (key as! SecKey)
    }

    func ensureKeys() throws {
        lock.lock()
        defer { lock.unlock() }

        if loadPrivateKey(tag: signTag) == nil {
            let ecParams: [String: Any] = [
                kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
                kSecAttrKeySizeInBits as String: 256,
                kSecPrivateKeyAttrs as String: [
                    kSecAttrIsPermanent as String: true,
                    kSecAttrApplicationTag as String: signTag,
                    kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
                ]
            ]
            var error: Unmanaged<CFError>?
            guard SecKeyCreateRandomKey(ecParams as CFDictionary, &error) != nil else {
                throw error?.takeRetainedValue() ?? NSError(domain: "Identity", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to generate EC key"])
            }
        }

        if loadPrivateKey(tag: wrapTag) == nil {
            let rsaParams: [String: Any] = [
                kSecAttrKeyType as String: kSecAttrKeyTypeRSA,
                kSecAttrKeySizeInBits as String: 2048,
                kSecPrivateKeyAttrs as String: [
                    kSecAttrIsPermanent as String: true,
                    kSecAttrApplicationTag as String: wrapTag,
                    kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
                ]
            ]
            var error: Unmanaged<CFError>?
            guard SecKeyCreateRandomKey(rsaParams as CFDictionary, &error) != nil else {
                throw error?.takeRetainedValue() ?? NSError(domain: "Identity", code: 2, userInfo: [NSLocalizedDescriptionKey: "Failed to generate RSA key"])
            }
        }

        if storage.get("ownCertDer") == nil {
            guard let priv = loadPrivateKey(tag: signTag),
                  let pub = SecKeyCopyPublicKey(priv),
                  let pubX963 = SecKeyCopyExternalRepresentation(pub, nil) as Data? else {
                throw NSError(domain: "Identity", code: 3, userInfo: [NSLocalizedDescriptionKey: "EC public key unavailable"])
            }
            let der = try Asn1Der.buildSelfSignedEcCertificate(privateKey: priv, publicKeyX963: pubX963, commonName: "MeshLink")
            storage.put("ownCertDer", der.b64)
            storeCertificateInKeychain(der)
        } else if let b64 = storage.get("ownCertDer"), let der = Data(b64: b64) {
            storeCertificateInKeychain(der)
        }
    }

    private func storeCertificateInKeychain(_ der: Data) {
        guard let cert = SecCertificateCreateWithData(nil, der as CFData) else { return }
        let check: [String: Any] = [
            kSecClass as String: kSecClassCertificate,
            kSecAttrLabel as String: certLabel,
            kSecReturnRef as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var ref: CFTypeRef?
        if SecItemCopyMatching(check as CFDictionary, &ref) == errSecSuccess,
           let existingRef = ref,
           CFGetTypeID(existingRef) == SecCertificateGetTypeID() {
            let existingCert = unsafeBitCast(existingRef, to: SecCertificate.self)
            if (SecCertificateCopyData(existingCert) as Data) == der {
                return
            }
            SecItemDelete([
                kSecClass as String: kSecClassCertificate,
                kSecAttrLabel as String: certLabel
            ] as CFDictionary)
        }
        let add: [String: Any] = [
            kSecClass as String: kSecClassCertificate,
            kSecAttrLabel as String: certLabel,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueRef as String: cert
        ]
        SecItemAdd(add as CFDictionary, nil)
    }

    func ownCertDer() throws -> Data {
        try ensureKeys()
        guard let b64 = storage.get("ownCertDer"), let der = Data(b64: b64) else {
            throw NSError(domain: "Identity", code: 4, userInfo: [NSLocalizedDescriptionKey: "Certificate missing"])
        }
        return der
    }

    func secIdentity() throws -> SecIdentity {
        let der = try ownCertDer()
        storeCertificateInKeychain(der)
        let query: [String: Any] = [
            kSecClass as String: kSecClassIdentity,
            kSecAttrLabel as String: certLabel,
            kSecReturnRef as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecSuccess, let ref = result, CFGetTypeID(ref) == SecIdentityGetTypeID() {
            return unsafeBitCast(ref, to: SecIdentity.self)
        }
        throw NSError(domain: "Identity", code: 5, userInfo: [NSLocalizedDescriptionKey: "SecIdentity unavailable (status \(status))"])
    }

    func signingKey() throws -> SecKey {
        try ensureKeys()
        guard let key = loadPrivateKey(tag: signTag) else {
            throw NSError(domain: "Identity", code: 6, userInfo: [NSLocalizedDescriptionKey: "EC signing key missing"])
        }
        return key
    }

    func decryptingKey() throws -> SecKey {
        try ensureKeys()
        guard let key = loadPrivateKey(tag: wrapTag) else {
            throw NSError(domain: "Identity", code: 7, userInfo: [NSLocalizedDescriptionKey: "RSA decrypt key missing"])
        }
        return key
    }

    func own(id: String, name: String) throws -> PeerCard {
        let certDer = try ownCertDer()
        let wrapPriv = try decryptingKey()
        guard let wrapPub = SecKeyCopyPublicKey(wrapPriv),
              let pkcs1 = SecKeyCopyExternalRepresentation(wrapPub, nil) as Data? else {
            throw NSError(domain: "Identity", code: 8, userInfo: [NSLocalizedDescriptionKey: "RSA public key export failed"])
        }
        let spki = Asn1Der.wrapRsaSpki(pkcs1PublicKey: pkcs1)
        return PeerCard(version: 2, id: id, name: name, certificate: certDer.b64, encryption: spki.b64)
    }

    func profile(id: String, name: String, about: String) throws -> SignedProfile {
        lock.lock()
        if let existing = localProfile,
           existing.profile.card.id == id,
           existing.profile.card.name == name,
           existing.profile.about == about {
            lock.unlock()
            return existing
        }
        lock.unlock()
        let card = try own(id: id, name: name)
        let priv = try signingKey()
        let signed = try ParticipantProfile(card: card, about: about, updated: Int64(Date().timeIntervalSince1970 * 1000)).sign(with: priv)
        lock.lock()
        localProfile = signed
        lock.unlock()
        return signed
    }

    // MARK: - Trust Store (Verified Pins, Learned Profiles, Rejected, Blocked)

    func peers() -> [PeerCard] {
        lock.lock(); defer { lock.unlock() }
        if let c = cachedPeers { return c }
        let raw = storage.get("pins") ?? "[]"
        let decoded = (try? JSONDecoder().decode([PeerCard].self, from: Data(raw.utf8))) ?? []
        cachedPeers = decoded
        return decoded
    }

    func profiles() -> [String: SignedProfile] {
        lock.lock(); defer { lock.unlock() }
        if let c = cachedProfiles { return c }
        let raw = storage.get("profiles") ?? "{}"
        let decoded = (try? JSONDecoder().decode([String: SignedProfile].self, from: Data(raw.utf8))) ?? [:]
        cachedProfiles = decoded
        return decoded
    }

    func rejectedCards() -> [PeerCard] {
        lock.lock(); defer { lock.unlock() }
        if let c = cachedRejected { return c }
        let raw = storage.get("rejected") ?? "[]"
        let decoded = (try? JSONDecoder().decode([PeerCard].self, from: Data(raw.utf8))) ?? []
        cachedRejected = decoded
        return decoded
    }

    func blocked() -> Set<String> {
        lock.lock(); defer { lock.unlock() }
        if let c = cachedBlocked { return c }
        let raw = storage.get("blocked") ?? "[]"
        let decoded = Set((try? JSONDecoder().decode([String].self, from: Data(raw.utf8))) ?? [])
        cachedBlocked = decoded
        return decoded
    }

    func setBlocked(_ id: String, block: Bool) {
        var next = blocked()
        if block { next.insert(id) } else { next.remove(id) }
        lock.lock()
        storage.put("blocked", CanonicalJson.encodeString(Array(next)))
        cachedBlocked = next
        lock.unlock()
    }

    func peer(_ id: String) -> PeerCard? {
        peers().first { $0.id == id }
    }

    func pinned(certDer: Data) -> PeerCard? {
        let b64 = certDer.b64
        return peers().first { $0.certificate == b64 }
    }

    func linkCard(_ id: String) -> PeerCard? {
        let card = profiles()[id]?.profile.card ?? peer(id)
        guard let card else { return nil }
        if rejectedCards().contains(where: { $0.sameKeys(card) }) && peer(id)?.sameKeys(card) != true {
            return nil
        }
        return card
    }

    func participant(_ id: String) -> PeerCard? {
        blocked().contains(id) ? nil : linkCard(id)
    }

    func learn(_ signed: SignedProfile, local: PeerCard) throws -> PeerCard {
        let card = signed.profile.card
        guard card.id != local.id, card.certificate != local.certificate, card.encryption != local.encryption else {
            throw NSError(domain: "Identity", code: 10, userInfo: [NSLocalizedDescriptionKey: "Cannot learn own identity"])
        }
        let allProfiles = profiles()
        let existing = allProfiles[card.id]
        if signed == existing, let linked = linkCard(card.id) { return linked }
        try signed.profile.verify(signature: signed.signature)
        let verified = peer(card.id)
        if rejectedCards().contains(where: { $0.sameKeys(card) }) && verified?.sameKeys(card) != true {
            throw NSError(domain: "Identity", code: 11, userInfo: [NSLocalizedDescriptionKey: "Identity was rejected"])
        }
        let known = peers() + allProfiles.values.map { $0.profile.card }
        for k in known {
            if k.id == card.id {
                guard k.sameKeys(card) else {
                    throw NSError(domain: "Identity", code: 12, userInfo: [NSLocalizedDescriptionKey: "Conflicting participant identity"])
                }
            } else {
                guard k.certificate != card.certificate && k.encryption != card.encryption else {
                    throw NSError(domain: "Identity", code: 13, userInfo: [NSLocalizedDescriptionKey: "Duplicate participant keys"])
                }
            }
        }
        if let existing, signed.profile.updated <= existing.profile.updated {
            return existing.profile.card
        }
        guard existing != nil || allProfiles.count < 512 else {
            throw NSError(domain: "Identity", code: 14, userInfo: [NSLocalizedDescriptionKey: "Directory full"])
        }
        var next = allProfiles
        next[card.id] = signed
        lock.lock()
        storage.put("profiles", CanonicalJson.encodeString(next))
        cachedProfiles = next
        lock.unlock()
        return card
    }

    func trust(_ card: PeerCard, local: PeerCard) throws {
        guard card.id != local.id, card.certificate != local.certificate, card.encryption != local.encryption else {
            throw NSError(domain: "Identity", code: 20, userInfo: [NSLocalizedDescriptionKey: "Cannot trust own card"])
        }
        for sp in profiles().values {
            let known = sp.profile.card
            if !known.sameKeys(card) && (known.id == card.id || known.certificate == card.certificate || known.encryption == card.encryption) {
                throw NSError(domain: "Identity", code: 21, userInfo: [NSLocalizedDescriptionKey: "Conflicting known profile"])
            }
        }
        let current = peers()
        for p in current {
            if p.id == card.id && !p.sameKeys(card) {
                throw NSError(domain: "Identity", code: 22, userInfo: [NSLocalizedDescriptionKey: "Remove previous pin before replacing"])
            }
            if p.id != card.id && (p.certificate == card.certificate || p.encryption == card.encryption) {
                throw NSError(domain: "Identity", code: 23, userInfo: [NSLocalizedDescriptionKey: "Key already pinned to another peer"])
            }
        }
        let next = current.filter { $0.id != card.id } + [card]
        guard next.count <= 128 else {
            throw NSError(domain: "Identity", code: 24, userInfo: [NSLocalizedDescriptionKey: "Pin limit reached"])
        }
        lock.lock()
        storage.put("pins", CanonicalJson.encodeString(next))
        cachedPeers = next
        lock.unlock()
    }

    func forget(_ id: String) {
        let next = peers().filter { $0.id != id }
        lock.lock()
        storage.put("pins", CanonicalJson.encodeString(next))
        cachedPeers = next
        lock.unlock()
    }

    func reject(_ card: PeerCard) {
        guard card != peer(card.id) else { return }
        let cards = Array((rejectedCards().filter { $0.id != card.id } + [card]).suffix(128))
        lock.lock()
        storage.put("rejected", CanonicalJson.encodeString(cards))
        cachedRejected = cards
        lock.unlock()
    }

    func authenticateHello(_ hello: BleHandshake, peerCertDer: Data, local: PeerCard, expectedId: String?) throws -> PeerCard {
        guard hello.protocolVersion == 2,
              hello.nodeId != local.id,
              (expectedId == nil || hello.nodeId == expectedId) else {
            throw NSError(domain: "Identity", code: 30, userInfo: [NSLocalizedDescriptionKey: "Invalid handshake identity"])
        }
        let pin: PeerCard
        if let profileStr = hello.profile {
            let signed = try SignedProfile.parse(profileStr)
            guard signed.profile.card.id == hello.nodeId,
                  Data(b64: signed.profile.card.certificate) == peerCertDer else {
                throw NSError(domain: "Identity", code: 31, userInfo: [NSLocalizedDescriptionKey: "Handshake cert mismatch"])
            }
            pin = try learn(signed, local: local)
        } else if let existing = pinned(certDer: peerCertDer) {
            pin = existing
        } else {
            throw NSError(domain: "Identity", code: 32, userInfo: [NSLocalizedDescriptionKey: "Unverified peer certificate"])
        }
        guard pin.id == hello.nodeId, linkCard(pin.id)?.sameKeys(pin) == true else {
            throw NSError(domain: "Identity", code: 33, userInfo: [NSLocalizedDescriptionKey: "Pinned card mismatch"])
        }
        return pin
    }
}

// MARK: - EndToEndCrypto (matches Android EndToEnd.kt: AES-256-GCM + RSA-OAEP(SHA-256, MGF1-SHA1) + ECDSA-P256)

enum EndToEndCrypto {
    private struct Envelope: Codable {
        let version: Int
        let wrapped: String
        let iv: String
        let body: String
        let signature: String
    }

    private static func metadata(_ p: MessagePacket) -> Data {
        let items = [
            "MeshLink/E2E/2",
            p.messageId,
            p.sourceId,
            p.sourceName,
            p.destinationId,
            p.destinationName,
            String(p.timestamp),
            String(p.ttl + p.hopCount),
            p.ackFor ?? "",
            CanonicalJson.stringArray(p.returnPath)
        ]
        return Data(CanonicalJson.stringArray(items).utf8)
    }

    private static func signatureInput(header: Data, version: Int, wrapped: String, iv: String, body: String) -> Data {
        var items = [header.b64, wrapped, iv, body]
        if version == 3 { items.append("group/3") }
        return Data(CanonicalJson.stringArray(items).utf8)
    }

    private static func keysEqual(_ a: SecKey?, _ b: SecKey?) -> Bool {
        guard let a, let b,
              let da = SecKeyCopyExternalRepresentation(a, nil) as Data?,
              let db = SecKeyCopyExternalRepresentation(b, nil) as Data? else { return false }
        return da == db
    }

    static func seal(_ p: MessagePacket, signingKey: SecKey, recipientKey: SecKey) throws -> MessagePacket {
        guard p.control == nil, p.payload.utf8.count <= 2000 else {
            throw NSError(domain: "E2E", code: 1, userInfo: [NSLocalizedDescriptionKey: "Message exceeds 2000 bytes"])
        }
        let plain: Data
        if let grp = p.group {
            guard p.ackFor == nil else {
                throw NSError(domain: "E2E", code: 2, userInfo: [NSLocalizedDescriptionKey: "Group ACK disallowed"])
            }
            try grp.verify(sender: p.sourceId, recipient: p.destinationId)
            if grp.kind != "removed" {
                guard keysEqual(grp.chat.member(p.destinationId)?.wrappingPublicKey(), recipientKey) else {
                    throw NSError(domain: "E2E", code: 2, userInfo: [NSLocalizedDescriptionKey: "Group recipient key mismatch"])
                }
            }
            plain = CanonicalJson.encode(GroupBody(context: grp, text: p.payload))
        } else {
            plain = Data(p.payload.utf8)
        }
        guard plain.count <= 16_000 else {
            throw NSError(domain: "E2E", code: 3, userInfo: [NSLocalizedDescriptionKey: "Plaintext exceeds 16000 bytes"])
        }

        let header = metadata(p)
        var rawAes = Data(count: 32)
        _ = rawAes.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 32, $0.baseAddress!) }
        var iv = Data(count: 12)
        _ = iv.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 12, $0.baseAddress!) }

        let nonce = try AES.GCM.Nonce(data: iv)
        let sealed = try AES.GCM.seal(plain, using: SymmetricKey(data: rawAes), nonce: nonce, authenticating: header)
        let bodyData = sealed.ciphertext + sealed.tag
        let wrappedData = try RsaOaepSha256Mgf1Sha1.encrypt(rawAes, publicKey: recipientKey)

        let version = p.group == nil ? 2 : 3
        let sigInput = signatureInput(header: header, version: version, wrapped: wrappedData.b64, iv: iv.b64, body: bodyData.b64)
        var error: Unmanaged<CFError>?
        guard let sig = SecKeyCreateSignature(signingKey, .ecdsaSignatureMessageX962SHA256, sigInput as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "E2E", code: 4, userInfo: [NSLocalizedDescriptionKey: "E2E sign failed"])
        }

        let env = Envelope(version: version, wrapped: wrappedData.b64, iv: iv.b64, body: bodyData.b64, signature: sig.b64)
        var out = p
        out.payload = CanonicalJson.encodeString(env)
        out.group = nil
        return out
    }

    static func open(_ p: MessagePacket, recipientKey: SecKey, senderKey: SecKey, nowMs: Int64) throws -> MessagePacket {
        guard p.control == nil,
              p.group == nil,
              p.payload.count <= 24_000,
              p.timestamp >= nowMs - MeshProtocol.e2eLifetimeMs,
              p.timestamp <= nowMs + 30_000,
              let envData = p.payload.data(using: .utf8) else {
            throw NSError(domain: "E2E", code: 5, userInfo: [NSLocalizedDescriptionKey: "E2E packet invalid or expired"])
        }
        let env = try JSONDecoder().decode(Envelope.self, from: envData)
        guard (2...3).contains(env.version),
              let sigBytes = Data(b64: env.signature),
              let wrappedBytes = Data(b64: env.wrapped),
              let ivBytes = Data(b64: env.iv),
              let bodyBytes = Data(b64: env.body),
              bodyBytes.count >= 16 else {
            throw NSError(domain: "E2E", code: 6, userInfo: [NSLocalizedDescriptionKey: "Malformed E2E envelope"])
        }

        let header = metadata(p)
        let sigInput = signatureInput(header: header, version: env.version, wrapped: env.wrapped, iv: env.iv, body: env.body)
        guard SecKeyVerifySignature(senderKey, .ecdsaSignatureMessageX962SHA256, sigInput as CFData, sigBytes as CFData, nil) else {
            throw NSError(domain: "E2E", code: 7, userInfo: [NSLocalizedDescriptionKey: "Invalid endpoint signature"])
        }

        let aesKeyBytes = try RsaOaepSha256Mgf1Sha1.decrypt(wrappedBytes, privateKey: recipientKey)
        guard aesKeyBytes.count == 32 else {
            throw NSError(domain: "E2E", code: 8, userInfo: [NSLocalizedDescriptionKey: "Invalid wrapped AES key"])
        }
        let ciphertext = bodyBytes.prefix(bodyBytes.count - 16)
        let tag = bodyBytes.suffix(16)
        let sealed = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: ivBytes), ciphertext: ciphertext, tag: tag)
        let plain = try AES.GCM.open(sealed, using: SymmetricKey(data: aesKeyBytes), authenticating: header)

        if env.version == 3 {
            guard p.ackFor == nil, plain.count <= 16_000 else {
                throw NSError(domain: "E2E", code: 9, userInfo: [NSLocalizedDescriptionKey: "Invalid group payload"])
            }
            let body = try JSONDecoder().decode(GroupBody.self, from: plain)
            try body.context.verify(sender: p.sourceId, recipient: p.destinationId)
            guard keysEqual(body.context.chat.member(p.sourceId)?.signingPublicKey(), senderKey) else {
                throw NSError(domain: "E2E", code: 10, userInfo: [NSLocalizedDescriptionKey: "Group sender key mismatch"])
            }
            guard body.text.utf8.count <= 2000 else {
                throw NSError(domain: "E2E", code: 10, userInfo: [NSLocalizedDescriptionKey: "Group text too large"])
            }
            var out = p
            out.payload = body.text
            out.group = body.context
            out.voice = nil
            out.voiceAudio = nil
            return out
        }

        guard plain.count <= 2000, let text = String(data: plain, encoding: .utf8) else {
            throw NSError(domain: "E2E", code: 11, userInfo: [NSLocalizedDescriptionKey: "Invalid plaintext"])
        }
        var out = p
        out.payload = text
        out.voice = nil
        out.voiceAudio = nil
        return out
    }
}
