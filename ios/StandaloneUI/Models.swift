import SwiftUI
import UserNotifications

enum ConversationKind: String, CaseIterable, Codable {
    case chat = "Chats"
    case group = "Groups"
    case channel = "Channels"
}

enum DemoReadStatus: String, Codable {
    case pending
    case sent
    case delivered
    case read
    case failed
}

struct DemoMessage: Identifiable, Codable {
    var id = UUID()
    var text: String
    var outgoing: Bool
    var senderName: String? = nil
    var senderId: String? = nil
    var timestamp: Date = .now
    var location: DemoLocation? = nil
    var readStatus: DemoReadStatus? = nil
    var deliveryLabel: String? = nil
    var wireID: String? = nil
    var receiptSent: Bool? = nil
}

struct DemoLocation: Identifiable, Codable, Equatable {
    var id = UUID()
    var label: String
    var latitude: Double
    var longitude: Double
    var accuracyMeters: Int? = nil

    var isValid: Bool {
        latitude.isFinite && longitude.isFinite &&
        (-90...90).contains(latitude) && (-180...180).contains(longitude)
    }

    func toLocationPin() -> LocationPin {
        LocationPin(latitude: latitude, longitude: longitude, label: label, accuracyMeters: accuracyMeters)
    }

    static func from(_ pin: LocationPin) -> DemoLocation {
        DemoLocation(label: pin.label.isEmpty ? pin.shortCoordinates() : pin.label, latitude: pin.latitude, longitude: pin.longitude, accuracyMeters: pin.accuracyMeters)
    }
}

struct MessageSearchResult: Identifiable {
    let id: UUID
    let conversationID: UUID
    let conversationName: String
    let kind: ConversationKind
    let text: String
    let timestamp: Date
}

struct GroupMember: Identifiable, Codable, Equatable {
    var id = UUID()
    var name: String
    var nodeId: String? = nil
}

struct Conversation: Identifiable, Codable {
    var id = UUID()
    var name: String
    var kind: ConversationKind
    var messages: [DemoMessage]
    var profileStatus: String = ""
    var members: [GroupMember]? = nil
    var pinned: Bool? = nil
    var unreadCount: Int? = nil
    var channelDescription: String? = nil
    var channelPassphrase: String? = nil
    var peerID: String? = nil
    var groupID: String? = nil

    var isPinned: Bool { pinned ?? false }
    var unread: Int { max(0, unreadCount ?? 0) }
    var isProtectedChannel: Bool { !(channelPassphrase ?? "").isEmpty }
}

/// Central app store coordinating encrypted local history, identity/trust, E2E crypto,
/// dynamic signed groups, passphrase-protected channels, AODV routing, and CoreBluetooth BLE.
@MainActor
final class DemoStore: ObservableObject {
    @Published private(set) var persistenceError: String?
    @Published var conversations: [Conversation] = [] {
        didSet { save() }
    }
    @Published private(set) var activeRoutes: [AodvRoute] = []
    @Published private(set) var verifiedPeers: [PeerCard] = []
    @Published private(set) var knownProfiles: [SignedProfile] = []
    @Published private(set) var blockedIds: Set<String> = []
    @Published private(set) var channelSubscriptions: [ChannelSubscription] = []
    @Published private(set) var groupChats: [GroupChat] = []
    @Published var activeConversationID: UUID?

    let identity = MeshIdentity()
    private let journalVault = EncryptedVault(namespace: "MeshLink.v2.journal")
    private let groupVault = EncryptedVault(namespace: "MeshLink.v2.groups")
    private let channelVault = EncryptedVault(namespace: "MeshLink.v2.channels")
    private var groupStore: GroupStore!
    private var channelStore: ChannelStore!
    private var aodv: AodvEngine!
    weak var transport: CoreBluetoothTransport?
    private var tickTimer: Timer?
    private var isBootstrapped = false

    private static let historyKey = "conversations.v2"
    private static let deletedKey = "deleted.wireIds.v2"
    private var deletedWireIDs: Set<String> = []
    private var consumedAcks: [String: Int64] = [:]

    private struct GroupFanoutState {
        let total: Int
        var delivered: Set<String> = []
        var failed: Set<String> = []
    }
    private var groupFanoutStates: [String: GroupFanoutState] = [:]
    private var fanoutChildToParent: [String: String] = [:]

    init() {
        let nodeId = localNodeID()
        self.groupStore = GroupStore(storage: groupVault, owner: nodeId)
        self.channelStore = ChannelStore(storage: channelVault, owner: nodeId)
        wireVaultErrors()
        loadHistory()
        refreshSecurityState()
        seedDefaultChannels()
        isBootstrapped = true
    }

    private func wireVaultErrors() {
        let handler: (String) -> Void = { [weak self] msg in
            Task { @MainActor in
                self?.persistenceError = msg
            }
        }
        journalVault.onError = handler
        groupVault.onError = handler
        channelVault.onError = handler
        if let err = journalVault.lastError ?? groupVault.lastError ?? channelVault.lastError {
            persistenceError = err
        }
    }

