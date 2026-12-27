package com.meshlink.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

/**
 * Shown when Bluetooth is switched off while Always-on Emergency Mesh is active,
 * explaining why staying on the mesh helps both as an emergency receiver and as a relay node.
 */
@Composable
fun BluetoothOffEmergencyDialog(
    onTurnBluetoothOn: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Surface(
                shape = androidx.compose.foundation.shape.CircleShape,
                color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
            ) {
                Icon(
                    imageVector = Icons.Default.BluetoothDisabled,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = androidx.compose.ui.Modifier.padding(12.dp)
                )
            }
        },
        title = { Text("Bluetooth is off — Left emergency mesh") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "With Bluetooth turned off, your phone is no longer part of the MeshLink network.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    "Keeping Bluetooth on is important during emergencies: your phone can receive urgent offline messages meant for you, and even when you are safe, it acts as a relay node forwarding messages for people nearby without internet or cell service.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = onTurnBluetoothOn) {
                Text("Turn Bluetooth back on")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Keep off for now")
            }
        }
    )
}
