# MeshLink

> **Platform Status**
> - **Android — Completely Developed ✅:** The Android version of MeshLink is completely developed and validated on physical Android devices with Always-On Emergency Mesh, multi-hop BLE GATT + AODV routing, mutual TLS 1.2, end-to-end encryption, dynamic groups, local broadcast channels, offline QR pairing, GPS pin sharing, and full unit test and build verification.
> - **iOS — In Testing Phase 🧪:** The native iOS SwiftUI + CoreBluetooth version (`ios/StandaloneUI/`) implements the cross-platform MeshLink v2 wire protocol and security stack and is currently in active testing and cross-platform validation.

MeshLink is an offline, emergency-ready peer-to-peer mesh messaging platform for nearby devices without internet or cellular infrastructure. The **Android** app (Kotlin & Jetpack Compose, completely developed) and **iOS** app (SwiftUI & CoreBluetooth, currently in testing phase) use Bluetooth Low Energy (BLE) for direct links and AODV routing to forward encrypted messages across participating phones.

## Features

- **Offline one-to-one and dynamic group chats:** Send encrypted text over direct BLE links or multi-hop routes. Creators can dynamically add or remove group members (up to 8 members) using creator-signed versioned roster updates.
- **Public and passphrase-protected local channels:** Join open broadcast rooms (such as `#general`, `#campus`, `#trail-team`, `#emergency`) or AES-256-GCM passphrase-protected rooms with opaque topic hashes to coordinate nearby without pairwise setup.
- **QR code pairing and verification:** Display a compact scannable QR code for your public pairing card and scan a peer's QR code offline (CameraX + ZXing) for instant in-person verification.
- **Offline GPS coordinate / pin sharing:** Share compact (<100-byte) GPS pins with optional labels via Android's offline `LocationManager` or manual coordinates in 1:1 chats, groups, and channels, rendered as interactive cards with copy and offline map launch actions.
- **Encrypted read receipts and smart notifications:** End-to-end encrypted read confirmations with double-check indicators (with a Settings privacy toggle), foreground notification suppression while actively reading in-app, and automatic notification clearing when messages are read.
- **Full-text encrypted history search:** Search decrypted local chat history across contacts, groups, channels, and GPS pin labels with scope and date-range filters.
- **First-launch profile setup and always-on emergency relay mode:** Guided first-install profile creation (nickname + unique Mesh ID) and always-on background relay permission onboarding, sticky background service, automatic BLE recovery across radio changes, and a system-wide floating pop-up alert if Bluetooth is switched off (manual mesh stop is intentionally removed on Android so the emergency mesh stays active whenever Bluetooth is on).
- **End-to-end and link security:** Encrypt message contents between participants, authenticate neighboring connections, and let users compare identity fingerprints.
- **Nearby discovery and mesh diagnostics:** Discover peers, inspect routes and network activity, and keep mesh networking active with a foreground service.
- **Participant profiles:** Edit your own profile and open a contact's profile from the conversation header to view their available details and identity fingerprint.
- **Delete for me:** Long-press a message to remove it from your own chat history. The choice is stored locally and suppresses the message if history is loaded again; it does not send a deletion to other participants.
- **Offline speech input:** Dictate message text with Android's on-device speech recognizer, review it, and send it as an ordinary encrypted message.
- **Encrypted local history:** Keep chat history on the device in encrypted storage.

## What it does

- Discovers nearby BLE peers and forwards messages over multiple hops.
- Authenticates direct links with TLS and encrypts text end to end.
- Tracks destination acknowledgments, bounded retries, and delivery failures.
- Supports personal and group conversations, participant profiles, and a persistent encrypted message journal. Contact profiles open from conversation headers.
- Lets users delete an individual message for themselves, with the local deletion persisted across app restarts and history reloads. No deletion command is sent to other devices.
- Offers strictly on-device speech-to-text and a teal audio-reactive waveform.
- Provides connection/routing diagnostics and a permanently active always-on foreground mesh service on Android.

The **Android** application is completely developed. The **iOS** application (`ios/StandaloneUI/`) is currently in the testing phase for cross-platform Android ↔ iOS BLE mesh interoperability. Voice-note recording, playback, and transfers are retired; historical voice storage compatibility remains preserved.

## Offline mesh architecture

The Compose UI calls the application repository, which coordinates messages, the journal, security, and routing. BLE GATT carries fragmented frames between direct neighbors. TLS authenticates these links; endpoint encryption protects message contents across relays.

For multi-hop messaging, AODV discovers a route through participating peers. Intermediate phones forward packets toward the destination. All required relays must be running and reachable. Mesh range depends on device radios, surroundings, and connected participants; it is not unlimited.

A successful local BLE write only confirms progress on a direct link. **Delivery is confirmed by an authenticated destination acknowledgment**, not by a local write. Missing acknowledgments can lead to bounded retries and a visible failure.

