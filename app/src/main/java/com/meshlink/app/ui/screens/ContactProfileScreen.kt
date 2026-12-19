package com.meshlink.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.meshlink.app.domain.network.DestinationOption
import com.meshlink.app.ui.components.IdentityAvatar
import com.meshlink.app.ui.components.ParticipantName
import com.meshlink.app.ui.theme.DarkColorScheme
import com.meshlink.app.ui.theme.MeshSpace

/** A full-screen destination over the conversation, preserving its scroll and composer state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactProfileScreen(id: String, name: String, contact: DestinationOption?, fingerprint: String?, back: () -> Unit) {
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        MaterialTheme(colorScheme = DarkColorScheme) {
            Scaffold(topBar = {
                TopAppBar(title = { Text("Contact Profile") }, navigationIcon = {
                    IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to conversation") }
                })
            }) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    IdentityAvatar(name)
                    ParticipantName(name, contact?.verified == true, MaterialTheme.typography.headlineSmall)
                    Column(Modifier.widthIn(max = MeshSpace.contentWidth).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        ProfileField("Device identifier", id)
                        contact?.about?.takeIf { it.isNotBlank() }?.let { ProfileField("About", it) }
                        if (fingerprint != null) {
                            ProfileField("Identity", if (contact?.verified == true) "Fingerprint verified" else "Fingerprint unverified")
                            ProfileField("Identity fingerprint", fingerprint)
                            ProfileField("Message security", "MeshLink uses end-to-end encryption over the offline BLE mesh.")
                        } else ProfileField("Identity", "No identity fingerprint available on this device.")
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileField(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge) }
    }
}
