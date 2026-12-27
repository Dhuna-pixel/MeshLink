package com.meshlink.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.meshlink.app.ui.theme.*

@Composable
fun IdentityAvatar(name: String, group: Boolean = false) {
    val shape = if (group) RoundedCornerShape(16.dp) else CircleShape
    val (brush, fg, ring) = meshAvatarColors(name, group)
    val initials = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2)
        .mapNotNull { it.firstOrNull()?.uppercaseChar() }.joinToString("").ifBlank { "·" }
    Box(
        modifier = Modifier
            .size(MeshSpace.touch)
            .clip(shape)
            .background(brush, shape)
            .border(1.25.dp, ring, shape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = initials,
            color = fg,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
        )
    }
}

@Composable
fun MeshStatus(label: String, active: Boolean, problem: Boolean = false) {
    val color by animateColorAsState(
        if (problem) MaterialTheme.colorScheme.error
        else if (active) MaterialTheme.colorScheme.secondary
        else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "Mesh status"
    )
    Surface(
        shape = CircleShape,
        color = color.copy(alpha = if (active || problem) 0.13f else 0.08f),
        border = BorderStroke(1.dp, color.copy(alpha = if (active || problem) 0.34f else 0.18f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(Modifier.size(12.dp), contentAlignment = Alignment.Center) {
                if (active || problem) {
                    Box(Modifier.size(12.dp).background(color.copy(alpha = 0.28f), CircleShape))
                }
                Box(Modifier.size(6.dp).background(color, CircleShape))
            }
            Text(
                text = label,
                color = color,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun EmptyConversation(title: String, description: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = MeshSpace.medium, vertical = MeshSpace.large),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
        border = meshGlassBorder()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MeshSpace.large),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(meshHeroBrush(), CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Chat,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun MessageComposer(value: String, edit: (String) -> Unit, send: () -> Unit, enabled: Boolean,
    error: Boolean, label: String = "Message", canSendPin: Boolean = false, onSendPin: ((String) -> Unit)? = null) {
    var showPinDialog by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = MeshSpace.small),
        horizontalArrangement = Arrangement.spacedBy(MeshSpace.small),
        verticalAlignment = Alignment.Bottom
    ) {
        if (onSendPin != null) {
            FilledTonalIconButton(
                onClick = { showPinDialog = true },
                enabled = canSendPin,
                modifier = Modifier.size(52.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.primary
                )
            ) {
                Icon(Icons.Default.LocationOn, contentDescription = "Share offline GPS pin")
            }
        }
        OutlinedTextField(
            value = value,
            onValueChange = edit,
            modifier = Modifier.weight(1f),
            maxLines = 4,
            shape = RoundedCornerShape(24.dp),
            label = { Text(label) },
            isError = error,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                unfocusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
            ),
            trailingIcon = { OfflineSpeechInput(value, edit) }
        )
        Button(
            onClick = send,
            enabled = enabled,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.heightIn(min = 52.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Send")
        }
    }
    if (showPinDialog && onSendPin != null) {
        LocationPinDialog(
            onSendPin = { pinPayload -> onSendPin(pinPayload) },
            onDismiss = { showPinDialog = false }
        )
    }
}

@Composable
fun DeliveryStatus(label: String) {
    val isRead = label.startsWith("Read")
    val isDelivered = label.startsWith("Delivered")
    val color = when {
        label.startsWith("Failed") -> MaterialTheme.colorScheme.error
        isRead -> MaterialTheme.colorScheme.primary
        isDelivered -> MaterialTheme.colorScheme.secondary
        label == "Queued" || label == "Discovering route" -> MeshAmberWarning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier.animateContentSize(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (isRead || isDelivered) {
            Icon(
                imageVector = if (isRead) Icons.Default.DoneAll else Icons.Default.Done,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(14.dp)
            )
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Preview(name = "Dark · phone", widthDp = 360, showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Preview(name = "Light · tablet", widthDp = 800, showBackground = true)
@Composable
private fun ComponentsPreview() {
    MeshLinkTheme {
        Surface {
            Column(Modifier.padding(MeshSpace.medium), verticalArrangement = Arrangement.spacedBy(MeshSpace.medium)) {
                MeshStatus("Mesh off", false)
                IdentityAvatar("Alex Rivera")
                EmptyConversation("Your conversations start here", "Find a nearby device to start a conversation over the mesh.")
                MessageComposer("", {}, {}, false, false)
            }
        }
    }
}
