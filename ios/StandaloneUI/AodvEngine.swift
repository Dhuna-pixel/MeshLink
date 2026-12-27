import Foundation

struct AodvRoute: Identifiable, Equatable {
    var id: String { destination }
    let destination: String
    var nextHop: String
    var hops: Int
    var sequence: Int64
    var expires: Int64
    var valid: Bool = true
    var precursors: Set<String> = []
}

/// Full AODV subset matching Android's AodvEngine.kt:
/// ANNOUNCE, RREQ, RREP, RERR, destination ACKs with returnPath, and CHANNEL_BROADCAST flooding.
final class AodvEngine {
    let id: String
    private var name: String
    private var profile: String?
    private let transmit: (String, MessagePacket) -> BooleanResult
    private let delivered: (MessagePacket) -> Void
    private let status: (String, String) -> Void
    private let learned: (String, String, String?) -> Void
    private let log: (String) -> Void
    private let acknowledged: (String, [String]) -> Void

    typealias BooleanResult = Bool

    private var neighbors = Set<String>()
    private var routes: [String: AodvRoute] = [:]
    private var seenRequests: [String: Int64] = [:]
    private var seenData: [String: Int64] = [:]
    private var seenAnnouncements: [String: Int64] = [:]

    private struct Pending {
        let packet: MessagePacket
        let started: Int64
        var attempt: Int = 0
        var retryAt: Int64 = 0
        var awaitingTransfer: Bool = false
    }

