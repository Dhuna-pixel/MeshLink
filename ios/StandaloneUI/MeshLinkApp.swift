import SwiftUI

@main
struct MeshLinkApp: App {
    @StateObject private var store = DemoStore()

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(store)
                .tint(.teal)
        }
    }
}
