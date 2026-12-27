import Foundation

// MARK: - BLE Protocol Constants (matches AndroidBleGattTransport.kt)

enum MeshProtocol {
    static let serviceUUIDString = "A17E0001-83B8-4F28-9E44-1C9C8DE4A630"
    static let txCharUUIDString  = "A17E0002-83B8-4F28-9E44-1C9C8DE4A630" // Client Write / Server Receive
    static let rxCharUUIDString  = "A17E0003-83B8-4F28-9E44-1C9C8DE4A630" // Server Indicate / Client Receive
    static let cccdUUIDString    = "00002902-0000-1000-8000-00805F9B34FB"
    static let protocolVersion   = 2
    static let e2eLifetimeMs: Int64 = 300_000
    static let broadcastChannelDestination = "CHANNEL_BROADCAST"

    static func nodeToken(_ nodeId: String) -> Data {
        Data(nodeId.utf8).sha256().prefix(8)
    }

    static func nodeTokenHex(_ nodeId: String) -> String {
        nodeToken(nodeId).hexString
    }
}

// MARK: - BleHandshake (matches BleHandshake.kt)

struct BleHandshake: Codable, Equatable {
    var type: String = "HANDSHAKE"
    var protocolVersion: Int = 2
    var nodeId: String
    var displayName: String
    var isRelayCapable: Bool = true
    var profile: String? = nil

    init(
        type: String = "HANDSHAKE",
        protocolVersion: Int = 2,
        nodeId: String,
        displayName: String,
        isRelayCapable: Bool = true,
        profile: String? = nil
    ) {
        self.type = type
        self.protocolVersion = protocolVersion
        self.nodeId = nodeId
        self.displayName = displayName
        self.isRelayCapable = isRelayCapable
        self.profile = profile
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        type = try c.decodeIfPresent(String.self, forKey: .type) ?? "HANDSHAKE"
        protocolVersion = try c.decodeIfPresent(Int.self, forKey: .protocolVersion) ?? 1
        nodeId = try c.decode(String.self, forKey: .nodeId)
        displayName = try c.decode(String.self, forKey: .displayName)
        isRelayCapable = try c.decodeIfPresent(Bool.self, forKey: .isRelayCapable) ?? true
        profile = try c.decodeIfPresent(String.self, forKey: .profile)
    }

    private enum CodingKeys: String, CodingKey {
        case type, protocolVersion, nodeId, displayName, isRelayCapable, profile
    }

    func toData() -> Data {
        CanonicalJson.encode(self)
    }

    static func fromData(_ data: Data) -> BleHandshake? {
        guard let parsed = try? JSONDecoder().decode(BleHandshake.self, from: data),
              parsed.type == "HANDSHAKE",
              !parsed.nodeId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return nil
        }
        return parsed
    }
}

// MARK: - RouteControl (matches AodvEngine.kt)

struct RouteControl: Codable, Equatable {
    var kind: String
    var origin: String
    var destination: String = ""
    var requestId: String = UUID().uuidString
    var sequence: Int64 = 0
    var destinationSequence: Int64 = -1
    var hops: Int = 0
    var ttl: Int = 16
    var name: String = ""
    var unreachable: [String: Int64] = [:]
    var profile: String? = nil

    init(
        kind: String,
        origin: String,
        destination: String = "",
        requestId: String = UUID().uuidString,
        sequence: Int64 = 0,
        destinationSequence: Int64 = -1,
        hops: Int = 0,
        ttl: Int = 16,
        name: String = "",
        unreachable: [String: Int64] = [:],
        profile: String? = nil
    ) {
        self.kind = kind
        self.origin = origin
        self.destination = destination
        self.requestId = requestId
        self.sequence = sequence
        self.destinationSequence = destinationSequence
        self.hops = hops
        self.ttl = ttl
        self.name = name
        self.unreachable = unreachable
        self.profile = profile
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        kind = try c.decode(String.self, forKey: .kind)
        origin = try c.decode(String.self, forKey: .origin)
        destination = try c.decodeIfPresent(String.self, forKey: .destination) ?? ""
        requestId = try c.decodeIfPresent(String.self, forKey: .requestId) ?? UUID().uuidString
        sequence = try c.decodeIfPresent(Int64.self, forKey: .sequence) ?? 0
        destinationSequence = try c.decodeIfPresent(Int64.self, forKey: .destinationSequence) ?? -1
        hops = try c.decodeIfPresent(Int.self, forKey: .hops) ?? 0
        ttl = try c.decodeIfPresent(Int.self, forKey: .ttl) ?? 16
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        unreachable = try c.decodeIfPresent([String: Int64].self, forKey: .unreachable) ?? [:]
        profile = try c.decodeIfPresent(String.self, forKey: .profile)
    }

