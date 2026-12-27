package com.meshlink.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.meshlink.app.security.*
import com.meshlink.app.ui.components.PairingQrImage
import com.meshlink.app.ui.components.QrScannerDialog
import com.meshlink.app.ui.theme.meshGlassBorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PairingPanel(
    identity: Identity,
    id: String,
    name: String,
    active: Boolean = false,
    onTrustChanged: () -> Unit = {},
    onPeerRejected: (String) -> Unit = {}
) {
    var local by remember(id, name) { mutableStateOf<PeerCard?>(null) }
    var peers by remember { mutableStateOf(emptyList<PeerCard>()) }
    var input by remember { mutableStateOf("") }
    var preview by remember(input) { mutableStateOf<PeerCard?>(null) }
    var scannedViaQr by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(id, name) {
        runCatching { withContext(Dispatchers.IO) { identity.own(id, name) to identity.peers() } }
            .onSuccess { local = it.first; peers = it.second }
            .onFailure { note = "Secure identity unavailable" }
    }

    Card(
        Modifier.fillMaxWidth().padding(16.dp),
        shape = MaterialTheme.shapes.large,
        border = meshGlassBorder(emphasized = true),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f))
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Pairing and security", style = MaterialTheme.typography.titleLarge)
            Text("MeshLink 1.0 · Secure protocol 2")
            Text("Local device: $name · $id", style = MaterialTheme.typography.bodySmall)

            local?.let { own ->
                Text("Your pairing QR code", style = MaterialTheme.typography.titleSmall)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PairingQrImage(own)
                }
                Text("Your fingerprint", style = MaterialTheme.typography.labelMedium)
                Text(own.fingerprint(), style = MaterialTheme.typography.bodySmall)

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showScanner = true }) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Scan peer QR code")
                    }
                    OutlinedButton(onClick = {
                        clipboard.setText(AnnotatedString(own.export()))
                        note = "Public pairing card copied"
                    }) {
                        Text("Copy public pairing card")
                    }
                }

                Text(
                    "Participants can message automatically. Scan each other's QR code in person or compare fingerprints to verify.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.take(6000); scannedViaQr = false },
                    label = { Text("Paste peer’s public card") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    enabled = input.isNotBlank(),
                    onClick = {
                        runCatching { PairingQr.decodeCardPayload(input) }
                            .onSuccess { preview = it; scannedViaQr = false; note = "" }
                            .onFailure { note = "Rejected: invalid or incompatible pairing card" }
                    }
                ) { Text("Inspect peer card") }

                preview?.let { card ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                if (scannedViaQr) "QR Scanned · ${card.name} · ${card.id}" else "Unverified · ${card.name} · ${card.id}",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(card.fingerprint(), style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        runCatching { identity.trust(card, own) }.onSuccess {
                                            peers = identity.peers()
                                            input = ""
                                            preview = null
                                            scannedViaQr = false
                                            note = "Peer trusted (${card.name})"
                                            onTrustChanged()
                                        }.onFailure { note = "Rejected: invalid, conflicting, or unavailable identity" }
                                    }
                                ) { Text("Fingerprints match · trust peer") }
                                TextButton(
                                    enabled = card.id != id,
                                    onClick = {
                                        runCatching { identity.reject(card) }.onSuccess {
                                            input = ""
                                            preview = null
                                            scannedViaQr = false
                                            note = "Card rejected"
                                            onPeerRejected(card.id)
                                        }.onFailure { note = "Could not reject this card. Remove any existing trust first." }
                                    }
                                ) { Text("Reject card") }
                            }
                        }
                    }
                }
            }

            if (peers.isNotEmpty()) {
                HorizontalDivider()
                Text("Verified peers (${peers.size})", style = MaterialTheme.typography.titleSmall)
            }
            peers.forEach { card ->
                com.meshlink.app.ui.components.ParticipantName(card.name, verified = true)
                Text(card.id, style = MaterialTheme.typography.bodySmall)
                TextButton(
                    onClick = {
                        runCatching { identity.forget(card.id); peers = identity.peers(); onTrustChanged() }
                            .onFailure { note = "Could not update trust" }
                    }
                ) { Text("Remove trust") }
            }
            if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.bodyMedium)
        }
    }

    if (showScanner) {
        QrScannerDialog(
            onScanned = { scanned ->
                showScanner = false
                runCatching { PairingQr.decodeCardPayload(scanned) }
                    .onSuccess { card ->
                        input = card.export()
                        preview = card
                        scannedViaQr = true
                        note = "QR code scanned for ${card.name}."
                    }
                    .onFailure {
                        note = "Scanned QR is not a valid MeshLink pairing card."
                    }
            },
            onDismiss = { showScanner = false }
        )
    }
}