## Security

Text envelopes use AES-GCM encryption, RSA-OAEP key wrapping, and ECDSA signatures. Direct neighbors use authenticated TLS. Replay checks, message lifetime checks, and encrypted local storage complement these protections. Fingerprint verification lets users explicitly verify a participant; unverified participants can still communicate.

This is a student project, not an independently audited security product or a guaranteed emergency-alert service. Relays and nearby observers can still learn network metadata. See [architecture notes](docs/ARCHITECTURE.md).

## Offline speech and waveform

Tap the microphone in the composer to dictate text, review it, then send it as a normal encrypted text message. The app uses `createOnDeviceSpeechRecognizer` on Android 12/API 31 or later and does not fall back to cloud recognition. Availability depends on the device recognizer and installed language model. Typing remains available on unsupported devices.

The teal waveform uses recognizer `onRmsChanged` callbacks. Some recognizers do not provide useful RMS callbacks, so visible loudness response is not guaranteed. Recognition error 11 releases the disconnected recognizer and lets the user retry; session ownership checks reject stale callbacks and lifecycle cleanup cancels listening when leaving the screen.

## Screenshots & Feature Showcase

### Android (Completely Developed ✅) — Onboarding, Always-On Emergency Mesh & Bluetooth-Off Alert

| First-Launch Profile Setup | Always-On Relay Onboarding | Bluetooth-Off Emergency Pop-Up |
| :---: | :---: | :---: |
| ![Profile Setup](docs/screenshots/01-profile-setup.png) | ![Emergency Mesh Onboarding](docs/screenshots/02-emergency-onboarding.png) | ![Bluetooth-Off Emergency Pop-Up](docs/screenshots/09-bluetooth-off-popup.png) |
| *Required nickname, status & unique Mesh ID* | *Guided always-on background & overlay setup* | *Unmissable alert if Bluetooth is switched off* |

### Android — Encrypted Messaging, Offline GPS Pins, Read Receipts & Search

| Chats Home | Offline GPS Pin & Read Receipts | Encrypted History Search |
| :---: | :---: | :---: |
| ![Chats Home](docs/screenshots/00-chats-home.png) | ![GPS Pin & Read Receipts](docs/screenshots/03-conversation-gps-read.png) | ![Encrypted History Search](docs/screenshots/08-history-search.png) |
| *Live mesh status pill, glass cards & Read status* | *<100-byte GPS pin card, Read receipts & mic* | *Full-text search across chats, groups & pins* |

### Android — Local Broadcast Channels & Dynamic Versioned Groups

| Public & Encrypted Channels | Passphrase-Protected Channel | Dynamic Group & Roster Management |
| :---: | :---: | :---: |
| ![Local Nearby Channels](docs/screenshots/04-channels.png) | ![Encrypted Channel Broadcast](docs/screenshots/05-channel-chat.png) | ![Dynamic Group Members](docs/screenshots/06b-dynamic-group-members.png) |
| *Open rooms & AES-256-GCM passphrase rooms* | *Multi-hop broadcasts with hop count & GPS pins* | *Creator-signed versioned Add/Remove members* |

### Android — QR Code Pairing, Group Delivery Tracking & Emergency Settings

| Offline QR Code Pairing | Dynamic Group Chat & Read Counts | Always-On Emergency Settings |
| :---: | :---: | :---: |
| ![QR Code Pairing](docs/screenshots/07-qr-pairing.png) | ![Dynamic Group Chat](docs/screenshots/06a-dynamic-group-chat.png) | ![Settings Always-On](docs/screenshots/10-settings-always-on.png) |
| *Live QR card verification while mesh stays active* | *Roster updates & per-member delivery/read counts* | *Always-on emergency mesh, battery & overlay setup* |

### Android — Arctic Cyber Light Theme

| Chats (Light) | Nearby (Light) | Settings (Light) |
| :---: | :---: | :---: |
| ![Chats (Light)](verification/ui-review/phone/phone-light-chats.png) | ![Nearby (Light)](verification/ui-review/phone/phone-light-nearby.png) | ![Settings (Light)](verification/ui-review/phone/phone-light-settings.png) |

### iOS Version (In Testing Phase 🧪)

The iOS build (`ios/StandaloneUI/`) brings MeshLink's offline BLE GATT transport, TLS 1.2 link security, end-to-end encryption, local channels, QR pairing, and AODV routing to iPhone and is currently in testing:

| iOS Profile Setup | iOS Local Broadcast Channels | iOS Nearby BLE & TLS 1.2 | iOS Settings & QR Pairing |
| :---: | :---: | :---: | :---: |
| ![iOS Profile Setup](docs/screenshots/ios-01-onboarding.png) | ![iOS Channels](docs/screenshots/ios-03-channels.png) | ![iOS Nearby BLE](docs/screenshots/ios-04-nearby.png) | ![iOS Settings](docs/screenshots/ios-05-settings.png) |
| *Keychain EC P-256 + RSA-2048 identity* | *Open & passphrase-protected rooms* | *Android ↔ iOS BLE mesh & QR verification* | *Profile, theme, receipts & background BLE* |

