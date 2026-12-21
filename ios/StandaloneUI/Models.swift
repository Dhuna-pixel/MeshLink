import SwiftUI
import UserNotifications

enum ConversationKind: String, CaseIterable, Codable {
    case chat = "Chats"
    case group = "Groups"
    case channel = "Channels"
}

enum DemoReadStatus: String, Codable {
    case sent
    case read
}

struct DemoMessage: Identifiable, Codable {
    var id = UUID()
    var text: String
    var outgoing: Bool
    var timestamp: Date = .now
    var location: DemoLocation? = nil
    var readStatus: DemoReadStatus? = nil
    var wireID: String? = nil
    var receiptSent: Bool? = nil
}

struct DemoLocation: Identifiable, Codable {
    var id = UUID()
    var label: String
    var latitude: Double
    var longitude: Double

    var isValid: Bool {
        latitude.isFinite && longitude.isFinite &&
        (-90...90).contains(latitude) && (-180...180).contains(longitude)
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

struct GroupMember: Identifiable, Codable {
    var id = UUID()
    var name: String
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
    var peerID: String? = nil

    var isPinned: Bool { pinned ?? false }
    var unread: Int { max(0, unreadCount ?? 0) }
}

@MainActor
final class DemoStore: ObservableObject {
    @Published private(set) var persistenceError: String?
    @Published var conversations: [Conversation] {
        didSet { save() }
    }
    private var storageURL: URL?
    private var canSave = true

    init() {
        conversations = Self.sampleConversations()
        do {
            let directory = try FileManager.default.url(for: .applicationSupportDirectory,
                                                        in: .userDomainMask,
                                                        appropriateFor: nil, create: true)
            let url = directory.appendingPathComponent("prototype-conversations.json")
            storageURL = url
            if FileManager.default.fileExists(atPath: url.path) {
                let data = try Data(contentsOf: url)
                conversations = try JSONDecoder().decode([Conversation].self, from: data)
                var migrated = false
                for index in conversations.indices where conversations[index].kind == .group && conversations[index].members == nil {
                    conversations[index].members = conversations[index].name == "Trail Team" ? Self.sampleMembers() : []
                    migrated = true
                }
                if migrated { save() }
            }
        } catch {
            // Keep an unreadable existing file intact until it can be investigated.
            canSave = false
            persistenceError = "Could not load local conversations. Existing data will be left untouched."
        }
    }

    private func save() {
        guard canSave, let storageURL else { return }
        do {
            let data = try JSONEncoder().encode(conversations)
            try data.write(to: storageURL, options: .atomic)
        } catch {
            persistenceError = "Could not save local conversations. Please try again."
        }
    }

    func dismissPersistenceError() {
        persistenceError = nil
    }

    private static func sampleConversations() -> [Conversation] { [
        Conversation(name: "Alex", kind: .chat, messages: [
            DemoMessage(text: "Hey, are you there?", outgoing: false)
        ], profileStatus: "Out on the trail"),
        Conversation(name: "Sam", kind: .chat, messages: [
            DemoMessage(text: "See you tomorrow!", outgoing: false)
        ], profileStatus: "See you on campus"),
        Conversation(name: "Trail Team", kind: .group, messages: [
            DemoMessage(text: "Meet at the entrance.", outgoing: false)
        ], members: sampleMembers()),
        Conversation(name: "Campus", kind: .channel, messages: [
            DemoMessage(text: "Good morning!", outgoing: false)
        ])
    ] }

    private static func sampleMembers() -> [GroupMember] {
        [GroupMember(name: "Alex"), GroupMember(name: "Sam")]
    }

    var onSendPacket: ((@MainActor (MeshPacket) -> Void))?

    func localNodeID() -> String {
        let key = "localNodeID"
        if let existing = UserDefaults.standard.string(forKey: key), !existing.isEmpty {
            return existing
        }
        let created = UUID().uuidString
        UserDefaults.standard.set(created, forKey: key)
        return created
    }

    private func localProfileName() -> String {
        let saved = UserDefaults.standard.string(forKey: "profileName")?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return saved.isEmpty ? "iPhone" : saved
    }

    func openConversation(with peer: ConnectedPeer) -> UUID {
        if let existing = conversations.firstIndex(where: { $0.peerID == peer.id }) {
            conversations[existing].name = peer.displayName
            if !peer.status.isEmpty { conversations[existing].profileStatus = peer.status }
            return conversations[existing].id
        }
        let conversation = Conversation(
            name: peer.displayName,
            kind: .chat,
            messages: [],
            profileStatus: peer.status,
            peerID: peer.id
        )
        conversations.append(conversation)
        return conversation.id
    }

    func receive(_ packet: MeshPacket) {
        if packet.kind == .readReceipt {
            for ci in conversations.indices {
                if let mi = conversations[ci].messages.firstIndex(where: { $0.wireID == packet.payload && $0.outgoing }) {
                    conversations[ci].messages[mi].readStatus = .read
                }
            }
            return
        }

        // Ignore duplicate deliveries already stored locally.
        if conversations.contains(where: { convo in convo.messages.contains(where: { $0.wireID == packet.messageId }) }) {
            return
        }

        let index: Int
        if packet.kind == .channel {
            if let existing = conversations.firstIndex(where: {
                $0.kind == .channel &&
                $0.name.caseInsensitiveCompare(packet.destinationName) == .orderedSame
            }) {
                index = existing
            } else {
                conversations.append(Conversation(name: packet.destinationName, kind: .channel, messages: []))
                index = conversations.count - 1
            }
        } else if let existing = conversations.firstIndex(where: { $0.peerID == packet.sourceId }) {
            index = existing
            conversations[index].name = packet.sourceName
        } else {
            conversations.append(Conversation(
                name: packet.sourceName,
                kind: .chat,
                messages: [],
                peerID: packet.sourceId
            ))
            index = conversations.count - 1
        }

        var message = DemoMessage(text: packet.payload, outgoing: false, wireID: packet.messageId)
        if packet.kind == .location,
           let data = packet.payload.data(using: .utf8),
           let location = try? JSONDecoder().decode(DemoLocation.self, from: data),
           location.isValid {
            message.text = location.label
            message.location = location
        }

        conversations[index].messages.append(message)
        conversations[index].unreadCount = conversations[index].unread + 1
        scheduleIncomingNotification(title: packet.sourceName, body: message.text)
    }

    func sendReadReceipts(for conversationID: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == conversationID }),
              conversations[index].kind == .chat,
              let peerID = conversations[index].peerID else { return }

        let targetName = conversations[index].name
        for mi in conversations[index].messages.indices {
            let msg = conversations[index].messages[mi]
            guard !msg.outgoing, msg.receiptSent != true, let wireID = msg.wireID else { continue }
            conversations[index].messages[mi].receiptSent = true
            let receipt = MeshPacket.make(
                sourceId: localNodeID(),
                sourceName: localProfileName(),
                destinationId: peerID,
                destinationName: targetName,
                kind: .readReceipt,
                payload: wireID
            )
            onSendPacket?(receipt)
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

    func send(_ text: String, to id: UUID) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        let wireID = UUID().uuidString
        conversations[index].messages.append(
            DemoMessage(text: clean, outgoing: true, readStatus: .sent, wireID: wireID)
        )
        dispatchPacket(for: conversations[index], wireID: wireID, kind: .text, payload: clean)
    }

    func addLocation(_ location: DemoLocation, to id: UUID) {
        guard location.isValid, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        let wireID = UUID().uuidString
        conversations[index].messages.append(
            DemoMessage(text: location.label, outgoing: true, location: location, readStatus: .sent, wireID: wireID)
        )
        if let encoded = try? JSONEncoder().encode(location),
           let json = String(data: encoded, encoding: .utf8) {
            dispatchPacket(for: conversations[index], wireID: wireID, kind: .location, payload: json)
        }
    }

    private func dispatchPacket(for conversation: Conversation, wireID: String, kind: WirePacketKind, payload: String) {
        let destinationId: String
        let packetKind: WirePacketKind
        if conversation.kind == .channel {
            destinationId = "BROADCAST"
            packetKind = .channel
        } else if let peerID = conversation.peerID {
            destinationId = peerID
            packetKind = kind
        } else {
            return
        }

        let packet = MeshPacket.make(
            messageId: wireID,
            sourceId: localNodeID(),
            sourceName: localProfileName(),
            destinationId: destinationId,
            destinationName: conversation.name,
            kind: packetKind,
            payload: payload
        )
        onSendPacket?(packet)
    }

    func add(_ name: String, kind: ConversationKind) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        conversations.append(Conversation(name: clean, kind: kind, messages: [],
                                          members: kind == .group ? [] : nil))
    }

    func deleteMessage(_ messageID: UUID, from conversationID: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == conversationID }) else { return }
        conversations[index].messages.removeAll { $0.id == messageID }
    }

    func addMember(_ name: String, to groupID: UUID) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty,
              let index = conversations.firstIndex(where: { $0.id == groupID && $0.kind == .group }) else { return }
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
        guard let conversationIndex = conversations.firstIndex(where: { $0.id == conversationID }),
              let messageIndex = conversations[conversationIndex].messages.firstIndex(where: { $0.id == messageID && $0.outgoing })
        else { return }
        conversations[conversationIndex].messages[messageIndex].readStatus = .read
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

    func updateChannel(_ id: UUID, name: String, description: String) {
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanName.isEmpty,
              let index = conversations.firstIndex(where: { $0.id == id && $0.kind == .channel }) else { return }
        var channel = conversations[index]
        channel.name = cleanName
        channel.channelDescription = description.trimmingCharacters(in: .whitespacesAndNewlines)
        conversations[index] = channel
    }

    func deleteChannel(_ id: UUID) {
        conversations.removeAll { $0.id == id && $0.kind == .channel }
    }
}
