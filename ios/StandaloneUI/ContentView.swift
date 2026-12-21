import SwiftUI
import MapKit
import CoreLocation
import Speech
import AVFoundation
import UIKit
import UserNotifications

struct RootView: View {
    @EnvironmentObject private var store: DemoStore
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("appearance") private var appearance = "System"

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
                    MessageSearchView()
                        .tabItem { Label("Search", systemImage: "magnifyingglass") }
                    PreferencesView()
                        .tabItem { Label("Settings", systemImage: "gearshape") }
                }
            }
        }
        .preferredColorScheme(appearance == "Light" ? .light : appearance == "Dark" ? .dark : nil)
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

struct OnboardingView: View {
    @AppStorage("profileName") private var profileName = ""
    @State private var name = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 20) {
            Spacer()
            Image(systemName: "bubble.left.and.bubble.right.fill")
                .font(.system(size: 56))
                .foregroundStyle(.teal)
                .accessibilityHidden(true)
            Text("Welcome to MeshLink")
                .font(.largeTitle.bold())
            Text("Set up your display profile to explore the messaging interface.")
                .foregroundStyle(.secondary)
            TextField("Display name", text: $name)
                .textFieldStyle(.roundedBorder)
                .textContentType(.nickname)
            Button {
                profileName = name.trimmingCharacters(in: .whitespacesAndNewlines)
            } label: {
                Text("Continue")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            Spacer()
        }
        .padding(28)
    }
}

struct ConversationList: View {
    @EnvironmentObject private var store: DemoStore
    let kind: ConversationKind
    @State private var query = ""
    @State private var showingAdd = false
    @State private var newName = ""
    @State private var channelToDelete: UUID?
    @State private var showingChannelDelete = false

    private var filtered: [Conversation] {
        store.conversations.filter {
            $0.kind == kind && (query.isEmpty || $0.name.localizedCaseInsensitiveContains(query))
        }
        .sorted { $0.isPinned && !$1.isPinned }
    }

    private var symbol: String {
        switch kind {
        case .chat: return "person.crop.circle.fill"
        case .group: return "person.3.fill"
        case .channel: return "number.circle.fill"
        }
    }

    var body: some View {
        NavigationStack {
            List(filtered) { conversation in
                NavigationLink {
                    ConversationView(id: conversation.id)
                } label: {
                    HStack(spacing: 14) {
                        Image(systemName: symbol)
                            .font(.system(size: kind == .group ? 26 : 36))
                            .foregroundStyle(.teal)
                            .frame(width: 44, height: 44)
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 5) {
                                Text(conversation.name).font(.headline)
                                if conversation.isPinned {
                                    Image(systemName: "pin.fill")
                                        .font(.caption2)
                                        .foregroundStyle(.teal)
                                        .accessibilityLabel("Pinned")
                                }
                            }
                            Text(conversation.messages.last?.text ?? "No messages yet")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                        Spacer()
                        if conversation.unread > 0 {
                            Text("\(conversation.unread)")
                                .font(.caption.bold())
                                .foregroundStyle(.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(.teal, in: Capsule())
                                .accessibilityLabel("\(conversation.unread) unread")
                        }
                    }
                    .padding(.vertical, 5)
                }
                .contextMenu {
                    Button {
                        store.setPinned(!conversation.isPinned, for: conversation.id)
                    } label: {
                        Label(conversation.isPinned ? "Unpin conversation" : "Pin conversation",
                              systemImage: conversation.isPinned ? "pin.slash" : "pin")
                    }
                    Button {
                        store.setUnread(conversation.unread == 0, for: conversation.id)
                    } label: {
                        Label(conversation.unread == 0 ? "Mark as unread" : "Mark as read",
                              systemImage: "envelope")
                    }
                    if conversation.kind == .channel {
                        Button(role: .destructive) {
                            channelToDelete = conversation.id
                            showingChannelDelete = true
                        } label: {
                            Label("Delete local channel", systemImage: "trash")
                        }
                    }
                }
            }
            .overlay {
                if filtered.isEmpty {
                    ContentUnavailableView("No conversations", systemImage: "bubble.left")
                }
            }
            .navigationTitle(kind.rawValue)
            .searchable(text: $query, prompt: "Search")
            .toolbar {
                Button {
                    newName = ""
                    showingAdd = true
                } label: {
                    Image(systemName: "plus")
                }
                .accessibilityLabel("Add conversation")
            }
            .alert("New conversation", isPresented: $showingAdd) {
                TextField("Name", text: $newName)
                Button("Add") { store.add(newName, kind: kind) }
                Button("Cancel", role: .cancel) {}
            }
            .confirmationDialog("Delete local channel?", isPresented: $showingChannelDelete,
                                titleVisibility: .visible) {
                Button("Delete channel", role: .destructive) {
                    if let channelToDelete { store.deleteChannel(channelToDelete) }
                    channelToDelete = nil
                }
                Button("Cancel", role: .cancel) { channelToDelete = nil }
            } message: {
                Text("This removes the channel and its local message history.")
            }
        }
    }
}

