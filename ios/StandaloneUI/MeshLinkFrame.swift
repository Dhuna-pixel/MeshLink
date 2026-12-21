import Foundation

/// Deterministic binary application framing matching Android's MeshLinkFrame.kt:
/// [VERSION (1B=0x01) | FRAME_TYPE (1B) | PAYLOAD_LENGTH (2B BE) | PAYLOAD (N) | CRC-16-CCITT (2B BE)]
enum MeshLinkFrame {
    static let protocolVersion: UInt8 = 0x01
    static let frameTypeRoutedPacket: UInt8 = 0x01
    static let frameTypeHelloHandshake: UInt8 = 0x02
    static let frameTypeHeartbeat: UInt8 = 0x03
    static let frameTypeTls: UInt8 = 0x04

    static let headerSize = 4
    static let crcSize = 2
    static let minFrameSize = headerSize + crcSize // 6
    static let maxPayloadSize = 4096

    enum FrameResult {
        case success(frameType: UInt8, payload: Data, crc: UInt16)
        case crcError(frameType: UInt8, payloadLength: Int, received: UInt16, calculated: UInt16)
        case corruptedHeader(String)
    }

    static func encode(frameType: UInt8, payload: Data) throws -> Data {
        guard payload.count <= maxPayloadSize else {
            throw NSError(domain: "MeshLinkFrame", code: 1, userInfo: [NSLocalizedDescriptionKey: "Payload exceeds \(maxPayloadSize) bytes"])
        }
        var buf = Data(capacity: headerSize + payload.count + crcSize)
        buf.append(protocolVersion)
        buf.append(frameType)
        buf.appendBE(UInt16(payload.count))
        buf.append(payload)
        let crc = Crc16Ccitt.compute(buf, offset: 0, length: headerSize + payload.count)
        buf.appendBE(crc)
        return buf
    }

    static func decode(_ frameBytes: Data) -> FrameResult {
        guard frameBytes.count >= minFrameSize else {
            return .corruptedHeader("Frame size \(frameBytes.count) < \(minFrameSize)")
        }
        let version = frameBytes[frameBytes.startIndex]
        guard version == protocolVersion else {
            return .corruptedHeader("Unsupported version \(version)")
        }
        let frameType = frameBytes[frameBytes.startIndex + 1]
        guard (frameTypeRoutedPacket...frameTypeTls).contains(frameType) else {
            return .corruptedHeader("Unsupported frame type \(frameType)")
        }
        let payloadLength = Int(frameBytes.readBEUInt16(at: 2))
        guard payloadLength <= maxPayloadSize else {
            return .corruptedHeader("Payload length \(payloadLength) > \(maxPayloadSize)")
        }
        let expectedTotal = headerSize + payloadLength + crcSize
        guard frameBytes.count == expectedTotal else {
            return .corruptedHeader("Truncated frame: expected \(expectedTotal), got \(frameBytes.count)")
        }
        let receivedCrc = frameBytes.readBEUInt16(at: headerSize + payloadLength)
        let calculatedCrc = Crc16Ccitt.compute(frameBytes, offset: 0, length: headerSize + payloadLength)
        guard calculatedCrc == receivedCrc else {
            return .crcError(frameType: frameType, payloadLength: payloadLength, received: receivedCrc, calculated: calculatedCrc)
        }
        let payload = frameBytes.subdata(in: (frameBytes.startIndex + headerSize)..<(frameBytes.startIndex + headerSize + payloadLength))
        return .success(frameType: frameType, payload: payload, crc: calculatedCrc)
    }
}

/// Versioned BLE fragment datagrams matching Android's BleFragments.kt:
/// [0x4D | transferId (4B BE) | index (2B BE) | count (2B BE) | totalLength (2B BE) | part]
enum BleFragments {
    static let magic: UInt8 = 0x4D
    static let headerSize = 11
    static let maxFrame = MeshLinkFrame.maxPayloadSize + MeshLinkFrame.minFrameSize // 4102

