import Foundation

struct BleHandshake: Codable {
    let type: String
    let nodeId: String
    let displayName: String
    let status: String

    init(nodeId: String, displayName: String, status: String) {
        self.type = "HANDSHAKE"
        self.nodeId = nodeId
        self.displayName = displayName
        self.status = status
    }
}

enum WirePacketKind: String, Codable {
    case text
    case location
    case readReceipt
    case group
    case channel
}

struct MeshPacket: Codable, Identifiable, Equatable {
    var id: String { messageId }

    let messageId: String
    let sourceId: String
    let sourceName: String
    let destinationId: String
    let destinationName: String
    let kind: WirePacketKind
    let payload: String
    let ttl: Int
    let hopCount: Int
    let timestamp: Int64
    let routeHistory: [String]
    let previousHopId: String?

    static func make(
        messageId: String = UUID().uuidString,
        sourceId: String,
        sourceName: String,
        destinationId: String,
        destinationName: String,
        kind: WirePacketKind,
        payload: String,
        ttl: Int = 5
    ) -> MeshPacket {
        MeshPacket(
            messageId: messageId,
            sourceId: sourceId,
            sourceName: sourceName,
            destinationId: destinationId,
            destinationName: destinationName,
            kind: kind,
            payload: payload,
            ttl: ttl,
            hopCount: 0,
            timestamp: Int64(Date().timeIntervalSince1970 * 1000),
            routeHistory: [sourceId],
            previousHopId: sourceId
        )
    }

    func forwarded(by relayNodeId: String) -> MeshPacket {
        let nextHistory = routeHistory.contains(relayNodeId) ? routeHistory : routeHistory + [relayNodeId]
        return MeshPacket(
            messageId: messageId,
            sourceId: sourceId,
            sourceName: sourceName,
            destinationId: destinationId,
            destinationName: destinationName,
            kind: kind,
            payload: payload,
            ttl: ttl - 1,
            hopCount: hopCount + 1,
            timestamp: timestamp,
            routeHistory: nextHistory,
            previousHopId: relayNodeId
        )
    }
}

/// Discriminator so the BLE transport separates handshakes from routed packets.
enum BleEnvelope: Codable {
    case handshake(BleHandshake)
    case packet(MeshPacket)
}
