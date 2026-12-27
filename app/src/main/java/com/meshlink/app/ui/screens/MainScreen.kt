package com.meshlink.app.ui.screens

import com.meshlink.app.ui.components.ParticipantName
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.meshlink.app.presentation.viewmodels.*
import com.meshlink.app.presentation.viewmodels.MeshScreenTab.*
import com.meshlink.app.ui.components.*
import com.meshlink.app.ui.theme.isMeshDark

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: MeshViewModel,
    onToggleNetworking: () -> Unit,
    onNotificationPermission: () -> Unit,
    onSystemNotificationSettings: () -> Unit,
    onBatteryOptimizationSettings: () -> Unit = {},
    onAlwaysOnToggled: (Boolean) -> Unit = viewModel::setAlwaysOnMesh,
    onEnableAlwaysOnPermissions: () -> Unit = {},
    onDismissEmergencyOnboarding: () -> Unit = { viewModel.completeEmergencyOnboarding() },
    onOpenEmergencyOnboarding: () -> Unit = { viewModel.setShowEmergencyOnboarding(true) },
    onEnableBluetoothFromWarning: () -> Unit = onToggleNetworking,
    onDismissBluetoothWarning: () -> Unit = { viewModel.setShowBluetoothOffWarning(false) },
    onOverlayPermissionSettings: () -> Unit = {},
    onAppInfoSettings: () -> Unit = {},
    onFullScreenAlertSettings: () -> Unit = {},
    onTestEmergencyPopup: () -> Unit = {},
    onCompleteProfileSetup: (nickname: String, about: String) -> Unit = viewModel::completeProfileSetup
) {
    val state by viewModel.uiState.collectAsState()
    if (state.showProfileSetup) {
        ProfileSetupScreen(
            uniqueNodeId = state.currentNode.nodeId,
            initialNickname = state.currentNode.nodeName,
            initialAbout = state.currentNode.about,
            onComplete = onCompleteProfileSetup
        )
        return
    }
    val tab = state.selectedTab
    var profileOpen by rememberSaveable(tab, state.peerId) { mutableStateOf(false) }
    var confirmDelete by remember(tab, state.peerId, state.groupId, state.channelName) { mutableStateOf(false) }
    val parent = when (tab) {
        EVENTS -> DIAGNOSTICS
        DIAGNOSTICS, PHYSICAL -> SETTINGS
        PAIRING -> NEARBY
        CHANNEL -> CHANNELS
        else -> CHATS
    }
    val back = { viewModel.selectTab(parent) }
    BackHandler(enabled = tab != CHATS, onBack = back)
    val contact = state.destinations.find { it.id == state.peerId }
    val history = remember(state.messages, state.currentNode.nodeId) { conversations(state.currentNode.nodeId, state.messages) }
    val title = when (tab) {
        CHATS -> "MeshLink"
        CHANNELS -> "Channels"
        CHANNEL -> state.channelName.ifBlank { "Channel" }
        SEARCH -> "Search history"
        NEARBY -> "Nearby"
        SETTINGS -> "Settings"
        CONVERSATION -> contact?.name ?: history[state.peerId]?.lastOrNull()?.peerName(state.currentNode.nodeId) ?: state.peerId
        COMPOSE -> "New message"
        CREATE_GROUP -> "New group"
        GROUP -> state.groups.find { it.id == state.groupId }?.name ?: "Group"
        EVENTS -> "Network events"
        DIAGNOSTICS -> "Diagnostics"
        PHYSICAL -> "Physical BLE Test Configuration"
        PAIRING -> "Pairing and security"
    }
    val tabs = listOf(CHATS, CHANNELS, NEARBY, SETTINGS)
    val status = when {
        state.startupBusy -> "Starting"
        state.isNetworkingActive && state.connectedNodes.isNotEmpty() -> "Connected · ${state.connectedNodes.size}"
        state.connectionProblem -> "Connection problem"
        state.isNetworkingActive -> "Discovering devices"
        state.startupMessage.isNotBlank() || state.bluetoothStatus.startsWith("Networking stopped") -> "Connection problem"
        else -> "Mesh off"
    }
    val primaryGlow = MaterialTheme.colorScheme.primary.copy(alpha = if (isMeshDark()) 0.11f else 0.08f)
    val tertiaryGlow = MaterialTheme.colorScheme.tertiary.copy(alpha = if (isMeshDark()) 0.09f else 0.06f)
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(primaryGlow, Color.Transparent),
                        center = Offset(size.width * 0.88f, size.height * 0.06f),
                        radius = size.minDimension * 0.78f
                    )
                )
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(tertiaryGlow, Color.Transparent),
                        center = Offset(size.width * 0.10f, size.height * 0.20f),
                        radius = size.minDimension * 0.70f
                    )
                )
            }
    ) {
    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent), title = { Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (tab == CONVERSATION) Row(
                Modifier.heightIn(min = 48.dp).semantics { contentDescription = "View contact profile" }.clickable(role = Role.Button, onClickLabel = "View contact profile") { profileOpen = true },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IdentityAvatar(title)
                ParticipantName(title, contact?.verified == true, MaterialTheme.typography.titleLarge)
            } else ParticipantName(title, false, MaterialTheme.typography.titleLarge)
            MeshStatus(status, state.isNetworkingActive, state.connectionProblem)
        } }, navigationIcon = {
            if (tab !in tabs) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        }, actions = {
            if (tab == CHATS || tab == CHANNELS) IconButton(onClick = viewModel::openSearch) {
                Icon(Icons.Default.Search, "Search history")
            }
            if (tab == CONVERSATION) TextButton({ viewModel.setBlocked(state.peerId, contact?.blocked != true) }) {
                Text(if (contact?.blocked == true) "Unblock" else "Block")
            }
            if (tab == CONVERSATION || tab == GROUP || tab == CHANNEL) IconButton({ confirmDelete = true }) {
                Icon(Icons.Default.Delete, when (tab) {
                    GROUP -> "Delete group"
                    CHANNEL -> "Clear channel history"
                    else -> "Delete conversation"
                })
            }
            if ((tab == NEARBY || tab == SETTINGS) && !state.isNetworkingActive) TextButton(onClick = onToggleNetworking, enabled = !state.startupBusy) {
                Text("Start mesh")
            }
        })
    }, bottomBar = {
        if (tab in tabs) Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f), tonalElevation = 0.dp) {
                tabs.forEach { item ->
                    val (label, icon) = when (item) {
                        CHATS -> "Chats" to Icons.AutoMirrored.Filled.Chat
                        CHANNELS -> "Channels" to Icons.Default.Tag
                        NEARBY -> "Nearby" to Icons.Default.Bluetooth
                        else -> "Settings" to Icons.Default.Settings
                    }
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = { viewModel.selectTab(item) },
                        icon = { Icon(icon, label) },
                        label = { Text(label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                }
            }
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
        Column(Modifier.widthIn(max = com.meshlink.app.ui.theme.MeshSpace.contentWidth).fillMaxSize()) {
            if (state.connectionProblem && tab == NEARBY) Text("Check Bluetooth and nearby device permissions, then restart the mesh.", Modifier.padding(12.dp))
            if (state.startupMessage.isNotBlank()) Text(state.startupMessage, Modifier.padding(12.dp))
            when (tab) {
                CHATS -> ChatsScreen(state, history, viewModel::openChat, { viewModel.selectTab(NEARBY) },
                    { viewModel.selectTab(CREATE_GROUP) }, viewModel::openGroup)
                CHANNELS -> ChannelsScreen(state, viewModel::openChannel, viewModel::joinChannel)
                CHANNEL -> ChannelConversationScreen(
                    state = state,
                    edit = viewModel::updateMessageInput,
                    send = viewModel::sendMessage,
                    read = viewModel::markRead,
                    leave = viewModel::leaveCurrentChannel,
                    delete = viewModel::deleteMessageForMe,
                    sendPin = viewModel::sendLocationPin
                )
                SEARCH -> SearchScreen(
                    state = state,
                    onQueryChange = viewModel::updateSearchQuery,
                    onScopeChange = viewModel::updateSearchScope,
                    onContactFilterChange = viewModel::updateSearchContact,
                    onGroupFilterChange = viewModel::updateSearchGroup,
                    onChannelFilterChange = viewModel::updateSearchChannel,
                    onDatePresetChange = viewModel::updateSearchDatePreset,
                    onOpenResult = viewModel::openSearchResult
                )
                CREATE_GROUP -> CreateGroupScreen(state, viewModel::updateGroupName, viewModel::updateSelectedDestination, viewModel::createGroup)
                GROUP -> GroupConversationScreen(
                    state = state,
                    edit = viewModel::updateMessageInput,
                    send = viewModel::sendMessage,
                    retry = viewModel::retry,
                    read = viewModel::markRead,
                    leave = viewModel::leaveGroup,
                    invite = viewModel::inviteBack,
                    delete = viewModel::deleteMessageForMe,
                    addMember = viewModel::addGroupMember,
                    removeMember = viewModel::removeGroupMember,
                    sendPin = viewModel::sendLocationPin
                )
                CONVERSATION, COMPOSE -> ConversationScreen(
                    state = state,
                    messages = history[state.peerId].orEmpty(),
                    edit = viewModel::updateMessageInput,
                    send = viewModel::sendMessage,
                    retry = viewModel::retry,
                    read = viewModel::markRead,
                    select = viewModel::updateSelectedDestination,
                    delete = viewModel::deleteMessageForMe,
                    sendPin = viewModel::sendLocationPin
                )
                NEARBY -> NeighborsScreen(state, viewModel::openChat, viewModel::connectToNode, viewModel::disconnectNode,
                    { viewModel.selectTab(PAIRING) }, { viewModel.selectTab(COMPOSE) }, viewModel::messageEveryone, viewModel::setBlocked) { id ->
                        (viewModel.identity.linkCard(id) ?: viewModel.identity.rejectedCards().find { it.id == id })?.fingerprint()
                    }
                SETTINGS -> SettingsScreen(state, back, viewModel::setTheme, viewModel::setNotifications, viewModel::setPrivatePreview,
                    onNotificationPermission, onSystemNotificationSettings, { viewModel.showIdentityDialog(true) }, viewModel::selectTab,
                    onAlwaysOnToggled, onBatteryOptimizationSettings, onOpenEmergencyOnboarding, viewModel::setReadReceipts,
                    onOverlayPermissionSettings, onAppInfoSettings, onFullScreenAlertSettings, onTestEmergencyPopup)
                PHYSICAL -> LazyColumn { item { DemoTopologyPanel(state.currentNode.nodeId,state.demoTopology,state.demoMessage,state.startupBusy,viewModel::configureDemo) } }
                PAIRING -> LazyColumn { item { PairingPanel(viewModel.identity, state.currentNode.nodeId, state.currentNode.nodeName, state.isNetworkingActive, onTrustChanged = viewModel::refreshTrust, onPeerRejected = viewModel::onPeerRejected) } }
                EVENTS -> LogScreen(state, viewModel::setLogFilter, viewModel::clearLogs)
                DIAGNOSTICS -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Text("Mesh health", style = MaterialTheme.typography.headlineSmall)
                        Spacer(Modifier.height(8.dp))
                        Text(state.bluetoothStatus, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${state.connectedNodes.size} direct neighbors", style = MaterialTheme.typography.labelLarge)
                    }
                    item { TextButton({ viewModel.selectTab(EVENTS) }) { Text("Network events") } }
                    item { Text("Routing table", style = MaterialTheme.typography.titleMedium) }
                    if (state.routes.isEmpty()) item { Text("No routes recorded") }
                    items(state.routes) { route ->
                        ListItem(headlineContent = { Text(route.destination, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) },
                            supportingContent = { Text("via ${route.nextHop} · ${route.hops} hops", style = MaterialTheme.typography.bodySmall) })
                    }
                    item { Text("Message details", style = MaterialTheme.typography.titleMedium) }
                    items(state.messages) { TextButton({ viewModel.inspectPacket(it) }) { Text(it.messageId) } }
                }
            }
        }
    }
    }
    }
    if (profileOpen && tab == CONVERSATION) ContactProfileScreen(state.peerId, title, contact,
        viewModel.identity.linkCard(state.peerId)?.fingerprint(), { profileOpen = false })
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false },
        title = {
            Text(when (tab) {
                GROUP -> "Delete group chat?"
                CHANNEL -> "Clear channel history?"
                else -> "Delete conversation?"
            })
        },
        text = {
            Text(when (tab) {
                GROUP -> "Remove this group chat and its saved messages from this phone? This does not exit the group or reset your exit count. If you are still a member, new group messages can make it appear again. Exit first to stop receiving messages. Other members keep their messages."
                CHANNEL -> "Remove saved messages in ${state.channelName} from this phone? You will remain joined to the channel and other devices keep their copies."
                else -> "Delete the saved messages in this conversation from this phone? The other person keeps their messages. New messages can start the conversation again."
            })
        },
        confirmButton = { TextButton({ confirmDelete = false; viewModel.deleteCurrentChat() }) { Text("Delete") } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } })
    if (state.showEmergencyOnboarding) {
        EmergencyOnboardingDialog(
            readiness = state.relayReadiness,
            onEnableAlwaysOn = onEnableAlwaysOnPermissions,
            onDismiss = onDismissEmergencyOnboarding
        )
    }
    if (state.showBluetoothOffWarning) {
        BluetoothOffEmergencyDialog(
            onTurnBluetoothOn = onEnableBluetoothFromWarning,
            onDismiss = onDismissBluetoothWarning
        )
    }
    if (state.isEditingIdentityDialogShown) NodeIdentityDialog(state.currentNode.nodeId, state.currentNode.nodeName, state.currentNode.about,
        viewModel::updateNodeIdentity) { viewModel.showIdentityDialog(false) }
    state.isInspectingPacket?.let { PacketInspectorDialog(it) { viewModel.inspectPacket(null) } }
}