struct ConversationView: View {
    @EnvironmentObject private var store: DemoStore
    let id: UUID
    var initialMessageID: UUID? = nil
    @State private var draft = ""
    @State private var messageToDelete: UUID?
    @State private var showingDeleteConfirmation = false
    @State private var showingLocationComposer = false
    @State private var showingDictation = false
    @State private var selectedLocation: DemoLocation?

    private var conversation: Conversation? {
        store.conversations.first { $0.id == id }
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 12) {
                        ForEach(conversation?.messages ?? []) { message in
                            HStack {
                                if message.outgoing { Spacer(minLength: 44) }
                                VStack(alignment: message.outgoing ? .trailing : .leading, spacing: 3) {
                                    Group {
                                        if let location = message.location {
                                            Button {
                                                selectedLocation = location
                                            } label: {
                                                LocationPinCard(location: location)
                                            }
                                            .buttonStyle(.plain)
                                        } else {
                                            Text(message.text)
                                                .padding(12)
                                                .background(message.outgoing ? Color.teal.opacity(0.22) : Color.gray.opacity(0.16))
                                                .clipShape(RoundedRectangle(cornerRadius: 16))
                                        }
                                    }
                                    .contextMenu {
                                        if message.outgoing && message.readStatus != .read {
                                            Button {
                                                store.simulateReadReceipt(for: message.id, in: id)
                                            } label: {
                                                Label("Simulate read receipt", systemImage: "checkmark")
                                            }
                                        }
                                        Button(role: .destructive) {
                                            messageToDelete = message.id
                                            showingDeleteConfirmation = true
                                        } label: {
                                            Label("Delete for me", systemImage: "trash")
                                        }
                                    }
                                    if message.outgoing {
                                        ReadIndicator(isRead: message.readStatus == .read)
                                    }
                                }
                                if !message.outgoing { Spacer(minLength: 44) }
                            }
                            .id(message.id)
                        }
                    }
                    .padding()
                }
                .onAppear {
                    if let initialMessageID {
                        proxy.scrollTo(initialMessageID, anchor: .center)
                    }
                }
                .onChange(of: conversation?.messages.count) { oldCount, newCount in
                    if (newCount ?? 0) > (oldCount ?? 0), let last = conversation?.messages.last {
                        withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
                    }
                }
            }
            HStack {
                Button {
                    showingDictation = true
                } label: {
                    Image(systemName: "mic").font(.title3)
                }
                .accessibilityLabel("Dictate message")
                Button {
                    showingLocationComposer = true
                } label: {
                    Image(systemName: "mappin.and.ellipse").font(.title3)
                }
                .accessibilityLabel("Add location pin")
                TextField("Message", text: $draft, axis: .vertical)
                    .textFieldStyle(.roundedBorder)
                    .lineLimit(1...4)
                Button {
                    store.send(draft, to: id)
                    draft = ""
                } label: {
                    Image(systemName: "arrow.up.circle.fill").font(.title)
                }
                .accessibilityLabel("Send message")
                .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding()
        }
        .navigationTitle(conversation?.name ?? "Conversation")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            store.setUnread(false, for: id)
            store.sendReadReceipts(for: id)
        }
        .sheet(isPresented: $showingLocationComposer) {
            LocationComposerView { location in
                store.addLocation(location, to: id)
            }
        }
        .sheet(isPresented: $showingDictation) {
            DictationView { text in
                let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !clean.isEmpty else { return }
                draft = draft.isEmpty ? clean : draft + " " + clean
            }
        }
        .sheet(item: $selectedLocation) { location in
            LocationMapView(location: location)
        }
        .alert("Delete for me?", isPresented: $showingDeleteConfirmation) {
            Button("Delete", role: .destructive) {
                if let messageToDelete {
                    store.deleteMessage(messageToDelete, from: id)
                }
                messageToDelete = nil
            }
            Button("Cancel", role: .cancel) { messageToDelete = nil }
        } message: {
            Text("This removes the message from local prototype history.")
        }
        .toolbar {
            if let conversation, conversation.kind == .chat {
                ToolbarItem(placement: .principal) {
                    NavigationLink {
                        ParticipantProfileView(conversation: conversation)
                    } label: {
                        HStack(spacing: 5) {
                            Text(conversation.name).font(.headline)
                            Image(systemName: "chevron.right")
                                .font(.caption2)
                        }
                    }
                    .accessibilityLabel("Open profile for \(conversation.name)")
                }
            }
            if conversation?.kind == .group {
                ToolbarItem(placement: .topBarTrailing) {
                    NavigationLink {
                        GroupMembersView(groupID: id)
                    } label: {
                        Image(systemName: "person.3")
                    }
                    .accessibilityLabel("Group members")
                }
            }
            if conversation?.kind == .channel {
                ToolbarItem(placement: .topBarTrailing) {
                    NavigationLink {
                        ChannelDetailsView(channelID: id)
                    } label: {
                        Image(systemName: "slider.horizontal.3")
                    }
                    .accessibilityLabel("Channel details")
                }
            }
        }
    }
}

