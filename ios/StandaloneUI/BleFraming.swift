import Foundation

/// Splits and reassembles encoded BLE payloads across MTU-limited GATT chunks.
/// Big-endian 11-byte header: [magic 0x4D | transferId 4B | index 2B | count 2B | totalLen 2B].
enum BleFraming {
    static let magic: UInt8 = 0x4D
    static let headerSize = 11
    static let maxPayloadBytes = 65_000

    static func split(_ data: Data, maxChunkSize: Int, transferId: UInt32) -> [Data] {
        // Cap chunks at 180 bytes to stay inside a single ATT packet and avoid prepared-write offsets.
        let safeChunk = min(180, max(20, maxChunkSize))
        let capacity = safeChunk - headerSize
        guard capacity > 0, !data.isEmpty, data.count <= maxPayloadBytes else { return [] }

        let count = (data.count + capacity - 1) / capacity
        guard count <= Int(UInt16.max) else { return [] }

        var chunks: [Data] = []
        chunks.reserveCapacity(count)

        for i in 0..<count {
            let start = i * capacity
            let end = min(data.count, start + capacity)
            let slice = data.subdata(in: start..<end)

            var header = Data(capacity: headerSize + slice.count)
            header.append(magic)
            appendBigEndian(transferId, to: &header)
            appendBigEndian(UInt16(i), to: &header)
            appendBigEndian(UInt16(count), to: &header)
            appendBigEndian(UInt16(data.count), to: &header)
            header.append(slice)
            chunks.append(header)
        }
        return chunks
    }

    private static func appendBigEndian(_ value: UInt32, to data: inout Data) {
        var be = value.bigEndian
        withUnsafeBytes(of: &be) { data.append(contentsOf: $0) }
    }

    private static func appendBigEndian(_ value: UInt16, to data: inout Data) {
        var be = value.bigEndian
        withUnsafeBytes(of: &be) { data.append(contentsOf: $0) }
    }
}

final class FragmentAssembler {
    private struct Transfer {
        let count: Int
        let totalLength: Int
        var lastUpdated: Date
        var parts: [Int: Data] = [:]
    }

    private var transfers: [UInt32: Transfer] = [:]
    private let timeout: TimeInterval = 10
    private let maxConcurrentTransfers = 4

    func accept(_ chunk: Data) -> Data? {
        expireStale()
        guard chunk.count > BleFraming.headerSize, chunk[chunk.startIndex] == BleFraming.magic else {
            return nil
        }

        let transferId = readUInt32(chunk, at: 1)
        let index = Int(readUInt16(chunk, at: 5))
        let count = Int(readUInt16(chunk, at: 7))
        let total = Int(readUInt16(chunk, at: 9))
        guard count > 0, index < count, total > 0, total <= BleFraming.maxPayloadBytes else {
            return nil
        }

        if transfers[transferId] == nil && transfers.count >= maxConcurrentTransfers {
            if let oldestKey = transfers.min(by: { $0.value.lastUpdated < $1.value.lastUpdated })?.key {
                transfers.removeValue(forKey: oldestKey)
            }
        }

        var transfer = transfers[transferId] ?? Transfer(count: count, totalLength: total, lastUpdated: Date())
        guard transfer.count == count, transfer.totalLength == total else {
            transfers.removeValue(forKey: transferId)
            return nil
        }

        let part = chunk.subdata(in: (chunk.startIndex + BleFraming.headerSize)..<chunk.endIndex)
        transfer.parts[index] = part
        transfer.lastUpdated = Date()
        transfers[transferId] = transfer

        guard transfer.parts.count == count else { return nil }
        transfers.removeValue(forKey: transferId)

        var assembled = Data(capacity: total)
        for i in 0..<count {
            guard let piece = transfer.parts[i] else { return nil }
            assembled.append(piece)
        }
        return assembled.count == total ? assembled : nil
    }

    func reset() {
        transfers.removeAll()
    }

    private func expireStale() {
        let now = Date()
        transfers = transfers.filter { now.timeIntervalSince($0.value.lastUpdated) < timeout }
    }

    private func readUInt32(_ data: Data, at offset: Int) -> UInt32 {
        let start = data.startIndex + offset
        return data[start..<(start + 4)].reduce(0) { ($0 << 8) | UInt32($1) }
    }

    private func readUInt16(_ data: Data, at offset: Int) -> UInt16 {
        let start = data.startIndex + offset
        return data[start..<(start + 2)].reduce(0) { ($0 << 8) | UInt16($1) }
    }
}
