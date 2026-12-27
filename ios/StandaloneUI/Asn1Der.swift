import Foundation
import Security
import CryptoKit

// MARK: - Minimal ASN.1 DER Builder & Parser (for X.509 v3 self-signed EC P-256 certs + RSA SPKI)

enum Asn1Der {
    static func length(_ count: Int) -> Data {
        if count < 0x80 { return Data([UInt8(count)]) }
        var temp = count
        var bytes: [UInt8] = []
        while temp > 0 {
            bytes.insert(UInt8(temp & 0xFF), at: 0)
            temp >>= 8
        }
        return Data([0x80 | UInt8(bytes.count)]) + Data(bytes)
    }

    static func tlv(tag: UInt8, content: Data) -> Data {
        Data([tag]) + length(content.count) + content
    }

    static func sequence(_ items: [Data]) -> Data {
        tlv(tag: 0x30, content: items.reduce(Data(), +))
    }

    static func set(_ items: [Data]) -> Data {
        tlv(tag: 0x31, content: items.reduce(Data(), +))
    }

    static func integer(_ bytes: Data) -> Data {
        var b = bytes
        while b.count > 1 && b[b.startIndex] == 0x00 && (b[b.startIndex + 1] & 0x80) == 0 {
            b.removeFirst()
        }
        if let first = b.first, (first & 0x80) != 0 {
            b.insert(0x00, at: 0)
        }
        return tlv(tag: 0x02, content: b)
    }

    static func bitString(_ bytes: Data) -> Data {
        tlv(tag: 0x03, content: Data([0x00]) + bytes)
    }

    static func octetString(_ bytes: Data) -> Data {
        tlv(tag: 0x04, content: bytes)
    }

    static func null() -> Data {
        Data([0x05, 0x00])
    }

    static func oid(_ rawBytes: [UInt8]) -> Data {
        tlv(tag: 0x06, content: Data(rawBytes))
    }

    static func utf8String(_ string: String) -> Data {
        tlv(tag: 0x0C, content: Data(string.utf8))
    }

    static func utcTime(_ date: Date) -> Data {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = TimeZone(secondsFromGMT: 0)
        df.dateFormat = "yyMMddHHmmss'Z'"
        return tlv(tag: 0x17, content: Data(df.string(from: date).utf8))
    }

    static func generalizedTime(_ date: Date) -> Data {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = TimeZone(secondsFromGMT: 0)
        df.dateFormat = "yyyyMMddHHmmss'Z'"
        return tlv(tag: 0x18, content: Data(df.string(from: date).utf8))
    }

