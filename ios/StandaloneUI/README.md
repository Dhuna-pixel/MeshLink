# MeshLink iOS interface prototype

This standalone SwiftUI project contains onboarding, sample chats, groups, channels, a message composer, and profile and appearance settings.

## Open on a Mac

1. Install Xcode from the Mac App Store.
2. Copy this entire folder to the Mac and open `MeshLink.xcodeproj`.
3. Select the MeshLink scheme and an iPhone simulator, then press Command-R.
4. For a physical iPhone, select the target's Signing & Capabilities tab, choose your Apple account team, and use a unique bundle identifier. Select your connected iPhone and press Command-R. Follow any device prompts.

The deployment target is iOS 17. The simulator is the easiest first check.

## Prototype limits

Messages and newly created conversations exist only for the current app session. Profile and appearance settings are stored on the device. The interface uses sample data and has no communication with other devices.

## Files

- `MeshLinkApp.swift` starts the app.
- `Models.swift` holds sample conversations and local UI state.
- `ContentView.swift` contains the screens.

This project was prepared on Windows. Compilation and device testing still need to be performed in Xcode on macOS.
