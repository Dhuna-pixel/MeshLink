package com.meshlink.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.meshlink.app.domain.network.RelayReadiness

/**
 * First-launch & settings-accessible dialog that walks the user through granting all OS permissions
 * needed for their phone to serve as an always-on emergency mesh relay node (even when the app is closed).
 */
@Composable
fun EmergencyOnboardingDialog(
    readiness: RelayReadiness,
    onEnableAlwaysOn: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Default.Shield,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text("Join the Emergency Mesh") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "MeshLink is built for emergency offline communication. Even when you are safe, keeping MeshLink running in the background lets your phone relay messages for people nearby who have no cell service or internet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HorizontalDivider()
                PermissionChecklistRow(
                    icon = Icons.Default.Bluetooth,
                    title = "Bluetooth & Nearby Devices",
                    subtitle = "Discover and relay encrypted BLE packets to nearby phones.",
                    granted = readiness.bluetoothPermitted
                )
                if (readiness.needsBackgroundLocation) {
                    PermissionChecklistRow(
                        icon = Icons.Default.LocationOn,
                        title = "Background Location (Allow all the time)",
                        subtitle = "Required on Android 10–11 so BLE relay works even when the app is closed.",
                        granted = readiness.backgroundLocationGranted
                    )
                }
                if (readiness.needsNotificationsPermission) {
                    PermissionChecklistRow(
                        icon = Icons.Default.Notifications,
                        title = "Notifications",
                        subtitle = "Deliver urgent messages and alert you if Bluetooth is turned off.",
                        granted = readiness.notificationsGranted
                    )
                }
                PermissionChecklistRow(
                    icon = Icons.Default.BatteryChargingFull,
                    title = "Always Run in Background",
                    subtitle = "Exempt MeshLink from battery sleep so your phone stays an active relay node when closed.",
                    granted = readiness.batteryUnrestricted
                )
                PermissionChecklistRow(
                    icon = Icons.Default.OpenInBrowser,
                    title = "Emergency Pop-up Over Other Apps",
                    subtitle = "Shows a real pop-up alert over any screen if Bluetooth is accidentally switched off.",
                    granted = readiness.overlayPermitted
                )
                PermissionChecklistRow(
                    icon = Icons.Default.Bluetooth,
                    title = "Bluetooth Turned On",
                    subtitle = "Keeps the offline mesh radio ready to receive and forward messages.",
                    granted = readiness.bluetoothEnabled
                )
            }
        },
        confirmButton = {
            Button(onClick = onEnableAlwaysOn) {
                Text(if (readiness.fullyReady) "Start Emergency Mesh" else "Allow Always-on Mesh")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        }
    )
}

@Composable
private fun PermissionChecklistRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (granted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 2.dp).size(20.dp)
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(
            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
            contentDescription = if (granted) "Granted" else "Needed",
            tint = if (granted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp).size(20.dp)
        )
    }
}
