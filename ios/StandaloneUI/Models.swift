import SwiftUI

enum ConversationKind: String, CaseIterable, Codable {
    case chat = "Chats"
    case group = "Groups"
    case channel = "Channels"
}

struct DemoMessage: Identifiable, Codable {
    var id = UUID()
    var text: String
    var outgoing: Bool
    var timestamp: Date = .now
    var location: DemoLocation? = nil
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

struct Conversation: Identifiable, Codable {
    var id = UUID()
    var name: String
    var kind: ConversationKind
    var messages: [DemoMessage]
    var profileStatus: String = ""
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
        ]),
        Conversation(name: "Campus", kind: .channel, messages: [
            DemoMessage(text: "Good morning!", outgoing: false)
        ])
    ] }

    func send(_ text: String, to id: UUID) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        conversations[index].messages.append(DemoMessage(text: clean, outgoing: true))
    }

    func addLocation(_ location: DemoLocation, to id: UUID) {
        guard location.isValid, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        conversations[index].messages.append(
            DemoMessage(text: location.label, outgoing: true, location: location)
        )
    }

    func add(_ name: String, kind: ConversationKind) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        conversations.append(Conversation(name: clean, kind: kind, messages: []))
    }

    func deleteMessage(_ messageID: UUID, from conversationID: UUID) {
        guard let index = conversations.firstIndex(where: { $0.id == conversationID }) else { return }
        conversations[index].messages.removeAll { $0.id == messageID }
    }
}
