import SwiftUI

enum ConversationKind: String, CaseIterable {
    case chat = "Chats"
    case group = "Groups"
    case channel = "Channels"
}

struct DemoMessage: Identifiable {
    let id = UUID()
    var text: String
    var outgoing: Bool
    var timestamp: Date = .now
}

struct MessageSearchResult: Identifiable {
    let id: UUID
    let conversationID: UUID
    let conversationName: String
    let kind: ConversationKind
    let text: String
    let timestamp: Date
}

struct Conversation: Identifiable {
    let id = UUID()
    var name: String
    var kind: ConversationKind
    var messages: [DemoMessage]
    var profileStatus: String = ""
}

final class DemoStore: ObservableObject {
    @Published var conversations: [Conversation] = [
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
    ]

    func send(_ text: String, to id: UUID) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let index = conversations.firstIndex(where: { $0.id == id }) else { return }
        conversations[index].messages.append(DemoMessage(text: clean, outgoing: true))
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
