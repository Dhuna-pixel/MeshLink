package com.meshlink.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.meshlink.app.data.preferences.AppPreferences
import com.meshlink.app.data.preferences.ThemeMode
import com.meshlink.app.domain.models.LocationPin
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.domain.models.Node
import com.meshlink.app.domain.models.NodeStatus
import com.meshlink.app.domain.network.DestinationOption
import com.meshlink.app.domain.network.RelayReadiness
import com.meshlink.app.domain.search.HistorySearch
import com.meshlink.app.domain.search.HistorySearchQuery
import com.meshlink.app.domain.search.SearchDatePreset
import com.meshlink.app.domain.search.SearchScope
import com.meshlink.app.presentation.viewmodels.MeshScreenTab
import com.meshlink.app.presentation.viewmodels.MeshUiState
import com.meshlink.app.security.*
import com.meshlink.app.ui.components.*
import com.meshlink.app.ui.screens.*
import com.meshlink.app.ui.theme.MeshLinkTheme
import com.meshlink.app.ui.theme.MeshSpace
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Captures real Jetpack Compose UI screenshots of all flagship MeshLink Android features
 * for README documentation. Pure presentation fixtures (no live BLE traffic required).
 */
@OptIn(ExperimentalMaterial3Api::class)
class FeatureShowcaseScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test fun captureAllFeatureScreenshots() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val now = 1_797_660_000_000L // Dec 2026
        val localId = "7f4e9c2a-8b1d-4e3f-9a5c-1d2e3f4a5b6c"
        val aliceId = "a1b2c3d4-1111-4222-8333-444455556666"
        val bobId = "b2c3d4e5-2222-4333-8444-555566667777"
        val charlieId = "c3d4e5f6-3333-4444-8555-666677778888"

        val identityNs = "showcase-" + UUID.randomUUID()
        val localIdentity = Identity(context, "$identityNs-me")
        val aliceIdentity = Identity(context, "$identityNs-alice")
        val bobIdentity = Identity(context, "$identityNs-bob")
        val charlieIdentity = Identity(context, "$identityNs-charlie")

        val localNode = Node(localId, "Dhuna", status = NodeStatus.CONNECTED, about = "Emergency relay active")
        val meProfile = localIdentity.profile(localNode)
        val aliceProfile = aliceIdentity.profile(Node(aliceId, "Alex Rivera", about = "North ridge team"))
        val bobProfile = bobIdentity.profile(Node(bobId, "Priya Nair", about = "Medical station"))
        charlieIdentity.profile(Node(charlieId, "Sam Chen", about = "Base camp relay"))

        val ownCard = localIdentity.own(localId, "Dhuna")
        localIdentity.trust(aliceIdentity.own(aliceId, "Alex Rivera"), ownCard)
        localIdentity.trust(bobIdentity.own(bobId, "Priya Nair"), ownCard)

        val groupId = UUID.randomUUID().toString()
        val groupV1 = GroupChat(groupId, "Trail Rescue Team", localId, listOf(meProfile, aliceProfile))
            .sign(localIdentity.signing())
        val groupV2 = groupV1.withRoster(listOf(meProfile, aliceProfile, bobProfile), localIdentity.signing())

        val campPin = LocationPin(37.774929, -122.419416, "Base Camp North", accuracyMeters = 8).encode()
        val waterPin = LocationPin(37.781200, -122.411500, "Water Drop Point", accuracyMeters = 12).encode()

        val groupMsgId1 = UUID.randomUUID().toString()
        val groupMsgId2 = UUID.randomUUID().toString()

        val directMessages = listOf(
            MessagePacket(
                "msg-1", aliceId, "Alex Rivera", localId, "Dhuna",
                "Cell service is completely down here. Can you confirm your location?",
                hopCount = 2, routeHistory = listOf(aliceId, bobId, localId), timestamp = now - 240_000
            ),
            MessagePacket(
                "msg-2", localId, "Dhuna", aliceId, "Alex Rivera",
                campPin,
                hopCount = 1, routeHistory = listOf(localId, aliceId), timestamp = now - 180_000
            ),
            MessagePacket(
                "msg-3", aliceId, "Alex Rivera", localId, "Dhuna",
                "Got your pin! Heading over via the north trail with supplies.",
                hopCount = 1, routeHistory = listOf(aliceId, localId), timestamp = now - 120_000
            ),
            MessagePacket(
                "msg-4", localId, "Dhuna", aliceId, "Alex Rivera",
                "Great, keeping Bluetooth mesh active as relay for the ridge.",
                hopCount = 1, routeHistory = listOf(localId, aliceId), timestamp = now - 45_000
            )
        )

        val groupMessages = listOf(
            MessagePacket(
                "grp-1a", localId, "Dhuna", aliceId, "Alex Rivera",
                "Added Priya Nair to the group (v2)",
                routeHistory = listOf(localId, aliceId), timestamp = now - 300_000,
                group = GroupContext(groupV2, groupMsgId1, kind = "roster_update")
            ),
            MessagePacket(
                "grp-1b", localId, "Dhuna", bobId, "Priya Nair",
                "Added Priya Nair to the group (v2)",
                routeHistory = listOf(localId, bobId), timestamp = now - 300_000,
                group = GroupContext(groupV2, groupMsgId1, kind = "roster_update")
            ),
            MessagePacket(
                "grp-2a", localId, "Dhuna", aliceId, "Alex Rivera",
                "Everyone check in — medical kit is stocked at Base Camp.",
                routeHistory = listOf(localId, aliceId), timestamp = now - 90_000,
                group = GroupContext(groupV2, groupMsgId2, kind = "message")
            ),
            MessagePacket(
                "grp-2b", localId, "Dhuna", bobId, "Priya Nair",
                "Everyone check in — medical kit is stocked at Base Camp.",
                routeHistory = listOf(localId, aliceId, bobId), timestamp = now - 90_000,
                group = GroupContext(groupV2, groupMsgId2, kind = "message")
            )
        )

        val channels = listOf(
            ChannelSubscription("#emergency", "", now - 3_600_000),
            ChannelSubscription("#rescue-ops", "summit-42", now - 1_800_000),
            ChannelSubscription("#campus", "", now - 900_000)
        )

        val channelMessages = listOf(
            MessagePacket(
                "ch-1", bobId, "Priya Nair", ChannelCodec.BROADCAST_DESTINATION, "#rescue-ops",
                "Generator running at West Hall shelter. Charging stations available.",
                hopCount = 1, routeHistory = listOf(bobId, localId), timestamp = now - 200_000,
                channel = ChannelEnvelope(topicId = channels[1].topicId, channelName = "#rescue-ops", encrypted = true)
            ),
            MessagePacket(
                "ch-2", charlieId, "Sam Chen", ChannelCodec.BROADCAST_DESTINATION, "#rescue-ops",
                waterPin,
                hopCount = 2, routeHistory = listOf(charlieId, bobId, localId), timestamp = now - 60_000,
                channel = ChannelEnvelope(topicId = channels[1].topicId, channelName = "#rescue-ops", encrypted = true)
            ),
            MessagePacket(
                "ch-3", aliceId, "Alex Rivera", ChannelCodec.BROADCAST_DESTINATION, "#emergency",
                "North bridge closed due to flooding — use east footbridge.",
                hopCount = 2, routeHistory = listOf(aliceId, bobId, localId), timestamp = now - 150_000,
                channel = ChannelEnvelope(topicId = channels[0].topicId, channelName = "#emergency", encrypted = false)
            )
        )

        val allMessages = directMessages + groupMessages + channelMessages
        val destinations = listOf(
            DestinationOption(aliceId, "Alex Rivera", "Directly connected · Fingerprint verified", verified = true, canMessage = true, about = "North ridge team"),
            DestinationOption(bobId, "Priya Nair", "Directly connected · Fingerprint verified", verified = true, canMessage = true, about = "Medical station"),
            DestinationOption(charlieId, "Sam Chen", "2 hops · Fingerprint unverified", verified = false, canMessage = true, about = "Base camp relay")
        )
        val connectedNodes = listOf(
            Node(aliceId, "Alex Rivera", status = NodeStatus.CONNECTED, endpointId = "AA:BB:CC:11:22:33"),
            Node(bobId, "Priya Nair", status = NodeStatus.CONNECTED, endpointId = "AA:BB:CC:44:55:66")
        )
        val statuses = mapOf(
            "msg-2" to "Read",
            "msg-4" to "Read",
            "grp-1a" to "Delivered (destination ACK)",
            "grp-1b" to "Delivered (destination ACK)",
            "grp-2a" to "Read",
            "grp-2b" to "Read"
        )
        val searchResults = HistorySearch.filter(
            localId,
            allMessages,
            HistorySearchQuery(query = "Base Camp", scope = SearchScope.ALL),
            resolvePeerName = { id -> destinations.find { it.id == id }?.name ?: id }
        )

        val baseState = MeshUiState(
            currentNode = localNode,
            isNetworkingActive = true,
            bluetoothStatus = "On",
            connectedNodes = connectedNodes,
            destinations = destinations,
            messages = allMessages,
            deliveryStatuses = statuses,
            groups = listOf(groupV2),
            groupId = groupId,
            channels = channels,
            channelName = "#rescue-ops",
            peerId = aliceId,
            unread = setOf(aliceId to "ch-3"),
            loadingHistory = false,
            preferences = AppPreferences(
                theme = ThemeMode.DARK,
                notificationsEnabled = true,
                hideLockScreenPreview = true,
                alwaysOnMesh = true,
                readReceiptsEnabled = true
            ),
            notificationSystemStatus = "System notifications allowed",
            batteryUnrestricted = true,
            relayReadiness = RelayReadiness(
                sdkInt = 34,
                bluetoothSupported = true,
                bluetoothPermitted = true,
                backgroundLocationGranted = true,
                bluetoothEnabled = true,
                notificationsGranted = true,
                batteryUnrestricted = true,
                overlayPermitted = true
            ),
            searchQuery = "Base Camp",
            searchScope = SearchScope.ALL,
            searchDatePreset = SearchDatePreset.ANY,
            searchResults = searchResults
        )

        var shot by mutableStateOf("01-profile-setup")

        compose.setContent {
            MeshLinkTheme(darkTheme = true) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    when (shot) {
                        "00-chats-home" -> {
                            ScaffoldShell("MeshLink", "Connected · 2", MeshScreenTab.CHATS) {
                                ChatsScreen(baseState, conversations(localId, allMessages), {}, {}, {}, {})
                            }
                        }
                        "01-profile-setup" -> ProfileSetupScreen(
                            uniqueNodeId = localId,
                            initialNickname = "Dhuna",
                            initialAbout = "Emergency relay active",
                            onComplete = { _, _ -> }
                        )
                        "02-emergency-onboarding" -> {
                            ScaffoldShell("MeshLink", "Connected · 2", MeshScreenTab.CHATS) {
                                ChatsScreen(baseState, conversations(localId, allMessages), {}, {}, {}, {})
                            }
                            EmergencyOnboardingDialog(
                                readiness = RelayReadiness(
                                    sdkInt = 34,
                                    bluetoothSupported = true,
                                    bluetoothPermitted = true,
                                    backgroundLocationGranted = true,
                                    bluetoothEnabled = true,
                                    notificationsGranted = true,
                                    batteryUnrestricted = false,
                                    overlayPermitted = false
                                ),
                                onEnableAlwaysOn = {},
                                onDismiss = {}
                            )
                        }
                        "03-conversation-gps-read" -> {
                            ScaffoldShell("Alex Rivera", "Connected · 2", MeshScreenTab.CONVERSATION, verified = true) {
                                ConversationScreen(
                                    state = baseState.copy(selectedTab = MeshScreenTab.CONVERSATION),
                                    messages = directMessages,
                                    edit = {}, send = {}, retry = {}, read = { _, _ -> }, select = {}, delete = {}, sendPin = {}
                                )
                            }
                        }
                        "04-channels" -> {
                            ScaffoldShell("Channels", "Connected · 2", MeshScreenTab.CHANNELS) {
                                ChannelsScreen(baseState, {}, { _, _ -> })
                            }
                        }
                        "05-channel-chat" -> {
                            ScaffoldShell("#rescue-ops", "Connected · 2", MeshScreenTab.CHANNEL) {
                                ChannelConversationScreen(
                                    state = baseState.copy(selectedTab = MeshScreenTab.CHANNEL),
                                    edit = {}, send = {}, read = { _, _ -> }, leave = {}, delete = {}, sendPin = {}
                                )
                            }
                        }
                        "06-dynamic-group" -> {
                            ScaffoldShell("Trail Rescue Team", "Connected · 2", MeshScreenTab.GROUP) {
                                GroupConversationScreen(
                                    state = baseState.copy(selectedTab = MeshScreenTab.GROUP),
                                    edit = {}, send = {}, retry = {}, read = { _, _ -> }, leave = {},
                                    invite = {}, delete = {}, addMember = {}, removeMember = {}, sendPin = {}
                                )
                            }
                        }
                        "07-qr-pairing" -> {
                            ScaffoldShell("Pairing and security", "Connected · 2", MeshScreenTab.PAIRING) {
                                LazyColumn(contentPadding = PaddingValues(16.dp)) {
                                    item { PairingPanel(localIdentity, localId, "Dhuna", active = false) }
                                }
                            }
                        }
                        "08-history-search" -> {
                            ScaffoldShell("Search history", "Connected · 2", MeshScreenTab.SEARCH) {
                                SearchScreen(
                                    state = baseState.copy(selectedTab = MeshScreenTab.SEARCH),
                                    onQueryChange = {}, onScopeChange = {}, onContactFilterChange = {},
                                    onGroupFilterChange = {}, onChannelFilterChange = {},
                                    onDatePresetChange = {}, onOpenResult = {}
                                )
                            }
                        }
                        "09-bluetooth-off-popup" -> {
                            ScaffoldShell("MeshLink", "Mesh off", MeshScreenTab.CHATS, active = false) {
                                ChatsScreen(baseState.copy(isNetworkingActive = false), conversations(localId, allMessages), {}, {}, {}, {})
                            }
                            BluetoothOffEmergencyDialog(onTurnBluetoothOn = {}, onDismiss = {})
                        }
                        "10-settings-always-on" -> {
                            ScaffoldShell("Settings", "Connected · 2", MeshScreenTab.SETTINGS) {
                                SettingsScreen(
                                    state = baseState.copy(selectedTab = MeshScreenTab.SETTINGS),
                                    onBack = {}, onTheme = {}, onNotifications = {}, onPrivatePreview = {},
                                    onPermission = {}, onSystemSettings = {}, onIdentity = {}, navigate = {},
                                    onAlwaysOnMesh = {}, onBatterySettings = {}, onSetupPermissions = {},
                                    onReadReceipts = {}, onOverlaySettings = {}, onAppInfoSettings = {},
                                    onFullScreenAlertSettings = {}, onTestEmergencyPopup = {}
                                )
                            }
                        }
                    }
                }
            }
        }

        val shots = listOf(
            "00-chats-home",
            "01-profile-setup",
            "02-emergency-onboarding",
            "03-conversation-gps-read",
            "04-channels",
            "05-channel-chat",
            "06-dynamic-group",
            "07-qr-pairing",
            "08-history-search",
            "09-bluetooth-off-popup",
            "10-settings-always-on"
        )
        for (name in shots) {
            compose.runOnIdle { shot = name }
            compose.waitForIdle()
            if (name == "07-qr-pairing") {
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithContentDescription("Your MeshLink pairing QR code")
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }
            Thread.sleep(350)
            compose.waitForIdle()
            if (name == "06-dynamic-group") {
                capture("06a-dynamic-group-chat")
                compose.onNodeWithText("Members (3)").performClick()
                compose.waitForIdle()
                Thread.sleep(350)
                capture("06b-dynamic-group-members")
                continue
            }
            capture(name)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ScaffoldShell(
        title: String,
        status: String,
        tab: MeshScreenTab,
        active: Boolean = true,
        verified: Boolean = false,
        content: @Composable () -> Unit
    ) {
        val bottomTabs = listOf(MeshScreenTab.CHATS, MeshScreenTab.CHANNELS, MeshScreenTab.NEARBY, MeshScreenTab.SETTINGS)
        Scaffold(
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    title = {
                        Column {
                            if (tab == MeshScreenTab.CONVERSATION) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    IdentityAvatar(title)
                                    ParticipantName(title, verified, MaterialTheme.typography.titleLarge)
                                }
                            } else {
                                ParticipantName(title, false, MaterialTheme.typography.titleLarge)
                            }
                            MeshStatus(status, active)
                        }
                    },
                    navigationIcon = {
                        if (tab !in bottomTabs) IconButton(onClick = {}) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    },
                    actions = {
                        if (tab == MeshScreenTab.CHATS || tab == MeshScreenTab.CHANNELS) {
                            IconButton(onClick = {}) { Icon(Icons.Default.Search, "Search history") }
                        }
                    }
                )
            },
            bottomBar = {
                if (tab in bottomTabs) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.background, tonalElevation = 0.dp) {
                        bottomTabs.forEach { item ->
                            val (label, icon) = when (item) {
                                MeshScreenTab.CHATS -> "Chats" to Icons.AutoMirrored.Filled.Chat
                                MeshScreenTab.CHANNELS -> "Channels" to Icons.Default.Tag
                                MeshScreenTab.NEARBY -> "Nearby" to Icons.Default.Bluetooth
                                else -> "Settings" to Icons.Default.Settings
                            }
                            NavigationBarItem(tab == item, {}, { Icon(icon, label) }, label = { Text(label) })
                        }
                    }
                }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.widthIn(max = MeshSpace.contentWidth).fillMaxSize()) {
                    content()
                }
            }
        }
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "feature-showcase").apply { mkdirs() }
        // Use uiAutomation.takeScreenshot() so AlertDialogs (Onboarding, Members, Bluetooth-Off Popup) are captured over the screen!
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: compose.onRoot().captureToImage().asAndroidBitmap()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