struct ChannelDetailsView: View {
    @EnvironmentObject private var store: DemoStore
    @Environment(\.dismiss) private var dismiss
    let channelID: UUID
    @State private var name = ""
    @State private var description = ""
    @State private var loaded = false

    var body: some View {
        Form {
            Section("Channel details") {
                TextField("Channel name", text: $name)
                TextField("Description (optional)", text: $description, axis: .vertical)
                    .lineLimit(2...5)
            }
            Section {
                Button("Save changes") {
                    store.updateChannel(channelID, name: name, description: description)
                    dismiss()
                }
                .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .navigationTitle("Channel Details")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            guard !loaded, let channel = store.conversations.first(where: { $0.id == channelID }) else { return }
            name = channel.name
            description = channel.channelDescription ?? ""
            loaded = true
        }
    }
}

@MainActor
final class DictationController: ObservableObject {
    @Published var transcript = ""
    @Published private(set) var isListening = false
    @Published private(set) var isStarting = false
    @Published private(set) var errorMessage: String?
    @Published private(set) var levels = Array(repeating: 0.0, count: 24)
    private var engine: AVAudioEngine?
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private var tapInstalled = false
    private var audioSessionActive = false
    private var sessionID = UUID()

    func start() {
        guard !isStarting, !isListening else { return }
        let token = UUID()
        sessionID = token
        isStarting = true
        errorMessage = nil
        Task { @MainActor in
            let authorization = await withCheckedContinuation { continuation in
                SFSpeechRecognizer.requestAuthorization { continuation.resume(returning: $0) }
            }
            guard sessionID == token else { return }
            guard authorization == .authorized else {
                fail("Speech recognition permission is required.")
                return
            }
            let microphoneAllowed = await AVAudioApplication.requestRecordPermission()
            guard sessionID == token else { return }
            guard microphoneAllowed else {
                fail("Microphone permission is required.")
                return
            }
            guard let recognizer = SFSpeechRecognizer(locale: .current),
                  recognizer.supportsOnDeviceRecognition, recognizer.isAvailable else {
                fail("On-device dictation is unavailable for this device or language.")
                return
            }
            beginAudio(recognizer: recognizer, token: token)
        }
    }

