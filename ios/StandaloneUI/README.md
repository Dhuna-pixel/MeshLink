# MeshLink iOS (Android-Compatible Build)

Native SwiftUI iOS client for **MeshLink** matching the current Android (`main`) wire protocol and feature set.

## Android ↔ iOS Interoperability Stack

- **BLE GATT UUIDs**: Service `A17E0001-83B8-4F28-9E44-1C9C8DE4A630`, TX `A17E0002-...` (write with response), RX `A17E0003-...` (**INDICATE**).
- **Fragmentation**: 11-byte big-endian header (`0x4D` magic, transfer ID, index, count, total length).
- **Framing & CRC**: `MeshLinkFrame` (`0x01` version, `0x04` TLS frame type, 2B length, **CRC-16/CCITT-FALSE**).
- **Link Security**: Mutual **TLS 1.2** (`TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256`) over in-memory `SecureTransport` custom I/O callbacks with Keychain-backed EC P-256 self-signed X.509 certificates.
- **Handshake v2**: `BleHandshake` (`protocolVersion: 2`) carrying a signed `ParticipantProfile` + `PeerCard` (EC P-256 + RSA-2048).
- **End-to-End Encryption**: **AES-256-GCM** + **RSA-OAEP (SHA-256 / MGF1-SHA1)** key wrapping + **ECDSA-P256** signatures.
- **Routing**: Full **AODV** (`ANNOUNCE`, `RREQ`, `RREP`, `RERR`, return-path destination ACKs, `CHANNEL_BROADCAST` flooding).
- **Discovery note**: iOS cannot advertise custom 128-bit service data in the primary BLE packet, so when an iPhone sees an Android device's 8-byte SHA-256 service data token, **iOS initiates the GATT connection as Central**.

## Feature Parity

- First-launch profile setup (display name, about, unique Mesh ID)
- Encrypted 1:1 chats & dynamic creator-signed groups (up to 8 members, versioned add/remove/leave)
- Public (`#general`, `#campus`, `#trail-team`, `#emergency`) and **AES-256-GCM passphrase-protected** local broadcast channels
- **QR code pairing & verification** (`ML2Z:` / `ML2B:` / raw JSON, `CoreImage` generator + `AVFoundation` scanner, fingerprint comparison, verify/forget/block)
- Compact **RFC 5870 `geo:` GPS pins** (< 96 bytes) with MapKit preview & offline capture
- **Encrypted read receipts** (`ML_READ:v1:`) with Settings privacy toggle and foreground suppression
- **AES-256-GCM encrypted local history** (migrates legacy `prototype-conversations.json`)
- Full-text history search, Delete for me, pinning, unread markers
- On-device speech dictation with live waveform
- Always-on background BLE modes (`bluetooth-central`, `bluetooth-peripheral`), Bluetooth-off alert, AODV route table & filtered diagnostics console

## Build & Test

Pushes to the `ios` branch touching `ios/StandaloneUI/**` trigger `.github/workflows/ios-build.yml` (`macos-latest` unsigned simulator compile check).

For physical Android ↔ iOS testing:
1. Pull the `ios` branch on a Mac with Xcode.
2. Open `ios/StandaloneUI/MeshLink.xcodeproj`, choose your Apple Team & unique Bundle ID.
3. Install on a physical iPhone (iOS 17+). Install the current `main` build on a physical Android phone.
4. Open **Nearby → Enable BLE Mesh** on both phones and grant Bluetooth permissions.
5. Wait for the iPhone to discover Android's token and auto-connect over TLS 1.2 (or scan each other's QR codes under **Pair & Verify**).
