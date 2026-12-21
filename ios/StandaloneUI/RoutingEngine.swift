import Foundation

enum ForwardingDecision: Equatable {
    case deliver(MeshPacket)
    case forward(MeshPacket, nextHops: [String])
    case deliverAndForward(MeshPacket, forwardPacket: MeshPacket, nextHops: [String])
    case dropDuplicate
    case dropTtlExpired
    case dropNoRoute
}

/// Pure Swift multi-hop routing engine with bounded duplicate detection and loop prevention.
final class RoutingEngine {
    let localNodeId: String
    private var seenIds: Set<String> = []
    private var seenOrder: [String] = []
    private let maxSeen: Int

    init(localNodeId: String, maxSeen: Int = 500) {
        self.localNodeId = localNodeId
        self.maxSeen = maxSeen
    }

    func markSeen(_ messageId: String) {
        guard !seenIds.contains(messageId) else { return }
        seenIds.insert(messageId)
        seenOrder.append(messageId)
        if seenOrder.count > maxSeen, let oldest = seenOrder.first {
            seenOrder.removeFirst()
            seenIds.remove(oldest)
        }
    }

    func process(_ packet: MeshPacket, connectedNeighborIds: [String]) -> ForwardingDecision {
        if seenIds.contains(packet.messageId) {
            return .dropDuplicate
        }
        markSeen(packet.messageId)

        let isBroadcast = packet.destinationId == "BROADCAST" || packet.kind == .channel
        let isForMe = packet.destinationId == localNodeId

        if isForMe && !isBroadcast {
            return .deliver(packet)
        }

        var excluded = Set(packet.routeHistory)
        excluded.insert(localNodeId)
        if let prev = packet.previousHopId {
            excluded.insert(prev)
        }

        let candidates = connectedNeighborIds.filter { !excluded.contains($0) }
        let nextHops: [String] = {
            if !isBroadcast, candidates.contains(packet.destinationId) {
                return [packet.destinationId]
            }
            return candidates
        }()

        if isBroadcast {
            if packet.ttl > 1 && !nextHops.isEmpty {
                return .deliverAndForward(packet, forwardPacket: packet.forwarded(by: localNodeId), nextHops: nextHops)
            }
            return .deliver(packet)
        }

        guard packet.ttl > 1 else { return .dropTtlExpired }
        guard !nextHops.isEmpty else { return .dropNoRoute }
        return .forward(packet.forwarded(by: localNodeId), nextHops: nextHops)
    }
}