    private func beginAudio(recognizer: SFSpeechRecognizer, token: UUID) {
        do {
            let audioSession = AVAudioSession.sharedInstance()
            try audioSession.setCategory(.record, mode: .measurement)
            try audioSession.setActive(true)
            audioSessionActive = true
            let engine = AVAudioEngine()
            self.engine = engine
            let input = engine.inputNode
            let format = input.outputFormat(forBus: 0)
            guard format.sampleRate > 0, format.channelCount > 0 else {
                fail("No microphone input is available.")
                return
            }
            let request = SFSpeechAudioBufferRecognitionRequest()
            request.requiresOnDeviceRecognition = true
            request.shouldReportPartialResults = true
            self.request = request
            input.installTap(onBus: 0, bufferSize: 1024, format: format) { [weak self] buffer, _ in
                request.append(buffer)
                let level = Self.audioLevel(buffer)
                Task { @MainActor [weak self] in
                    guard let self, self.sessionID == token else { return }
                    self.levels.removeFirst()
                    self.levels.append(level)
                }
            }
            tapInstalled = true
            engine.prepare()
            try engine.start()
            isStarting = false
            isListening = true
            task = recognizer.recognitionTask(with: request) { [weak self] result, error in
                Task { @MainActor in
                    guard let self, self.sessionID == token else { return }
                    if let result {
                        self.transcript = result.bestTranscription.formattedString
                        if result.isFinal { self.stop() }
                    }
                    if error != nil, self.sessionID == token {
                        self.fail("Dictation stopped. You can review the text or try again.")
                    }
                }
            }
        } catch {
            fail("Could not start the microphone. Please try again.")
        }
    }

    nonisolated private static func audioLevel(_ buffer: AVAudioPCMBuffer) -> Double {
        guard let channel = buffer.floatChannelData?[0], buffer.frameLength > 0 else { return 0 }
        let count = Int(buffer.frameLength)
        var sum = 0.0
        var samples = 0
        for index in stride(from: 0, to: count, by: 16) {
            let value = Double(channel[index])
            sum += value * value
            samples += 1
        }
        guard samples > 0 else { return 0 }
        let rms = sqrt(sum / Double(samples))
        guard rms.isFinite, rms > 0 else { return 0 }
        let decibels = 20 * log10(rms)
        return min(1, max(0, (decibels + 55) / 45))
    }

    func stop() {
        sessionID = UUID()
        if let engine {
            if engine.isRunning { engine.stop() }
            if tapInstalled { engine.inputNode.removeTap(onBus: 0) }
        }
        tapInstalled = false
        request?.endAudio()
        task?.cancel()
        task = nil
        request = nil
        engine = nil
        if audioSessionActive {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            audioSessionActive = false
        }
        isListening = false
        isStarting = false
        levels = Array(repeating: 0, count: 24)
    }

    private func fail(_ message: String) {
        stop()
        errorMessage = message
    }
}

struct DictationView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var controller = DictationController()
    let onUse: (String) -> Void

