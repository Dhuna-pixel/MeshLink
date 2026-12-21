import Foundation
import Security

// MARK: - GroupChat / GroupContext / GroupStore (matches Android GroupChat.kt)

struct GroupChat: Codable, Equatable, Identifiable {
    static let maxMembers = 8

    let id: String
    let name: String
    let creator: String
    var members: [SignedProfile]
    var signature: String = ""
    var version: Int = 1

    func canonicalJson(includeSignature: Bool = true) -> String {
        let membersJson = "[" + members.map { $0.canonicalJson() }.joined(separator: ",") + "]"
        var parts = [
            "\"id\":\(CanonicalJson.quote(id))",
            "\"name\":\(CanonicalJson.quote(name))",
            "\"creator\":\(CanonicalJson.quote(creator))",
            "\"members\":\(membersJson)"
        ]
        // Match Kotlin kotlinx.serialization default encodeDefaults=false
        if includeSignature && !signature.isEmpty {
            parts.append("\"signature\":\(CanonicalJson.quote(signature))")
        }
        if version != 1 {
            parts.append("\"version\":\(version)")
        }
        return "{" + parts.joined(separator: ",") + "}"
    }

    private func signingBytes() -> Data {
        Data(("MeshLink/Group/1\n" + canonicalJson(includeSignature: false)).utf8)
    }

    func sign(with key: SecKey) throws -> GroupChat {
        var error: Unmanaged<CFError>?
        guard let sig = SecKeyCreateSignature(key, .ecdsaSignatureMessageX962SHA256, signingBytes() as CFData, &error) as Data? else {
            throw error?.takeRetainedValue() ?? NSError(domain: "GroupChat", code: 1, userInfo: [NSLocalizedDescriptionKey: "Group sign failed"])
        }
        var copy = self
        copy.signature = sig.b64
        return copy
    }

    func withRoster(_ newMembers: [SignedProfile], key: SecKey) throws -> GroupChat {
        var next = self
        next.members = newMembers
        next.version = version + 1
        next.signature = ""
        let signed = try next.sign(with: key)
        try signed.verify()
        return signed
    }

    func member(_ memberId: String) -> PeerCard? {
        members.first { $0.profile.card.id == memberId }?.profile.card
    }

    func verify() throws {
        guard version >= 1,
              UUID(uuidString: id)?.uuidString.lowercased() == id.lowercased(),
              !name.trimmingCharacters(in: .whitespaces).isEmpty,
              name.count <= 64 else {
            throw NSError(domain: "GroupChat", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid group metadata"])
        }
        let minMembers = version == 1 ? 2 : 1
        let ids = members.map { $0.profile.card.id }
        guard (minMembers...Self.maxMembers).contains(members.count),
              Set(ids).count == ids.count else {
            throw NSError(domain: "GroupChat", code: 3, userInfo: [NSLocalizedDescriptionKey: "Invalid group member count"])
        }
        guard canonicalJson().utf8.count <= 12_000 else {
            throw NSError(domain: "GroupChat", code: 4, userInfo: [NSLocalizedDescriptionKey: "Group profiles too large"])
        }
        for sp in members {
            try sp.profile.verify(signature: sp.signature)
        }
        guard let owner = member(creator),
              let ownerKey = owner.signingPublicKey(),
              let sigBytes = Data(b64: signature),
              SecKeyVerifySignature(ownerKey, .ecdsaSignatureMessageX962SHA256, signingBytes() as CFData, sigBytes as CFData, nil) else {
            throw NSError(domain: "GroupChat", code: 5, userInfo: [NSLocalizedDescriptionKey: "Invalid group signature"])
        }
    }

    init(id: String, name: String, creator: String, members: [SignedProfile], signature: String = "", version: Int = 1) {
        self.id = id
        self.name = name
        self.creator = creator
        self.members = members
        self.signature = signature
        self.version = version
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        creator = try c.decode(String.self, forKey: .creator)
        members = try c.decode([SignedProfile].self, forKey: .members)
        signature = try c.decodeIfPresent(String.self, forKey: .signature) ?? ""
        version = try c.decodeIfPresent(Int.self, forKey: .version) ?? 1
    }

    private enum CodingKeys: String, CodingKey {
        case id, name, creator, members, signature, version
    }
}

struct GroupContext: Codable, Equatable {
    var chat: GroupChat
    var messageId: String
    var kind: String = "message"
    var exitCount: Int = 0
    var exitToken: String = ""

