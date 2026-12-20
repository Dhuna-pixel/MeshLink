import SwiftUI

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

    var isPinned: Bool { pinned ?? false }
    var unread: Int { max(0, unreadCount ?? 0) }
}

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

    func send(_ text: String, to id: UUID) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        conversations[index].messages.append(DemoMessage(text: clean, outgoing: true, readStatus: .sent))
    }

    func addLocation(_ location: DemoLocation, to id: UUID) {
        guard location.isValid, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        conversations[index].messages.append(
            DemoMessage(text: location.label, outgoing: true, location: location, readStatus: .sent)
        )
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