    var body: some View {
        NavigationStack {
            Form {
                Section("Dictation") {
                    AudioWaveformView(levels: controller.levels, isListening: controller.isListening)
                    TextEditor(text: $controller.transcript)
                        .frame(minHeight: 120)
                        .disabled(controller.isListening || controller.isStarting)
                    if controller.isListening {
                        Button("Stop listening") { controller.stop() }
                    } else {
                        Button("Start listening") { controller.start() }
                            .disabled(controller.isStarting)
                    }
                    if controller.isStarting { ProgressView("Requesting permission") }
                }
                Section {
                    Text("Dictation stays on this device when supported. Review the text before adding it to your draft.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    if let error = controller.errorMessage {
                        Text(error).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("Dictate message")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Use text") {
                        controller.stop()
                        onUse(controller.transcript)
                        dismiss()
                    }
                    .disabled(controller.isListening || controller.isStarting ||
                              controller.transcript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
        .onDisappear { controller.stop() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { controller.stop() }
        }
    }
}

struct AudioWaveformView: View {
    let levels: [Double]
    let isListening: Bool

    var body: some View {
        HStack(spacing: 3) {
            ForEach(Array(levels.enumerated()), id: \.offset) { _, level in
                Capsule()
                    .fill(isListening ? Color.teal : Color.gray.opacity(0.35))
                    .frame(width: 5, height: max(4, CGFloat(level) * 44))
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: 50)
        .animation(.linear(duration: 0.06), value: levels)
        .accessibilityHidden(true)
    }
}

struct ReadIndicator: View {
    let isRead: Bool

    var body: some View {
        HStack(spacing: 4) {
            HStack(spacing: -7) {
                Image(systemName: "checkmark")
                if isRead { Image(systemName: "checkmark") }
            }
            .foregroundStyle(isRead ? Color.teal : Color.secondary)
            Text(isRead ? "Read (demo)" : "Sent locally")
                .foregroundStyle(.secondary)
        }
        .font(.caption2)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(isRead ? "Read, simulated" : "Sent locally")
    }
}

struct GroupMembersView: View {
    @EnvironmentObject private var store: DemoStore
    let groupID: UUID
    @State private var newName = ""
    @State private var memberToRemove: UUID?
    @State private var showingRemoveConfirmation = false

    private var members: [GroupMember] {
        store.conversations.first { $0.id == groupID }?.members ?? []
    }

    private var cleanName: String {
        newName.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var duplicate: Bool {
        members.contains { $0.name.localizedCaseInsensitiveCompare(cleanName) == .orderedSame }
    }

    var body: some View {
        Form {
            Section("Members (\(members.count))") {
                if members.isEmpty {
                    Text("No members added yet").foregroundStyle(.secondary)
                }
                ForEach(members) { member in
                    HStack {
                        Label(member.name, systemImage: "person.crop.circle")
                        Spacer()
                        Button(role: .destructive) {
                            memberToRemove = member.id
                            showingRemoveConfirmation = true
                        } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("Remove \(member.name)")
                    }
                }
            }
            Section("Add member") {
                TextField("Display name", text: $newName)
                if duplicate && !cleanName.isEmpty {
                    Text("This name is already in the group.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                Button("Add member") {
                    store.addMember(cleanName, to: groupID)
                    newName = ""
                }
                .disabled(cleanName.isEmpty || duplicate)
            }
        }
        .navigationTitle("Group Members")
        .navigationBarTitleDisplayMode(.inline)
        .alert("Remove member?", isPresented: $showingRemoveConfirmation) {
            Button("Remove", role: .destructive) {
                if let memberToRemove {
                    store.removeMember(memberToRemove, from: groupID)
                }
                memberToRemove = nil
            }
            Button("Cancel", role: .cancel) { memberToRemove = nil }
        } message: {
            Text("This removes the member from the local group list.")
        }
    }
}

struct LocationPinCard: View {
    let location: DemoLocation

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "mappin.circle.fill")
                .font(.title2)
                .foregroundStyle(.teal)
            VStack(alignment: .leading, spacing: 4) {
                Text(location.label).font(.headline)
                Text("\(location.latitude.formatted()), \(location.longitude.formatted())")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)
                Text("View map").font(.caption)
            }
        }
        .padding(12)
        .background(Color.teal.opacity(0.14))
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }
}

struct LocationComposerView: View {
    @Environment(\.dismiss) private var dismiss
    @StateObject private var locator = CurrentLocationController()
    @State private var label = ""
    @State private var latitude = ""
    @State private var longitude = ""
    let onAdd: (DemoLocation) -> Void

    private var location: DemoLocation? {
        guard let lat = Double(latitude.trimmingCharacters(in: .whitespacesAndNewlines)),
              let lon = Double(longitude.trimmingCharacters(in: .whitespacesAndNewlines)) else { return nil }
        let cleanLabel = label.trimmingCharacters(in: .whitespacesAndNewlines)
        let pin = DemoLocation(label: cleanLabel.isEmpty ? "Location pin" : cleanLabel,
                               latitude: lat, longitude: lon)
        return pin.isValid ? pin : nil
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("Pin details") {
                    Button {
                        locator.request()
                    } label: {
                        Label("Use current location", systemImage: "location")
                    }
                    .disabled(locator.isRequesting)
                    if locator.isRequesting { ProgressView("Finding location") }
                    if let message = locator.message {
                        Text(message).font(.footnote).foregroundStyle(.secondary)
                    }
                    TextField("Label (optional)", text: $label)
                    TextField("Latitude", text: $latitude)
                        .keyboardType(.numbersAndPunctuation)
                        .textInputAutocapitalization(.never)
                    TextField("Longitude", text: $longitude)
                        .keyboardType(.numbersAndPunctuation)
                        .textInputAutocapitalization(.never)
                }
                Section {
                    Text("Enter latitude from −90 to 90 and longitude from −180 to 180.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Add location pin")
            .navigationBarTitleDisplayMode(.inline)
            .onReceive(locator.$location.compactMap { $0 }) { fix in
                latitude = String(format: "%.6f", fix.coordinate.latitude)
                longitude = String(format: "%.6f", fix.coordinate.longitude)
            }
            .onDisappear { locator.cancel() }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add pin") {
                        guard let location else { return }
                        onAdd(location)
                        dismiss()
                    }
                    .disabled(location == nil)
                }
            }
        }
    }
}

