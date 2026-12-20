import SwiftUI

struct RootView: View {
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
                    PreferencesView()
                        .tabItem { Label("Settings", systemImage: "gearshape") }
                }
            }
        }
        .preferredColorScheme(appearance == "Light" ? .light : appearance == "Dark" ? .dark : nil)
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

    private var filtered: [Conversation] {
        store.conversations.filter {
            $0.kind == kind && (query.isEmpty || $0.name.localizedCaseInsensitiveContains(query))
        }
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
                            Text(conversation.name).font(.headline)
                            Text(conversation.messages.last?.text ?? "No messages yet")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }
                    .padding(.vertical, 5)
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
        }
    }
}

struct ConversationView: View {
    @EnvironmentObject private var store: DemoStore
    let id: UUID
    @State private var draft = ""
    @State private var messageToDelete: UUID?
    @State private var showingDeleteConfirmation = false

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
                                Text(message.text)
                                    .padding(12)
                                    .background(message.outgoing ? Color.teal.opacity(0.22) : Color.gray.opacity(0.16))
                                    .clipShape(RoundedRectangle(cornerRadius: 16))
                                    .contextMenu {
                                        Button(role: .destructive) {
                                            messageToDelete = message.id
                                            showingDeleteConfirmation = true
                                        } label: {
                                            Label("Delete for me", systemImage: "trash")
                                        }
                                    }
                                if !message.outgoing { Spacer(minLength: 44) }
                            }
                            .id(message.id)
                        }
                    }
                    .padding()
                }
                .onChange(of: conversation?.messages.count) { oldCount, newCount in
                    if (newCount ?? 0) > (oldCount ?? 0), let last = conversation?.messages.last {
                        withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
                    }
                }
            }
            HStack {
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
        .alert("Delete for me?", isPresented: $showingDeleteConfirmation) {
            Button("Delete", role: .destructive) {
                if let messageToDelete {
                    store.deleteMessage(messageToDelete, from: id)
                }
                messageToDelete = nil
            }
            Button("Cancel", role: .cancel) { messageToDelete = nil }
        } message: {
            Text("This removes the message from this prototype session.")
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
                Section("About") {
                    LabeledContent("Version", value: "UI prototype")
                }
            }
            .navigationTitle("Settings")
            .onAppear { editedName = profileName }
        }
    }
}
