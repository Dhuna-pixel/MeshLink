import SwiftUI
import MapKit
import CoreLocation
import Speech
import AVFoundation
import UIKit
import UserNotifications

// MARK: - RootView (5 clean tabs: Chats, Groups, Channels, Nearby, Settings)

struct RootView: View {
    @EnvironmentObject private var store: DemoStore
    @EnvironmentObject private var mesh: CoreBluetoothTransport
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("appearance") private var appearance = "System"
    @State private var bluetoothAlertDismissed = false

    var body: some View {
        Group {
            if profileName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                OnboardingView()
            } else {
                TabView {
                    ConversationList(kind: .chat)
                        .tabItem { Label("Chats", systemImage: "bubble.left.and.bubble.right") }
                    ConversationList(kind: .group)
                        .tabItem { Label("Groups", systemImage: "person.3") }
                    ConversationList(kind: .channel)
                        .tabItem { Label("Channels", systemImage: "number") }
                    NearbyView()
                        .tabItem { Label("Nearby", systemImage: "antenna.radiowaves.left.and.right") }
                    PreferencesView()
                        .tabItem { Label("Settings", systemImage: "gearshape") }
                }
            }
        }
        .preferredColorScheme(appearance == "Light" ? .light : appearance == "Dark" ? .dark : nil)
        .onChange(of: mesh.isBluetoothOff) { _, isOff in
            if !isOff { bluetoothAlertDismissed = false }
        }
        .onChange(of: mesh.isRunning) { _, running in
            if running { bluetoothAlertDismissed = false }
        }
        .alert("Bluetooth is turned off", isPresented: Binding(
            get: { mesh.isBluetoothOff && mesh.isRunning && !bluetoothAlertDismissed },
            set: { if !$0 { bluetoothAlertDismissed = true } }
        )) {
            Button("Open Settings") {
                bluetoothAlertDismissed = true
                if let url = URL(string: UIApplication.openSettingsURLString) {
                    UIApplication.shared.open(url)
                }
            }
            Button("OK", role: .cancel) { bluetoothAlertDismissed = true }
        } message: {
            Text("MeshLink needs Bluetooth enabled to discover nearby Android and iOS devices and relay emergency messages.")
        }
        .alert("Local history", isPresented: Binding(
            get: { store.persistenceError != nil },
            set: { if !$0 { store.dismissPersistenceError() } }
        )) {
            Button("OK", role: .cancel) { store.dismissPersistenceError() }
        } message: {
            Text(store.persistenceError ?? "")
        }
    }
}

// MARK: - OnboardingView

struct OnboardingView: View {
    @EnvironmentObject private var store: DemoStore
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("profileStatus") private var profileStatus = ""
    @State private var name = ""
    @State private var status = ""
    @State private var nodeId = ""

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Spacer(minLength: 32)
                Image(systemName: "antenna.radiowaves.left.and.right.circle.fill")
                    .font(.system(size: 64))
                    .foregroundStyle(.teal)
                    .accessibilityHidden(true)
                Text("Create your MeshLink profile")
                    .font(.largeTitle.bold())
                Text("Offline, encrypted peer-to-peer messaging over Bluetooth Low Energy — compatible with Android and iOS MeshLink.")
                    .foregroundStyle(.secondary)

                VStack(alignment: .leading, spacing: 12) {
                    TextField("Nickname (required)", text: $name)
                        .textFieldStyle(.roundedBorder)
                        .textContentType(.nickname)
                    TextField("About / status (optional)", text: $status)
                        .textFieldStyle(.roundedBorder)
                    TextField("Unique Mesh ID", text: $nodeId)
                        .textFieldStyle(.roundedBorder)
                        .textInputAutocapitalization(.characters)
                        .autocorrectionDisabled()
                }

                Button {
                    let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
                    let cleanStatus = status.trimmingCharacters(in: .whitespacesAndNewlines)
                    let cleanId = nodeId.trimmingCharacters(in: .whitespacesAndNewlines)
                    profileName = cleanName
                    profileStatus = cleanStatus
                    store.syncLocalProfile(nodeId: cleanId.isEmpty ? nil : cleanId, name: cleanName, about: cleanStatus)
                } label: {
                    Text("Join the Mesh")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
                .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                Text("Keys (EC P-256 + RSA-2048) are generated securely inside the iOS Keychain on first use.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .padding(24)
        }
        .onAppear {
            if nodeId.isEmpty { nodeId = store.localNodeID() }
        }
    }
}

// MARK: - ConversationList

struct ConversationList: View {
    @EnvironmentObject private var store: DemoStore
    let kind: ConversationKind

    @State private var showingComposer = false
    @State private var showingSearch = false
    @State private var newName = ""
    @State private var newPassphrase = ""
    @State private var selectedGroupMemberIds = Set<String>()
    @State private var channelDeleteTarget: Conversation?
    @State private var errorMessage: String?

    private var filtered: [Conversation] {
        store.conversations
            .filter { $0.kind == kind }
            .sorted {
                if $0.isPinned != $1.isPinned { return $0.isPinned && !$1.isPinned }
                let t0 = $0.messages.last?.timestamp ?? .distantPast
                let t1 = $1.messages.last?.timestamp ?? .distantPast
                return t0 > t1
            }
    }

