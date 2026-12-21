import Foundation
import Compression
import CryptoKit

// MARK: - Deterministic JSON (matches Kotlin kotlinx.serialization output: compact, declaration order, no slash escaping)

enum CanonicalJson {
    static func quote(_ string: String) -> String {
        var out = "\""
        out.reserveCapacity(string.utf8.count + 2)
        for scalar in string.unicodeScalars {
            switch scalar.value {
            case 0x22: out += "\\\""
            case 0x5C: out += "\\\\"
            case 0x08: out += "\\b"
            case 0x0C: out += "\\f"
            case 0x0A: out += "\\n"
            case 0x0D: out += "\\r"
            case 0x09: out += "\\t"
            case 0x00...0x1F:
                out += String(format: "\\u%04x", scalar.value)
            default:
                out.unicodeScalars.append(scalar)
            }
        }
        out += "\""
        return out
    }

    static func stringArray(_ items: [String]) -> String {
        "[" + items.map(quote).joined(separator: ",") + "]"
    }

    static func encode<T: Encodable>(_ value: T) -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.withoutEscapingSlashes]
        return (try? encoder.encode(value)) ?? Data()
    }

    static func encodeString<T: Encodable>(_ value: T) -> String {
        String(data: encode(value), encoding: .utf8) ?? "{}"
    }
}

// MARK: - Data helpers

extension Data {
    var b64: String { base64EncodedString() }

    init?(b64 string: String) {
        self.init(base64Encoded: string)
    }

    var hexString: String {
        map { String(format: "%02x", $0) }.joined()
    }

    var upperHexGrouped: String {
        let hex = map { String(format: "%02X", $0) }.joined()
        var groups: [String] = []
        var idx = hex.startIndex
        while idx < hex.endIndex {
            let end = hex.index(idx, offsetBy: 8, limitedBy: hex.endIndex) ?? hex.endIndex
            groups.append(String(hex[idx..<end]))
            idx = end
        }
        return groups.joined(separator: " ")
    }

    func sha256() -> Data {
        Data(SHA256.hash(data: self))
    }

    mutating func appendBE(_ value: UInt16) {
        var be = value.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }

    mutating func appendBE(_ value: UInt32) {
        var be = value.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }

    func readBEUInt16(at offset: Int) -> UInt16 {
        let s = startIndex + offset
        return (UInt16(self[s]) << 8) | UInt16(self[s + 1])
    }

    func readBEUInt32(at offset: Int) -> UInt32 {
        let s = startIndex + offset
        return (UInt32(self[s]) << 24) |
               (UInt32(self[s + 1]) << 16) |
               (UInt32(self[s + 2]) << 8) |
               UInt32(self[s + 3])
    }
}

// MARK: - CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF, check "123456789" -> 0x29B1)

enum Crc16Ccitt {
    private static let table: [UInt16] = {
        (0..<256).map { i in
            var temp = UInt16(i) << 8
            for _ in 0..<8 {
                if (temp & 0x8000) != 0 {
                    temp = (temp << 1) ^ 0x1021
                } else {
                    temp = temp << 1
                }
            }
            return temp
        }
    }()

    static func compute(_ data: Data, offset: Int = 0, length: Int? = nil) -> UInt16 {
        let len = length ?? (data.count - offset)
        var crc: UInt16 = 0xFFFF
        let base = data.startIndex + offset
        for i in 0..<len {
            let b = UInt16(data[base + i])
            let idx = Int(((crc >> 8) ^ b) & 0xFF)
            crc = (crc << 8) ^ table[idx]
        }
        return crc
    }

    static func verify(_ data: Data, offset: Int = 0, length: Int? = nil, expected: UInt16) -> Bool {
        compute(data, offset: offset, length: length) == expected
    }
}

// MARK: - RFC 1950 Zlib wrapper around Apple's raw-deflate Compression framework (byte-compatible with Java Deflater/Inflater)

enum ZlibCodec {
    private static func adler32(_ data: Data) -> UInt32 {
        let mod: UInt32 = 65521
        var a: UInt32 = 1
        var b: UInt32 = 0
        for byte in data {
            a = (a + UInt32(byte)) % mod
            b = (b + a) % mod
        }
        return (b << 16) | a
    }

    static func compress(_ input: Data) -> Data? {
        guard !input.isEmpty else { return nil }
        let dstCapacity = max(input.count + 64, 128)
        var rawDeflate = Data(count: dstCapacity)
        let encodedSize = rawDeflate.withUnsafeMutableBytes { dstPtr in
            input.withUnsafeBytes { srcPtr in
                guard let dst = dstPtr.bindMemory(to: UInt8.self).baseAddress,
                      let src = srcPtr.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                return compression_encode_buffer(dst, dstCapacity, src, input.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard encodedSize > 0 else { return nil }
        rawDeflate.count = encodedSize

        // RFC 1950 zlib header: CMF=0x78 (deflate, 32K window), FLG=0x9C (default level, (0x78*256+0x9C)%31 == 0)
        var out = Data(capacity: 2 + rawDeflate.count + 4)
        out.append(0x78)
        out.append(0x9C)
        out.append(rawDeflate)
        out.appendBE(adler32(input))
        return out
    }

    static func decompress(_ input: Data, maxBytes: Int) -> Data? {
        guard input.count >= 6 else { return nil }
        let cmf = input[input.startIndex]
        let flg = input[input.startIndex + 1]
        guard (cmf & 0x0F) == 8, ((UInt16(cmf) << 8) | UInt16(flg)) % 31 == 0, (flg & 0x20) == 0 else {
            return nil
        }
        let rawSlice = input.subdata(in: (input.startIndex + 2)..<(input.endIndex - 4))
        let expectedAdler = input.readBEUInt32(at: input.count - 4)

        var output = Data(count: maxBytes)
        let decodedSize = output.withUnsafeMutableBytes { dstPtr in
            rawSlice.withUnsafeBytes { srcPtr in
                guard let dst = dstPtr.bindMemory(to: UInt8.self).baseAddress,
                      let src = srcPtr.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                return compression_decode_buffer(dst, maxBytes, src, rawSlice.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard decodedSize > 0, decodedSize <= maxBytes else { return nil }
        output.count = decodedSize
        guard adler32(output) == expectedAdler else { return nil }
        return output
    }
}