    private enum CodingKeys: String, CodingKey {
        case kind, origin, destination, requestId, sequence, destinationSequence
        case hops, ttl, name, unreachable, profile
    }
}

// MARK: - VoicePayloadMetadata (matches Android SecureVoicePayload.kt for lossless multi-hop relay)

struct VoicePayloadMetadata: Codable, Equatable {
    var version: Int = 1
    var transferId: String
    var sourceId: String
    var destinationId: String
    var conversationId: String
    var createdAt: Int64
    var durationMs: Int64
    var audioBytes: Int
    var codec: String = "audio/mp4;codecs=mp4a.40.2"
    var chunkBytes: Int = 1024
    var chunkCount: Int

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decodeIfPresent(Int.self, forKey: .version) ?? 1
        transferId = try c.decode(String.self, forKey: .transferId)
        sourceId = try c.decode(String.self, forKey: .sourceId)
        destinationId = try c.decode(String.self, forKey: .destinationId)
        conversationId = try c.decode(String.self, forKey: .conversationId)
        createdAt = try c.decode(Int64.self, forKey: .createdAt)
        durationMs = try c.decode(Int64.self, forKey: .durationMs)
        audioBytes = try c.decode(Int.self, forKey: .audioBytes)
        codec = try c.decodeIfPresent(String.self, forKey: .codec) ?? "audio/mp4;codecs=mp4a.40.2"
        chunkBytes = try c.decodeIfPresent(Int.self, forKey: .chunkBytes) ?? 1024
        chunkCount = try c.decode(Int.self, forKey: .chunkCount)
    }

    private enum CodingKeys: String, CodingKey {
        case version, transferId, sourceId, destinationId, conversationId
        case createdAt, durationMs, audioBytes, codec, chunkBytes, chunkCount
    }
}

// MARK: - MessagePacket (wire-compatible with Android MessagePacket.kt)

struct MessagePacket: Codable, Identifiable, Equatable {
    var id: String { messageId }

    var messageId: String
    var sourceId: String
    var sourceName: String = ""
    var destinationId: String
    var destinationName: String = ""
    var payload: String
    var ttl: Int = 5
    var hopCount: Int = 0
    var timestamp: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    var routeHistory: [String] = []
    var previousHopId: String? = nil
    var control: RouteControl? = nil
    var ackFor: String? = nil
    var returnPath: [String] = []
    var senderProfile: String? = nil
    var voice: VoicePayloadMetadata? = nil
    var voiceAudio: String? = nil
    var group: GroupContext? = nil
    var channel: ChannelEnvelope? = nil

    func createHopPacket(receivingNodeId: String) -> MessagePacket {
        var next = self
        if !next.routeHistory.contains(receivingNodeId) {
            next.routeHistory.append(receivingNodeId)
        }
        next.ttl -= 1
        next.hopCount += 1
        next.previousHopId = receivingNodeId
        return next
    }

    func toData() -> Data {
        CanonicalJson.encode(self)
    }

    static func fromData(_ data: Data) -> MessagePacket? {
        try? JSONDecoder().decode(MessagePacket.self, from: data)
    }