    private var pending: [String: Pending] = [:]
    private var sequence: Int64
    private var lastAnnouncement: Int64 = 0
    private let lock = NSLock()

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }

    init(
        id: String,
        name: String,
        profile: String? = nil,
        transmit: @escaping (String, MessagePacket) -> Bool,
        delivered: @escaping (MessagePacket) -> Void,
        status: @escaping (String, String) -> Void,
        learned: @escaping (String, String, String?) -> Void,
        log: @escaping (String) -> Void,
        acknowledged: @escaping (String, [String]) -> Void = { _, _ in }
    ) {
        self.id = id
        self.name = name
        self.profile = profile
        self.transmit = transmit
        self.delivered = delivered
        self.status = status
        self.learned = learned
        self.log = log
        self.acknowledged = acknowledged
        self.sequence = max(0, Self.nowMs())
    }

    func rename(displayName: String, signedProfile: String?) {
        lock.lock()
        name = displayName
        profile = signedProfile
        let hasNeighbors = !neighbors.isEmpty
        lock.unlock()
        if hasNeighbors { announce() }
    }

    func snapshot() -> [AodvRoute] {
        lock.lock(); defer { lock.unlock() }
        let now = Self.nowMs()
        return routes.values.map {
            var r = $0
            r.valid = r.valid && r.expires > now
            return r
        }.sorted { $0.destination < $1.destination }
    }

    func hasSendCapacity() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return pending.count < 64
    }

    func neighborUp(_ peer: String) {
        lock.lock()
        neighbors.insert(peer)
        for key in pending.keys {
            if pending[key]?.awaitingTransfer == false {
                pending[key]?.retryAt = 0
                if (pending[key]?.attempt ?? 0) >= 2 { pending[key]?.attempt = 1 }
            }
        }
        lock.unlock()
        announce()
        tick()
    }

    func neighborDown(_ peer: String) {
        lock.lock()
        neighbors.remove(peer)
        let rerrs = invalidateViaLocked(peer)
        lock.unlock()
        log("neighbor_down=\(peer)")
        for (target, ctrl) in rerrs { sendControl(ctrl, peer: target) }
    }

    func cancelDestination(_ destination: String) {
        lock.lock()
        let ids = pending.filter { $0.value.packet.destinationId == destination }.map { $0.key }
        ids.forEach { pending.removeValue(forKey: $0) }
        lock.unlock()
        ids.forEach { status($0, "Failed: participant blocked") }
    }

    func probeNeighbors() {
        lock.lock()
        let has = !neighbors.isEmpty
        lock.unlock()
        if has { announce() }
    }

    @discardableResult
    func broadcast(_ packet: MessagePacket) -> Int {
        lock.lock()
        let dataKey = "ch:\(packet.sourceId.count):\(packet.sourceId)\(packet.messageId)"
        _ = remember(&seenData, key: dataKey)
        let targets = Array(neighbors)
        lock.unlock()
        var sent = 0
        for next in targets where transmit(next, packet) { sent += 1 }
        log("channel_broadcast=\(packet.messageId) transmitted=\(sent)/\(targets.count)")
        return sent
    }

    func send(_ packet: MessagePacket) {
        lock.lock()
        guard pending.count < 64 else {
            lock.unlock()
            status(packet.messageId, "Failed: outgoing queue full")
            return
        }
        pending[packet.messageId] = Pending(packet: packet, started: Self.nowMs())
        lock.unlock()
        status(packet.messageId, "Discovering route")
        tick()
    }

    func transmitted(_ messageId: String) {
        lock.lock()
        if pending[messageId]?.awaitingTransfer == true {
            pending[messageId]?.awaitingTransfer = false
            pending[messageId]?.retryAt = Self.nowMs() + 30_000
        }
        lock.unlock()
    }

    func tick() {
        let now = Self.nowMs()
        var statusUpdates: [(String, String)] = []
        var dispatches: [(String, MessagePacket, String)] = []
        var controls: [(RouteControl, String?)] = []
        var needAnnounce = false

        lock.lock()
        for (k, r) in routes where r.expires <= now { routes[k]?.valid = false }
        if now - lastAnnouncement >= 30_000 && !neighbors.isEmpty { needAnnounce = true }

        var discovering = Set<String>()
        for (key, var p) in pending {
            if now - p.started >= 120_000 || (p.attempt >= 3 && now >= p.retryAt) {
                pending.removeValue(forKey: key)
                statusUpdates.append((key, neighbors.isEmpty ? "Failed: no connected mesh devices" : "Failed: delivery acknowledgment timed out"))
                continue
            }
            if now < p.retryAt || neighbors.isEmpty { continue }
            if let r = activeRouteLocked(p.packet.destinationId, now: now) {
                p.attempt += 1
                p.awaitingTransfer = true
                p.retryAt = now + 60_000
                pending[key] = p
                dispatches.append((r.nextHop, p.packet, key))
            } else if discovering.insert(p.packet.destinationId).inserted {
                if sequence < Int64.max { sequence += 1 }
                let c = RouteControl(
                    kind: "RREQ",
                    origin: id,
                    destination: p.packet.destinationId,
                    sequence: sequence,
                    destinationSequence: routes[p.packet.destinationId]?.sequence ?? -1
                )
                _ = remember(&seenRequests, key: "\(id):\(c.requestId)")
                controls.append((c, nil))
                p.attempt += 1
                p.retryAt = now + 15_000
                pending[key] = p
            }
        }
        lock.unlock()

        if needAnnounce { announce() }
        for (key, msg) in statusUpdates { status(key, msg) }
        for (c, peer) in controls { sendControl(c, peer: peer) }
        for (next, pkt, key) in dispatches {
            let ok = transmit(next, pkt)
            log("packet=\(key) dispatch next=\(next) accepted=\(ok)")
            if ok {
                status(key, "Sending over Bluetooth")
            } else {
                lock.lock()
                let rerrs = invalidateViaLocked(next)
                if pending[key] != nil {
                    pending[key]?.awaitingTransfer = false
                    pending[key]?.retryAt = Self.nowMs() + 5_000
                }
                lock.unlock()
                for (target, ctrl) in rerrs { sendControl(ctrl, peer: target) }
            }
        }
    }

    func receive(_ packet: MessagePacket, from: String) {
        lock.lock()
        guard neighbors.contains(from) else { lock.unlock(); return }
        let now = Self.nowMs()

        if let c = packet.control {
            guard (1...16).contains(c.ttl), (0...15).contains(c.hops),
                  (1...80).contains(c.origin.count),
                  c.sequence >= 0, c.sequence < Int64.max,
                  (-1..<Int64.max).contains(c.destinationSequence),
                  c.destination.count <= 80, (1...160).contains(c.requestId.count),
                  c.unreachable.count <= 64,
                  c.unreachable.allSatisfy({ (1...80).contains($0.key.count) && (0..<Int64.max).contains($0.value) }) else {
                lock.unlock(); return
            }
            switch c.kind {
            case "ANNOUNCE":
                if c.origin != id && remember(&seenAnnouncements, key: c.requestId) {
                    var fwd: RouteControl?
                    if c.ttl > 1 {
                        var copy = c; copy.ttl -= 1; fwd = copy
                    }
                    lock.unlock()
                    learned(c.origin, String(c.name.prefix(64)), c.profile)
                    if let fwd { sendControl(fwd, except: from) }
                    return
                }
            case "RREQ":
                guard !c.destination.isEmpty else { lock.unlock(); return }
                if c.origin == id || !remember(&seenRequests, key: "\(c.origin):\(c.requestId)") {
                    lock.unlock(); return
                }
                installLocked(dest: c.origin, via: from, hops: c.hops + 1, seq: c.sequence, now: now)
                if c.destination == id {
                    let baseSeq = max(sequence, c.destinationSequence)
                    sequence = baseSeq < Int64.max ? baseSeq + 1 : Int64.max
                    let rrep = RouteControl(kind: "RREP", origin: c.origin, destination: id, sequence: sequence)
                    lock.unlock()
                    sendControl(rrep, peer: from)
                    return
                } else if c.ttl > 1 {
                    var copy = c; copy.hops += 1; copy.ttl -= 1
                    lock.unlock()
                    sendControl(copy, except: from)
                    return
                }
            case "RREP":
                guard !c.destination.isEmpty else { lock.unlock(); return }
                installLocked(dest: c.destination, via: from, hops: c.hops + 1, seq: c.sequence, now: now)
                if c.origin == id {
                    for key in pending.keys where pending[key]?.packet.destinationId == c.destination {
                        pending[key]?.retryAt = 0
                        pending[key]?.attempt = 0
                    }
                    lock.unlock()
                    tick()
                    return
                } else if let reverse = activeRouteLocked(c.origin, now: now), reverse.nextHop != from, c.ttl > 1 {
                    routes[c.destination]?.precursors.insert(reverse.nextHop)
                    routes[c.origin]?.precursors.insert(from)
                    var copy = c; copy.hops += 1; copy.ttl -= 1
                    lock.unlock()
                    sendControl(copy, peer: reverse.nextHop)
                    return
                }
            case "RERR":
                var forwardTargets = Set<String>()
                for (dest, r) in routes where r.valid && r.nextHop == from {
                    if let seq = c.unreachable[dest], seq >= r.sequence {
                        routes[dest]?.valid = false
                        routes[dest]?.sequence = seq
                        forwardTargets.formUnion(r.precursors)
                    }
                }
                for key in pending.keys {
                    if let dest = pending[key]?.packet.destinationId, activeRouteLocked(dest, now: now) == nil {
                        pending[key]?.retryAt = 0
                    }
                }
                let targets = forwardTargets.filter { $0 != from && neighbors.contains($0) }
                lock.unlock()
                if c.ttl > 1 {
                    var copy = c; copy.ttl -= 1
                    for t in targets { sendControl(copy, peer: t) }
                }
                return
            default: break
            }
            lock.unlock()
            return
        }

        // Data packet
        guard (1...32).contains(packet.ttl), (0...31).contains(packet.hopCount), !packet.routeHistory.contains(id) else {
            lock.unlock(); return
        }
        let arrived = packet.createHopPacket(receivingNodeId: id)

        if packet.destinationId == ChannelCodec.broadcastDestination && packet.channel != nil {
            let dataKey = "ch:\(packet.sourceId.count):\(packet.sourceId)\(packet.messageId)"
            guard remember(&seenData, key: dataKey) else { lock.unlock(); return }
            let nexts = neighbors.filter { $0 != from && !arrived.routeHistory.contains($0) }
            lock.unlock()
            delivered(arrived)
            if arrived.ttl > 0 {
                for next in nexts { _ = transmit(next, arrived) }
            }
            return
        }

        if packet.destinationId == id {
            if let ackFor = packet.ackFor {
                if let p = pending[ackFor], p.packet.destinationId == packet.sourceId {
                    pending.removeValue(forKey: ackFor)
                    lock.unlock()
                    acknowledged(ackFor, packet.returnPath.reversed())
                    status(ackFor, "Delivered (destination ACK)")
                    return
                }
                lock.unlock()
                return
            } else {
                let dataKey = "\(packet.sourceId.count):\(packet.sourceId)\(packet.messageId)"
                let isNew = remember(&seenData, key: dataKey)
                let ack = MessagePacket(
                    messageId: UUID().uuidString,
                    sourceId: id,
                    sourceName: name,
                    destinationId: packet.sourceId,
                    payload: "",
                    ttl: 16,
                    routeHistory: [id],
                    ackFor: packet.messageId,
                    returnPath: arrived.routeHistory.reversed()
                )
                lock.unlock()
                if isNew { delivered(arrived) }
                _ = transmit(from, ack)
                return
            }
        }

        guard remember(&seenData, key: packet.messageId) else { lock.unlock(); return }
        seenData[packet.messageId] = now + 8_000
        guard arrived.ttl > 0 else { lock.unlock(); return }

        if packet.ackFor != nil {
            if let idx = packet.returnPath.firstIndex(of: id),
               idx + 1 < packet.returnPath.count {
                let next = packet.returnPath[idx + 1]
                if neighbors.contains(next) && next != from {
                    lock.unlock()
                    _ = transmit(next, arrived)
                    return
                }
            }
            lock.unlock()
        } else if let r = activeRouteLocked(packet.destinationId, now: now),
                  r.nextHop != from,
                  !arrived.routeHistory.contains(r.nextHop) {
            routes[packet.destinationId]?.precursors.insert(from)
            let nextHop = r.nextHop
            lock.unlock()
            if transmit(nextHop, arrived) {
                log("Message forwarded to \(nextHop)")
            } else {
                lock.lock()
                let rerrs = invalidateViaLocked(nextHop)
                lock.unlock()
                for (target, ctrl) in rerrs { sendControl(ctrl, peer: target) }
            }
        } else {
            let oldSeq = routes[packet.destinationId]?.sequence ?? 0
            let seq = oldSeq < Int64.max ? oldSeq + 1 : Int64.max
            let rerr = RouteControl(kind: "RERR", origin: id, unreachable: [packet.destinationId: seq])
            lock.unlock()
            sendControl(rerr, peer: from)
        }
    }

    // MARK: - Private helpers

    private func announce() {
        lock.lock()
        lastAnnouncement = Self.nowMs()
        let c = RouteControl(kind: "ANNOUNCE", origin: id, ttl: 8, name: name, profile: profile)
        lock.unlock()
        sendControl(c)
    }

    private func sendControl(_ c: RouteControl, peer: String? = nil, except: String? = nil) {
        let pkt = MessagePacket(
            messageId: "CTRL-\(c.requestId)-\(c.kind)",
            sourceId: id,
            sourceName: name,
            destinationId: c.destination,
            payload: "",
            control: c
        )
        lock.lock()
        let targets = peer.map { [$0] } ?? neighbors.filter { $0 != except }
        lock.unlock()
        for next in targets { _ = transmit(next, pkt) }
    }

    private func activeRouteLocked(_ dest: String, now: Int64) -> AodvRoute? {
        guard let r = routes[dest], r.valid, r.expires > now, neighbors.contains(r.nextHop) else { return nil }
        return r
    }

    private func remember(_ cache: inout [String: Int64], key: String) -> Bool {
        let now = Self.nowMs()
        cache = cache.filter { $0.value > now }
        if cache[key] != nil { return false }
        if cache.count >= 2048, let firstKey = cache.keys.first { cache.removeValue(forKey: firstKey) }
        cache[key] = now + 120_000
        return true
    }

    private func installLocked(dest: String, via: String, hops: Int, seq: Int64, now: Int64) {
        guard dest != id, neighbors.contains(via), (1...16).contains(hops), seq >= 0 else { return }
        let old = routes[dest]
        if old == nil || seq > old!.sequence || (seq == old!.sequence && (!old!.valid || hops < old!.hops || (hops == old!.hops && via == old!.nextHop))) {
            routes[dest] = AodvRoute(destination: dest, nextHop: via, hops: hops, sequence: seq, expires: now + 60_000, valid: true, precursors: old?.precursors ?? [])
            log("Route installed: \(dest) via \(via) (\(hops) hops)")
        }
    }

    private func invalidateViaLocked(_ peer: String) -> [(String, RouteControl)] {
        var unreachable: [String: Int64] = [:]
        var precursors = Set<String>()
        for (dest, var r) in routes where r.valid && r.nextHop == peer {
            r.valid = false
            if r.sequence < Int64.max { r.sequence += 1 }
            routes[dest] = r
            unreachable[dest] = r.sequence
            precursors.formUnion(r.precursors)
        }
        for key in pending.keys { pending[key]?.retryAt = 0 }
        guard !unreachable.isEmpty else { return [] }
        let rerr = RouteControl(kind: "RERR", origin: id, unreachable: unreachable)
        return precursors.filter { neighbors.contains($0) }.map { ($0, rerr) }
    }
}