    /// RFC 5280 §4.1.2.5: dates through 2049 MUST use UTCTime (0x17); 2050+ use GeneralizedTime (0x18).
    static func x509Time(_ date: Date) -> Data {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0)!
        let year = cal.component(.year, from: date)
        return (1950...2049).contains(year) ? utcTime(date) : generalizedTime(date)
    }

    private static func parseTimeElement(_ data: Data, element: Element) -> Date? {
        let slice = data.subdata(in: (data.startIndex + element.contentStart)..<(data.startIndex + element.end))
        guard let str = String(data: slice, encoding: .ascii) else { return nil }
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = TimeZone(secondsFromGMT: 0)
        switch element.tag {
        case 0x17: // UTCTime
            df.dateFormat = "yyMMddHHmmss'Z'"
            return df.date(from: str)
        case 0x18: // GeneralizedTime
            df.dateFormat = "yyyyMMddHHmmss'Z'"
            return df.date(from: str)
        default:
            return nil
        }
    }

    /// Verifies that an X.509 DER certificate's NotBefore <= now <= NotAfter validity window holds.
    static func checkCertificateValidity(_ der: Data, now: Date = Date()) -> Bool {
        guard let outer = parseElement(der, at: 0), outer.tag == 0x30,
              let tbs = parseElement(der, at: outer.contentStart), tbs.tag == 0x30 else { return false }
        var pos = tbs.contentStart
        guard let first = parseElement(der, at: pos) else { return false }
        if first.tag == 0xA0 { // optional explicit [0] version
            pos = first.end
        }
        // serialNumber (INTEGER), signature (SEQUENCE), issuer (SEQUENCE), validity (SEQUENCE)
        guard let serial = parseElement(der, at: pos), serial.tag == 0x02,
              let sigAlg = parseElement(der, at: serial.end), sigAlg.tag == 0x30,
              let issuer = parseElement(der, at: sigAlg.end), issuer.tag == 0x30,
              let validity = parseElement(der, at: issuer.end), validity.tag == 0x30,
              let notBeforeEl = parseElement(der, at: validity.contentStart),
              let notAfterEl = parseElement(der, at: notBeforeEl.end),
              let notBefore = parseTimeElement(der, element: notBeforeEl),
              let notAfter = parseTimeElement(der, element: notAfterEl) else {
            return false
        }
        return now >= notBefore && now <= notAfter
    }

    static func explicit(tagIndex: UInt8, content: Data) -> Data {
        tlv(tag: 0xA0 | tagIndex, content: content)
    }

    // Standard OIDs
    static let oidRsaEncryption: [UInt8]      = [0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01] // 1.2.840.113549.1.1.1
    static let oidEcPublicKey: [UInt8]        = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01]             // 1.2.840.10045.2.1
    static let oidPrime256v1: [UInt8]         = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07]       // 1.2.840.10045.3.1.7
    static let oidEcdsaWithSha256: [UInt8]    = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02]       // 1.2.840.10045.4.3.2
    static let oidCommonName: [UInt8]         = [0x55, 0x04, 0x03]                                     // 2.5.4.3
    static let oidBasicConstraints: [UInt8]   = [0x55, 0x1D, 0x13]                                     // 2.5.29.19

    /// Wraps an iOS SecKey RSA PKCS#1 public key DER into an X.509 SubjectPublicKeyInfo (Java-compatible).
    static func wrapRsaSpki(pkcs1PublicKey: Data) -> Data {
        let algId = sequence([oid(oidRsaEncryption), null()])
        return sequence([algId, bitString(pkcs1PublicKey)])
    }

    /// Extracts the inner PKCS#1 RSAPublicKey bytes from an X.509 SubjectPublicKeyInfo DER.
    static func unwrapSpkiPublicKey(_ spki: Data) -> Data? {
        guard let outer = parseElement(spki, at: 0), outer.tag == 0x30 else { return nil }
        guard let algId = parseElement(spki, at: outer.contentStart), algId.tag == 0x30 else { return nil }
        guard let bitStr = parseElement(spki, at: algId.end), bitStr.tag == 0x03, bitStr.contentLength > 1 else { return nil }
        // Skip the leading unused-bits byte (0x00)
        return spki.subdata(in: (spki.startIndex + bitStr.contentStart + 1)..<(spki.startIndex + bitStr.end))
    }

    struct Element {
        let tag: UInt8
        let contentStart: Int
        let contentLength: Int
        var end: Int { contentStart + contentLength }
    }

    static func parseElement(_ data: Data, at offset: Int) -> Element? {
        guard offset + 2 <= data.count else { return nil }
        let s = data.startIndex
        let tag = data[s + offset]
        let lenByte = data[s + offset + 1]
        if (lenByte & 0x80) == 0 {
            let len = Int(lenByte)
            guard offset + 2 + len <= data.count else { return nil }
            return Element(tag: tag, contentStart: offset + 2, contentLength: len)
        }
        let numBytes = Int(lenByte & 0x7F)
        guard numBytes > 0, numBytes <= 4, offset + 2 + numBytes <= data.count else { return nil }
        var len = 0
        for i in 0..<numBytes {
            len = (len << 8) | Int(data[s + offset + 2 + i])
        }
        guard offset + 2 + numBytes + len <= data.count else { return nil }
        return Element(tag: tag, contentStart: offset + 2 + numBytes, contentLength: len)
    }

    /// Generates a self-signed X.509 v3 DER certificate for an EC P-256 SecKey pair.
    static func buildSelfSignedEcCertificate(
        privateKey: SecKey,
        publicKeyX963: Data,
        commonName: String,
        validDays: Int = 3650
    ) throws -> Data {
        var serial = Data(count: 16)
        _ = serial.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        serial[0] &= 0x7F
        if serial[0] == 0 { serial[0] = 1 }

        let now = Date().addingTimeInterval(-300) // tolerate minor clock skew
        let expiry = Date().addingTimeInterval(Double(validDays) * 86_400)
        let sigAlg = sequence([oid(oidEcdsaWithSha256)])
        let rdn = set([sequence([oid(oidCommonName), utf8String(commonName)])])
        let name = sequence([rdn])
        let validity = sequence([x509Time(now), x509Time(expiry)])
        let spki = sequence([
            sequence([oid(oidEcPublicKey), oid(oidPrime256v1)]),
            bitString(publicKeyX963)
        ])
        let bcExt = sequence([oid(oidBasicConstraints), octetString(sequence([]))])
        let extensions = explicit(tagIndex: 3, content: sequence([bcExt]))

        let tbs = sequence([
            explicit(tagIndex: 0, content: integer(Data([0x02]))), // v3
            integer(serial),
            sigAlg,
            name,
            validity,
            name,
            spki,
            extensions
        ])

        var error: Unmanaged<CFError>?
        guard let derSig = SecKeyCreateSignature(privateKey, .ecdsaSignatureMessageX962SHA256, tbs as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "Asn1Der", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to sign self-signed cert"])
        }
        return sequence([tbs, sigAlg, bitString(derSig)])
    }
}

