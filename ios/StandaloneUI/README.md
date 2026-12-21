# MeshLink iOS interface prototype

This standalone SwiftUI project contains onboarding, sample chats, groups, channels, a message composer, and profile and appearance settings.

## Open on a Mac

1. Install Xcode from the Mac App Store.
2. Copy this entire folder to the Mac and open `MeshLink.xcodeproj`.
3. Select the MeshLink scheme and an iPhone simulator, then press Command-R.
4. For a physical iPhone, select the target's Signing & Capabilities tab, choose your Apple account team, and use a unique bundle identifier. Select your connected iPhone and press Command-R. Follow any device prompts.

The deployment target is iOS 17. The simulator is the easiest first check.

## Prototype limits

Messages, conversations, and deletions are saved as a JSON file in the app's local Application Support directory. This demo storage is not designed for sensitive information. Profile and appearance settings are stored on the device.

Bluetooth Low Energy (BLE) messaging is implemented for iOS-to-iOS connections (it does not use the Android app's TLS/protocol stack). BLE messages are currently unencrypted JSON frames and require **physical iPhones** to test — the iOS Simulator cannot advertise or discover BLE peripherals.

To test BLE messaging on two physical iPhones:

1. Build and run on both iPhones with different Display Names.
2. Open the **Nearby** tab on both devices and toggle **Enable BLE Mesh**.
3. Grant the Bluetooth permission prompt when asked.
4. On one iPhone, tap **Connect** next to the other device under **Discovered Nearby**.
5. Once connected, tap **Chat** to send text messages, location pins, and automatic read receipts.

To test multi-hop relay with three iPhones (A <-> B <-> C), connect A to B and B to C (without connecting A directly to C), then check B's **BLE Log** for relay entries.

To test persistence, add a conversation and message, terminate the app, and reopen it. Verify that the message is searchable. Delete it, relaunch again, and verify it remains absent.

Tap the pin button in a conversation to enter coordinates manually or choose **Use current location**. The latter requests location access while the app is in use and fills the fields for review. Tap the card to open its map. Map tiles may require an internet connection. Pins are saved with local history.

Group member lists are editable locally. Open a group and tap the people icon to view, add, or remove members. Changes are saved with the conversation history.

Outgoing messages show a sent indicator and automatically update to read when a connected peer opens the conversation and sends back a read receipt. Long-press an outgoing message and choose **Simulate read receipt** to preview the indicator locally.

The microphone button opens dictation. Grant microphone and speech permissions, tap **Start listening**, speak, then stop and review the text. **Use text** adds it to the draft for editing before sending. Dictation requires on-device recognition support for the current language and device. There is no cloud fallback.

The waveform in the dictation screen responds to microphone input while listening and resets when listening stops.

Notification preferences are under **Settings → Notification preferences**. Enable notifications and schedule a local test. The test appears after about five seconds, subject to iOS notification settings.

Long-press a conversation in a list to pin or unpin it, or mark it read or unread. Pinned conversations appear first. Opening a conversation clears its local unread marker and sends read receipts for any unread incoming messages from connected peers.

Open a channel and tap its details button to edit its name and description. Long-press a channel in the Channels list to delete its local history after confirmation.

## Files

- `MeshLinkApp.swift` starts the app and connects `DemoStore` to `CoreBluetoothTransport`.
- `Models.swift` holds conversations, persistence, notification hooks, and local UI state.
- `ContentView.swift` contains the screens, including `NearbyView`.
- `MeshPacket.swift` defines `BleHandshake`, `MeshPacket`, and `BleEnvelope`.
- `BleFraming.swift` splits and reassembles payloads across BLE MTU-sized chunks.
- `RoutingEngine.swift` handles duplicate detection, TTL, loop prevention, and multi-hop forwarding.
- `CoreBluetoothTransport.swift` implements dual-role CoreBluetooth Central and Peripheral BLE networking.

Pushes to the `ios` branch touching `ios/StandaloneUI/**` trigger `.github/workflows/ios-build.yml` on a macOS runner to verify unsigned simulator compilation. Physical device deployment and BLE testing still require Xcode on macOS.