@MainActor
final class CurrentLocationController: NSObject, ObservableObject, CLLocationManagerDelegate {
    @Published private(set) var location: CLLocation?
    @Published private(set) var isRequesting = false
    @Published private(set) var message: String?
    private let manager = CLLocationManager()

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
    }

    func request() {
        guard !isRequesting else { return }
        location = nil
        message = nil
        isRequesting = true
        handleAuthorization()
    }

    private func handleAuthorization() {
        guard isRequesting else { return }
        switch manager.authorizationStatus {
        case .notDetermined:
            manager.requestWhenInUseAuthorization()
        case .authorizedWhenInUse, .authorizedAlways:
            manager.requestLocation()
        case .denied, .restricted:
            isRequesting = false
            message = "Location access is unavailable. Enter coordinates manually or change permission in iOS Settings."
        @unknown default:
            isRequesting = false
            message = "Location access is unavailable."
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        handleAuthorization()
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard isRequesting else { return }
        isRequesting = false
        guard let fix = locations.last(where: { $0.horizontalAccuracy >= 0 && CLLocationCoordinate2DIsValid($0.coordinate) }) else {
            message = "No usable location was found. Try again or enter coordinates manually."
            return
        }
        location = fix
        message = "Coordinates filled in. Review them before adding the pin."
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        guard isRequesting else { return }
        isRequesting = false
        message = "Could not determine your location. Try again or enter coordinates manually."
    }

    func cancel() {
        isRequesting = false
        manager.stopUpdatingLocation()
    }
}

struct LocationMapView: View {
    @Environment(\.dismiss) private var dismiss
    let location: DemoLocation

    private var coordinate: CLLocationCoordinate2D {
        CLLocationCoordinate2D(latitude: location.latitude, longitude: location.longitude)
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 12) {
                Map(initialPosition: .region(MKCoordinateRegion(
                    center: coordinate,
                    span: MKCoordinateSpan(latitudeDelta: 0.02, longitudeDelta: 0.02)
                ))) {
                    Marker(location.label, coordinate: coordinate)
                }
                Text(location.label).font(.title2.bold())
                Text("\(location.latitude.formatted()), \(location.longitude.formatted())")
                    .font(.subheadline.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            .padding()
            .navigationTitle("Location")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }
}

struct MessageSearchView: View {
    @EnvironmentObject private var store: DemoStore
    @State private var query = ""
    @State private var scope = "All"
    @State private var useDateRange = false
    @State private var startDate = Calendar.current.date(byAdding: .day, value: -7, to: .now) ?? .now
    @State private var endDate = Date.now

    private var results: [MessageSearchResult] {
        let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !term.isEmpty else { return [] }
        let calendar = Calendar.current
        let start = calendar.startOfDay(for: startDate)
        let end = calendar.date(byAdding: .day, value: 1, to: calendar.startOfDay(for: endDate)) ?? endDate
        return store.conversations
            .filter { scope == "All" || $0.kind.rawValue == scope }
            .flatMap { conversation in
                conversation.messages
                    .filter { message in
                        message.text.localizedCaseInsensitiveContains(term) &&
                        (!useDateRange || (message.timestamp >= start && message.timestamp < end))
                    }
                    .map { message in
                        MessageSearchResult(id: message.id, conversationID: conversation.id,
                                            conversationName: conversation.name, kind: conversation.kind,
                                            text: message.text, timestamp: message.timestamp)
                    }
            }
            .sorted { $0.timestamp > $1.timestamp }
    }