    init(
        messageId: String,
        sourceId: String,
        sourceName: String = "",
        destinationId: String,
        destinationName: String = "",
        payload: String,
        ttl: Int = 5,
        hopCount: Int = 0,
        timestamp: Int64 = Int64(Date().timeIntervalSince1970 * 1000),
        routeHistory: [String] = [],
        previousHopId: String? = nil,
        control: RouteControl? = nil,
        ackFor: String? = nil,
        returnPath: [String] = [],
        senderProfile: String? = nil,
        voice: VoicePayloadMetadata? = nil,
        voiceAudio: String? = nil,
        group: GroupContext? = nil,
        channel: ChannelEnvelope? = nil
    ) {
        self.messageId = messageId
        self.sourceId = sourceId
        self.sourceName = sourceName
        self.destinationId = destinationId
        self.destinationName = destinationName
        self.payload = payload
        self.ttl = ttl
        self.hopCount = hopCount
        self.timestamp = timestamp
        self.routeHistory = routeHistory
        self.previousHopId = previousHopId
        self.control = control
        self.ackFor = ackFor
        self.returnPath = returnPath
        self.senderProfile = senderProfile
        self.voice = voice
        self.voiceAudio = voiceAudio
        self.group = group
        self.channel = channel
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        messageId = try c.decode(String.self, forKey: .messageId)
        sourceId = try c.decode(String.self, forKey: .sourceId)
        sourceName = try c.decodeIfPresent(String.self, forKey: .sourceName) ?? ""
        destinationId = try c.decode(String.self, forKey: .destinationId)
        destinationName = try c.decodeIfPresent(String.self, forKey: .destinationName) ?? ""
        payload = try c.decode(String.self, forKey: .payload)
        ttl = try c.decodeIfPresent(Int.self, forKey: .ttl) ?? 5
        hopCount = try c.decodeIfPresent(Int.self, forKey: .hopCount) ?? 0
        timestamp = try c.decodeIfPresent(Int64.self, forKey: .timestamp) ?? Int64(Date().timeIntervalSince1970 * 1000)
        routeHistory = try c.decodeIfPresent([String].self, forKey: .routeHistory) ?? []
        previousHopId = try c.decodeIfPresent(String.self, forKey: .previousHopId)
        control = try c.decodeIfPresent(RouteControl.self, forKey: .control)
        ackFor = try c.decodeIfPresent(String.self, forKey: .ackFor)
        returnPath = try c.decodeIfPresent([String].self, forKey: .returnPath) ?? []
        senderProfile = try c.decodeIfPresent(String.self, forKey: .senderProfile)
        voice = try c.decodeIfPresent(VoicePayloadMetadata.self, forKey: .voice)
        voiceAudio = try c.decodeIfPresent(String.self, forKey: .voiceAudio)
        group = try c.decodeIfPresent(GroupContext.self, forKey: .group)
        channel = try c.decodeIfPresent(ChannelEnvelope.self, forKey: .channel)
    }

    private enum CodingKeys: String, CodingKey {
        case messageId, sourceId, sourceName, destinationId, destinationName
        case payload, ttl, hopCount, timestamp, routeHistory, previousHopId
        case control, ackFor, returnPath, senderProfile, voice, voiceAudio, group, channel
    }
}

// MARK: - LocationPin (RFC 5870 compact geo: URI, matches Android LocationPin.kt)

struct LocationPin: Identifiable, Codable, Equatable {
    var id: String { "\(latitude),\(longitude),\(label)" }
    let latitude: Double
    let longitude: Double
    var label: String = ""
    var accuracyMeters: Int? = nil

    static let prefix = "geo:"
    static let maxWireBytes = 96

    var isValid: Bool {
        latitude.isFinite && longitude.isFinite &&
        (-90.0...90.0).contains(latitude) && (-180.0...180.0).contains(longitude) &&
        (accuracyMeters == nil || (accuracyMeters ?? 0) >= 0)
    }

    func encode() -> String {
        var base = Self.prefix + Self.formatCoord(latitude) + "," + Self.formatCoord(longitude)
        if let acc = accuracyMeters, (1...99_999).contains(acc) {
            base += ";u=\(acc)"
        }
        let clean = Self.sanitizeLabel(label)
        guard !clean.isEmpty else { return base }
        let budget = Self.maxWireBytes - base.utf8.count - 3
        guard budget > 0 else { return base }
        let encoded = Self.fitEncodedLabel(clean, maxBytes: budget)
        return encoded.isEmpty ? base : "\(base)?q=\(encoded)"
    }

    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    func shortCoordinates() -> String {
        String(format: "%.5f, %.5f", locale: Self.posixLocale, latitude, longitude)
    }

    func formattedCoordinates() -> String {
        let ns = latitude >= 0 ? "N" : "S"
        let ew = longitude >= 0 ? "E" : "W"
        return String(format: "%.6f° %@, %.6f° %@", locale: Self.posixLocale, abs(latitude), ns, abs(longitude), ew)
    }

    func previewText() -> String {
        label.trimmingCharacters(in: .whitespaces).isEmpty
            ? "Location: \(shortCoordinates())"
            : "Location: \(label) (\(shortCoordinates()))"
    }

    static func parse(_ payload: String) -> LocationPin? {
        let trimmed = payload.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(prefix), trimmed.utf8.count <= 256 else { return nil }
        let body = String(trimmed.dropFirst(prefix.count))
        let qParts = body.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let coordAndParams = String(qParts[0])
        let queryPart = qParts.count > 1 ? String(qParts[1]) : ""

        let pParts = coordAndParams.split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false)
        let coordPart = String(pParts[0])
        let paramsPart = pParts.count > 1 ? String(pParts[1]) : ""