    static func split(frame: Data, payloadSize: Int, id: UInt32) -> [Data] {
        let clampedPayload = min(512, max(20, payloadSize))
        guard (6...maxFrame).contains(frame.count) else { return [] }
        let capacity = clampedPayload - headerSize
        guard capacity > 0 else { return [] }
        let count = (frame.count + capacity - 1) / capacity
        var result: [Data] = []
        result.reserveCapacity(count)
        for index in 0..<count {
            let start = frame.startIndex + index * capacity
            let end = min(frame.endIndex, start + capacity)
            let part = frame.subdata(in: start..<end)
            var out = Data(capacity: headerSize + part.count)
            out.append(magic)
            out.appendBE(id)
            out.appendBE(UInt16(index))
            out.appendBE(UInt16(count))
            out.appendBE(UInt16(frame.count))
            out.append(part)
            result.append(out)
        }
        return result
    }
}

final class FragmentAssembler {
    enum AssemblerError: Error {
        case expired
        case invalid(String)
    }

    private struct Transfer {
        let count: Int
        let total: Int
        let started: TimeInterval
        var progressed: TimeInterval
        var parts: [Int: Data] = [:]
    }

    private var transfers: [UInt32: Transfer] = [:]
    private let lock = NSLock()

    func expire(now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Int {
        lock.lock()
        defer { lock.unlock() }
        let before = transfers.count
        transfers = transfers.filter { _, t in
            (now - t.progressed) < 10.0 && (now - t.started) < 60.0
        }
        return before - transfers.count
    }

    func accept(_ bytes: Data, now: TimeInterval = ProcessInfo.processInfo.systemUptime) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }

        let before = transfers.count
        transfers = transfers.filter { _, t in
            (now - t.progressed) < 10.0 && (now - t.started) < 60.0
        }
        if transfers.count != before {
            throw AssemblerError.expired
        }

        guard ((BleFragments.headerSize + 1)...512).contains(bytes.count) else {
            throw AssemblerError.invalid("Invalid fragment size \(bytes.count)")
        }
        guard bytes[bytes.startIndex] == BleFragments.magic else {
            throw AssemblerError.invalid("Unsupported fragment magic")
        }

        let id = bytes.readBEUInt32(at: 1)
        let index = Int(bytes.readBEUInt16(at: 5))
        let count = Int(bytes.readBEUInt16(at: 7))
        let total = Int(bytes.readBEUInt16(at: 9))
        guard (6...BleFragments.maxFrame).contains(total),
              (1...456).contains(count),
              index < count,
              count <= total else {
            throw AssemblerError.invalid("Invalid fragment header")
        }

        var transfer: Transfer
        if let existing = transfers[id] {
            transfer = existing
        } else {
            guard transfers.count < 4 else {
                throw AssemblerError.invalid("Too many incomplete transfers")
            }
            transfer = Transfer(count: count, total: total, started: now, progressed: now)
        }
        guard transfer.count == count && transfer.total == total else {
            throw AssemblerError.invalid("Mismatched fragment metadata")
        }

        let part = bytes.subdata(in: (bytes.startIndex + BleFragments.headerSize)..<bytes.endIndex)
        if let old = transfer.parts[index] {
            guard old == part else {
                throw AssemblerError.invalid("Conflicting duplicate fragment")
            }
        } else {
            transfer.progressed = now
            transfer.parts[index] = part
        }
        transfers[id] = transfer

        let sum = transfer.parts.values.reduce(0) { $0 + $1.count }
        if sum > total {
            transfers.removeValue(forKey: id)
            throw AssemblerError.invalid("Oversized transfer")
        }
        guard transfer.parts.count == count else { return nil }
        transfers.removeValue(forKey: id)

        var frame = Data(capacity: total)
        for i in 0..<count {
            guard let piece = transfer.parts[i] else {
                throw AssemblerError.invalid("Missing fragment \(i)")
            }
            frame.append(piece)
        }
        guard frame.count == total else {
            throw AssemblerError.invalid("Incomplete transfer")
        }
        return frame
    }

    func reset() {
        lock.lock()
        transfers.removeAll()
        lock.unlock()
    }
}