    func attach(transport: CoreBluetoothTransport) {
        self.transport = transport
        configureAodv(for: transport)
    }

    private func configureAodv(for transport: CoreBluetoothTransport) {
        let nodeId = localNodeID()
        let name = localProfileName()
        let about = localProfileAbout()
        let signedProfile = (try? identity.profile(id: nodeId, name: name, about: about))?.export()

        self.aodv = AodvEngine(
            id: nodeId,
            name: name,
            profile: signedProfile,
            transmit: { [weak self, weak transport] peerId, packet in
                guard let self, let transport else { return false }
                let sendBlock: () -> Bool = {
                    let localId = self.localNodeID()
                    var outgoing = packet
                    let isChannelBroadcast = outgoing.destinationId == ChannelCodec.broadcastDestination && outgoing.channel != nil
                    if !isChannelBroadcast && outgoing.control == nil && outgoing.sourceId == localId && outgoing.ackFor != nil {
                        // Match Android MeshRepository.kt: destination ACKs must be E2E-encrypted & signed.
                        guard let recipientCard = self.identity.linkCard(outgoing.destinationId),
                              let wrapPub = recipientCard.wrappingPublicKey(),
                              let signingKey = try? self.identity.signingKey(),
                              let sealedAck = try? EndToEndCrypto.seal(outgoing, signingKey: signingKey, recipientKey: wrapPub) else {
                            return false
                        }
                        outgoing = sealedAck
                    }
                    if outgoing.control == nil && outgoing.sourceId == localId && outgoing.senderProfile == nil {
                        outgoing.senderProfile = (try? self.identity.profile(
                            id: localId,
                            name: self.localProfileName(),
                            about: self.localProfileAbout()
                        ))?.export()
                    }
                    return transport.sendPacket(outgoing, toNodeId: peerId)
                }
                if Thread.isMainThread {
                    return MainActor.assumeIsolated { sendBlock() }
                } else {
                    return DispatchQueue.main.sync { sendBlock() }
                }
            },
            delivered: { [weak self] packet in
                Task { @MainActor in self?.handleAodvDelivered(packet) }
            },
            status: { [weak self] msgId, statusText in
                Task { @MainActor in self?.updateMessageStatus(wireId: msgId, status: statusText) }
            },
            learned: { [weak self] peerId, peerName, profileJson in
                Task { @MainActor in self?.handleLearnedPeer(id: peerId, name: peerName, profileJson: profileJson) }
            },
            log: { [weak transport] text in
                Task { @MainActor in transport?.emitLog("AODV", text, .info) }
            },
            acknowledged: { [weak self] msgId, path in
                Task { @MainActor in
                    self?.updateMessageStatus(wireId: msgId, status: "Delivered (\(max(1, path.count - 1)) hop)")
                }
            }
        )

        transport.onPeerConnected = { [weak self] peer in
            self?.refreshSecurityState()
            self?.aodv.neighborUp(peer.id)
            self?.activeRoutes = self?.aodv.snapshot() ?? []
        }
        transport.onPeerDisconnected = { [weak self] peerId in
            self?.aodv.neighborDown(peerId)
            self?.activeRoutes = self?.aodv.snapshot() ?? []
        }
        transport.onPacketReceived = { [weak self] packet, fromId in
            self?.handleTransportPacket(packet, from: fromId)
        }
        transport.onPacketSent = { [weak self] msgId in
            self?.aodv.transmitted(msgId)
        }

        tickTimer?.invalidate()
        tickTimer = Timer.scheduledTimer(withTimeInterval: 5.0, repeats: true) { [weak self] _ in
            Task { @MainActor in
                self?.aodv?.tick()
                self?.activeRoutes = self?.aodv?.snapshot() ?? []
            }
        }
    }

    func syncLocalProfile(nodeId: String? = nil, name: String, about: String) {
        let previousId = localNodeID()
        if let nodeId, !nodeId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            UserDefaults.standard.set(nodeId.trimmingCharacters(in: .whitespacesAndNewlines), forKey: "localNodeID")
        }
        let id = localNodeID()
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "iPhone" : name.trimmingCharacters(in: .whitespacesAndNewlines)
        transport?.updateProfile(nodeId: id, name: cleanName, about: about)

        if id != previousId || aodv?.id != id {
            // Re-scope stores and AODV engine to the updated Mesh ID (e.g. customized during onboarding).
            self.groupStore = GroupStore(storage: groupVault, owner: id)
            self.channelStore = ChannelStore(storage: channelVault, owner: id)
            seedDefaultChannels()
            if let transport {
                configureAodv(for: transport)
            }
            refreshSecurityState()
            return
        }