// MARK: - RFC 8017 RSA-OAEP (SHA-256 hash + MGF1-SHA1) matching Android Keystore's OAEPParameterSpec("SHA-256","MGF1",SHA1)

enum RsaOaepSha256Mgf1Sha1 {
    private static let hLen = 32 // SHA-256 digest length
    private static let lHash = Data(SHA256.hash(data: Data())) // empty label

    private static func mgf1Sha1(seed: Data, maskLen: Int) -> Data {
        var mask = Data()
        mask.reserveCapacity(maskLen + 20)
        var counter: UInt32 = 0
        while mask.count < maskLen {
            var input = seed
            input.appendBE(counter)
            mask.append(Data(Insecure.SHA1.hash(data: input)))
            counter += 1
        }
        return mask.prefix(maskLen)
    }

    static func encrypt(_ message: Data, publicKey: SecKey) throws -> Data {
        let k = SecKeyGetBlockSize(publicKey)
        guard k >= 2 * hLen + 2, message.count <= k - 2 * hLen - 2 else {
            throw NSError(domain: "RSA-OAEP", code: 1, userInfo: [NSLocalizedDescriptionKey: "Message too long for OAEP"])
        }
        let ps = Data(repeating: 0, count: k - message.count - 2 * hLen - 2)
        let db = lHash + ps + Data([0x01]) + message
        var seed = Data(count: hLen)
        let status = seed.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, hLen, $0.baseAddress!) }
        guard status == errSecSuccess else {
            throw NSError(domain: "RSA-OAEP", code: 2, userInfo: [NSLocalizedDescriptionKey: "RNG failed"])
        }
        let dbMask = mgf1Sha1(seed: seed, maskLen: k - hLen - 1)
        let maskedDB = Data(zip(db, dbMask).map { $0 ^ $1 })
        let seedMask = mgf1Sha1(seed: maskedDB, maskLen: hLen)
        let maskedSeed = Data(zip(seed, seedMask).map { $0 ^ $1 })
        let em = Data([0x00]) + maskedSeed + maskedDB

        var error: Unmanaged<CFError>?
        guard let ct = SecKeyCreateEncryptedData(publicKey, .rsaEncryptionRaw, em as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "RSA-OAEP", code: 3, userInfo: [NSLocalizedDescriptionKey: "RSA raw encrypt failed"])
        }
        return ct
    }

    static func decrypt(_ ciphertext: Data, privateKey: SecKey) throws -> Data {
        let k = SecKeyGetBlockSize(privateKey)
        guard k >= 2 * hLen + 2 else {
            throw NSError(domain: "RSA-OAEP", code: 4, userInfo: [NSLocalizedDescriptionKey: "RSA key too small for OAEP"])
        }
        var error: Unmanaged<CFError>?
        guard var em = SecKeyCreateDecryptedData(privateKey, .rsaEncryptionRaw, ciphertext as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "RSA-OAEP", code: 4, userInfo: [NSLocalizedDescriptionKey: "RSA raw decrypt failed"])
        }
        if em.count < k {
            em = Data(repeating: 0, count: k - em.count) + em
        }
        guard em.count == k, em[0] == 0x00 else {
            throw NSError(domain: "RSA-OAEP", code: 5, userInfo: [NSLocalizedDescriptionKey: "Invalid OAEP padding"])
        }
        let maskedSeed = em.subdata(in: 1..<(1 + hLen))
        let maskedDB = em.subdata(in: (1 + hLen)..<k)
        let seedMask = mgf1Sha1(seed: maskedDB, maskLen: hLen)
        let seed = Data(zip(maskedSeed, seedMask).map { $0 ^ $1 })
        let dbMask = mgf1Sha1(seed: seed, maskLen: k - hLen - 1)
        let db = Data(zip(maskedDB, dbMask).map { $0 ^ $1 })

        guard db.prefix(hLen) == lHash else {
            throw NSError(domain: "RSA-OAEP", code: 6, userInfo: [NSLocalizedDescriptionKey: "OAEP label hash mismatch"])
        }
        var idx = hLen
        while idx < db.count && db[db.startIndex + idx] == 0x00 { idx += 1 }
        guard idx < db.count && db[db.startIndex + idx] == 0x01 else {
            throw NSError(domain: "RSA-OAEP", code: 7, userInfo: [NSLocalizedDescriptionKey: "OAEP separator not found"])
        }
        return db.subdata(in: (db.startIndex + idx + 1)..<db.endIndex)
    }
}