    var body: some View {
        NavigationStack {
            List {
                Section("Filters") {
                    Picker("Conversation type", selection: $scope) {
                        Text("All").tag("All")
                        ForEach(ConversationKind.allCases, id: \.self) { kind in
                            Text(kind.rawValue).tag(kind.rawValue)
                        }
                    }
                    Toggle("Filter by date", isOn: $useDateRange)
                    if useDateRange {
                        DatePicker("From", selection: $startDate, in: ...endDate, displayedComponents: .date)
                        DatePicker("Through", selection: $endDate, in: startDate..., displayedComponents: .date)
                    }
                }
                Section("Messages") {
                    if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Text("Enter text to search local messages.")
                            .foregroundStyle(.secondary)
                    } else if results.isEmpty {
                        Text("No matching messages")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(results) { result in
                            NavigationLink {
                                ConversationView(id: result.conversationID, initialMessageID: result.id)
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(result.conversationName).font(.headline)
                                    Text(result.text).lineLimit(3)
                                    Text(result.timestamp.formatted(date: .abbreviated, time: .shortened))
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("Message Search")
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always),
                        prompt: "Search message text")
        }
    }
}

struct ParticipantProfileView: View {
    let conversation: Conversation

    var body: some View {
        Form {
            Section {
                VStack(spacing: 12) {
                    Image(systemName: "person.crop.circle.fill")
                        .font(.system(size: 76))
                        .foregroundStyle(.teal)
                        .accessibilityHidden(true)
                    Text(conversation.name)
                        .font(.title2.bold())
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
            }
            Section("Details") {
                LabeledContent("Status", value: conversation.profileStatus.isEmpty
                    ? "No status set" : conversation.profileStatus)
            }
        }
        .navigationTitle("Profile")
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct PreferencesView: View {
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("profileStatus") private var status = ""
    @AppStorage("appearance") private var appearance = "System"
    @State private var editedName = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("Profile") {
                    TextField("Display name", text: $editedName)
                    Button("Save display name") {
                        profileName = editedName.trimmingCharacters(in: .whitespacesAndNewlines)
                        editedName = profileName
                    }
                    .disabled(editedName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                              editedName.trimmingCharacters(in: .whitespacesAndNewlines) == profileName)
                    TextField("Status", text: $status)
                }
                Section("Appearance") {
                    Picker("Theme", selection: $appearance) {
                        Text("System").tag("System")
                        Text("Light").tag("Light")
                        Text("Dark").tag("Dark")
                    }
                }
                Section("Notifications") {
                    NavigationLink("Notification preferences") {
                        NotificationPreferencesView()
                    }
                }
                Section("About") {
                    LabeledContent("Version", value: "UI prototype")
                }
            }
            .navigationTitle("Settings")
            .onAppear { editedName = profileName }
        }
    }
}

struct NotificationPreferencesView: View {
    @AppStorage("notificationsEnabled") private var enabled = false
    @AppStorage("notificationSound") private var sound = true
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @State private var authorization: UNAuthorizationStatus = .notDetermined
    @State private var requesting = false
    @State private var feedback = ""

    private var authorized: Bool {
        authorization == .authorized || authorization == .provisional || authorization == .ephemeral
    }

    var body: some View {
        Form {
            Section("Preferences") {
                Toggle("Enable notifications", isOn: Binding(
                    get: { enabled },
                    set: { value in
                        if value {
                            Task { await enableNotifications() }
                        } else {
                            enabled = false
                            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: ["meshlink-test"])
                            feedback = "Notifications disabled in the prototype."
                        }
                    }
                ))
                .disabled(requesting)
                Toggle("Play sound", isOn: $sound)
                    .disabled(!enabled)
                LabeledContent("System permission", value: permissionLabel)
                if authorization == .denied, let url = URL(string: UIApplication.openSettingsURLString) {
                    Button("Open iOS Settings") { openURL(url) }
                }
            }
            Section("Test") {
                Button("Schedule test notification") {
                    Task { await scheduleTest() }
                }
                .disabled(!enabled || !authorized)
                Text("The test appears in about five seconds. You can leave the app to check the banner.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                if !feedback.isEmpty {
                    Text(feedback).font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
        .navigationTitle("Notifications")
        .navigationBarTitleDisplayMode(.inline)
        .task { await refreshPermission() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await refreshPermission() } }
        }
    }

    private var permissionLabel: String {
        switch authorization {
        case .authorized: return "Allowed"
        case .denied: return "Denied"
        case .notDetermined: return "Not requested"
        case .provisional: return "Provisional"
        case .ephemeral: return "Temporary"
        @unknown default: return "Unknown"
        }
    }

    @MainActor private func refreshPermission() async {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        authorization = settings.authorizationStatus
        if !authorized { enabled = false }
    }

    @MainActor private func enableNotifications() async {
        requesting = true
        defer { requesting = false }
        do {
            let granted = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
            enabled = granted
            feedback = granted ? "Notifications enabled." : "Permission was not granted."
        } catch {
            enabled = false
            feedback = "Could not request notification permission."
        }
        await refreshPermission()
    }

    @MainActor private func scheduleTest() async {
        let center = UNUserNotificationCenter.current()
        await refreshPermission()
        guard enabled && authorized else {
            feedback = "Notifications are unavailable."
            return
        }
        let content = UNMutableNotificationContent()
        content.title = "MeshLink test"
        content.body = "Your local notification is working."
        if sound { content.sound = .default }
        let request = UNNotificationRequest(
            identifier: "meshlink-test", content: content,
            trigger: UNTimeIntervalNotificationTrigger(timeInterval: 5, repeats: false)
        )
        do {
            try await center.add(request)
            feedback = "Test notification scheduled."
        } catch {
            feedback = "Could not schedule the test notification."
        }
    }
}

struct NearbyView: View {
    @EnvironmentObject private var store: DemoStore
    @EnvironmentObject private var mesh: CoreBluetoothTransport
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("profileStatus") private var profileStatus = ""
    @State private var selectedChatID: UUID?

    var body: some View {
        NavigationStack {
            List {
                Section("Mesh Control") {
                    Toggle("Enable BLE Mesh", isOn: Binding(
                        get: { mesh.isRunning },
                        set: { enabled in
                            mesh.updateProfile(name: profileName, status: profileStatus)
                            enabled ? mesh.start() : mesh.stop()
                        }
                    ))
                    LabeledContent("Status", value: mesh.bluetoothStatusText)
                    LabeledContent("Node ID", value: String(mesh.localNodeId.prefix(8)))
                }

                Section("Connected Peers (\(mesh.connectedPeers.count))") {
                    if mesh.connectedPeers.isEmpty {
                        Text("No connected peers yet.")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(mesh.connectedPeers) { peer in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(peer.displayName).font(.headline)
                                if !peer.status.isEmpty {
                                    Text(peer.status)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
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
                        Text(mesh.isRunning ? "Scanning for nearby MeshLink iPhones..." : "Turn on BLE Mesh to scan.")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(mesh.discoveredPeers) { peer in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(peer.name)
                                Text("RSSI \(peer.rssi) dBm")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            if peer.isConnected {
                                Text("Connected")
                                    .font(.caption)
                                    .foregroundStyle(.green)
                            } else {
                                Button("Connect") {
                                    mesh.connect(to: peer)
                                }
                                .buttonStyle(.borderedProminent)
                                .controlSize(.small)
                            }
                        }
                    }
                }

                Section("BLE Log") {
                    if mesh.logs.isEmpty {
                        Text("No events yet.")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(Array(mesh.logs.prefix(25).enumerated()), id: \.offset) { _, line in
                            Text(line)
                                .font(.caption2.monospaced())
                                .textSelection(.enabled)
                        }
                    }
                }
            }
            .navigationTitle("Nearby")
            .navigationDestination(item: $selectedChatID) { id in
                ConversationView(id: id)
            }
            .onChange(of: profileName) { _, newValue in
                mesh.updateProfile(name: newValue, status: profileStatus)
            }
            .onChange(of: profileStatus) { _, newValue in
                mesh.updateProfile(name: profileName, status: newValue)
            }
        }
    }
}
