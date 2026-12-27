package com.meshlink.app.ui.screens

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import com.meshlink.app.ui.components.IdentityAvatar
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.meshlink.app.data.preferences.ThemeMode
import com.meshlink.app.presentation.viewmodels.MeshUiState
import com.meshlink.app.ui.theme.meshGlassBorder

@Composable
fun SettingsScreen(
    state: MeshUiState,
    onBack: () -> Unit,
    onTheme: (ThemeMode) -> Unit,
    onNotifications: (Boolean) -> Unit,
    onPrivatePreview: (Boolean) -> Unit,
    onPermission: () -> Unit,
    onSystemSettings: () -> Unit,
    onIdentity: () -> Unit,
    navigate: (com.meshlink.app.presentation.viewmodels.MeshScreenTab) -> Unit,
    onAlwaysOnMesh: (Boolean) -> Unit = {},
    onBatterySettings: () -> Unit = {},
    onSetupPermissions: () -> Unit = {},
    onReadReceipts: (Boolean) -> Unit = {},
    onOverlaySettings: () -> Unit = {},
    onAppInfoSettings: () -> Unit = {},
    onFullScreenAlertSettings: () -> Unit = {},
    onTestEmergencyPopup: () -> Unit = {}
) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IdentityAvatar(state.currentNode.nodeName)
                Text("Your preferences",style = MaterialTheme.typography.titleMedium)
            }
            TextButton(onClick = onBack) { Text("Done") }
        }
        OutlinedButton(onClick = onIdentity, modifier = Modifier.fillMaxWidth()) { Text("Edit my profile") }
        Card(
            Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            border = meshGlassBorder(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Always-on emergency mesh", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Mesh auto-starts on launch, resumes after reboot or Bluetooth recovery, and alerts you immediately if Bluetooth is switched off.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    if (state.batteryUnrestricted) "Battery optimization: Unrestricted (recommended for emergencies)"
                    else "Battery optimization: Restricted — Android may sleep the mesh in the background.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.batteryUnrestricted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                )
                OutlinedButton(onClick = onBatterySettings) {
                    Text(if (state.batteryUnrestricted) "Review battery settings" else "Allow unrestricted battery use")
                }
                Text(
                    if (state.relayReadiness.overlayPermitted) "Bluetooth-off emergency pop-up: Allowed over other apps"
                    else "Bluetooth-off emergency pop-up: Not allowed — enable so MeshLink can pop up over any app if Bluetooth turns off.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.relayReadiness.overlayPermitted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                )
                OutlinedButton(onClick = onOverlaySettings) {
                    Text(if (state.relayReadiness.overlayPermitted) "Review pop-up over apps permission" else "Allow pop-up over other apps")
                }
                if (!state.relayReadiness.overlayPermitted && Build.VERSION.SDK_INT >= 33) {
                    Text(
                        "On Android 13/14 sideloaded installs, if 'Display over other apps' is greyed out: tap Open App Info below → tap the ⋮ menu (top right) → Allow restricted settings, then enable it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(onClick = onAppInfoSettings) {
                        Text("Open App Info (restricted settings)")
                    }
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    OutlinedButton(onClick = onFullScreenAlertSettings) {
                        Text("Allow full-screen lock-screen pop-up")
                    }
                }
                FilledTonalButton(onClick = onTestEmergencyPopup) {
                    Text("Test emergency pop-up now")
                }
                OutlinedButton(onClick = onSetupPermissions) {
                    Text("Setup always-on relay permissions")
                }
                Text(
                    "Note: Android requires your confirmation to turn Bluetooth back on if it is manually switched off. MeshLink will prompt you immediately and auto-resume the moment Bluetooth is on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Card(
            Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            border = meshGlassBorder(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
        ) {
            Column(Modifier.padding(16.dp).selectableGroup()) {
                Text("Appearance",style = MaterialTheme.typography.titleLarge)
                Text("Applies immediately across MeshLink. System Default follows your device.",style = MaterialTheme.typography.bodyMedium)
                ThemeMode.entries.forEach { mode ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(selected = state.preferences.theme == mode,onClick = { onTheme(mode) },role = Role.RadioButton).padding(vertical = 8.dp),verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = state.preferences.theme == mode,onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(mode.label, style = MaterialTheme.typography.titleSmall)
                            Text(when (mode.label) { "Dark" -> "Charcoal with soft teal accents"; "Light" -> "Warm whites and graphite text"; else -> "Follow your device appearance" },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        Card(
            Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            border = meshGlassBorder(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
        ) {
            Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Message notifications",style = MaterialTheme.typography.titleLarge)
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Text("Enable message notifications",Modifier.weight(1f))
                    Switch(checked = state.preferences.notificationsEnabled,onCheckedChange = onNotifications)
                }
                Text(state.notificationSystemStatus,style = MaterialTheme.typography.bodyMedium)
                Text("Notifications are sent only for valid BLE messages delivered to this phone. Relays and routing traffic never notify.",style = MaterialTheme.typography.bodySmall)
                if (Build.VERSION.SDK_INT >= 33 && !state.preferences.notificationPermissionAsked) {
                    OutlinedButton(onClick = onPermission,enabled = state.preferences.notificationsEnabled) { Text("Allow Android notifications") }
                }
                OutlinedButton(onClick = onSystemSettings) { Text("Android notification settings") }
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Text("Hide message previews on lock screen",Modifier.weight(1f))
                    Switch(checked = state.preferences.hideLockScreenPreview,onCheckedChange = onPrivatePreview)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Send read receipts", Modifier.weight(1f))
                    Switch(checked = state.preferences.readReceiptsEnabled, onCheckedChange = onReadReceipts)
                }
                Text("When enabled, MeshLink sends an encrypted confirmation when you open and read messages in 1:1 and group chats.", style = MaterialTheme.typography.bodySmall)
                Text("Android's channel, lock-screen and Do Not Disturb settings take priority. Changing preview privacy clears existing MeshLink notifications.",style = MaterialTheme.typography.bodySmall)
                Text("Start mesh networking to receive while the screen is locked. The mesh service has its own status notification.",style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("Advanced",style = MaterialTheme.typography.titleMedium)
        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { navigate(com.meshlink.app.presentation.viewmodels.MeshScreenTab.DIAGNOSTICS) }) { Text("Diagnostics") }
        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { navigate(com.meshlink.app.presentation.viewmodels.MeshScreenTab.PHYSICAL) }) { Text("Physical BLE Test Configuration") }
    }
}