        let coords = coordPart.split(separator: ",")
        guard coords.count == 2,
              let lat = Double(coords[0]),
              let lon = Double(coords[1]),
              lat.isFinite, lon.isFinite,
              (-90.0...90.0).contains(lat), (-180.0...180.0).contains(lon) else { return nil }

        var accuracy: Int? = nil
        if !paramsPart.isEmpty {
            for param in paramsPart.split(separator: ";") {
                let kv = param.split(separator: "=", maxSplits: 1)
                if kv.count == 2 && kv[0] == "u" {
                    guard let parsed = Int(kv[1]), parsed >= 0 else { return nil }
                    accuracy = parsed
                }
            }
        }

        var label = ""
        if !queryPart.isEmpty {
            if let qItem = queryPart.split(separator: "&").first(where: { $0.hasPrefix("q=") }) {
                let rawQ = String(qItem.dropFirst(2)).replacingOccurrences(of: "+", with: " ")
                label = sanitizeLabel(rawQ.removingPercentEncoding ?? rawQ)
            }
        }
        return LocationPin(latitude: lat, longitude: lon, label: label, accuracyMeters: accuracy)
    }

    static func previewOrText(_ payload: String) -> String {
        parse(payload)?.previewText() ?? payload
    }

    private static func formatCoord(_ value: Double) -> String {
        var s = String(format: "%.6f", locale: posixLocale, value)
        while s.contains(".") && s.hasSuffix("0") { s.removeLast() }
        if s.hasSuffix(".") { s.removeLast() }
        return (s == "-0" || s.isEmpty) ? "0" : s
    }

    private static func sanitizeLabel(_ raw: String) -> String {
        String(raw.unicodeScalars.filter { $0.value >= 0x20 && $0.value != 0x7F }).trimmingCharacters(in: .whitespaces).prefix(48).description
    }

    private static func urlEncodeForm(_ text: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._*")
        return text.replacingOccurrences(of: " ", with: "+")
            .addingPercentEncoding(withAllowedCharacters: allowed.union(CharacterSet(charactersIn: "+"))) ?? ""
    }

    private static func fitEncodedLabel(_ clean: String, maxBytes: Int) -> String {
        var end = clean.count
        while end > 0 {
            let prefixStr = String(clean.prefix(end))
            let encoded = urlEncodeForm(prefixStr)
            if encoded.utf8.count <= maxBytes { return encoded }
            end -= 1
        }
        return ""
    }
}

// MARK: - ReadReceipt (matches Android ReadReceipt.kt: ML_READ:v1:{...})

struct ReadReceipt: Codable, Equatable {
    static let prefix = "ML_READ:v1:"
    static let maxIdsPerPacket = 32
    static let maxWireBytes = 1800

    var ids: [String]
    var readAt: Int64 = Int64(Date().timeIntervalSince1970 * 1000)

    init(ids: [String], readAt: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        self.ids = ids
        self.readAt = readAt
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        ids = try c.decode([String].self, forKey: .ids)
        readAt = try c.decodeIfPresent(Int64.self, forKey: .readAt) ?? Int64(Date().timeIntervalSince1970 * 1000)
    }

    private enum CodingKeys: String, CodingKey {
        case ids, readAt
    }

    func encode() -> String? {
        var seen = Set<String>()
        let clean = ids
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { (1...128).contains($0.count) && seen.insert($0).inserted }
            .prefix(Self.maxIdsPerPacket)
        guard !clean.isEmpty else { return nil }
        let body = Self.prefix + "{\"ids\":\(CanonicalJson.stringArray(Array(clean))),\"readAt\":\(readAt)}"
        guard body.utf8.count <= Self.maxWireBytes else { return nil }
        return body
    }

    static func isReceiptPayload(_ payload: String) -> Bool {
        payload.hasPrefix(prefix)
    }

    static func parse(_ payload: String) -> ReadReceipt? {
        guard payload.hasPrefix(prefix), payload.utf8.count <= maxWireBytes else { return nil }
        let jsonStr = String(payload.dropFirst(prefix.count))
        guard let data = jsonStr.data(using: .utf8),
              let decoded = try? JSONDecoder().decode(ReadReceipt.self, from: data) else { return nil }
        var seen = Set<String>()
        let clean = decoded.ids
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { (1...128).contains($0.count) && seen.insert($0).inserted }
        guard !clean.isEmpty, clean.count <= maxIdsPerPacket else { return nil }
        return ReadReceipt(ids: clean, readAt: decoded.readAt)
    }
}
