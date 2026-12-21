import SwiftUI
import UIKit
import UserNotifications

@main
struct MeshLinkApp: App {
    @UIApplicationDelegateAdaptor(NotificationDelegate.self) private var notificationDelegate
    @StateObject private var store: DemoStore
    @StateObject private var mesh: CoreBluetoothTransport

    init() {
        let demoStore = DemoStore()
        let transport = CoreBluetoothTransport(
            identity: demoStore.identity,
            localNodeId: demoStore.localNodeID(),
            localName: demoStore.localProfileName(),
            localAbout: demoStore.localProfileAbout()
        )
        demoStore.attach(transport: transport)
        _store = StateObject(wrappedValue: demoStore)
        _mesh = StateObject(wrappedValue: transport)
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(store)
                .environmentObject(mesh)
                .tint(.teal)
        }
    }
}

final class NotificationDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        return true
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        guard UserDefaults.standard.bool(forKey: "notificationsEnabled") else { return [] }
        return [.banner, .sound]
    }
}
