package com.meshlink.app.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.repeatOnLifecycle
import com.meshlink.app.domain.models.LocationPin
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.presentation.viewmodels.MeshUiState
import com.meshlink.app.security.ChannelCodec
import com.meshlink.app.security.ChannelSubscription
import com.meshlink.app.ui.components.*
import com.meshlink.app.ui.theme.*
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelsScreen(
    state: MeshUiState,
    openChannel: (String) -> Unit,
    joinChannel: (name: String, passphrase: String) -> Unit
) {
    var showJoinDialog by remember { mutableStateOf(false) }
    var dialogName by remember { mutableStateOf("") }
    var dialogPassphrase by remember { mutableStateOf("") }
    var dialogError by remember { mutableStateOf("") }

    val joinedNames = remember(state.channels) { state.channels.map { it.name }.toSet() }
    val suggestions = remember(joinedNames) { ChannelCodec.SUGGESTED_CHANNELS.filterNot { it in joinedNames } }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Surface(
                modifier = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(meshHeroBrush(), MaterialTheme.shapes.large),
                color = Color.Transparent,
                shape = MaterialTheme.shapes.large,
                border = meshGlassBorder(emphasized = true)
            ) {
                Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Local nearby channels", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Join open or passphrase-protected broadcast rooms (#campus, #trail-team, #emergency) to coordinate with nearby devices without pairwise setup.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { dialogName = ""; dialogPassphrase = ""; dialogError = ""; showJoinDialog = true },
                        shape = CircleShape
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Join or create channel")
                    }
                }
            }
        }
        if (suggestions.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Quick join open rooms", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        suggestions.forEach { topic ->
                            AssistChip(
                                onClick = { joinChannel(topic, "") },
                                label = { Text(topic) },
                                leadingIcon = { Icon(Icons.Default.Tag, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            )
                        }
                    }
                }
            }
        }
        if (state.channels.isEmpty()) {
            item {
                EmptyConversation(
                    "No channels joined",
                    "Tap a quick-join topic above or create a passphrase-protected channel to broadcast over the nearby mesh."
                )
            }
        } else {
            items(state.channels.sortedByDescending { sub ->
                state.messages.firstOrNull { it.channel?.channelName == sub.name }?.timestamp ?: sub.joinedAt
            }, key = { it.name }) { sub ->
                val chMessages = state.messages.filter { it.channel?.channelName == sub.name }
                val latest = chMessages.maxByOrNull { it.timestamp }
                val unreadCount = chMessages.count { it.sourceId to it.messageId in state.unread }
                ChannelRow(sub, latest, unreadCount) { openChannel(sub.name) }
            }
        }
    }

    if (showJoinDialog) {
        AlertDialog(
            onDismissRequest = { showJoinDialog = false },
            title = { Text("Join or create channel") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = dialogName,
                        onValueChange = { dialogName = it.take(32); dialogError = "" },
                        label = { Text("Channel topic (e.g. #trail-team)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = dialogPassphrase,
                        onValueChange = { dialogPassphrase = it.take(128) },
                        label = { Text("Passphrase (optional)") },
                        supportingText = { Text("Leave blank for an open public room. Set a shared passphrase for AES-256-GCM encryption.") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (dialogError.isNotBlank()) {
                        Text(dialogError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = dialogName.isNotBlank(),
                    onClick = {
                        runCatching { ChannelCodec.normalizeName(dialogName) }
                            .onSuccess { normalized ->
                                joinChannel(normalized, dialogPassphrase)
                                showJoinDialog = false
                                openChannel(normalized)
                            }
                            .onFailure { dialogError = it.message ?: "Invalid channel name" }
                    }
                ) { Text("Join") }
            },
            dismissButton = {
                TextButton(onClick = { showJoinDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun ChannelRow(
    sub: ChannelSubscription,
    latest: MessagePacket?,
    unreadCount: Int,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).clickable(onClick = onClick),
        shape = MaterialTheme.shapes.large,
        border = meshGlassBorder(emphasized = unreadCount > 0),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MeshSpace.medium),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (sub.isProtected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer
            ) {
                Box(Modifier.size(MeshSpace.touch), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (sub.isProtected) Icons.Default.Lock else Icons.Default.Public,
                        contentDescription = if (sub.isProtected) "Passphrase-protected channel" else "Open public channel"
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(sub.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = latest?.let { "${it.sourceName.ifBlank { it.sourceId.take(8) }}: ${LocationPin.previewOrText(it.payload)}" }
                        ?: if (sub.isProtected) "Encrypted channel · No messages yet" else "Open local channel · No messages yet",
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = if (sub.isProtected) "Passphrase-protected · AES-256-GCM" else "Open public room",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                latest?.timestamp?.let { ts ->
                    Text(
                        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ts)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (unreadCount > 0) {
                    Badge(Modifier.semantics { contentDescription = "$unreadCount unread messages" }) {
                        Text("$unreadCount", modifier = Modifier.padding(horizontal = MeshSpace.xs))
                    }
                }
            }
        }
    }
}

@Composable
fun ChannelConversationScreen(
    state: MeshUiState,
    edit: (String) -> Unit,
    send: () -> Unit,
    read: (String, Set<String>) -> Unit,
    leave: () -> Unit,
    delete: (MessagePacket) -> Unit = {},
    sendPin: ((String) -> Unit)? = null
) {
    val sub = state.channels.find { it.name == state.channelName } ?: return
    val owner = state.currentNode.nodeId
    val messages = remember(state.messages, sub.name) {
        state.messages.filter { it.channel?.channelName == sub.name }
            .sortedWith(compareBy<MessagePacket> { it.timestamp }.thenBy { it.messageId })
    }
    var confirmLeave by remember(sub.name) { mutableStateOf(false) }

    val unread = messages.filter { it.sourceId to it.messageId in state.unread }
        .groupBy { it.sourceId }
        .mapValues { (_, list) -> list.map { it.messageId }.toSet() }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(sub.name, unread, lifecycle) {
        if (unread.isNotEmpty()) lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            unread.forEach { (sender, ids) -> read(sender, ids) }
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(sub.name, messages.lastOrNull()?.messageId) {
        if (messages.isNotEmpty() && (listState.firstVisibleItemIndex < 2 || messages.last().sourceId == owner)) {
            listState.animateScrollToItem(0)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    if (sub.isProtected) Icons.Default.Lock else Icons.Default.Public,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.secondary
                )
                Text(
                    if (sub.isProtected) "Passphrase-protected room" else "Open nearby broadcast room",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = { confirmLeave = true }) { Text("Leave") }
        }
        if (messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                EmptyConversation(
                    "Broadcast in ${sub.name}",
                    if (sub.isProtected) "Messages are encrypted with your room passphrase and relayed across nearby BLE hops."
                    else "Messages broadcast over nearby BLE hops to everyone joined to ${sub.name}."
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                state = listState,
                reverseLayout = true,
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(messages.asReversed(), key = { "${it.sourceId.length}:${it.sourceId}${it.messageId}" }) { packet ->
                    val outgoing = packet.sourceId == owner
                    val sender = state.destinations.find { it.id == packet.sourceId }
                    val bubbleShape = messageShape(outgoing)
                    val outgoingBrush = meshOutgoingBubbleBrush()
                    Box(Modifier.fillMaxWidth(), contentAlignment = if (outgoing) Alignment.CenterEnd else Alignment.CenterStart) {
                        LocalMessageActions({ delete(packet) }) { actions ->
                            Surface(
                                modifier = actions
                                    .clip(bubbleShape)
                                    .then(if (outgoing) Modifier.background(outgoingBrush, bubbleShape) else Modifier)
                                    .border(
                                        1.dp,
                                        if (outgoing) MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)
                                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                        bubbleShape
                                    )
                                    .animateContentSize(),
                                shape = bubbleShape,
                                color = if (outgoing) Color.Transparent else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.90f)
                            ) {
                                Column(Modifier.widthIn(max = MeshSpace.bubbleWidth).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    ParticipantName(
                                        if (outgoing) "You" else sender?.name ?: packet.sourceName.ifBlank { packet.sourceId.take(8) },
                                        !outgoing && sender?.verified == true,
                                        MaterialTheme.typography.labelMedium
                                    )
                                    val pin = remember(packet.payload) { LocationPin.parse(packet.payload) }
                                    if (pin != null) LocationPinCard(pin)
                                    else Text(packet.payload)
                                    val meta = buildString {
                                        append(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(packet.timestamp)))
                                        if (outgoing) {
                                            state.deliveryStatuses[packet.messageId]?.let { append(" · $it") }
                                        } else if (packet.hopCount > 0) {
                                            append(if (packet.hopCount == 1) " · Direct" else " · ${packet.hopCount} hops")
                                        }
                                    }
                                    Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
        val tooLong = state.messageInputText.trim().toByteArray().size > 2000
        val hint = when {
            state.composeError.isNotEmpty() -> state.composeError
            tooLong -> "Message exceeds 2,000 UTF-8 bytes"
            !state.isNetworkingActive -> "Start mesh networking in Nearby to broadcast."
            state.connectedNodes.isEmpty() -> "No direct neighbors connected yet. Messages broadcast to connected peers."
            else -> null
        }
        hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        MessageComposer(
            value = state.messageInputText,
            edit = edit,
            send = send,
            enabled = state.isNetworkingActive && state.messageInputText.isNotBlank() && !tooLong,
            error = tooLong,
            label = "Broadcast to ${sub.name}",
            canSendPin = state.isNetworkingActive,
            onSendPin = sendPin
        )
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("Leave ${sub.name}?") },
            text = { Text("You will stop receiving new broadcasts in ${sub.name}. You can rejoin anytime.") },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false; leave() }) { Text("Leave") }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text("Cancel") }
            }
        )
    }
}