        let profileJson = (try? identity.profile(id: id, name: cleanName, about: about))?.export()
        aodv?.rename(displayName: cleanName, signedProfile: profileJson)
    }

    func isGroupReadOnly(_ groupID: String?) -> Bool {
        guard let groupID else { return false }
        if groupStore.removed().contains(groupID) { return true }
        return groupStore.exit(groupID, member: localNodeID()).left
    }

    // MARK: - Local Identity & Pairing

    func localNodeID() -> String {
        let key = "localNodeID"
        if let existing = UserDefaults.standard.string(forKey: key), !existing.isEmpty {
            return existing
        }
        let created = "IOS-" + String(UUID().uuidString.prefix(8)).uppercased()
        UserDefaults.standard.set(created, forKey: key)
        return created
    }

    func localProfileName() -> String {
        let saved = UserDefaults.standard.string(forKey: "profileName")?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return saved.isEmpty ? "iPhone" : saved
    }

    func localProfileAbout() -> String {
        UserDefaults.standard.string(forKey: "profileStatus") ?? ""
    }

    func ownPeerCard() -> PeerCard? {
        try? identity.own(id: localNodeID(), name: localProfileName())
    }

    func ownQrPayload() -> String? {
        guard let card = ownPeerCard() else { return nil }
        return PairingQr.encodeCardPayload(card)
    }

    func pairAndTrust(rawPayload: String) throws -> PeerCard {
        let card = try PairingQr.decodeCardPayload(rawPayload)
        guard let local = ownPeerCard() else {
            throw NSError(domain: "Pairing", code: 1, userInfo: [NSLocalizedDescriptionKey: "Local identity unavailable"])
        }
        try identity.trust(card, local: local)
        refreshSecurityState()
        _ = openConversation(forPeerId: card.id, name: card.name, status: "Verified contact")
        return card
    }

    func trust(card: PeerCard) throws {
        guard let local = ownPeerCard() else { return }
        try identity.trust(card, local: local)
        refreshSecurityState()
    }

    func forgetTrust(peerId: String) {
        identity.forget(peerId)
        refreshSecurityState()
    }

    func setBlocked(peerId: String, blocked: Bool) {
        identity.setBlocked(peerId, block: blocked)
        if blocked { aodv?.cancelDestination(peerId) }
        refreshSecurityState()
    }

    func refreshSecurityState() {
        verifiedPeers = identity.peers()
        knownProfiles = identity.profiles().values.sorted { $0.profile.card.name < $1.profile.card.name }
        blockedIds = identity.blocked()
        channelSubscriptions = channelStore.channels()
        groupChats = groupStore.chats()
    }

    // MARK: - Conversations

    func openConversation(with peer: ConnectedPeer) -> UUID {
        openConversation(forPeerId: peer.id, name: peer.displayName, status: "")
    }

    func openConversation(forPeerId peerId: String, name: String, status: String) -> UUID {
        if let existing = conversations.firstIndex(where: { $0.peerID == peerId && $0.kind == .chat }) {
            conversations[existing].name = name
            if !status.isEmpty { conversations[existing].profileStatus = status }
            return conversations[existing].id
        }
        let convo = Conversation(name: name, kind: .chat, messages: [], profileStatus: status, peerID: peerId)
        conversations.append(convo)
        return convo.id
    }

    func send(_ text: String, to id: UUID) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        let wireID = UUID().uuidString
        conversations[index].messages.append(
            DemoMessage(text: clean, outgoing: true, senderName: localProfileName(), senderId: localNodeID(), readStatus: .pending, deliveryLabel: "Sending...", wireID: wireID)
        )
        routeOutgoing(conversation: conversations[index], wireID: wireID, payload: clean)
    }

    func addLocation(_ location: DemoLocation, to id: UUID) {
        guard location.isValid, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        let wireID = UUID().uuidString
        let geoPayload = location.toLocationPin().encode()
        conversations[index].messages.append(
            DemoMessage(text: location.label, outgoing: true, senderName: localProfileName(), senderId: localNodeID(), location: location, readStatus: .pending, deliveryLabel: "Sending...", wireID: wireID)
        )
        routeOutgoing(conversation: conversations[index], wireID: wireID, payload: geoPayload)
    }

    func sendReadReceipts(for conversationID: UUID) {
        let sendReceiptsEnabled = UserDefaults.standard.object(forKey: "readReceiptsEnabled") as? Bool ?? true
        guard sendReceiptsEnabled,
              let index = conversations.firstIndex(where: { $0.id == conversationID }),
              conversations[index].kind == .chat,
              let peerId = conversations[index].peerID else { return }

        var pendingIds: [String] = []
        for mi in conversations[index].messages.indices {
            let msg = conversations[index].messages[mi]
            if !msg.outgoing && msg.receiptSent != true, let wid = msg.wireID {
                conversations[index].messages[mi].receiptSent = true
                pendingIds.append(wid)
            }
        }
        guard !pendingIds.isEmpty,
              let encoded = ReadReceipt(ids: pendingIds).encode() else { return }
        sendEncryptedUnicast(to: peerId, name: conversations[index].name, messageId: UUID().uuidString, payload: encoded, group: nil)
    }

    // MARK: - Dynamic Signed Groups

    func createDynamicGroup(name: String, memberCards: [PeerCard]) throws {
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanName.isEmpty else { return }
        let ownProfile = try identity.profile(id: localNodeID(), name: localProfileName(), about: localProfileAbout())
        let profilesMap = identity.profiles()
        var roster: [SignedProfile] = [ownProfile]
        for card in memberCards where card.id != ownProfile.profile.card.id {
            if let sp = profilesMap[card.id] { roster.append(sp) }
        }
        let groupId = UUID().uuidString.lowercased()
        let signingKey = try identity.signingKey()
        let chat = try GroupChat(id: groupId, name: cleanName, creator: localNodeID(), members: roster, version: roster.count >= 2 ? 1 : 2).sign(with: signingKey)
        try chat.verify()
        try groupStore.remember(chat)
        refreshSecurityState()

        let uiMembers = roster.map { GroupMember(name: $0.profile.card.name, nodeId: $0.profile.card.id) }
        conversations.append(Conversation(name: cleanName, kind: .group, messages: [
            DemoMessage(text: "Group created (\(roster.count) members)", outgoing: true, readStatus: .sent)
        ], members: uiMembers, groupID: groupId))

        let ctx = GroupContext(chat: chat, messageId: UUID().uuidString.lowercased(), kind: "created")
        for sp in roster where sp.profile.card.id != localNodeID() {
            sendEncryptedUnicast(to: sp.profile.card.id, name: sp.profile.card.name, messageId: UUID().uuidString, payload: "Created group \(cleanName)", group: ctx)
        }
    }

    func updateGroupMembers(groupID: String, newMemberProfiles: [SignedProfile]) throws {
        guard let existing = groupStore.chats().first(where: { $0.id == groupID }),
              existing.creator == localNodeID() else { return }
        let key = try identity.signingKey()
        let updated = try existing.withRoster(newMemberProfiles, key: key)
        try groupStore.remember(updated)
        refreshSecurityState()

        let oldIds = Set(existing.members.map { $0.profile.card.id })
        let newIds = Set(updated.members.map { $0.profile.card.id })
        let removedIds = oldIds.subtracting(newIds)

        if let ci = conversations.firstIndex(where: { $0.groupID == groupID }) {
            conversations[ci].members = updated.members.map { GroupMember(name: $0.profile.card.name, nodeId: $0.profile.card.id) }
            conversations[ci].messages.append(DemoMessage(text: "Roster updated (v\(updated.version))", outgoing: true, readStatus: .sent))
        }

        let updateCtx = GroupContext(chat: updated, messageId: UUID().uuidString.lowercased(), kind: "roster_update")
        for sp in updated.members where sp.profile.card.id != localNodeID() {
            sendEncryptedUnicast(to: sp.profile.card.id, name: sp.profile.card.name, messageId: UUID().uuidString, payload: "Roster updated", group: updateCtx)
        }
        let remCtx = GroupContext(chat: updated, messageId: UUID().uuidString.lowercased(), kind: "removed")
        for rid in removedIds where rid != localNodeID() {
            sendEncryptedUnicast(to: rid, name: existing.member(rid)?.name ?? rid, messageId: UUID().uuidString, payload: "Removed from group", group: remCtx)
        }
    }

    func leaveDynamicGroup(groupID: String) {
        guard let chat = groupStore.chats().first(where: { $0.id == groupID }) else { return }
        let ex = groupStore.leave(groupID)
        let ctx = GroupContext(chat: chat, messageId: UUID().uuidString.lowercased(), kind: "exit", exitCount: ex.count, exitToken: ex.token)
        for sp in chat.members where sp.profile.card.id != localNodeID() {
            sendEncryptedUnicast(to: sp.profile.card.id, name: sp.profile.card.name, messageId: UUID().uuidString, payload: "\(localProfileName()) left the group", group: ctx)
        }
        refreshSecurityState()
    }

    // MARK: - Local & Passphrase-Protected Channels

    func joinChannel(rawName: String, passphrase: String) throws {
        let sub = try channelStore.join(rawName: rawName, passphrase: passphrase)
        refreshSecurityState()
        if let idx = conversations.firstIndex(where: { $0.kind == .channel && $0.name.lowercased() == sub.name.lowercased() }) {
            conversations[idx].channelPassphrase = sub.passphrase
        } else {
            conversations.append(Conversation(
                name: sub.name,
                kind: .channel,
                messages: [],
                channelDescription: sub.isProtected ? "Passphrase-protected (AES-256-GCM)" : "Open local broadcast channel",
                channelPassphrase: sub.passphrase
            ))
        }
    }

    func leaveChannel(_ id: UUID) {
        guard let convo = conversations.first(where: { $0.id == id && $0.kind == .channel }) else { return }
        channelStore.leave(name: convo.name)
        conversations.removeAll { $0.id == id }
        refreshSecurityState()
    }

    // MARK: - Outgoing & Incoming Mesh Pipeline

    private func routeOutgoing(conversation: Conversation, wireID: String, payload: String) {
        if conversation.kind == .channel {
            let sub = channelStore.channels().first { $0.name.lowercased() == conversation.name.lowercased() }
                ?? ChannelSubscription(name: (try? ChannelCodec.normalizeName(conversation.name)) ?? "#general", passphrase: conversation.channelPassphrase ?? "")
            guard let signingKey = try? identity.signingKey() else {
                updateMessageStatus(wireId: wireID, status: "Failed: signing key missing")
                return
            }
            let basePacket = MessagePacket(
                messageId: wireID,
                sourceId: localNodeID(),
                sourceName: localProfileName(),
                destinationId: ChannelCodec.broadcastDestination,
                destinationName: sub.isProtected ? "" : sub.name,
                payload: payload,
                ttl: 5,
                routeHistory: [localNodeID()]
            )
            do {
                let sealed = try ChannelCodec.seal(basePacket, subscription: sub, signingKey: signingKey)
                let count = aodv?.broadcast(sealed) ?? 0
                updateMessageStatus(wireId: wireID, status: count > 0 ? "Broadcast (\(count) peer\(count == 1 ? "" : "s"))" : "Queued (no connected peers)")
            } catch {
                updateMessageStatus(wireId: wireID, status: "Failed: \(error.localizedDescription)")
            }
            return
        }

        if conversation.kind == .group, let gid = conversation.groupID,
           let chat = groupStore.chats().first(where: { $0.id == gid }) {
            if isGroupReadOnly(gid) {
                updateMessageStatus(wireId: wireID, status: "Failed: you are no longer in this group")
                return
            }
            let ownExit = groupStore.exit(gid, member: localNodeID())
            let ctx = GroupContext(
                chat: chat,
                messageId: UUID().uuidString.lowercased(),
                kind: "message",
                exitCount: ownExit.count,
                exitToken: ownExit.token
            )
            let recipients = chat.members.filter { $0.profile.card.id != localNodeID() }
            guard !recipients.isEmpty else {
                updateMessageStatus(wireId: wireID, status: "No other members")
                return
            }
            groupFanoutStates[wireID] = GroupFanoutState(total: recipients.count)
            updateMessageStatus(wireId: wireID, status: "Sending to group")
            for sp in recipients {
                let childId = "\(wireID)-\(sp.profile.card.id.prefix(6))"
                fanoutChildToParent[childId] = wireID
                sendEncryptedUnicast(to: sp.profile.card.id, name: sp.profile.card.name, messageId: childId, payload: payload, group: ctx)
            }
            return
        }

        if let peerId = conversation.peerID {
            sendEncryptedUnicast(to: peerId, name: conversation.name, messageId: wireID, payload: payload, group: nil)
        } else {
            updateMessageStatus(wireId: wireID, status: "Local only (unpaired contact)")
        }
    }

    private func sendEncryptedUnicast(to peerId: String, name: String, messageId: String, payload: String, group: GroupContext?) {
        guard let recipientCard = identity.participant(peerId),
              let wrapPub = recipientCard.wrappingPublicKey(),
              let signingKey = try? identity.signingKey() else {
            updateMessageStatus(wireId: messageId, status: "Failed: peer key unavailable (pair via QR or connect)")
            return
        }
        let plainPacket = MessagePacket(
            messageId: messageId,
            sourceId: localNodeID(),
            sourceName: localProfileName(),
            destinationId: peerId,
            destinationName: name,
            payload: payload,
            ttl: 5,
            routeHistory: [localNodeID()],
            group: group
        )
        do {
            let sealed = try EndToEndCrypto.seal(plainPacket, signingKey: signingKey, recipientKey: wrapPub)
            aodv?.send(sealed)
        } catch {
            updateMessageStatus(wireId: messageId, status: "Failed: E2E seal error")
        }
    }

    private func consumeAck(sourceId: String, messageId: String, nowMs: Int64) -> Bool {
        consumedAcks = consumedAcks.filter { $0.value > nowMs }
        let key = "\(sourceId.count):\(sourceId)\(messageId)"
        if consumedAcks[key] != nil { return false }
        if consumedAcks.count >= 2048, let first = consumedAcks.keys.first {
            consumedAcks.removeValue(forKey: first)
        }
        consumedAcks[key] = nowMs + MeshProtocol.e2eLifetimeMs + 30_000
        return true
    }

    /// Pre-AODV security gate matching Android MeshRepository.handleIncomingPacket:
    /// validates routeHistory, ANNOUNCE profiles, channel broadcast signatures before flooding,
    /// and decrypts/verifies E2E unicast packets & ACKs (with replay protection).
    private func handleTransportPacket(_ packet: MessagePacket, from fromId: String) {
        guard identity.linkCard(fromId) != nil, let engine = aodv else { return }
        let localId = localNodeID()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)

        do {
            if packet.control == nil {
                guard packet.routeHistory.first == packet.sourceId,
                      packet.routeHistory.last == fromId,
                      packet.routeHistory.count == packet.hopCount + 1,
                      Set(packet.routeHistory).count == packet.routeHistory.count else {
                    throw NSError(domain: "Security", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid routeHistory invariant"])
                }
            }

            if let ann = packet.control, ann.kind == "ANNOUNCE", ann.origin != localId {
                if let profileStr = ann.profile {
                    let signed = try SignedProfile.parse(profileStr)
                    guard signed.profile.card.id == ann.origin, let localCard = ownPeerCard() else {
                        throw NSError(domain: "Security", code: 2, userInfo: [NSLocalizedDescriptionKey: "ANNOUNCE profile mismatch"])
                    }
                    _ = try identity.learn(signed, local: localCard)
                    refreshSecurityState()
                } else {
                    guard identity.linkCard(ann.origin) != nil else {
                        throw NSError(domain: "Security", code: 3, userInfo: [NSLocalizedDescriptionKey: "Unknown ANNOUNCE origin"])
                    }
                }
            }

            let isChannelBroadcast = packet.control == nil && packet.destinationId == ChannelCodec.broadcastDestination && packet.channel != nil
            if isChannelBroadcast && packet.sourceId != localId {
                if let spStr = packet.senderProfile, let localCard = ownPeerCard() {
                    let signed = try SignedProfile.parse(spStr)
                    guard signed.profile.card.id == packet.sourceId else {
                        throw NSError(domain: "Security", code: 4, userInfo: [NSLocalizedDescriptionKey: "Channel senderProfile mismatch"])
                    }
                    _ = try identity.learn(signed, local: localCard)
                    refreshSecurityState()
                }
                guard let senderCard = identity.linkCard(packet.sourceId),
                      let senderPub = senderCard.signingPublicKey(),
                      ChannelCodec.verifyWireSignature(packet, senderKey: senderPub, nowMs: nowMs) else {
                    throw NSError(domain: "Security", code: 5, userInfo: [NSLocalizedDescriptionKey: "Invalid channel broadcast signature"])
                }
            }

            var incoming = packet
            if packet.control == nil && packet.destinationId == localId {
                if let spStr = packet.senderProfile, let localCard = ownPeerCard() {
                    let signed = try SignedProfile.parse(spStr)
                    guard signed.profile.card.id == packet.sourceId else {
                        throw NSError(domain: "Security", code: 6, userInfo: [NSLocalizedDescriptionKey: "Packet senderProfile mismatch"])
                    }
                    _ = try identity.learn(signed, local: localCard)
                    refreshSecurityState()
                }
                guard let senderCard = identity.linkCard(packet.sourceId),
                      let senderPub = senderCard.signingPublicKey() else {
                    throw NSError(domain: "Security", code: 7, userInfo: [NSLocalizedDescriptionKey: "Unknown sender key"])
                }
                let privWrap = try identity.decryptingKey()
                var opened = try EndToEndCrypto.open(packet, recipientKey: privWrap, senderKey: senderPub, nowMs: nowMs)
                if packet.ackFor != nil {
                    guard consumeAck(sourceId: packet.sourceId, messageId: packet.messageId, nowMs: nowMs) else {
                        throw NSError(domain: "Security", code: 8, userInfo: [NSLocalizedDescriptionKey: "Replayed ACK"])
                    }
                }
                opened.senderProfile = nil
                incoming = opened
            }

            engine.receive(incoming, from: fromId)
            activeRoutes = engine.snapshot()
        } catch {
            transport?.emitLog("SECURITY", "Rejected inbound packet from \(fromId.prefix(8)): \(error.localizedDescription)", .warning)
        }
    }

    private func handleLearnedPeer(id: String, name: String, profileJson: String?) {
        if let profileJson, let local = ownPeerCard(),
           let sp = try? SignedProfile.parse(profileJson) {
            _ = try? identity.learn(sp, local: local)
            refreshSecurityState()
        }
    }

    private func handleAodvDelivered(_ packet: MessagePacket) {
        if deletedWireIDs.contains(packet.messageId) { return }
        guard !identity.blocked().contains(packet.sourceId) else { return }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)

        // Channel broadcast (wire signature already verified in handleTransportPacket)
        if packet.destinationId == ChannelCodec.broadcastDestination, packet.channel != nil {
            guard let senderCard = identity.linkCard(packet.sourceId),
                  let senderPub = senderCard.signingPublicKey(),
                  let (sub, opened) = try? ChannelCodec.open(packet, subscriptions: channelStore.channels(), senderKey: senderPub, nowMs: nowMs) else {
                return
            }
            appendIncoming(
                kind: .channel,
                convoKey: sub.name,
                displayName: sub.name,
                senderName: opened.sourceName,
                senderId: opened.sourceId,
                wireID: opened.messageId,
                payload: opened.payload,
                groupID: nil
            )
            return
        }

        // Unicast / Group E2E packet (already opened and verified in handleTransportPacket)
        guard let senderCard = identity.participant(packet.sourceId) else {
            return
        }

        // Read receipt?
        if let receipt = ReadReceipt.parse(packet.payload) {
            for wid in receipt.ids {
                markMessageRead(wireId: wid)
            }
            return
        }

        // Group message?
        if let grp = packet.group {
            guard !deletedWireIDs.contains(grp.messageId) else { return }
            guard groupStore.canReceive(grp, sender: packet.sourceId, blocked: identity.blocked()) else { return }
            do {
                try groupStore.remember(grp.chat)
            } catch {
                transport?.emitLog("SECURITY", "Rejected invalid group state update: \(error.localizedDescription)", .warning)
                return
            }
            groupStore.applyEvent(grp, sender: packet.sourceId)
            refreshSecurityState()
            appendIncoming(
                kind: .group,
                convoKey: grp.chat.id,
                displayName: grp.chat.name,
                senderName: packet.sourceName.isEmpty ? senderCard.name : packet.sourceName,
                senderId: packet.sourceId,
                wireID: grp.messageId,
                payload: packet.payload,
                groupID: grp.chat.id
            )
            return
        }

        // 1:1 Direct message
        appendIncoming(
            kind: .chat,
            convoKey: packet.sourceId,
            displayName: packet.sourceName.isEmpty ? senderCard.name : packet.sourceName,
            senderName: packet.sourceName.isEmpty ? senderCard.name : packet.sourceName,
            senderId: packet.sourceId,
            wireID: packet.messageId,
            payload: packet.payload,
            groupID: nil
        )
    }

    private func appendIncoming(kind: ConversationKind, convoKey: String, displayName: String, senderName: String, senderId: String, wireID: String, payload: String, groupID: String?) {
        if conversations.contains(where: { $0.messages.contains(where: { $0.wireID == wireID }) }) { return }
        let idx: Int
        if kind == .channel {
            if let existing = conversations.firstIndex(where: { $0.kind == .channel && $0.name.lowercased() == convoKey.lowercased() }) {
                idx = existing
            } else {
                conversations.append(Conversation(name: displayName, kind: .channel, messages: []))
                idx = conversations.count - 1
            }
        } else if kind == .group, let groupID {
            if let existing = conversations.firstIndex(where: { $0.groupID == groupID }) {
                idx = existing
                conversations[idx].name = displayName
                if let g = groupStore.chats().first(where: { $0.id == groupID }) {
                    conversations[idx].members = g.members.map { GroupMember(name: $0.profile.card.name, nodeId: $0.profile.card.id) }
                }
            } else {
                let members = groupStore.chats().first(where: { $0.id == groupID })?.members.map {
                    GroupMember(name: $0.profile.card.name, nodeId: $0.profile.card.id)
                } ?? []
                conversations.append(Conversation(name: displayName, kind: .group, messages: [], members: members, groupID: groupID))
                idx = conversations.count - 1
            }
        } else if let existing = conversations.firstIndex(where: { $0.kind == .chat && $0.peerID == convoKey }) {
            idx = existing
            conversations[idx].name = displayName
        } else {
            conversations.append(Conversation(name: displayName, kind: .chat, messages: [], peerID: convoKey))
            idx = conversations.count - 1
        }

        var msg = DemoMessage(text: payload, outgoing: false, senderName: senderName, senderId: senderId, wireID: wireID)
        if let pin = LocationPin.parse(payload) {
            msg.location = DemoLocation.from(pin)
            msg.text = pin.label.isEmpty ? pin.shortCoordinates() : pin.label
        }
        conversations[idx].messages.append(msg)

        let isActivelyReading = (activeConversationID == conversations[idx].id)
        if !isActivelyReading {
            conversations[idx].unreadCount = conversations[idx].unread + 1
            scheduleIncomingNotification(title: kind == .chat ? displayName : "\(displayName) · \(senderName)", body: msg.text)
        } else if kind == .chat {
            sendReadReceipts(for: conversations[idx].id)
        }
    }

    private func updateMessageStatus(wireId: String, status: String) {
        if let parentId = fanoutChildToParent[wireId], var state = groupFanoutStates[parentId] {
            if status.hasPrefix("Delivered") {
                state.delivered.insert(wireId)
                state.failed.remove(wireId)
            } else if status.hasPrefix("Failed") {
                state.failed.insert(wireId)
            }
            groupFanoutStates[parentId] = state
            let aggregated: String
            if state.delivered.count == state.total {
                aggregated = "Delivered"
            } else if !state.delivered.isEmpty {
                aggregated = "Delivered (\(state.delivered.count)/\(state.total))"
            } else if state.failed.count == state.total {
                aggregated = status
            } else if status.hasPrefix("Sending") {
                aggregated = "Sending to group"
            } else {
                return
            }
            applyDirectMessageStatus(wireId: parentId, status: aggregated)
            return
        }
        applyDirectMessageStatus(wireId: wireId, status: status)
    }

    private func applyDirectMessageStatus(wireId: String, status: String) {
        for ci in conversations.indices {
            if let mi = conversations[ci].messages.firstIndex(where: { $0.wireID == wireId && $0.outgoing }) {
                if conversations[ci].messages[mi].readStatus == .read && !status.hasPrefix("Read") { return }
                conversations[ci].messages[mi].deliveryLabel = status
                if status.hasPrefix("Delivered") {
                    conversations[ci].messages[mi].readStatus = .delivered
                } else if status.hasPrefix("Failed") {
                    conversations[ci].messages[mi].readStatus = .failed
                } else if status.hasPrefix("Sending") || status.hasPrefix("Broadcast") {
                    conversations[ci].messages[mi].readStatus = .sent
                }
                return
            }
        }
    }

    private func markMessageRead(wireId: String) {
        for ci in conversations.indices {
            if let mi = conversations[ci].messages.firstIndex(where: { $0.wireID == wireId && $0.outgoing }) {
                conversations[ci].messages[mi].readStatus = .read
                conversations[ci].messages[mi].deliveryLabel = "Read"
            }
        }
    }

    private func scheduleIncomingNotification(title: String, body: String) {
        guard UserDefaults.standard.bool(forKey: "notificationsEnabled") else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        if UserDefaults.standard.object(forKey: "notificationSound") as? Bool ?? true {
            content.sound = .default
        }
        let request = UNNotificationRequest(identifier: "meshlink-\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }

    // MARK: - Local CRUD (compatible with existing UI)

    func add(_ name: String, kind: ConversationKind) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        if kind == .channel {
            try? joinChannel(rawName: clean, passphrase: "")
            return
        }
        conversations.append(Conversation(name: clean, kind: kind, messages: [], members: kind == .group ? [] : nil))
    }

    func deleteMessage(_ messageID: UUID, from conversationID: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == conversationID }) else { return }
        if let wid = conversations[index].messages.first(where: { $0.id == messageID })?.wireID {
            deletedWireIDs.insert(wid)
            journalVault.put(Self.deletedKey, CanonicalJson.encodeString(Array(deletedWireIDs)))
        }
        conversations[index].messages.removeAll { $0.id == messageID }
    }

    func addMember(_ name: String, to groupID: UUID) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let index = conversations.firstIndex(where: { $0.id == groupID && $0.kind == .group }) else { return }
        var members = conversations[index].members ?? []
        guard !members.contains(where: { $0.name.localizedCaseInsensitiveCompare(clean) == .orderedSame }) else { return }
        members.append(GroupMember(name: clean))
        conversations[index].members = members
    }

    func removeMember(_ memberID: UUID, from groupID: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == groupID && $0.kind == .group }) else { return }
        conversations[index].members?.removeAll { $0.id == memberID }
    }

    func simulateReadReceipt(for messageID: UUID, in conversationID: UUID) {
        guard let ci = conversations.firstIndex(where: { $0.id == conversationID }),
              let mi = conversations[ci].messages.firstIndex(where: { $0.id == messageID && $0.outgoing }) else { return }
        conversations[ci].messages[mi].readStatus = .read
        conversations[ci].messages[mi].deliveryLabel = "Read"
    }

    func setPinned(_ pinned: Bool, for id: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        conversations[index].pinned = pinned
    }

    func setUnread(_ unread: Bool, for id: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        let count = unread ? max(1, conversations[index].unread) : 0
        guard conversations[index].unread != count else { return }
        conversations[index].unreadCount = count
    }

    func updateChannel(_ id: UUID, name: String, description: String) throws {
        guard let index = conversations.firstIndex(where: { $0.id == id && $0.kind == .channel }) else { return }
        let normalized = try ChannelCodec.normalizeName(name)
        let oldName = conversations[index].name
        let passphrase = conversations[index].channelPassphrase ?? ""
        if oldName.lowercased() != normalized.lowercased() {
            channelStore.leave(name: oldName)
            _ = try channelStore.join(rawName: normalized, passphrase: passphrase)
            refreshSecurityState()
        }
        conversations[index].name = normalized
        conversations[index].channelDescription = description.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func deleteChannel(_ id: UUID) {
        leaveChannel(id)
    }

    func dismissPersistenceError() { persistenceError = nil }

    // MARK: - Encrypted Persistence (AES-256-GCM vault + legacy JSON migration)

    private func loadHistory() {
        if let rawDel = journalVault.get(Self.deletedKey),
           let list = try? JSONDecoder().decode([String].self, from: Data(rawDel.utf8)) {
            deletedWireIDs = Set(list)
        }
        if let encJson = journalVault.get(Self.historyKey),
           let decoded = try? JSONDecoder().decode([Conversation].self, from: Data(encJson.utf8)) {
            conversations = decoded
            return
        }
        // Migrate legacy plaintext prototype-conversations.json if present
        if let dir = try? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: false) {
            let legacyURL = dir.appendingPathComponent("prototype-conversations.json")
            if let data = try? Data(contentsOf: legacyURL),
               let decoded = try? JSONDecoder().decode([Conversation].self, from: data) {
                conversations = decoded
                save()
                return
            }
        }
        conversations = []
    }

    private func seedDefaultChannels() {
        for name in ChannelCodec.suggestedChannels {
            if !conversations.contains(where: { $0.kind == .channel && $0.name.lowercased() == name }) {
                _ = try? channelStore.join(rawName: name, passphrase: "")
                conversations.append(Conversation(
                    name: name,
                    kind: .channel,
                    messages: [],
                    channelDescription: "Open local broadcast channel"
                ))
            }
        }
        refreshSecurityState()
    }

    private func save() {
        guard isBootstrapped else { return }
        journalVault.put(Self.historyKey, CanonicalJson.encodeString(conversations))
    }
}