    func verify(sender: String, recipient: String) throws {
        guard UUID(uuidString: messageId) != nil,
              ["message", "created", "exit", "invite", "joined", "roster_update", "removed"].contains(kind),
              sender != recipient else {
            throw NSError(domain: "GroupContext", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid group context"])
        }
        if ["exit", "invite", "joined"].contains(kind) || (kind == "message" && exitCount > 0) {
            guard (1...3).contains(exitCount), UUID(uuidString: exitToken) != nil, (kind == "exit" || exitCount < 3) else {
                throw NSError(domain: "GroupContext", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid exit token"])
            }
        } else {
            guard exitCount == 0, exitToken.isEmpty else {
                throw NSError(domain: "GroupContext", code: 3, userInfo: [NSLocalizedDescriptionKey: "Unexpected exit metadata"])
            }
        }
        try chat.verify()
        switch kind {
        case "removed":
            guard sender == chat.creator, chat.version > 1, chat.member(recipient) == nil else {
                throw NSError(domain: "GroupContext", code: 4, userInfo: [NSLocalizedDescriptionKey: "Invalid removal context"])
            }
        case "roster_update":
            guard sender == chat.creator, chat.version > 1, chat.member(recipient) != nil else {
                throw NSError(domain: "GroupContext", code: 5, userInfo: [NSLocalizedDescriptionKey: "Invalid roster update"])
            }
        default:
            guard chat.member(sender) != nil, chat.member(recipient) != nil, (kind != "created" || sender == chat.creator) else {
                throw NSError(domain: "GroupContext", code: 6, userInfo: [NSLocalizedDescriptionKey: "Sender/recipient not in group"])
            }
        }
    }

    init(chat: GroupChat, messageId: String, kind: String = "message", exitCount: Int = 0, exitToken: String = "") {
        self.chat = chat
        self.messageId = messageId
        self.kind = kind
        self.exitCount = exitCount
        self.exitToken = exitToken
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        chat = try c.decode(GroupChat.self, forKey: .chat)
        messageId = try c.decode(String.self, forKey: .messageId)
        kind = try c.decodeIfPresent(String.self, forKey: .kind) ?? "message"
        exitCount = try c.decodeIfPresent(Int.self, forKey: .exitCount) ?? 0
        exitToken = try c.decodeIfPresent(String.self, forKey: .exitToken) ?? ""
    }

    private enum CodingKeys: String, CodingKey {
        case chat, messageId, kind, exitCount, exitToken
    }
}

struct GroupBody: Codable, Equatable {
    let context: GroupContext
    let text: String
}

struct GroupExit: Codable, Equatable {
    var count: Int = 0
    var token: String = ""
    var left: Bool = false
}

private struct SavedGroups: Codable {
    var chats: [GroupChat] = []
    var left: Set<String> = []
    var exits: [String: [String: GroupExit]] = [:]
    var hidden: Set<String> = []
    var removed: Set<String> = []
}

final class GroupStore {
    private let storage: EncryptedVault
    private let owner: String
    private let lock = NSLock()
    private var state: SavedGroups

    init(storage: EncryptedVault, owner: String) {
        self.storage = storage
        self.owner = owner
        let raw = storage.get(owner) ?? "{}"
        self.state = (try? JSONDecoder().decode(SavedGroups.self, from: Data(raw.utf8))) ?? SavedGroups()
    }

    func chats() -> [GroupChat] { lock.lock(); defer { lock.unlock() }; return state.chats }
    func hidden() -> Set<String> { lock.lock(); defer { lock.unlock() }; return state.hidden }
    func removed() -> Set<String> { lock.lock(); defer { lock.unlock() }; return state.removed }
    func left() -> Set<String> { lock.lock(); defer { lock.unlock() }; return state.left }

    func exit(_ id: String, member: String) -> GroupExit {
        lock.lock(); defer { lock.unlock() }
        return state.exits[id]?[member] ?? GroupExit(count: (member == owner && state.left.contains(id)) ? 1 : 0, left: member == owner && state.left.contains(id))
    }

    func remember(_ chat: GroupChat) throws {
        lock.lock(); defer { lock.unlock() }
        if let idx = state.chats.firstIndex(where: { $0.id == chat.id }) {
            let old = state.chats[idx]
            guard old.creator == chat.creator, chat.version >= old.version else {
                throw NSError(domain: "GroupStore", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid group update"])
            }
            if chat.version == old.version { return }
            state.chats[idx] = chat
            if !chat.members.isEmpty && chat.member(owner) == nil {
                state.removed.insert(chat.id)
            } else {
                state.removed.remove(chat.id)
            }
            save()
            return
        }
        guard state.chats.count < 64 else { return }
        state.chats.append(chat)
        save()
    }

    func canReceive(_ context: GroupContext, sender: String, blocked: Set<String>) -> Bool {
        let id = context.chat.id
        let existing = chats().first { $0.id == id }
        if let existing {
            if existing.creator != context.chat.creator { return false }
            if context.chat.version < existing.version { return false }
            if context.chat.version == existing.version && existing != context.chat { return false }
        }
        if context.kind == "removed" {
            return existing != nil && sender == existing?.creator && context.chat.version > (existing?.version ?? 0) && context.chat.member(owner) == nil
        }
        if context.kind == "roster_update" {
            guard sender == context.chat.creator, context.chat.version > 1, !blocked.contains(sender) else { return false }
            if let existing, context.chat.version <= existing.version { return false }
            let own = exit(id, member: owner)
            return own.count < 3 && !own.left
        }
        if removed().contains(id) { return false }
        if ["created", "invite"].contains(context.kind) && blocked.contains(sender) { return false }
        if existing == nil && (blocked.contains(sender) || blocked.contains(context.chat.creator)) { return false }
        let own = exit(id, member: owner)
        if context.kind == "invite" {
            return (1...2).contains(own.count) && context.exitCount == own.count && context.exitToken == own.token && !blocked.contains(sender)
        }
        if own.left { return false }
        let senderExit = exit(id, member: sender)
        if context.kind == "message" {
            if context.exitCount == 0 { return senderExit.count == 0 && !senderExit.left }
            return (1...2).contains(context.exitCount) && context.exitCount >= senderExit.count && (context.exitCount > senderExit.count || context.exitToken == senderExit.token)
        }
        if context.kind == "joined" { return senderExit.count < 3 }
        return context.kind == "exit" || !senderExit.left
    }

    func applyEvent(_ context: GroupContext, sender: String) {
        let member = context.kind == "invite" ? owner : sender
        let old = exit(context.chat.id, member: member)
        lock.lock(); defer { lock.unlock() }
        switch context.kind {
        case "removed":
            state.removed.insert(context.chat.id)
        case "roster_update":
            if context.chat.member(owner) != nil { state.removed.remove(context.chat.id) }
        case "exit":
            if context.exitCount > old.count {
                setExitLocked(context.chat.id, member: member, value: GroupExit(count: context.exitCount, token: context.exitToken, left: true))
            }
        case "invite":
            if old.count < 3 && old.count == context.exitCount && old.token == context.exitToken {
                setExitLocked(context.chat.id, member: owner, value: GroupExit(count: old.count, token: old.token, left: false))
            }
        case "joined", "message":
            if (1...2).contains(context.exitCount) && context.exitCount >= old.count && (context.exitCount > old.count || context.exitToken == old.token) {
                setExitLocked(context.chat.id, member: member, value: GroupExit(count: context.exitCount, token: context.exitToken, left: false))
            }
        default: break
        }
        save()
    }

    func leave(_ id: String) -> GroupExit {
        lock.lock(); defer { lock.unlock() }
        let old = state.exits[id]?[owner] ?? GroupExit(count: state.left.contains(id) ? 1 : 0, left: state.left.contains(id))
        if old.left { return old }
        let next = GroupExit(count: min(old.count + 1, 3), token: UUID().uuidString.lowercased(), left: true)
        setExitLocked(id, member: owner, value: next)
        save()
        return next
    }

    func hide(_ id: String) { lock.lock(); defer { lock.unlock() }; state.hidden.insert(id); save() }
    func show(_ id: String) { lock.lock(); defer { lock.unlock() }; state.hidden.remove(id); save() }

    private func setExitLocked(_ id: String, member: String, value: GroupExit) {
        var map = state.exits[id] ?? [:]
        map[member] = value
        state.exits[id] = map
        if member == owner {
            if value.left { state.left.insert(id) } else { state.left.remove(id) }
        }
    }

    private func save() {
        storage.put(owner, CanonicalJson.encodeString(state))
    }
}