## Requirements

- **Android (Completely Developed):** Android 7.0/API 24 or later (target and compile SDK 34), BLE central/peripheral/advertising/GATT server capabilities, JDK 17, Android SDK Platform 34, and the included Gradle 8.4 wrapper. Android 12/API 31+ with an on-device recognizer model is required for offline speech input.
- **iOS (Testing Phase):** iOS 17.0 or later with Xcode (`ios/StandaloneUI/MeshLink.xcodeproj`) and physical iPhone devices for CoreBluetooth BLE mesh testing.

Use current matching protocol builds across participating devices.

## Build and install

Set `ANDROID_HOME` to your SDK directory, or configure an untracked `local.properties`, then run:

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug compileDebugAndroidTestKotlin
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Add `--offline` when required dependencies are already cached. Windows users can use `gradlew.bat`. The APK is debug-signed; production signing and store distribution are not configured. Do not commit signing keys or local SDK configuration.

## Android permissions

- Bluetooth scan, connect, and advertise permissions on Android 12+.
- Legacy Bluetooth and location permissions (including background location on Android 10–11) for BLE discovery on older Android versions, plus optional on-demand GPS location for offline coordinate pin sharing.
- Camera permission for offline QR code pairing and verification.
- Microphone permission for optional on-device speech-to-text input.
- Notification permission on Android 13+ for message and service notifications.
- Foreground service, connected-device service, boot-completed, unrestricted battery exemption, and Display over other apps (`SYSTEM_ALERT_WINDOW`) permissions for always-on background emergency relay and Bluetooth-off on-screen alerts.

Camera and microphone hardware are optional. Android background restrictions and vendor battery policies can affect mesh availability.

## Try two devices

1. Install the same build on two compatible Android phones.
2. On first launch, enter your **Nickname** on the **Create your MeshLink profile** screen and approve the **Join the Emergency Mesh** permissions (Bluetooth, Notifications, Unrestricted Battery, and Display over other apps).
3. Wait for nearby peers to appear automatically in **Nearby** (or scan each other's QR codes in **Nearby → Pair and verify devices** for instant verification).
4. Open a 1:1 chat, create a dynamic group, or join a local channel (e.g., `#emergency`).
5. Type, dictate offline, or drop an offline GPS pin and send—even with Wi-Fi and mobile data turned off.
6. Confirm delivery, read receipts, and automatic notification clearing when messages are read.

For relay experiments, use a third phone and inspect routing diagnostics. Two phones alone cannot validate a multi-hop path.

## Limitations

- BLE capability, range, connection stability, and background behavior vary by device.
- Routes require participating peers; offline delivery is not guaranteed.
- Retries and queues are bounded. Group recipients may confirm independently.
- Speech and RMS availability vary by recognizer and language model.
- No supported voice-note messaging.
- The iOS version is currently in the testing phase while Android is completely developed.
- Emulator/unit tests do not establish real radio behavior or recognizer availability.

## Testing and validation

See [developer setup and validation](docs/DEVELOPMENT.md), [offline speech checks](verification/OFFLINE_SPEECH.md), [disconnect recovery](verification/SPEECH_DISCONNECT.md), and [shared transport retesting](verification/SHARED_TRANSPORT_RETEST.md). Historical reports describe their own checkpoints, not necessarily the current build. Current preparation results and the proposed commit inventory are in [release preparation](verification/RELEASE_PREPARATION.md).

## Project structure

- `app/src/main/`: Android application, Compose UI, BLE transport, routing, security, and journal.
- `app/src/test/`: JVM regression tests, routing simulations, speech state and waveform-level tests.
- `app/src/androidTest/`: device and Compose instrumentation tests.
- `docs/`: current architecture/setup notes and archived README.
- `verification/`: validation records and real screenshots.
- `ios/StandaloneUI/`: native iOS SwiftUI + CoreBluetooth application (currently in testing phase) implementing the cross-platform MeshLink v2 protocol.

## Future improvements

Potential work includes broader physical-device testing, clearer offline language-model setup, longer-running mesh reliability experiments, and removal of remaining retired voice machinery after separating historical storage compatibility. These are future goals, not shipped capabilities.

## Copyright

Copyright © 2026 MeshLink contributors. All rights reserved.

MeshLink is a proprietary software project made publicly available for viewing and evaluation.

No license is granted to reproduce, modify, redistribute, sublicense, or commercially use the source code without prior written permission from the respective copyright holders.

Third-party components remain subject to their own licenses.