    var body: some View {
        NavigationStack {
            List {
                if filtered.isEmpty {
                    ContentUnavailableView(
                        kind == .chat ? "No conversations yet" : (kind == .group ? "No groups yet" : "No channels yet"),
                        systemImage: kind == .chat ? "bubble.left.and.bubble.right" : (kind == .group ? "person.3" : "number"),
                        description: Text(kind == .chat
                                          ? "Turn on BLE Mesh in Nearby or pair via QR to start an encrypted chat."
                                          : "Tap + to create or join.")
                    )
                }
                ForEach(filtered) { convo in
                    NavigationLink {
                        ConversationView(id: convo.id)
                    } label: {
                        HStack(spacing: 12) {
                            ZStack {
                                Circle()
                                    .fill(Color.teal.opacity(0.16))
                                    .frame(width: 44, height: 44)
                                Image(systemName: iconName(for: convo))
                                    .foregroundStyle(.teal)
                            }
                            VStack(alignment: .leading, spacing: 3) {
                                HStack(spacing: 5) {
                                    Text(convo.name).font(.headline)
                                    if convo.isPinned {
                                        Image(systemName: "pin.fill").font(.caption2).foregroundStyle(.teal)
                                    }
                                    if convo.kind == .chat, let pid = convo.peerID, store.verifiedPeers.contains(where: { $0.id == pid }) {
                                        Image(systemName: "checkmark.seal.fill").font(.caption2).foregroundStyle(.green)
                                    }
                                    if convo.kind == .channel && convo.isProtectedChannel {
                                        Image(systemName: "lock.fill").font(.caption2).foregroundStyle(.orange)
                                    }
                                }
                                Text(convo.messages.last.map { $0.location != nil ? "📍 \($0.text)" : $0.text } ?? (convo.channelDescription ?? (convo.kind == .chat ? "End-to-end encrypted" : "No messages yet")))
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                            Spacer()
                            if convo.unread > 0 {
                                Text("\(convo.unread)")
                                    .font(.caption2.bold())
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 7)
                                    .padding(.vertical, 3)
                                    .background(Color.teal, in: Capsule())
                            }
                        }
                        .padding(.vertical, 2)
                    }
                    .contextMenu {
                        Button(convo.isPinned ? "Unpin" : "Pin") {
                            store.setPinned(!convo.isPinned, for: convo.id)
                        }
                        Button(convo.unread > 0 ? "Mark read" : "Mark unread") {
                            store.setUnread(convo.unread == 0, for: convo.id)
                        }
                        if kind == .channel {
                            Button("Leave & delete history", role: .destructive) {
                                channelDeleteTarget = convo
                            }
                        }
                    }
                }
            }
            .navigationTitle(kind.rawValue)
            .toolbar {
                if kind == .chat {
                    ToolbarItem(placement: .topBarLeading) {
                        Button { showingSearch = true } label: {
                            Image(systemName: "magnifyingglass")
                        }
                        .accessibilityLabel("Search history")
                    }
                }
                if kind != .chat {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            newName = ""
                            newPassphrase = ""
                            selectedGroupMemberIds.removeAll()
                            showingComposer = true
                        } label: {
                            Image(systemName: "plus")
                        }
                    }
                }
            }
            .sheet(isPresented: $showingSearch) {
                NavigationStack {
                    MessageSearchView()
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) {
                                Button("Done") { showingSearch = false }
                            }
                        }
                }
            }
            .sheet(isPresented: $showingComposer) {
                composerSheet
            }
            .alert("Leave channel?", isPresented: Binding(
                get: { channelDeleteTarget != nil },
                set: { if !$0 { channelDeleteTarget = nil } }
            )) {
                Button("Leave & Delete", role: .destructive) {
                    if let target = channelDeleteTarget { store.deleteChannel(target.id) }
                    channelDeleteTarget = nil
                }
                Button("Cancel", role: .cancel) { channelDeleteTarget = nil }
            } message: {
                Text("This leaves \(channelDeleteTarget?.name ?? "the channel") and removes its local messages.")
            }
        }
    }

    private func iconName(for convo: Conversation) -> String {
        switch convo.kind {
        case .chat: return "person.fill"
        case .group: return "person.3.fill"
        case .channel: return convo.isProtectedChannel ? "lock.shield.fill" : "number"
        }
    }

    private var composerSheet: some View {
        NavigationStack {
            Form {
                if kind == .channel {
                    Section("Join or Create Channel") {
                        TextField("Channel name (e.g. #emergency)", text: $newName)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                        SecureField("Passphrase (optional — AES-256-GCM)", text: $newPassphrase)
                    }
                    Section("Suggested") {
                        ForEach(ChannelCodec.suggestedChannels, id: \.self) { ch in
                            Button(ch) { newName = ch }
                        }
                    }
                } else if kind == .group {
                    Section("New Dynamic Group") {
                        TextField("Group name", text: $newName)
                    }
                    Section("Select Members (up to 7 others)") {
                        let known = store.knownProfiles.map { $0.profile.card }
                        if known.isEmpty {
                            Text("Connect to nearby peers over BLE first so their signed profiles are available.")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        ForEach(known) { card in
                            Button {
                                if selectedGroupMemberIds.contains(card.id) {
                                    selectedGroupMemberIds.remove(card.id)
                                } else if selectedGroupMemberIds.count < GroupChat.maxMembers - 1 {
                                    selectedGroupMemberIds.insert(card.id)
                                }
                            } label: {
                                HStack {
                                    VStack(alignment: .leading) {
                                        Text(card.name).foregroundStyle(.primary)
                                        Text(card.id).font(.caption).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if selectedGroupMemberIds.contains(card.id) {
                                        Image(systemName: "checkmark.circle.fill").foregroundStyle(.teal)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(kind == .channel ? "Join Channel" : "New Group")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { showingComposer = false }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(kind == .channel ? "Join" : "Create") {
                        do {
                            if kind == .channel {
                                try store.joinChannel(rawName: newName, passphrase: newPassphrase)
                            } else {
                                let members = store.knownProfiles.map { $0.profile.card }.filter { selectedGroupMemberIds.contains($0.id) }
                                try store.createDynamicGroup(name: newName, memberCards: members)
                            }
                            showingComposer = false
                        } catch {
                            errorMessage = error.localizedDescription
                        }
                    }
                    .disabled(newName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
            .alert("Error", isPresented: Binding(
                get: { errorMessage != nil },
                set: { if !$0 { errorMessage = nil } }
            )) {
                Button("OK", role: .cancel) { errorMessage = nil }
            } message: {
                Text(errorMessage ?? "")
            }
        }
    }
}

// MARK: - ConversationView

struct ConversationView: View {
    @EnvironmentObject private var store: DemoStore
    let id: UUID

    @State private var draft = ""
    @State private var showingLocationComposer = false
    @State private var showingDictation = false
    @State private var selectedLocation: DemoLocation?
    @State private var showingGroupMembers = false
    @State private var showingChannelDetails = false
    @State private var showingContactProfile = false
    @State private var showingDeleteConfirmation = false
    @State private var messageToDelete: UUID?

    private var conversation: Conversation? {
        store.conversations.first { $0.id == id }
    }

    var body: some View {
        VStack(spacing: 0) {
            if let convo = conversation {
                if convo.kind == .chat {
                    HStack(spacing: 6) {
                        Image(systemName: "lock.fill").font(.caption2).foregroundStyle(.teal)
                        Text(convo.peerID != nil && store.verifiedPeers.contains(where: { $0.id == convo.peerID })
                             ? "End-to-end encrypted · Verified peer"
                             : "End-to-end encrypted · Unverified fingerprint")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding(.horizontal)
                    .padding(.vertical, 4)
                    .background(Color(.secondarySystemBackground))
                } else if convo.kind == .channel {
                    HStack(spacing: 6) {
                        Image(systemName: convo.isProtectedChannel ? "lock.shield.fill" : "dot.radiowaves.left.and.right")
                            .font(.caption2)
                            .foregroundStyle(convo.isProtectedChannel ? .orange : .teal)
                        Text(convo.isProtectedChannel ? "AES-256-GCM passphrase room" : "Signed open local broadcast")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding(.horizontal)
                    .padding(.vertical, 4)
                    .background(Color(.secondarySystemBackground))
                } else if convo.kind == .group && store.isGroupReadOnly(convo.groupID) {
                    HStack(spacing: 6) {
                        Image(systemName: "person.fill.xmark")
                            .font(.caption2)
                            .foregroundStyle(.orange)
                        Text("You left or were removed from this group")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding(.horizontal)
                    .padding(.vertical, 4)
                    .background(Color(.secondarySystemBackground))
                }

                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 10) {
                            ForEach(convo.messages) { msg in
                                messageBubble(msg, convo: convo)
                                    .id(msg.id)
                            }
                        }
                        .padding()
                    }
                    .onChange(of: convo.messages.count) { _, _ in
                        if let last = convo.messages.last {
                            withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
                        }
                    }
                }
            } else {
                ContentUnavailableView("Conversation not found", systemImage: "bubble.left.and.exclamationmark.bubble.right")
            }

            Divider()

            let readOnlyGroup = conversation?.kind == .group && store.isGroupReadOnly(conversation?.groupID)
            HStack(spacing: 10) {
                Button { showingLocationComposer = true } label: {
                    Image(systemName: "mappin.and.ellipse").font(.title3)
                }
                .disabled(readOnlyGroup)
                .accessibilityLabel("Share GPS pin")

                Button { showingDictation = true } label: {
                    Image(systemName: "mic.fill").font(.title3)
                }
                .disabled(readOnlyGroup)
                .accessibilityLabel("Offline dictation")

                TextField(readOnlyGroup ? "Read-only group" : "Message", text: $draft, axis: .vertical)
                    .lineLimit(1...4)
                    .textFieldStyle(.roundedBorder)
                    .disabled(readOnlyGroup)

                Button {
                    store.send(draft, to: id)
                    draft = ""
                } label: {
                    Image(systemName: "arrow.up.circle.fill").font(.title)
                }
                .disabled(readOnlyGroup || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding()
        }
        .navigationTitle(conversation?.name ?? "Conversation")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            store.activeConversationID = id
            store.setUnread(false, for: id)
            store.sendReadReceipts(for: id)
        }
        .onDisappear {
            if store.activeConversationID == id { store.activeConversationID = nil }
        }
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if let convo = conversation {
                    if convo.kind == .chat, convo.peerID != nil {
                        Button { showingContactProfile = true } label: {
                            Image(systemName: "person.text.rectangle")
                        }
                    } else if convo.kind == .group {
                        Button { showingGroupMembers = true } label: {
                            Image(systemName: "person.2")
                        }
                    } else if convo.kind == .channel {
                        Button { showingChannelDetails = true } label: {
                            Image(systemName: "info.circle")
                        }
                    }
                }
            }
        }
        .sheet(isPresented: $showingLocationComposer) {
            LocationComposerView { loc in store.addLocation(loc, to: id) }
        }
        .sheet(isPresented: $showingDictation) {
            DictationView { text in
                let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !clean.isEmpty else { return }
                draft = draft.isEmpty ? clean : draft + " " + clean
            }
        }
        .sheet(item: $selectedLocation) { loc in LocationMapView(location: loc) }
        .sheet(isPresented: $showingGroupMembers) { GroupMembersView(conversationID: id) }
        .sheet(isPresented: $showingChannelDetails) { ChannelDetailsView(conversationID: id) }
        .sheet(isPresented: $showingContactProfile) {
            if let pid = conversation?.peerID {
                NavigationStack {
                    ContactProfileView(peerId: pid, fallbackName: conversation?.name ?? pid)
                }
            }
        }
        .alert("Delete for me?", isPresented: $showingDeleteConfirmation) {
            Button("Delete", role: .destructive) {
                if let mid = messageToDelete { store.deleteMessage(mid, from: id) }
                messageToDelete = nil
            }
            Button("Cancel", role: .cancel) { messageToDelete = nil }
        } message: {
            Text("Removes this message from your local encrypted history only.")
        }
    }

    private func messageBubble(_ msg: DemoMessage, convo: Conversation) -> some View {
        HStack {
            if msg.outgoing { Spacer(minLength: 48) }
            VStack(alignment: msg.outgoing ? .trailing : .leading, spacing: 4) {
                if !msg.outgoing, convo.kind != .chat, let sender = msg.senderName, !sender.isEmpty {
                    Text(sender).font(.caption2.bold()).foregroundStyle(.teal)
                }
                if let loc = msg.location {
                    Button { selectedLocation = loc } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Image(systemName: "mappin.circle.fill").foregroundStyle(msg.outgoing ? .white : .teal)
                                Text(loc.label).font(.subheadline.bold())
                            }
                            Text(loc.toLocationPin().shortCoordinates())
                                .font(.caption2.monospaced())
                                .opacity(0.85)
                            Text("Tap to open map")
                                .font(.caption2)
                                .underline()
                        }
                        .padding(10)
                        .background(msg.outgoing ? Color.teal : Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
                        .foregroundStyle(msg.outgoing ? .white : .primary)
                    }
                    .buttonStyle(.plain)
                } else {
                    Text(msg.text)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(msg.outgoing ? Color.teal : Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
                        .foregroundStyle(msg.outgoing ? .white : .primary)
                }

                HStack(spacing: 4) {
                    Text(msg.timestamp, style: .time)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    if msg.outgoing {
                        Text(statusBadge(for: msg))
                            .font(.caption2)
                            .foregroundStyle(msg.readStatus == .read ? .teal : (msg.readStatus == .failed ? .red : .secondary))
                    }
                }
            }
            .contextMenu {
                if let loc = msg.location {
                    Button("Copy coordinates") {
                        UIPasteboard.general.string = loc.toLocationPin().shortCoordinates()
                    }
                } else {
                    Button("Copy text") {
                        UIPasteboard.general.string = msg.text
                    }
                }
                Button("Delete for me", role: .destructive) {
                    messageToDelete = msg.id
                    showingDeleteConfirmation = true
                }
            }
            if !msg.outgoing { Spacer(minLength: 48) }
        }
    }

    private func statusBadge(for msg: DemoMessage) -> String {
        switch msg.readStatus {
        case .read: return "✓✓ Read"
        case .delivered: return "✓✓ \(msg.deliveryLabel ?? "Delivered")"
        case .sent: return "✓ \(msg.deliveryLabel ?? "Sent")"
        case .failed: return "⚠ \(msg.deliveryLabel ?? "Failed")"
        default: return msg.deliveryLabel ?? "…"
        }
    }
}

// MARK: - NearbyView (BLE Control + Android Auto-Connect + QR Pairing + Diagnostics)

struct NearbyView: View {
    @EnvironmentObject private var store: DemoStore
    @EnvironmentObject private var mesh: CoreBluetoothTransport
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("profileStatus") private var profileStatus = ""
    @State private var selectedChatID: UUID?
    @State private var showingPairing = false
    @State private var showingDiagnostics = false

    var body: some View {
        NavigationStack {
            List {
                Section("Mesh Control (Android ↔ iOS TLS 1.2)") {
                    Toggle("Enable BLE Mesh", isOn: Binding(
                        get: { mesh.isRunning },
                        set: { enabled in
                            store.syncLocalProfile(name: profileName, about: profileStatus)
                            enabled ? mesh.start() : mesh.stop()
                        }
                    ))
                    LabeledContent("Status", value: mesh.bluetoothStatusText)
                    LabeledContent("Mesh ID", value: store.localNodeID())
                }

                Section("Security & Diagnostics") {
                    Button { showingPairing = true } label: {
                        Label("Pair & Verify Devices (QR)", systemImage: "qrcode.viewfinder")
                    }
                    Button { showingDiagnostics = true } label: {
                        Label("AODV Routes & BLE Logs (\(store.activeRoutes.count) routes)", systemImage: "network")
                    }
                }

                Section("Connected Peers (\(mesh.connectedPeers.count))") {
                    if mesh.connectedPeers.isEmpty {
                        Text("No connected peers yet.").foregroundStyle(.secondary)
                    }
                    ForEach(mesh.connectedPeers) { peer in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 4) {
                                    Text(peer.displayName).font(.headline)
                                    if store.verifiedPeers.contains(where: { $0.id == peer.id }) {
                                        Image(systemName: "checkmark.seal.fill").font(.caption).foregroundStyle(.green)
                                    }
                                }
                                Text("\(peer.id) · TLS 1.2")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("Chat") {
                                selectedChatID = store.openConversation(with: peer)
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.small)
                        }
                        .swipeActions {
                            Button("Disconnect", role: .destructive) {
                                mesh.disconnect(peer: peer)
                            }
                        }
                    }
                }

                Section("Discovered Nearby (\(mesh.discoveredPeers.count))") {
                    if mesh.discoveredPeers.isEmpty {
                        Text(mesh.isRunning ? "Scanning for MeshLink Android & iOS peers..." : "Turn on BLE Mesh to scan.")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(mesh.discoveredPeers) { peer in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(peer.name)
                                Text(peer.tokenHex != nil ? "Android token \(peer.tokenHex!.prefix(8)) · \(peer.rssi) dBm" : "RSSI \(peer.rssi) dBm")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            if peer.isConnected {
                                Text("Connected").font(.caption).foregroundStyle(.green)
                            } else {
                                Button("Connect") { mesh.connect(to: peer) }
                                    .buttonStyle(.borderedProminent)
                                    .controlSize(.small)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Nearby")
            .navigationDestination(item: $selectedChatID) { id in
                ConversationView(id: id)
            }
            .sheet(isPresented: $showingPairing) { PairingSheetView() }
            .sheet(isPresented: $showingDiagnostics) { DiagnosticsView() }
            .onChange(of: profileName) { _, newValue in
                store.syncLocalProfile(name: newValue, about: profileStatus)
            }
            .onChange(of: profileStatus) { _, newValue in
                store.syncLocalProfile(name: profileName, about: newValue)
            }
        }
    }
}

// MARK: - PairingSheetView (QR Card + Camera Scanner + Paste + Verified Peers)

struct PairingSheetView: View {
    @EnvironmentObject private var store: DemoStore
    @Environment(\.dismiss) private var dismiss
    @State private var showingScanner = false
    @State private var pastedPayload = ""
    @State private var feedback: String?

    var body: some View {
        NavigationStack {
            List {
                Section("My Pairing Card") {
                    if let payload = store.ownQrPayload(),
                       let img = PairingQr.generateImage(for: payload) {
                        HStack {
                            Spacer()
                            Image(uiImage: img)
                                .interpolation(.none)
                                .resizable()
                                .scaledToFit()
                                .frame(width: 220, height: 220)
                                .padding(8)
                                .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
                            Spacer()
                        }
                        if let card = store.ownPeerCard() {
                            Text("Fingerprint:\n\(card.fingerprint())")
                                .font(.caption2.monospaced())
                                .textSelection(.enabled)
                        }
                        Button("Copy Pairing Payload") {
                            UIPasteboard.general.string = payload
                            feedback = "Copied compact pairing card."
                        }
                    }
                }

                Section("Verify a Peer") {
                    Button { showingScanner = true } label: {
                        Label("Scan Peer QR Code", systemImage: "camera.viewfinder")
                    }
                    TextField("Or paste ML2Z:/ML2B:/JSON card", text: $pastedPayload)
                        .font(.caption.monospaced())
                        .autocorrectionDisabled()
                    Button("Verify & Trust Pasted Card") {
                        do {
                            let card = try store.pairAndTrust(rawPayload: pastedPayload)
                            feedback = "Verified \(card.name) (\(card.id))!"
                            pastedPayload = ""
                        } catch {
                            feedback = "Error: \(error.localizedDescription)"
                        }
                    }
                    .disabled(pastedPayload.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    if let feedback {
                        Text(feedback).font(.caption).foregroundStyle(feedback.hasPrefix("Error") ? .red : .green)
                    }
                }

                Section("Verified Peers (\(store.verifiedPeers.count))") {
                    if store.verifiedPeers.isEmpty {
                        Text("No verified peers yet.").foregroundStyle(.secondary)
                    }
                    ForEach(store.verifiedPeers) { card in
                        NavigationLink {
                            ContactProfileView(peerId: card.id, fallbackName: card.name)
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(card.name).font(.headline)
                                Text(card.id).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Pair & Verify")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
            .sheet(isPresented: $showingScanner) {
                NavigationStack {
                    QrScannerRepresentable { scanned in
                        showingScanner = false
                        do {
                            let card = try store.pairAndTrust(rawPayload: scanned)
                            feedback = "Verified \(card.name) (\(card.id))!"
                        } catch {
                            feedback = "Error: \(error.localizedDescription)"
                        }
                    }
                    .ignoresSafeArea()
                    .navigationTitle("Scan QR")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { showingScanner = false }
                        }
                    }
                }
            }
        }
    }
}

// MARK: - ContactProfileView

struct ContactProfileView: View {
    @EnvironmentObject private var store: DemoStore
    let peerId: String
    let fallbackName: String

    private var card: PeerCard? { store.identity.linkCard(peerId) }
    private var isVerified: Bool { store.verifiedPeers.contains { $0.id == peerId } }
    private var isBlocked: Bool { store.blockedIds.contains(peerId) }

    var body: some View {
        List {
            Section {
                HStack(spacing: 14) {
                    Circle()
                        .fill(Color.teal.opacity(0.2))
                        .frame(width: 56, height: 56)
                        .overlay(Image(systemName: "person.fill").font(.title2).foregroundStyle(.teal))
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(card?.name ?? fallbackName).font(.title3.bold())
                            if isVerified { Image(systemName: "checkmark.seal.fill").foregroundStyle(.green) }
                        }
                        Text(peerId).font(.caption.monospaced()).foregroundStyle(.secondary)
                    }
                }
            }

            if let card {
                Section("Identity Fingerprint (SHA-256)") {
                    Text(card.fingerprint())
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                    Button("Copy Fingerprint") {
                        UIPasteboard.general.string = card.fingerprint()
                    }
                }
                Section("Trust Controls") {
                    if isVerified {
                        Button("Remove Verified Pin", role: .destructive) {
                            store.forgetTrust(peerId: peerId)
                        }
                    } else {
                        Button("Mark Identity as Verified") {
                            try? store.trust(card: card)
                        }
                    }
                }
            }

            Section {
                Button(isBlocked ? "Unblock Participant" : "Block Participant", role: isBlocked ? .none : .destructive) {
                    store.setBlocked(peerId: peerId, blocked: !isBlocked)
                }
            }
        }
        .navigationTitle("Contact Profile")
    }
}

// MARK: - DiagnosticsView (AODV Routes + Filtered BLE/TLS/CRC Logs)

struct DiagnosticsView: View {
    @EnvironmentObject private var store: DemoStore
    @EnvironmentObject private var mesh: CoreBluetoothTransport
    @Environment(\.dismiss) private var dismiss
    @State private var selectedLevel: String = "ALL"

    private var filteredLogs: [MeshLogEntry] {
        if selectedLevel == "ALL" { return mesh.logEntries }
        return mesh.logEntries.filter { $0.level.rawValue == selectedLevel }
    }

    var body: some View {
        NavigationStack {
            List {
                Section("AODV Route Table (\(store.activeRoutes.count))") {
                    if store.activeRoutes.isEmpty {
                        Text("No routes installed yet.").foregroundStyle(.secondary)
                    }
                    ForEach(store.activeRoutes) { route in
                        VStack(alignment: .leading, spacing: 2) {
                            HStack {
                                Text(route.destination).font(.caption.bold())
                                Spacer()
                                Text(route.valid ? "ACTIVE" : "STALE")
                                    .font(.caption2.bold())
                                    .foregroundStyle(route.valid ? .green : .orange)
                            }
                            Text("via \(route.nextHop) · \(route.hops) hop(s) · seq \(route.sequence)")
                                .font(.caption2.monospaced())
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Section("Event Logs") {
                    Picker("Severity", selection: $selectedLevel) {
                        Text("ALL").tag("ALL")
                        Text("OK").tag("SUCCESS")
                        Text("INFO").tag("INFO")
                        Text("WARN").tag("WARN")
                        Text("ERROR").tag("ERROR")
                    }
                    .pickerStyle(.segmented)

                    ForEach(filteredLogs.prefix(120)) { entry in
                        Text(entry.formatted)
                            .font(.caption2.monospaced())
                            .foregroundStyle(color(for: entry.level))
                            .textSelection(.enabled)
                    }
                }
            }
            .navigationTitle("Mesh Diagnostics")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }

    private func color(for level: MeshLogEntry.Level) -> Color {
        switch level {
        case .success: return .green
        case .warning: return .orange
        case .error: return .red
        case .info: return .primary
        }
    }
}

// MARK: - GroupMembersView (Dynamic Signed Roster Management)

struct GroupMembersView: View {
    @EnvironmentObject private var store: DemoStore
    @Environment(\.dismiss) private var dismiss
    let conversationID: UUID
    @State private var errorMsg: String?

    private var convo: Conversation? { store.conversations.first { $0.id == conversationID } }
    private var groupChat: GroupChat? {
        guard let gid = convo?.groupID else { return nil }
        return store.groupChats.first { $0.id == gid }
    }
    private var isCreator: Bool { groupChat?.creator == store.localNodeID() }

    var body: some View {
        NavigationStack {
            List {
                if let chat = groupChat {
                    Section("Members (v\(chat.version), \(chat.members.count)/\(GroupChat.maxMembers))") {
                        ForEach(chat.members, id: \.profile.card.id) { sp in
                            HStack {
                                VStack(alignment: .leading) {
                                    Text(sp.profile.card.name)
                                    Text(sp.profile.card.id == chat.creator ? "Creator" : sp.profile.card.id)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if isCreator && sp.profile.card.id != chat.creator {
                                    Button("Remove", role: .destructive) {
                                        let next = chat.members.filter { $0.profile.card.id != sp.profile.card.id }
                                        do { try store.updateGroupMembers(groupID: chat.id, newMemberProfiles: next) }
                                        catch { errorMsg = error.localizedDescription }
                                    }
                                    .buttonStyle(.borderless)
                                }
                            }
                        }
                    }

                    if isCreator && chat.members.count < GroupChat.maxMembers {
                        Section("Add Member") {
                            let existingIds = Set(chat.members.map { $0.profile.card.id })
                            let available = store.knownProfiles.filter { !existingIds.contains($0.profile.card.id) }
                            if available.isEmpty {
                                Text("No additional discovered peers.").font(.caption).foregroundStyle(.secondary)
                            }
                            ForEach(available, id: \.profile.card.id) { sp in
                                Button("Add \(sp.profile.card.name)") {
                                    do { try store.updateGroupMembers(groupID: chat.id, newMemberProfiles: chat.members + [sp]) }
                                    catch { errorMsg = error.localizedDescription }
                                }
                            }
                        }
                    }

                    Section {
                        Button("Leave Group", role: .destructive) {
                            store.leaveDynamicGroup(groupID: chat.id)
                            dismiss()
                        }
                    }
                } else {
                    Text("Local group metadata only.").foregroundStyle(.secondary)
                }
                if let errorMsg {
                    Text(errorMsg).font(.caption).foregroundStyle(.red)
                }
            }
            .navigationTitle("Group Members")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
        }
    }
}

// MARK: - ChannelDetailsView

struct ChannelDetailsView: View {
    @EnvironmentObject private var store: DemoStore
    @Environment(\.dismiss) private var dismiss
    let conversationID: UUID
    @State private var name = ""
    @State private var description = ""
    @State private var errorMessage: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Details") {
                    TextField("Channel name", text: $name)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    TextField("Description", text: $description)
                }
                if let errorMessage {
                    Section {
                        Text(errorMessage).font(.caption).foregroundStyle(.red)
                    }
                }
                if let convo = store.conversations.first(where: { $0.id == conversationID }) {
                    Section("Encryption") {
                        LabeledContent("Mode", value: convo.isProtectedChannel ? "AES-256-GCM (passphrase)" : "Open signed broadcast")
                        LabeledContent("Topic ID", value: ChannelCodec.topicId(name: convo.name, passphrase: convo.channelPassphrase ?? ""))
                    }
                }
            }
            .navigationTitle("Channel Info")
            .onAppear {
                if let c = store.conversations.first(where: { $0.id == conversationID }) {
                    name = c.name
                    description = c.channelDescription ?? ""
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        do {
                            try store.updateChannel(conversationID, name: name, description: description)
                            dismiss()
                        } catch {
                            errorMessage = error.localizedDescription
                        }
                    }
                }
            }
        }
    }
}

// MARK: - LocationComposerView & LocationMapView

struct LocationComposerView: View {
    @Environment(\.dismiss) private var dismiss
    var onSend: (DemoLocation) -> Void

    @State private var label = ""
    @State private var latText = ""
    @State private var lonText = ""
    @State private var capturedAccuracy: Int? = nil
    @StateObject private var locator = OneShotLocator()

    var body: some View {
        NavigationStack {
            Form {
                Section("GPS Pin (< 96-byte RFC 5870 geo: URI)") {
                    TextField("Label (optional)", text: $label)
                    TextField("Latitude (-90 to 90)", text: $latText).keyboardType(.numbersAndPunctuation)
                    TextField("Longitude (-180 to 180)", text: $lonText).keyboardType(.numbersAndPunctuation)
                }
                Section {
                    Button("Use current location") {
                        locator.request { coord, acc in
                            let posix = Locale(identifier: "en_US_POSIX")
                            latText = String(format: "%.6f", locale: posix, coord.latitude)
                            lonText = String(format: "%.6f", locale: posix, coord.longitude)
                            if let acc, acc >= 0 {
                                capturedAccuracy = Int(acc.rounded())
                                if label.isEmpty { label = "Current location" }
                            }
                        }
                    }
                    if let acc = capturedAccuracy {
                        Text("GPS accuracy: ±\(acc) m").font(.caption).foregroundStyle(.secondary)
                    }
                    if let err = locator.errorText {
                        Text(err).font(.caption).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("Share GPS Pin")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Send") {
                        if let lat = Double(latText.trimmingCharacters(in: .whitespaces)),
                           let lon = Double(lonText.trimmingCharacters(in: .whitespaces)) {
                            let cleanLabel = label.trimmingCharacters(in: .whitespacesAndNewlines)
                            let loc = DemoLocation(
                                label: cleanLabel.isEmpty ? "Shared pin" : cleanLabel,
                                latitude: lat,
                                longitude: lon,
                                accuracyMeters: capturedAccuracy
                            )
                            if loc.isValid { onSend(loc); dismiss() }
                        }
                    }
                    .disabled((Double(latText.trimmingCharacters(in: .whitespaces)).map { (-90...90).contains($0) } ?? false) == false ||
                              (Double(lonText.trimmingCharacters(in: .whitespaces)).map { (-180...180).contains($0) } ?? false) == false)
                }
            }
        }
    }
}

final class OneShotLocator: NSObject, ObservableObject, CLLocationManagerDelegate {
    @Published var errorText: String?
    private let manager = CLLocationManager()
    private var callback: ((CLLocationCoordinate2D, CLLocationAccuracy?) -> Void)?
    private var pendingRequest = false

    override init() {
        super.init()
        manager.delegate = self
    }

    func request(_ cb: @escaping (CLLocationCoordinate2D, CLLocationAccuracy?) -> Void) {
        callback = cb
        errorText = nil
        switch manager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways:
            pendingRequest = false
            manager.requestLocation()
        case .notDetermined:
            pendingRequest = true
            manager.requestWhenInUseAuthorization()
        case .denied, .restricted:
            pendingRequest = false
            errorText = "Location permission denied. Enable Location access in Settings."
        @unknown default:
            pendingRequest = true
            manager.requestWhenInUseAuthorization()
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        guard pendingRequest else { return }
        switch manager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways:
            pendingRequest = false
            manager.requestLocation()
        case .denied, .restricted:
            pendingRequest = false
            errorText = "Location permission denied. Enable Location access in Settings."
        default:
            break
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.first else { return }
        pendingRequest = false
        callback?(loc.coordinate, loc.horizontalAccuracy > 0 ? loc.horizontalAccuracy : nil)
        callback = nil
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        pendingRequest = false
        errorText = error.localizedDescription
    }
}

struct LocationMapView: View {
    @Environment(\.dismiss) private var dismiss
    let location: DemoLocation

    var body: some View {
        NavigationStack {
            Map(initialPosition: .region(MKCoordinateRegion(
                center: CLLocationCoordinate2D(latitude: location.latitude, longitude: location.longitude),
                span: MKCoordinateSpan(latitudeDelta: 0.01, longitudeDelta: 0.01)
            ))) {
                Marker(location.label, coordinate: CLLocationCoordinate2D(latitude: location.latitude, longitude: location.longitude))
            }
            .navigationTitle(location.label)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
                ToolbarItem(placement: .bottomBar) {
                    Button("Open in Maps") {
                        let item = MKMapItem(placemark: MKPlacemark(coordinate: CLLocationCoordinate2D(latitude: location.latitude, longitude: location.longitude)))
                        item.name = location.label
                        item.openInMaps()
                    }
                }
            }
        }
    }
}

// MARK: - DictationView (Strictly on-device speech + live waveform)

struct DictationView: View {
    @Environment(\.dismiss) private var dismiss
    var onUseText: (String) -> Void
    @StateObject private var recognizer = OfflineDictationController()

    var body: some View {
        NavigationStack {
            VStack(spacing: 20) {
                Text(recognizer.transcript.isEmpty ? "Tap Start listening to dictate offline." : recognizer.transcript)
                    .frame(maxWidth: .infinity, minHeight: 120, alignment: .topLeading)
                    .padding()
                    .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 12))

                HStack(spacing: 4) {
                    ForEach(0..<16, id: \.self) { i in
                        let height = max(6, CGFloat(recognizer.level) * 60 * CGFloat((sin(Double(i) + recognizer.phase) + 1.4) / 2.4))
                        Capsule()
                            .fill(Color.teal)
                            .frame(width: 6, height: recognizer.isListening ? height : 6)
                            .animation(.easeOut(duration: 0.1), value: recognizer.level)
                    }
                }
                .frame(height: 64)

                if let err = recognizer.errorText {
                    Text(err).font(.caption).foregroundStyle(.red)
                }

                Button(recognizer.isListening ? "Stop listening" : "Start listening") {
                    recognizer.isListening ? recognizer.stop() : recognizer.start()
                }
                .buttonStyle(.borderedProminent)
                Spacer()
            }
            .padding()
            .navigationTitle("Offline Dictation")
            .onDisappear { recognizer.stop() }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Use text") {
                        onUseText(recognizer.transcript)
                        dismiss()
                    }
                    .disabled(recognizer.transcript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }
}

final class OfflineDictationController: ObservableObject {
    @Published var transcript = ""
    @Published var isListening = false
    @Published var level: Float = 0
    @Published var phase: Double = 0
    @Published var errorText: String?

    private let audioEngine = AVAudioEngine()
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private var tapInstalled = false

    func start() {
        errorText = nil
        SFSpeechRecognizer.requestAuthorization { [weak self] auth in
            DispatchQueue.main.async {
                guard let self, auth == .authorized else {
                    self?.errorText = "Speech recognition permission denied."
                    return
                }
                AVAudioApplication.requestRecordPermission { [weak self] micGranted in
                    DispatchQueue.main.async {
                        guard let self, micGranted else {
                            self?.errorText = "Microphone permission denied."
                            return
                        }
                        self.beginRecording()
                    }
                }
            }
        }
    }

    private func beginRecording() {
        guard let sr = SFSpeechRecognizer(), sr.supportsOnDeviceRecognition else {
            self.errorText = "On-device speech recognition is unavailable for this device/language."
            return
        }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.record, mode: .measurement, options: .duckOthers)
            try session.setActive(true, options: .notifyOthersOnDeactivation)
        } catch {
            self.errorText = "Audio session error: \(error.localizedDescription)"
            return
        }

        let req = SFSpeechAudioBufferRecognitionRequest()
        req.requiresOnDeviceRecognition = true
        req.shouldReportPartialResults = true
        self.request = req

        let input = self.audioEngine.inputNode
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate > 0 && format.channelCount > 0 else {
            self.errorText = "Microphone audio format unavailable."
            return
        }
        if tapInstalled {
            input.removeTap(onBus: 0)
            tapInstalled = false
        }
        input.installTap(onBus: 0, bufferSize: 1024, format: format) { [weak self] buf, _ in
            req.append(buf)
            if let ch = buf.floatChannelData?[0] {
                let count = Int(buf.frameLength)
                var sum: Float = 0
                for i in 0..<count { sum += ch[i] * ch[i] }
                let rms = sqrt(sum / max(1, Float(count)))
                DispatchQueue.main.async {
                    self?.level = min(1.0, rms * 12.0)
                    self?.phase += 0.35
                }
            }
        }
        tapInstalled = true
        self.audioEngine.prepare()
        do {
            try self.audioEngine.start()
            self.isListening = true
            self.task = sr.recognitionTask(with: req) { [weak self] res, err in
                if let res {
                    DispatchQueue.main.async { self?.transcript = res.bestTranscription.formattedString }
                }
                if err != nil {
                    DispatchQueue.main.async { self?.stop() }
                }
            }
        } catch {
            self.stop()
            self.errorText = error.localizedDescription
        }
    }

    func stop() {
        if audioEngine.isRunning {
            audioEngine.stop()
        }
        if tapInstalled {
            audioEngine.inputNode.removeTap(onBus: 0)
            tapInstalled = false
        }
        request?.endAudio()
        task?.cancel()
        request = nil
        task = nil
        isListening = false
        level = 0
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
}

// MARK: - MessageSearchView (Scope + Date Filters)

struct MessageSearchView: View {
    @EnvironmentObject private var store: DemoStore
    @State private var query = ""
    @State private var scope: String = "All"
    @State private var daysFilter: Int = 0

    private var results: [MessageSearchResult] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let cutoff: Date? = daysFilter > 0 ? Calendar.current.date(byAdding: .day, value: -daysFilter, to: Date()) : nil
        var out: [MessageSearchResult] = []
        for c in store.conversations {
            if scope != "All" && c.kind.rawValue != scope { continue }
            for m in c.messages {
                if let cutoff, m.timestamp < cutoff { continue }
                let hay = (m.text + " " + (m.location?.label ?? "") + " " + c.name).lowercased()
                if q.isEmpty || hay.contains(q) {
                    out.append(MessageSearchResult(id: m.id, conversationID: c.id, conversationName: c.name, kind: c.kind, text: m.text, timestamp: m.timestamp))
                }
            }
        }
        return out.sorted { $0.timestamp > $1.timestamp }
    }

    var body: some View {
        List {
            Section {
                Picker("Scope", selection: $scope) {
                    Text("All").tag("All")
                    ForEach(ConversationKind.allCases, id: \.rawValue) { k in Text(k.rawValue).tag(k.rawValue) }
                }
                .pickerStyle(.segmented)
                Picker("Date", selection: $daysFilter) {
                    Text("Any time").tag(0)
                    Text("Last 24h").tag(1)
                    Text("Last 7d").tag(7)
                    Text("Last 30d").tag(30)
                }
            }
            Section("Results (\(results.count))") {
                ForEach(results) { r in
                    NavigationLink {
                        ConversationView(id: r.conversationID)
                    } label: {
                        VStack(alignment: .leading, spacing: 3) {
                            HStack {
                                Text(r.conversationName).font(.headline)
                                Spacer()
                                Text(r.timestamp, style: .date).font(.caption2).foregroundStyle(.secondary)
                            }
                            Text(r.text).font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                        }
                    }
                }
            }
        }
        .searchable(text: $query, prompt: "Search messages, channels & pins")
        .navigationTitle("Search History")
    }
}

// MARK: - PreferencesView

struct PreferencesView: View {
    @EnvironmentObject private var store: DemoStore
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("profileStatus") private var profileStatus = ""
    @AppStorage("appearance") private var appearance = "System"
    @AppStorage("readReceiptsEnabled") private var readReceiptsEnabled = true
    @State private var draftName = ""
    @State private var showingPairing = false
    @State private var showingDiagnostics = false

    var body: some View {
        NavigationStack {
            Form {
                Section("Profile") {
                    TextField("Display name", text: $draftName)
                    let cleanDraft = draftName.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !cleanDraft.isEmpty && cleanDraft != profileName {
                        Button("Save display name") {
                            profileName = cleanDraft
                            store.syncLocalProfile(name: cleanDraft, about: profileStatus)
                        }
                    }
                    TextField("About / status", text: $profileStatus)
                    LabeledContent("Mesh ID", value: store.localNodeID())
                }

                Section("Appearance") {
                    Picker("Theme", selection: $appearance) {
                        Text("System").tag("System")
                        Text("Light").tag("Light")
                        Text("Dark").tag("Dark")
                    }
                }

                Section("Privacy & Receipts") {
                    Toggle("Send read receipts", isOn: $readReceiptsEnabled)
                    Button { showingPairing = true } label: {
                        Label("QR Pairing & Fingerprints", systemImage: "qrcode")
                    }
                }

                Section("Emergency Mesh & Notifications") {
                    LabeledContent("Background BLE", value: "central + peripheral")
                    NavigationLink("Notification preferences") {
                        NotificationPreferencesView()
                    }
                    Button { showingDiagnostics = true } label: {
                        Label("AODV Routes & Logs", systemImage: "waveform.path.ecg")
                    }
                }
            }
            .navigationTitle("Settings")
            .onAppear { draftName = profileName }
            .sheet(isPresented: $showingPairing) { PairingSheetView() }
            .sheet(isPresented: $showingDiagnostics) { DiagnosticsView() }
            .onChange(of: profileName) { _, newValue in
                store.syncLocalProfile(name: newValue, about: profileStatus)
            }
            .onChange(of: profileStatus) { _, newValue in
                store.syncLocalProfile(name: profileName, about: newValue)
            }
        }
    }
}

struct NotificationPreferencesView: View {
    @AppStorage("notificationsEnabled") private var enabled = false
    @AppStorage("notificationSound") private var sound = true
    @State private var feedback = ""

    var body: some View {
        Form {
            Toggle("Enable local notifications", isOn: $enabled)
                .onChange(of: enabled) { _, isOn in
                    guard isOn else { return }
                    Task {
                        let granted = (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) ?? false
                        if !granted {
                            feedback = "Notification permission denied in iOS Settings."
                        } else {
                            feedback = ""
                        }
                    }
                }
            Toggle("Play sound", isOn: $sound)
            Button("Schedule 5s test notification") {
                Task { await scheduleTest() }
            }
            if !feedback.isEmpty {
                Text(feedback).font(.caption).foregroundStyle(.secondary)
            }
        }
        .navigationTitle("Notifications")
    }

    private func scheduleTest() async {
        let center = UNUserNotificationCenter.current()
        _ = try? await center.requestAuthorization(options: [.alert, .sound])
        let content = UNMutableNotificationContent()
        content.title = "MeshLink test"
        content.body = "Your local notification is working."
        if sound { content.sound = .default }
        let req = UNNotificationRequest(
            identifier: "meshlink-test",
            content: content,
            trigger: UNTimeIntervalNotificationTrigger(timeInterval: 5, repeats: false)
        )
        do {
            try await center.add(req)
            feedback = "Test notification scheduled."
        } catch {
            feedback = "Could not schedule test notification."
        }
    }
}
