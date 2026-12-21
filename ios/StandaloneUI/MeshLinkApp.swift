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
        let savedName = UserDefaults.standard.string(forKey: "profileName") ?? ""
        let name = savedName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "iPhone" : savedName
        let status = UserDefaults.standard.string(forKey: "profileStatus") ?? ""
        let transport = CoreBluetoothTransport(
            localNodeId: demoStore.localNodeID(),
            localName: name,
            localStatus: status
        )
        transport.onPacketDelivered = { [weak demoStore] packet in
            demoStore?.receive(packet)
        }
        demoStore.onSendPacket = { [weak transport] packet in
            transport?.send(packet)
        }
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
