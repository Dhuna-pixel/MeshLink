package com.meshlink.app.data.repository

import android.content.Context
import com.meshlink.app.data.transport.AndroidBleGattTransport
import com.meshlink.app.data.transport.MeshTransport
import com.meshlink.app.security.*
import com.meshlink.app.data.transport.TransportEvent
import com.meshlink.app.domain.models.ForwardingDecision
import com.meshlink.app.domain.models.LogLevel
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.domain.models.NetworkLogEntry
import com.meshlink.app.domain.models.Node
import com.meshlink.app.domain.models.NodeStatus
import com.meshlink.app.domain.routing.RoutingEngine
import com.meshlink.app.utils.IdGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

/**
 * Transport execution modes supported by MeshLink.
 */
enum class TransportMode {
    /** Primary Review III Transport: Hardware BLE GATT Dual-Role mesh */
    BLE_GATT
}

/**
 * Central repository managing the MeshLink node state, network discovery, message routing,
 * and event logging.
 *
 * Coordinates between the [RoutingEngine] (pure domain logic) and the active [MeshTransport].
 */
class MeshRepository(
    private val context: Context,
    private val routingEngine: RoutingEngine = RoutingEngine()
) {
    val appPreferences = com.meshlink.app.data.preferences.AppPreferencesStore(
        com.meshlink.app.data.preferences.AndroidPreferenceStorage(context,"mesh_settings"))
    val messageNotifier = com.meshlink.app.data.notifications.AndroidMessageNotifier(context)
    val identity = Identity(context)
    private val journal = MessageJournal(context)
    private val receivedInbox by lazy {
        val vault = Vault(context,"mesh_inbox_v2")
        val legacy = context.getSharedPreferences("mesh_received",Context.MODE_PRIVATE)
        legacy.getString("received",null)?.let { old ->
            if (vault.get("received") == null) vault.put("received",old)
            check(legacy.edit().remove("received").commit())
        }
        com.meshlink.app.domain.notifications.ReceivedMessageStore(vault)
    }
    @Volatile private var appInForeground: Boolean = false
    fun isAppInForeground(): Boolean = appInForeground
    fun setAppForeground(foreground: Boolean) { appInForeground = foreground }

    private val deliveryNotifications by lazy {
        com.meshlink.app.domain.notifications.DeliveredMessageNotifications(
            localId = { _currentNode.value.nodeId }, preferences = { appPreferences.state.value },
            systemAllowed = messageNotifier::permitted, inbox = receivedInbox,
            senderName = { id -> identity.participant(id)?.name },
            post = messageNotifier::post,
            shouldSuppress = { appInForeground })
    }
    fun hasReceivedMessage(target: com.meshlink.app.domain.notifications.NotificationTarget): Boolean {
        val owner = _currentNode.value.nodeId
        return target.senderId != owner && !journal.isDeleted(owner,target.senderId,target.messageId) && (journal.contains(owner,target.senderId,target.messageId) || receivedInbox.find(owner,target) != null)
    }
    fun notificationGroupId(target: com.meshlink.app.domain.notifications.NotificationTarget): String? {
        val packet = messages.value.find { it.sourceId == target.senderId && it.messageId == target.messageId }
            ?: journal.load(currentNode.value.nodeId).firstOrNull { it.first.sourceId == target.senderId && it.first.messageId == target.messageId }?.first
            ?: receivedInbox.find(currentNode.value.nodeId, target)
        return packet?.group?.chat?.id
    }
    fun notificationChannelName(target: com.meshlink.app.domain.notifications.NotificationTarget): String? {
        val packet = messages.value.find { it.sourceId == target.senderId && it.messageId == target.messageId }
            ?: journal.load(currentNode.value.nodeId).firstOrNull { it.first.sourceId == target.senderId && it.first.messageId == target.messageId }?.first
            ?: receivedInbox.find(currentNode.value.nodeId, target)
        return packet?.channel?.channelName?.takeIf { it.isNotBlank() }
    }
    private val repositoryScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    private val preferences = context.getSharedPreferences("mesh_identity", Context.MODE_PRIVATE)
    private val stableId = preferences.getString("id", null) ?: java.util.UUID.randomUUID().toString().also {
        preferences.edit().putString("id", it).apply()
    }
    private val groupStore = GroupStore(Vault(context, "mesh_groups_v1"), stableId)
    val groups = MutableStateFlow(groupStore.chats())
    val leftGroups = MutableStateFlow(groupStore.left())
    val hiddenGroups = MutableStateFlow(groupStore.hidden())
    val removedGroups = MutableStateFlow(groupStore.removed())
    val groupExits = MutableStateFlow(groupStore.exits())
    private fun refreshGroups() {
        groups.value = groupStore.chats()
        hiddenGroups.value = groupStore.hidden()
        leftGroups.value = groupStore.left()
        removedGroups.value = groupStore.removed()
        groupExits.value = groupStore.exits()
    }

    private val channelStore = ChannelStore(Vault(context, "mesh_channels_v1"), stableId)
    val channels = MutableStateFlow(channelStore.channels())
    private fun refreshChannels() { channels.value = channelStore.channels() }

    fun joinChannel(name: String, passphrase: String = ""): ChannelSubscription {
        val sub = channelStore.join(name, passphrase)
        refreshChannels()
        log("CHANNEL", "Joined ${sub.name} (${if (sub.isProtected) "passphrase-protected" else "open"})")
        return sub
    }

    fun leaveChannel(name: String) {
        channelStore.leave(name)
        refreshChannels()
        log("CHANNEL", "Left $name")
    }

    fun sendChannelMessage(channelName: String, payload: String): MessagePacket? {
        val sub = channelStore.find(channelName) ?: return null
        val text = payload.trim()
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > 2000 || !_isNetworkingActive.value) return null
        val engine = aodv ?: return null
        val current = _currentNode.value
        val messageId = IdGenerator.generateMessageId()
        val localPacket = routingEngine.createLocalPacket(
            messageId = messageId,
            sourceId = current.nodeId,
            sourceName = current.nodeName,
            destinationId = ChannelCodec.BROADCAST_DESTINATION,
            destinationName = sub.name,
            payload = text,
            initialTtl = 6
        ).copy(
            channel = ChannelEnvelope(
                version = 1,
                topicId = sub.topicId,
                channelName = sub.name,
                encrypted = sub.isProtected
            )
        )
        try {
            journal.save(current.nodeId, localPacket, "Broadcasting")
            _messages.update { (listOf(localPacket) + it).take(500) }
            deliveryStatus(messageId, "Broadcasting")
            repositoryScope.launch {
                try {
                    val sealed = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        ChannelCodec.seal(localPacket, sub, identity.signing())
                            .copy(senderProfile = identity.profile(current).export())
                    }
                    if (engine !== aodv) {
                        deliveryStatus(messageId, "Failed: mesh restarted")
                        return@launch
                    }
                    val peersReached = engine.broadcast(sealed)
                    deliveryStatus(
                        messageId,
                        if (peersReached > 0) "Broadcast to $peersReached neighbor${if (peersReached == 1) "" else "s"}"
                        else "No connected neighbors"
                    )
                } catch (e: Exception) {
                    deliveryStatus(messageId, "Failed: broadcast could not start")
                }
            }
            return localPacket
        } catch (_: Exception) {
            storageFailure()
            return null
        }
    }

    suspend fun searchHistory(query: com.meshlink.app.domain.search.HistorySearchQuery): List<com.meshlink.app.domain.search.HistorySearchResult> {
        val owner = _currentNode.value.nodeId
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            val profiles = identity.profiles()
            val pins = runCatching { identity.peers() }.getOrDefault(emptyList()).associateBy { it.id }
            val resolver: (String) -> String = { id ->
                profiles[id]?.profile?.card?.name ?: pins[id]?.name ?: ""
            }
            runCatching { journal.search(owner, query, resolver) }
                .getOrElse {
                    com.meshlink.app.domain.search.HistorySearch.filter(owner, messages.value, query, resolver)
                }
        }
    }

    // Keep only transient group authorization metadata for in-flight packets after UI deletion.
    // No message body is retained here; this never becomes a wire deletion event.
    private val deletedGroupContexts = mutableMapOf<Triple<String,String,String>, Pair<GroupContext,Long>>()
    private fun packetGroup(packet: MessagePacket): GroupContext? {
        packet.group?.let { return it }
        val key = if (packet.ackFor != null) Triple(packet.destinationId,packet.sourceId,packet.ackFor)
            else Triple(packet.sourceId,packet.destinationId,packet.messageId)
        messages.value.find { Triple(it.sourceId,it.destinationId,it.messageId) == key }?.group?.let { return it }
        return synchronized(historyLock) {
            deletedGroupContexts.entries.removeAll { it.value.second <= System.currentTimeMillis() }
            deletedGroupContexts[key]?.first
        }
    }

    internal fun outgoingPeer(packet: MessagePacket): PeerCard? {
        val group = packetGroup(packet)
        if (group == null) return identity.participant(packet.destinationId)
        if (packet.ackFor == null && group.chat.id in leftGroups.value && group.kind != "exit") return null
        if (packet.ackFor == null && group.chat.id in removedGroups.value) return null
        if (group.kind == "removed" && packet.sourceId == group.chat.creator) {
            return identity.linkCard(packet.destinationId)
        }
        if (group.kind in setOf("created", "invite", "roster_update") && packet.destinationId in identity.blocked()) return null
        return identity.linkCard(packet.destinationId)?.takeIf { group.chat.member(it.id)?.sameKeys(it) == true }
    }

    internal fun incomingAllowed(packet: MessagePacket): Boolean {
        packet.group?.let { return groupStore.canReceive(it, packet.sourceId, identity.blocked()) }
        if (packet.ackFor != null) {
            if (packetGroup(packet) != null) return true
        }
        return packet.sourceId !in identity.blocked()
    }

    fun createGroup(name: String, memberIds: Set<String>): GroupChat {
        require(name.trim().isNotEmpty() && name.trim().length <= 64)
        require(memberIds.size in 1 until GroupChat.MAX_MEMBERS && stableId !in memberIds)
        val members = listOf(identity.profile(currentNode.value)) + memberIds.sorted().map {
            requireNotNull(identity.participant(it)) { "A selected participant is unavailable or blocked" }
            requireNotNull(identity.profiles()[it]) { "Wait for this participant's signed profile" }
        }
        val chat = GroupChat(java.util.UUID.randomUUID().toString(), name.trim(), stableId, members).sign(identity.signing())
        chat.verify()
        groupStore.remember(chat)
        groups.value = groupStore.chats()
        return chat
    }

    fun leaveGroup(id: String) {
        if (id in leftGroups.value) return
        val exit = groupStore.leave(id)
        refreshGroups()
        messages.value.filter { it.sourceId == stableId && it.group?.chat?.id == id }.forEach {
            aodv?.cancelMessage(it.messageId, "Failed: you left the group")
        }
        sendGroupEvent(id, "Left the group (${exit.count}/3 exits)", "exit", exit = exit)
    }

    fun inviteBack(id: String, member: String): Boolean {
        val exit = groupStore.exit(id, member)
        if (!exit.left || exit.count >= 3 || member in identity.blocked() || id in leftGroups.value || id in removedGroups.value) return false
        return sendGroupEvent(id, "Invited you back to the group", "invite", member, exit)
    }

    fun addGroupMember(id: String, memberId: String): Boolean {
        val chat = groups.value.find { it.id == id } ?: return false
        if (chat.creator != stableId || id in leftGroups.value || id in removedGroups.value) return false
        if (chat.members.size >= GroupChat.MAX_MEMBERS || chat.member(memberId) != null) return false
        if (identity.participant(memberId) == null) return false
        val memberProfile = identity.profiles()[memberId] ?: return false
        return try {
            val refreshedMembers = chat.members.map { existing ->
                if (existing.profile.card.id == stableId) identity.profile(currentNode.value) else existing
            } + memberProfile
            val updated = chat.withRoster(refreshedMembers, identity.signing())
            groupStore.remember(updated)
            refreshGroups()
            sendGroupEvent(id, "Added ${memberProfile.profile.card.name} to the group (v${updated.version})", "roster_update")
            true
        } catch (_: Exception) { false }
    }

    fun removeGroupMember(id: String, memberId: String): Boolean {
        val chat = groups.value.find { it.id == id } ?: return false
        if (chat.creator != stableId || id in leftGroups.value || memberId == stableId) return false
        val target = chat.member(memberId) ?: return false
        return try {
            val refreshedMembers = chat.members.filterNot { it.profile.card.id == memberId }.map { existing ->
                if (existing.profile.card.id == stableId) identity.profile(currentNode.value) else existing
            }
            val updated = chat.withRoster(refreshedMembers, identity.signing())
            groupStore.remember(updated)
            refreshGroups()
            messages.value.filter { it.sourceId == stableId && it.destinationId == memberId && it.group?.chat?.id == id }.forEach {
                aodv?.cancelMessage(it.messageId, "Failed: member removed from group")
            }
            // Notify the removed member directly with the creator-signed higher-version roster.
            sendGroupRemovedNotice(updated, target)
            // Notify remaining active members of the updated roster.
            sendGroupEvent(id, "Removed ${target.name} from the group (v${updated.version})", "roster_update")
            true
        } catch (_: Exception) { false }
    }

    private fun sendGroupRemovedNotice(updated: GroupChat, removedMember: PeerCard) {
        val current = currentNode.value
        val context = GroupContext(updated, java.util.UUID.randomUUID().toString(), "removed")
        val packet = routingEngine.createLocalPacket(
            IdGenerator.generateMessageId(), current.nodeId, current.nodeName,
            removedMember.id, removedMember.name,
            "Removed you from ${updated.name} (v${updated.version})", 16
        ).copy(group = context)
        runCatching {
            journal.save(current.nodeId, packet, "Queued")
            dispatch(packet)
        }
    }

    private val voicePayloads by lazy { VoicePayloadService(context, identity, journal) }
    private val voiceTransfer by lazy { com.meshlink.app.domain.voice.VoiceTransfer(
        java.io.File(context.cacheDir, "voice-network"), repositoryScope,
        { currentNode.value.nodeId },
        { id -> identity.peer(id)?.let { identity.participant(id)?.sameKeys(it) } == true },
        { destination, wire ->
            val packet = routingEngine.createLocalPacket(IdGenerator.generateMessageId(), currentNode.value.nodeId,
                currentNode.value.nodeName, destination, "", wire.encode(), 16)
            log("VOICE", "${wire.transfer} ${wire.kind} index=${wire.index} packet=${packet.messageId}")
            val voiceEngine = aodv
            dispatch(packet)
            try { kotlinx.coroutines.withTimeout(125_000) {
                while (true) {
                    val status = deliveryStatuses.value[packet.messageId].orEmpty()
                    check(!status.startsWith("Failed")) { status }
                    if (status.startsWith("Delivered")) break
                    check(aodv === voiceEngine) { "Mesh session changed" }
                    kotlinx.coroutines.delay(100)
                }
            } } finally {
                voiceEngine?.cancelMessage(packet.messageId,"Failed: voice packet owner finished")
            }
        },
        { payload, completedPacket ->
            voicePayloads.decrypt(payload, currentNode.value.nodeId).delete()
            val packet = kotlinx.coroutines.withContext(Dispatchers.IO) { journal.load(currentNode.value.nodeId)
                .first { it.first.messageId == payload.metadata.transferId && it.first.sourceId == payload.metadata.sourceId }.first }
            _messages.update { (listOf(packet) + it.filterNot { old -> old.messageId == packet.messageId && old.sourceId == packet.sourceId }).take(500) }
            unread.value = journal.unread(currentNode.value.nodeId)
            // Preserve actual END packet route evidence for endpoint notification policy.
            runCatching { deliveryNotifications.onDelivered(packet.copy(hopCount = completedPacket.hopCount, ttl = completedPacket.ttl, routeHistory = completedPacket.routeHistory)) }
        },
        { sender, transfer -> kotlinx.coroutines.withContext(Dispatchers.IO) {
            journal.voiceReceipt(currentNode.value.nodeId, sender, transfer) != null
        } }, diagnostic = { log("VOICE",it) }) }
    val voiceTransferStates get() = voiceTransfer.states
    /** Production entry point; no UI sending state is fabricated. Caller retains payload ownership. */
    fun sendVoicePayload(payload: VoicePayloadService.Payload) {
        require(isNetworkingActive.value)
        error("Voice notes are retired")
        repositoryScope.launch {
            voiceTransfer.states.collect { states ->
                val state = states[payload.metadata.transferId] ?: return@collect
                deliveryStatus(payload.metadata.transferId, state)
                if (state == "Delivered" || state.startsWith("Failed")) {
                    payload.encryptedFile.delete()
                    throw kotlinx.coroutines.CancellationException("Voice transfer finished")
                }
            }
        }
    }
    private val voiceQueueWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val admittedDrafts = linkedSetOf<String>()
    private val queueAdmission = kotlinx.coroutines.sync.Mutex()
    private var activeQueuedVoice: String? = null
    private val canceledVoice = mutableSetOf<String>()
    suspend fun sendVoiceDraft(draft: java.io.File, recipient: String, durationMs: Long) {
        check(false) { "Voice notes are retired" }
        queueAdmission.lock()
        try {
            val draftKey="${draft.canonicalPath}:${draft.length()}:${draft.lastModified()}"
            if (draftKey in admittedDrafts) return
            val owner=currentNode.value.nodeId
            val peer=requireNotNull(identity.peer(recipient)) { "Verify this recipient before sending voice." }
            check(identity.participant(recipient)?.sameKeys(peer) == true) { "Recipient is blocked or identity changed." }
            val packet=kotlinx.coroutines.withContext(Dispatchers.IO) {
                require(draft.length() in 1..(95 * 1024).toLong()) { "Recording is empty or too large" }
                val id=java.util.UUID.randomUUID().toString()
                val size=draft.length().toInt()
                val metadata=VoicePayloadMetadata(transferId=id,sourceId=owner,destinationId=recipient,conversationId=recipient,
                    createdAt=System.currentTimeMillis(),durationMs=durationMs,audioBytes=size,chunkCount=(size+511)/512)
                MessagePacket(id,owner,currentNode.value.nodeName,recipient,peer.name,"Voice message · ${durationMs/1000}s",
                    voice=metadata,voiceAudio=draft.readBytes().b64()).also { journal.enqueueVoice(owner,it) }
            }
            admittedDrafts.add(draftKey)
            if(admittedDrafts.size>64) admittedDrafts.remove(admittedDrafts.first())
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                _messages.update { listOf(packet)+it }
                deliveryStatus(packet.messageId,if(isNetworkingActive.value) "Queued" else "Waiting for mesh")
                voiceQueueWake.trySend(Unit)
            }
        } finally { queueAdmission.unlock() }
    }
    fun cancelQueuedVoice(id: String) {
        canceledVoice.add(id)
        if(activeQueuedVoice==id) Unit /* legacy voice transfer disabled */
        repositoryScope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) { journal.finishQueuedVoice(currentNode.value.nodeId,id,"Canceled") }
            deliveryStatus(id,"Canceled"); voiceQueueWake.trySend(Unit)
        }
    }
    private suspend fun drainVoiceQueue() {
        while(isNetworkingActive.value && connectedNodes.value.isNotEmpty() && !loadingHistory.value) {
            val owner=currentNode.value.nodeId
            val packet=kotlinx.coroutines.withContext(Dispatchers.IO) { journal.queuedVoiceHead(owner) } ?: return
            if(packet.messageId in canceledVoice) return
            activeQueuedVoice=packet.messageId
            var plain: java.io.File?=null
            var payload: VoicePayloadService.Payload?=null
            var terminal="Failed: voice preparation failed"
            try {
                plain=kotlinx.coroutines.withContext(Dispatchers.IO) {
                    java.io.File.createTempFile("voice-queue-", ".m4a",context.cacheDir).also { it.writeBytes(requireNotNull(packet.voiceAudio).bytes64()) }
                }
                payload=voicePayloads.encrypt(plain!!,owner,packet.destinationId,packet.destinationId,packet.voice!!.durationMs,packet.messageId)
                check(isNetworkingActive.value && owner==currentNode.value.nodeId) { "Mesh stopped" }
                if(packet.messageId in canceledVoice) throw kotlinx.coroutines.CancellationException("Canceled")
                voiceTransfer.send(payload)
                val observer=repositoryScope.launch {
                    voiceTransfer.states.collect { states -> states[packet.messageId]?.let { deliveryStatus(packet.messageId,it) } }
                }
                try { voiceTransfer.awaitFinished(packet.messageId) } finally { observer.cancel() }
                terminal=voiceTransfer.states.value[packet.messageId] ?: "Failed: confirmation unavailable"
            } catch(e: Exception) {
                log("VOICE", "queue id=${packet.messageId} exception=${e.javaClass.simpleName}")
            } finally { plain?.delete(); payload?.encryptedFile?.delete(); activeQueuedVoice=null }
            if(packet.messageId in canceledVoice) terminal="Canceled"
            else if(terminal != "Delivered" && (!isNetworkingActive.value || connectedNodes.value.isEmpty())) {
                deliveryStatus(packet.messageId,"Waiting for mesh"); return
            }
            kotlinx.coroutines.withContext(Dispatchers.IO) { journal.finishQueuedVoice(owner,packet.messageId,terminal) }
            deliveryStatus(packet.messageId,terminal)
        }
    }

    suspend fun prepareVoicePayload(draft: java.io.File, recipient: String, durationMs: Long): VoicePayloadService.Payload =
        voicePayloads.encrypt(draft, currentNode.value.nodeId, recipient, recipient, durationMs)

    internal fun deliverIncoming(packet: MessagePacket) {
        synchronized(historyLock) {
            if (packet.destinationId == ChannelCodec.BROADCAST_DESTINATION && packet.channel != null) {
                if (packet.sourceId == currentNode.value.nodeId || packet.sourceId in identity.blocked()) return
                val senderCard = identity.linkCard(packet.sourceId) ?: return
                val opened = runCatching {
                    ChannelCodec.open(packet, channelStore.channels(), senderCard.cert().publicKey, System.currentTimeMillis())
                }.getOrNull() ?: return
                val (sub, channelPacket) = opened
                val local = currentNode.value.nodeId
                if (!journal.deliverOnce(local, channelPacket)) return
                _messages.update { (listOf(channelPacket) + it.filterNot { old -> old.sourceId == channelPacket.sourceId && old.messageId == channelPacket.messageId }).take(500) }
                unread.value = journal.unread(local)
                runCatching { deliveryNotifications.onDelivered(channelPacket) }
                log("CHANNEL", "Received broadcast in ${sub.name} from ${channelPacket.sourceName.ifBlank { channelPacket.sourceId }}", LogLevel.SUCCESS)
                return
            }
            require(incomingAllowed(packet))
            if (packet.payload.startsWith(com.meshlink.app.domain.voice.VoiceWire.PREFIX)) {
                // Retired voice protocol: do not instantiate transfer workers.
                return
            }
            com.meshlink.app.domain.models.ReadReceipt.parse(packet.payload)?.let { receipt ->
                if (packet.group != null || packet.channel != null) return
                val local = currentNode.value.nodeId
                if (!journal.consume(packet.sourceId, packet.messageId, packet.timestamp)) return
                val knownToSender = (messages.value + journal.load(local).map { it.first })
                    .filter { it.sourceId == local && it.destinationId == packet.sourceId }
                    .map { it.messageId }
                    .toSet()
                val matched = receipt.ids.filter { it in knownToSender }
                matched.forEach { msgId -> deliveryStatus(msgId, "Read") }
                if (matched.isNotEmpty()) {
                    log("READ-RECEIPT", "Marked ${matched.size} message(s) read by ${packet.sourceName.ifBlank { packet.sourceId }}", LogLevel.INFO)
                }
                return
            }
            acceptGroup(packet)
            val local = currentNode.value.nodeId
            if (!journal.deliverOnce(local, packet)) return
            packet.group?.let { groupStore.show(it.chat.id); refreshGroups() }
            _messages.update { (listOf(packet) + it.filterNot { old -> old.sourceId == packet.sourceId && old.messageId == packet.messageId }).take(500) }
            unread.value = journal.unread(local)
            runCatching { deliveryNotifications.onDelivered(packet) }
            log("DELIVER", "Message delivered: ${packet.getSummary()}", LogLevel.SUCCESS)
        }
    }

    private fun acceptGroup(packet: MessagePacket) {
        val chat = packet.group?.chat ?: return
        require(incomingAllowed(packet))
        val local = identity.profile(currentNode.value).profile.card
        if (packet.group.kind != "removed") {
            require(chat.member(local.id)?.sameKeys(local) == true)
        }
        groups.value.find { it.id == chat.id }?.let { existing ->
            require(existing.creator == chat.creator && chat.version >= existing.version)
            if (chat.version == existing.version) require(existing == chat)
        }
        chat.members.filter { it.profile.card.id != local.id }.forEach { identity.learn(it, local) }
        groupStore.remember(chat)
        val rejoining = packet.group.kind == "invite" && chat.id in leftGroups.value
        groupStore.applyEvent(packet.group, packet.sourceId)
        refreshGroups()
        if (rejoining) sendGroupEvent(chat.id, "Rejoined the group", "joined", exit = groupStore.exit(chat.id, stableId))
    }

    fun sendGroup(id: String, text: String, created: Boolean = false): Boolean =
        sendGroupEvent(id, text, if (created) "created" else "message")

    private fun sendGroupEvent(id: String, text: String, kind: String, only: String? = null, exit: GroupExit = GroupExit()): Boolean {
        val chat = groups.value.find { it.id == id } ?: return false
        if ((id in leftGroups.value && kind != "exit") || id in removedGroups.value || text.toByteArray().size !in 1..2000) return false
        val current = currentNode.value
        // A normal message carries the author's rejoin generation, repairing a missed joined notice.
        val generation = if (kind == "message") groupStore.exit(id, current.nodeId) else exit
        val group = GroupContext(chat, java.util.UUID.randomUUID().toString(), kind, generation.count, generation.token)
        val packets = chat.members.map { it.profile.card }.filter { it.id != current.nodeId && (only == null || it.id == only) &&
            (kind in setOf("exit", "invite", "joined", "roster_update") || !groupStore.exit(id, it.id).left) }.map { member ->
            routingEngine.createLocalPacket(IdGenerator.generateMessageId(), current.nodeId, current.nodeName,
                member.id, member.name, text, 16).copy(group = group)
        }
        if (packets.isEmpty()) return false
        return try {
            journal.saveBatch(current.nodeId, packets)
            _messages.update { (packets + it).take(500) }
            packets.forEach(::dispatch)
            true
        } catch (_: Exception) { storageFailure(); false }
    }

    private var aodv: com.meshlink.app.domain.routing.AodvEngine? = null
    val connectNotice = MutableStateFlow("")
    val connectionProblem = MutableStateFlow(false)
    val bluetoothStatus = MutableStateFlow("Checking")
    val knownNodes = MutableStateFlow<List<Node>>(emptyList())
    val routes = MutableStateFlow<List<com.meshlink.app.domain.routing.AodvRoute>>(emptyList())
    val deliveryStatuses = MutableStateFlow<Map<String, String>>(emptyMap())
    // Transports
    val bleTransport: AndroidBleGattTransport by lazy {
        AndroidBleGattTransport(context, identity)
    }


    private var activeTransport: MeshTransport = bleTransport

    // =========================================================================
    // STATE FLOWS
    // =========================================================================
    private val _currentNode = MutableStateFlow(
        Node(
            nodeId = stableId,
            about = preferences.getString("about", "").orEmpty(),
            nodeName = preferences.getString("name", null) ?: "Mesh-${stableId.take(6)}",
            status = NodeStatus.DISCONNECTED
        )
    )
    val currentNode: StateFlow<Node> = _currentNode.asStateFlow()

    private val _discoveredNodes = MutableStateFlow<List<Node>>(emptyList())
    val discoveredNodes: StateFlow<List<Node>> = _discoveredNodes.asStateFlow()

    private val _connectedNodes = MutableStateFlow<List<Node>>(emptyList())
    val connectedNodes: StateFlow<List<Node>> = _connectedNodes.asStateFlow()

    private val _messages = MutableStateFlow<List<MessagePacket>>(emptyList())
    val messages: StateFlow<List<MessagePacket>> = _messages.asStateFlow()

    private val _networkLogs = MutableStateFlow<List<NetworkLogEntry>>(emptyList())
    val networkLogs: StateFlow<List<NetworkLogEntry>> = _networkLogs.asStateFlow()

    private val _isNetworkingActive = MutableStateFlow(false)
    val isNetworkingActive: StateFlow<Boolean> = _isNetworkingActive.asStateFlow()

    // Default transport is BLE GATT for Review III
    private val _transportMode = MutableStateFlow(TransportMode.BLE_GATT)
    val transportMode: StateFlow<TransportMode> = _transportMode.asStateFlow()

    val demoTopology = MutableStateFlow(com.meshlink.app.domain.network.DemoTopology())

    @Synchronized fun configureDemo(topology: com.meshlink.app.domain.network.DemoTopology) {
        val wasActive = _isNetworkingActive.value
        if (wasActive) stopNetworking()
        bleTransport.configureDemo(topology)
        demoTopology.value = topology
        log("DEMO", if (topology.enabled) "Controlled BLE Demo Mode: allowed neighbors ${topology.permittedIds.joinToString()}" else "Normal BLE Mode: restrictions disabled")
        if (wasActive) startNetworking(_transportMode.value)
    }

    private fun storageFailure() { log("STORAGE", "Local message history could not be read or saved", LogLevel.ERROR) }
    val unread = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val loadingHistory = MutableStateFlow(true)
    private val pendingReadReceipts = mutableMapOf<String, MutableSet<String>>()

    fun markRead(peer: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        runCatching {
            journal.markRead(currentNode.value.nodeId, peer, ids)
            unread.update { previous -> previous.filterNot { it.first == peer && it.second in ids }.toSet() }
            messageNotifier.cancelMessages(ids.map { com.meshlink.app.domain.notifications.NotificationTarget(it, peer) }.toSet())
        }.onFailure { storageFailure() }

        if (!appPreferences.state.value.readReceiptsEnabled) return
        val local = currentNode.value.nodeId
        if (peer == local) return
        // Only send read receipts for direct and group messages, never for public broadcast channels.
        val channelIds = messages.value
            .filter { it.channel != null && it.sourceId == peer && it.messageId in ids }
            .map { it.messageId }
            .toSet()
        val eligible = ids - channelIds
        if (eligible.isEmpty()) return
        synchronized(pendingReadReceipts) {
            pendingReadReceipts.getOrPut(peer) { linkedSetOf() }.addAll(eligible)
        }
        flushReadReceipts(peer)
    }

    private fun flushReadReceipts(onlyPeer: String? = null) {
        if (!appPreferences.state.value.readReceiptsEnabled || !_isNetworkingActive.value) return
        val engine = aodv ?: return
        val current = _currentNode.value
        val batches = synchronized(pendingReadReceipts) {
            val peers = if (onlyPeer != null) listOf(onlyPeer) else pendingReadReceipts.keys.toList()
            peers.mapNotNull { peer ->
                val ids = pendingReadReceipts[peer]?.toList().orEmpty()
                if (ids.isEmpty()) null
                else if (identity.participant(peer) == null) null
                else {
                    pendingReadReceipts.remove(peer)
                    peer to ids
                }
            }
        }
        batches.forEach { (peerId, allIds) ->
            val peerCard = identity.participant(peerId) ?: return@forEach
            allIds.chunked(com.meshlink.app.domain.models.ReadReceipt.MAX_IDS_PER_PACKET).forEach { chunk ->
                val payload = runCatching { com.meshlink.app.domain.models.ReadReceipt(chunk).encode() }.getOrNull() ?: return@forEach
                val receiptPacket = routingEngine.createLocalPacket(
                    messageId = "RR-${java.util.UUID.randomUUID()}",
                    sourceId = current.nodeId,
                    sourceName = current.nodeName,
                    destinationId = peerId,
                    destinationName = peerCard.name,
                    payload = payload,
                    initialTtl = 16
                )
                repositoryScope.launch {
                    runCatching {
                        val sealed = kotlinx.coroutines.withContext(Dispatchers.IO) {
                            EndToEnd.seal(receiptPacket, identity.signing(), peerCard.wrappingKey())
                        }
                        if (engine === aodv && engine.hasSendCapacity()) {
                            engine.send(sealed)
                        } else {
                            synchronized(pendingReadReceipts) {
                                pendingReadReceipts.getOrPut(peerId) { linkedSetOf() }.addAll(chunk)
                            }
                        }
                    }
                }
            }
        }
    }

    fun clearNotificationsForChat(peerId: String) {
        if (peerId.isBlank()) return
        val owner = currentNode.value.nodeId
        val targets = (messages.value + receivedInbox.messages(owner))
            .filter { it.group == null && it.channel == null && it.sourceId == peerId }
            .map { com.meshlink.app.domain.notifications.NotificationTarget(it.messageId, it.sourceId) }
            .toSet()
        if (targets.isNotEmpty()) messageNotifier.cancelMessages(targets)
    }

    fun clearNotificationsForGroup(groupId: String) {
        if (groupId.isBlank()) return
        val owner = currentNode.value.nodeId
        val targets = (messages.value + receivedInbox.messages(owner))
            .filter { it.group?.chat?.id == groupId && it.sourceId != owner }
            .map { com.meshlink.app.domain.notifications.NotificationTarget(it.messageId, it.sourceId) }
            .toSet()
        if (targets.isNotEmpty()) messageNotifier.cancelMessages(targets)
    }

    fun clearNotificationsForChannel(channelName: String) {
        if (channelName.isBlank()) return
        val owner = currentNode.value.nodeId
        val targets = (messages.value + receivedInbox.messages(owner))
            .filter { it.channel?.channelName.equals(channelName, ignoreCase = true) && it.sourceId != owner }
            .map { com.meshlink.app.domain.notifications.NotificationTarget(it.messageId, it.sourceId) }
            .toSet()
        if (targets.isNotEmpty()) messageNotifier.cancelMessages(targets)
    }
    private val historyLock = Any()
    private val deletedOutgoingIds = mutableSetOf<String>()
    private var historyGeneration = 0L

    /** Local history only: do not cancel delivery, change IDs, or send any network event. */
    fun deleteMessageForMe(packet: MessagePacket): Boolean {
        val owner = currentNode.value.nodeId
        val isChannel = packet.channel != null
        if (!isChannel && packet.sourceId != owner && packet.destinationId != owner) return false
        // Membership notices remain protocol records; group chat text is deletable.
        if (packet.group != null && packet.group.kind != "message") return false
        val matches: (MessagePacket) -> Boolean = { candidate ->
            candidate.sourceId == packet.sourceId && if (packet.group == null)
                candidate.messageId == packet.messageId
            else candidate.group?.chat?.id == packet.group.chat.id && candidate.group.messageId == packet.group.messageId
        }
        return try {
            synchronized(historyLock) {
                val removed = (journal.load(owner).map { it.first } + receivedInbox.messages(owner) + messages.value + packet)
                    .filter(matches).distinctBy { it.sourceId to it.messageId }
                // Journal first: a failed legacy cleanup must never resurrect content on restart.
                journal.deleteForMe(owner, removed)
                removed.forEach { removedPacket -> removedPacket.group?.let { group ->
                    deletedGroupContexts[Triple(removedPacket.sourceId,removedPacket.destinationId,removedPacket.messageId)] =
                        group to (System.currentTimeMillis() + EndToEnd.LIFETIME)
                } }
                runCatching { receivedInbox.removeMessages(owner, matches) }.onFailure { storageFailure() }
                historyGeneration++
                _messages.update { it.filterNot(matches) }
                unread.value = journal.unread(owner)
                messageNotifier.cancelMessages(removed.map { com.meshlink.app.domain.notifications.NotificationTarget(it.messageId,it.sourceId) }.toSet())
                if (loadingHistory.value) restoreHistory(owner)
            }
            true
        } catch (_: Exception) { storageFailure(); false }
    }

    fun deleteConversation(peer: String): Boolean = deleteHistory { packet ->
        packet.group == null && packet.channel == null && ((packet.sourceId == stableId && packet.destinationId == peer) ||
            (packet.sourceId == peer && packet.destinationId == stableId))
    }

    fun deleteChannelHistory(channelName: String): Boolean = deleteHistory { packet ->
        packet.channel != null && packet.channel.channelName.equals(channelName, ignoreCase = true)
    }

    fun deleteGroup(id: String): Boolean {
        if (groups.value.none { it.id == id }) return false
        // Keep only unsent departure notices as protocol outbox records; never discard exit counters.
        val deleted = deleteHistory { packet -> packet.group?.chat?.id == id &&
            !(packet.sourceId == stableId && packet.group.kind == "exit" && deliveryStatuses.value[packet.messageId]?.startsWith("Delivered") != true) }
        if (!deleted) return false
        return runCatching { groupStore.hide(id); refreshGroups(); true }.getOrElse { storageFailure(); false }
    }

    private fun deleteHistory(matches: (MessagePacket) -> Boolean): Boolean {
        val owner = currentNode.value.nodeId
        return try {
            val removed = synchronized(historyLock) {
                val inboxMessages = receivedInbox.messages(owner).filter(matches)
                // Remove the fallback inbox first, so startup migration cannot restore deleted history.
                receivedInbox.removeMessages(owner, matches)
                journal.deleteMatching(owner, matches) + inboxMessages + messages.value.filter(matches)
            }.distinctBy { it.sourceId to it.messageId }
            val outgoing = removed.filter { it.sourceId == owner }.map { it.messageId }.toSet()
            outgoing.forEach { aodv?.cancelMessage(it, "Failed: conversation deleted") }
            canceledVoice.addAll(outgoing)
            if(activeQueuedVoice in outgoing) Unit /* legacy voice transfer disabled */
            deletedOutgoingIds.addAll(outgoing)
            historyGeneration++
            _messages.update { it.filterNot(matches) }
            deliveryStatuses.update { it - outgoing }
            unread.value = journal.unread(owner)
            messageNotifier.cancelMessages(removed.map { com.meshlink.app.domain.notifications.NotificationTarget(it.messageId, it.sourceId) }.toSet())
            if (loadingHistory.value) restoreHistory(owner)
            true
        } catch (_: Exception) { storageFailure(); false }
    }
    private fun restoreHistory(owner: String) {
        loadingHistory.value = true
        unread.value = emptySet()
        val generation = ++historyGeneration
        _messages.value = emptyList()
        deliveryStatuses.value = emptyMap()
        repositoryScope.launch {
            runCatching {
                val saved = kotlinx.coroutines.withContext(Dispatchers.IO) { synchronized(historyLock) {
                    if (receivedInbox.messages(owner).any { journal.isDeleted(owner,it.sourceId,it.messageId) }) {
                        runCatching { receivedInbox.removeMessages(owner) { journal.isDeleted(owner,it.sourceId,it.messageId) } }
                            .onFailure { storageFailure() }
                    }
                    val records = journal.load(owner)
                    val ids = records.map { it.first.sourceId to it.first.messageId }.toSet()
                    val legacy = receivedInbox.messages(owner).filter { (it.sourceId to it.messageId) !in ids && !journal.isDeleted(owner,it.sourceId,it.messageId) }
                    legacy.forEach { journal.save(owner,it,"Received") }
                    records + legacy.map { it to "Received" }
                } }
                if (generation != historyGeneration || currentNode.value.nodeId != owner) return@launch
                _messages.update { live -> (live + saved.map { it.first }).distinctBy { it.sourceId to it.messageId }
                    .sortedByDescending { it.timestamp }.take(500) }
                unread.value = journal.unread(owner)
                val restored = saved.mapNotNull { (packet, status) ->
                    if (status == null || packet.sourceId != owner) null else packet.messageId to
                        if (status.startsWith("Read") || status.startsWith("Delivered") || status.startsWith("Failed") || status == "Canceled") status else if(packet.voice != null) "Waiting for mesh" else "Failed: session ended before confirmation"
                }.toMap()
                deliveryStatuses.update { restored + it }
            }.onFailure { storageFailure() }
            if (generation == historyGeneration) { loadingHistory.value = false; voiceQueueWake.trySend(Unit) }
        }
    }

    private fun deliveryStatus(id: String, status: String) {
        if (id in deletedOutgoingIds || id.startsWith("RR-")) return
        val merged = com.meshlink.app.domain.models.ReadReceipt.mergeStatus(deliveryStatuses.value[id], status)
        deliveryStatuses.update { (it + (id to merged)).entries.toList().takeLast(500).associate { entry -> entry.toPair() } }
        runCatching { journal.status(currentNode.value.nodeId, id, merged) }.onFailure { storageFailure() }
    }

    private val lastPendingReconnectMs = mutableMapOf<String, Long>()
    private var lastPendingProbeMs = 0L

    private fun nudgePendingReconnects(now: Long) {
        val engine = aodv ?: return
        if (!_isNetworkingActive.value) return
        val pendingDests = engine.pendingDestinations()
        if (pendingDests.isEmpty()) return
        val connectedIds = _connectedNodes.value.map { it.nodeId }.toSet()
        pendingDests.forEach { destId ->
            if (destId !in connectedIds) {
                val last = lastPendingReconnectMs[destId] ?: 0L
                if (now - last >= 5_000L) {
                    lastPendingReconnectMs[destId] = now
                    val peer = identity.linkCard(destId)
                    val tokenHex = com.meshlink.app.domain.network.DemoTopology.identityToken(destId)
                        .joinToString("") { "%02x".format(it) }
                    val nearby = _discoveredNodes.value.lastOrNull {
                        it.nodeId == destId || it.nodeId == "discovered-$tokenHex"
                    }
                    val hasGroup = messages.value.any { it.destinationId == destId && it.group != null }
                    bleTransport.nudgeReconnectForPending(destId, peer?.name ?: destId, nearby?.endpointId, hasGroup)
                }
            }
        }
        // If connected neighbors exist while messages are still pending, probe links every 10s so half-open links self-heal fast.
        if (connectedIds.isNotEmpty() && now - lastPendingProbeMs >= 10_000L) {
            lastPendingProbeMs = now
            engine.probeNeighbors()
        }
    }

    init {
        bleTransport.onRadioStateChanged = {
            aodv?.probeNeighbors()
        }
        // Legacy voice queues remain persisted, but are never scheduled.
        restoreHistory(stableId)
        repositoryScope.launch {
            while (true) {
                kotlinx.coroutines.delay(1_000)
                bluetoothStatus.value = try {
                    val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
                    if (adapter == null) "Unavailable" else if (adapter.isEnabled) "On" else "Off"
                } catch (_: SecurityException) { "Permission required" }
                // Repair missed disconnect delivery from authoritative transport state.
                val unhealthyPeers = _connectedNodes.value.filterNot { bleTransport.isReadyPeer(it.nodeId,it.endpointId) }
                unhealthyPeers.forEach { peer ->
                    aodv?.neighborDown(peer.nodeId)
                    log("MESH-HEALTH","event=stale_neighbor_removed peer=${peer.nodeId}")
                }
                if (unhealthyPeers.isNotEmpty()) {
                    _connectedNodes.update { nodes -> nodes.filterNot { node -> unhealthyPeers.any { it.nodeId == node.nodeId && it.endpointId == node.endpointId } } }
                    connectionProblem.value=true
                    bluetoothStatus.value="Recovering Bluetooth link"
                }
                aodv?.tick()
                routes.value = aodv?.snapshot() ?: emptyList()
                nudgePendingReconnects(System.currentTimeMillis())
                knownNodes.update { known -> known.filter { node -> _connectedNodes.value.any { it.nodeId == node.nodeId } || System.currentTimeMillis() - node.lastSeenTimestamp < 300_000 } }
                if (_transportMode.value == TransportMode.BLE_GATT) {
                    _isNetworkingActive.value = bleTransport.isRunning.value
                    if (!bleTransport.isRunning.value) {
                        _connectedNodes.value = emptyList(); aodv = null; routes.value = emptyList()
                        val now = System.currentTimeMillis()
                        if (com.meshlink.app.domain.network.AlwaysOnMeshPolicy.shouldRecoverDroppedTransport(
                                alwaysOn = appPreferences.state.value.alwaysOnMesh,
                                explicitlyStopped = isExplicitlyStopped(),
                                serviceRunning = isMeshServiceRunning,
                                transportRunning = bleTransport.isRunning.value,
                                bluetoothEnabled = bluetoothStatus.value == "On",
                                nowMs = now,
                                lastAttemptMs = lastAutoRecoveryMs
                            )
                        ) {
                            lastAutoRecoveryMs = now
                            log("MESH-HEALTH", "Always-on emergency mesh attempting automatic BLE recovery", LogLevel.WARNING)
                            runCatching { startNetworking(_transportMode.value) }
                        }
                    }
                }
            }
        }
        repositoryScope.launch { bleTransport.diagnostics.collect { appendLog(it) } }
        // Collect transport events from all transports in background coroutines
        repositoryScope.launch {
            bleTransport.events.collect { event ->
                if (_transportMode.value == TransportMode.BLE_GATT) {
                    try { handleTransportEvent(event) }
                    catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (error: Exception) {
                        log("MESH-HEALTH","event_handler_failure type=${event.javaClass.simpleName} exception=${error.javaClass.simpleName} at ${error.stackTrace.take(8).joinToString(" <- ")}",LogLevel.ERROR)
                        connectionProblem.value=true
                    }
                }
            }
        }


        log(
            tag = "INIT",
            message = "MeshLink 1.0 initialized with ID '${_currentNode.value.nodeId}' (${_currentNode.value.nodeName}) | Primary Transport: BLE GATT with CRC-16-CCITT Integrity",
            level = LogLevel.INFO
        )
    }

    // =========================================================================
    // NODE IDENTITY CONFIGURATION
    // =========================================================================
    fun updateNodeIdentity(nodeId: String, nodeName: String, about: String) {
        val updated = _currentNode.value.copy(
            about = about.trim().take(160),
            nodeId = nodeId.trim().take(80).ifEmpty { IdGenerator.generateNodeId() },
            nodeName = nodeName.trim().take(64).ifEmpty { "Node" }
        )
        val changedId = updated.nodeId != _currentNode.value.nodeId
        val wasActive = _isNetworkingActive.value
        if (changedId && wasActive) stopNetworking()
        _currentNode.value = updated
        if (changedId) restoreHistory(updated.nodeId)
        preferences.edit().putString("id", updated.nodeId).putString("name", updated.nodeName).putString("about", updated.about).apply()

        log(
            tag = "CONFIG",
            message = "Node identity updated to '${updated.nodeName}' [${updated.nodeId}]",
            level = LogLevel.INFO,
            nodeId = updated.nodeId
        )

        if (wasActive && changedId) startNetworking()
        else if (wasActive) {
            bleTransport.updateProfile(updated)
            aodv?.rename(updated.nodeName, identity.profile(updated).export())
        }
    }

    // =========================================================================
    // TRANSPORT SELECTION & NETWORKING LIFECYCLE
    // =========================================================================
    fun setTransportMode(mode: TransportMode) {
        val wasActive = _isNetworkingActive.value
        if (wasActive) {
            stopNetworking()
        }
        _transportMode.value = mode
        log(
            tag = "CONFIG",
            message = "Transport mode selected: ${getTransportModeDescription(mode)}",
            level = LogLevel.INFO
        )
        if (wasActive) {
            startNetworking(mode)
        }
    }

    private val settingsPrefs = context.getSharedPreferences("mesh_settings", Context.MODE_PRIVATE)
    @Volatile var isMeshServiceRunning: Boolean = false
    @Volatile private var lastAutoRecoveryMs: Long = 0L

    fun isExplicitlyStopped(): Boolean = settingsPrefs.getBoolean("mesh_explicitly_stopped", false)

    fun markExplicitlyStopped(stopped: Boolean) {
        settingsPrefs.edit().putBoolean("mesh_explicitly_stopped", stopped).apply()
        if (stopped) com.meshlink.app.service.MeshAlwaysOnReceiver.cancelAlert(context)
    }

    fun setAlwaysOnMesh(enabled: Boolean) {
        appPreferences.setAlwaysOnMesh(enabled)
        if (enabled) markExplicitlyStopped(false)
        else com.meshlink.app.service.MeshAlwaysOnReceiver.cancelAlert(context)
    }

    fun isBatteryUnrestricted(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun requestNetworkingStart() {
        markExplicitlyStopped(false)
        androidx.core.content.ContextCompat.startForegroundService(context,
            android.content.Intent(context, com.meshlink.app.service.MeshNetworkingService::class.java))
    }
    fun requestNetworkingStop() {
        markExplicitlyStopped(true)
        connectionProblem.value = false
        context.stopService(android.content.Intent(context, com.meshlink.app.service.MeshNetworkingService::class.java))
    }

    @Synchronized fun startNetworking(mode: TransportMode) {
        if (_isNetworkingActive.value || activeTransport.isRunning.value) return
        connectionProblem.value = false
        _transportMode.value = mode
        activeTransport = when (mode) {
            TransportMode.BLE_GATT -> bleTransport
        }

        _isNetworkingActive.value = true
        _currentNode.update { it.copy(status = NodeStatus.CONNECTED) }

        log(
            tag = "ENGINE",
            message = "Starting networking in ${getTransportModeDescription(mode)} mode...",
            level = LogLevel.INFO
        )

        if (mode == TransportMode.BLE_GATT) {
            val current = _currentNode.value
            aodv = com.meshlink.app.domain.routing.AodvEngine(current.nodeId, current.nodeName,
                profile = identity.profile(current).export(),
                transmit = transmit@{ nextHop, packet ->
                    val isChannelBroadcast = packet.destinationId == ChannelCodec.BROADCAST_DESTINATION && packet.channel != null
                    if (!isChannelBroadcast && packet.control == null && packet.sourceId == current.nodeId && outgoingPeer(packet) == null) return@transmit false
                    val endpoint = _connectedNodes.value.find { it.nodeId == nextHop && demoTopology.value.permits(nextHop) }?.endpointId
                    if (endpoint == null) false else runCatching {
                        val outgoing = if (packet.sourceId == current.nodeId && packet.ackFor != null) {
                            EndToEnd.seal(packet,identity.signing(),requireNotNull(outgoingPeer(packet)).wrappingKey())
                        } else packet
                        bleTransport.sendPacket(if (outgoing.control == null && outgoing.sourceId == current.nodeId && outgoing.senderProfile == null) outgoing.copy(senderProfile = identity.profile(currentNode.value).export()) else outgoing,endpoint)
                    }.getOrDefault(false)
                },
                delivered = { packet -> deliverIncoming(packet) },
                status = ::deliveryStatus,
                learned = { id, name -> knownNodes.update { (it.filter { n -> n.nodeId != id } + Node(id, name, status = NodeStatus.DISCONNECTED)).takeLast(512) } },
                log = { log("AODV", it) },
                acknowledged = { messageId, path ->
                    _messages.update { messages -> messages.map { packet ->
                        if (packet.messageId == messageId && packet.sourceId == current.nodeId) packet.copy(routeHistory = path, hopCount = path.size - 1, ttl = packet.ttl - (path.size - 1)).also { updated -> runCatching { journal.save(current.nodeId,updated,deliveryStatuses.value[messageId]) }.onFailure { storageFailure() } } else packet
                    } }
                })
        }
        activeTransport.start(_currentNode.value)
        _isNetworkingActive.value = activeTransport.isRunning.value
        if (_isNetworkingActive.value) leftGroups.value.forEach { id ->
            val notices = messages.value.filter { it.sourceId == stableId && it.group?.chat?.id == id && it.group.kind == "exit" }
            if (notices.isEmpty()) {
                val exit = groupStore.exit(id, stableId)
                sendGroupEvent(id, "Left the group (${exit.count}/3 exits)", "exit", exit = exit)
            } else notices.filter { deliveryStatuses.value[it.messageId]?.startsWith("Failed") == true }.forEach { retryMessage(it.messageId) }
        }
    }

    fun startNetworking() = startNetworking(_transportMode.value)

    @Synchronized fun stopNetworking() {
        Unit /* legacy voice transfer disabled */
        aodv?.cancelPending("Failed: networking stopped")
        aodv = null
        routes.value = emptyList()
        activeTransport.stop()
        _isNetworkingActive.value = false
        _currentNode.update { it.copy(status = NodeStatus.DISCONNECTED) }
        deliveryStatuses.value.filterValues { !it.startsWith("Delivered") && !it.startsWith("Failed") }.keys.forEach { deliveryStatus(it,"Failed: networking stopped") }
        _discoveredNodes.value = emptyList()
        _connectedNodes.value = emptyList()

        log(
            tag = "ENGINE",
            message = "Mesh networking stopped. Disconnected from all peers.",
            level = LogLevel.INFO
        )
    }

    fun setBlocked(id: String, block: Boolean) {
        identity.setBlocked(id, block)
        if (block) {
            messages.value.filter { it.sourceId == stableId && it.destinationId == id &&
                (it.group == null || it.group.kind in setOf("created", "invite")) }.forEach {
                aodv?.cancelMessage(it.messageId, "Failed: participant blocked")
            }
            messageNotifier.cancelFrom(id)
        } else {
            // Restore routing membership only for a still-authenticated direct link.
            val neighbor = connectedNodes.value.find { it.nodeId == id }
            if (neighbor != null && bleTransport.isReadyPeer(id, neighbor.endpointId)) aodv?.neighborUp(id)
        }
    }

    fun connectToNode(targetNode: Node) {
        log(
            tag = "CONNECT",
            message = "Connecting to neighbor '${targetNode.nodeName}' [${targetNode.nodeId}]...",
            level = LogLevel.INFO,
            nodeId = targetNode.nodeId
        )
        connectNotice.value = bleTransport.connectManually(targetNode)
    }

    fun disconnectNode(nodeId: String) {
        connectNotice.value = ""
        bleTransport.disconnectManually(nodeId)
    }

    fun startMesh() = requestNetworkingStart()
    fun stopMesh() = requestNetworkingStop()
    fun connectToNeighbor(targetNode: Node) = connectToNode(targetNode)
    fun disconnectNeighbor(nodeId: String) = disconnectNode(nodeId)

    private fun getTransportModeDescription(mode: TransportMode): String {
        return when (mode) {
            TransportMode.BLE_GATT -> "BLE GATT (Dual-Role Android Mesh + CRC-16 Integrity)"
        }
    }

    // =========================================================================
    // MESSAGING & ROUTING ENGINE DISPATCH
    // =========================================================================
    fun sendMessage(
        destinationId: String,
        destinationName: String = "",
        payload: String,
        ttl: Int = 5
    ): MessagePacket? {
        val current = _currentNode.value
        val messageId = IdGenerator.generateMessageId()

        val packet = routingEngine.createLocalPacket(
            messageId = messageId,
            sourceId = current.nodeId,
            sourceName = current.nodeName,
            destinationId = destinationId,
            destinationName = destinationName.ifEmpty { destinationId },
            payload = payload,
            initialTtl = ttl
        )

        log(
            tag = "SEND [LOCAL]",
            message = "Created message '$messageId' for destination '$destinationId' with initial TTL $ttl (Hops: 0, Route: [${current.nodeId}])",
            level = LogLevel.INFO,
            packetSummary = packet.getSummary(),
            nodeId = destinationId
        )

        try {
            journal.save(current.nodeId,packet,"Queued")
            _messages.update { (listOf(packet) + it).take(500) }
            dispatch(packet)
        } catch (e: Exception) { storageFailure(); return null }
        return packet
    }

    fun retryMessage(messageId: String) {
        val owner = currentNode.value.nodeId
        val packet = messages.value.find { it.sourceId == owner && it.messageId == messageId } ?: return
        if (deliveryStatuses.value[messageId]?.startsWith("Failed") != true) return
        if (packet.voice == null && !isNetworkingActive.value) return
        if (packet.voice != null) return
        if (packet.voice != null) {
            repositoryScope.launch {
                try {
                    kotlinx.coroutines.withContext(Dispatchers.IO) { journal.enqueueVoice(owner,packet) }
                    canceledVoice.remove(messageId)
                    deliveryStatus(messageId,if(isNetworkingActive.value) "Queued" else "Waiting for mesh")
                    voiceQueueWake.trySend(Unit)
                } catch(e: Exception) { deliveryStatus(messageId,"Failed: ${e.message}") }
            }
            return
        }
        // Keep the original journal entry and ID. A new signed attempt needs a fresh validity window.
        dispatch(packet.copy(timestamp = System.currentTimeMillis()))
    }

    private fun dispatch(packet: MessagePacket) {
        val messageId = packet.messageId
        try {
            deliveryStatus(messageId,"Queued")
            require(_isNetworkingActive.value && packet.payload.toByteArray().size in 1..2000) { "Networking stopped or message exceeds 2000 bytes" }
            val peer = requireNotNull(outgoingPeer(packet)) { "Recipient unavailable or blocked" }
            val engine = requireNotNull(aodv)
            // Sending is an explicit request to communicate, including after a manual disconnect.
            if (connectedNodes.value.none { it.nodeId == peer.id }) {
                val token = com.meshlink.app.domain.network.DemoTopology.identityToken(peer.id)
                    .joinToString("") { "%02x".format(it) }
                val nearby = discoveredNodes.value.lastOrNull { it.nodeId == peer.id || it.nodeId == "discovered-$token" }
                bleTransport.connectForMessage(peer.id, peer.name, nearby?.endpointId, packet.group != null)
            }
            deliveryStatus(messageId,"Encrypting")
            repositoryScope.launch {
                try {
                    val sealed = kotlinx.coroutines.withContext(Dispatchers.IO) { EndToEnd.seal(packet, identity.signing(), peer.wrappingKey()) }
                    require(messageId !in deletedOutgoingIds && engine === aodv && outgoingPeer(packet)?.sameKeys(peer) == true) { "Networking or recipient trust changed" }
                    while (!engine.hasSendCapacity()) {
                        kotlinx.coroutines.delay(250)
                        require(messageId !in deletedOutgoingIds && engine === aodv && outgoingPeer(packet)?.sameKeys(peer) == true)
                    }
                    engine.send(sealed)
                } catch (e: Exception) {
                    if (currentNode.value.nodeId == packet.sourceId) deliveryStatus(messageId,"Failed: secure transmission could not start")
                }
            }
        } catch (e: Exception) { deliveryStatus(messageId,"Failed: " + (e.message ?: "secure storage unavailable")) }
    }

    private suspend fun handleIncomingPacket(packet: MessagePacket, fromEndpointId: String) {
        val neighbor = _connectedNodes.value.find { it.endpointId == fromEndpointId } ?: return
        if (!bleTransport.isReadyPeer(neighbor.nodeId, fromEndpointId) || identity.linkCard(neighbor.nodeId) == null) return
        val engine = aodv ?: return
        try {
            val local = currentNode.value.nodeId
            if (packet.control == null) {
                require(packet.routeHistory.firstOrNull() == packet.sourceId && packet.routeHistory.lastOrNull() == neighbor.nodeId)
                require(packet.routeHistory.size == packet.hopCount + 1 && packet.routeHistory.distinct().size == packet.routeHistory.size)
            }
            val announcement = packet.control
            if (announcement?.kind == "ANNOUNCE" && announcement.origin != local) {
                if (announcement.profile != null) {
                    val signed = SignedProfile.parse(announcement.profile)
                    require(signed.profile.card.id == announcement.origin)
                    identity.learn(signed, identity.profile(currentNode.value).profile.card)
                } else requireNotNull(identity.linkCard(announcement.origin))
            }
            val isChannelBroadcast = packet.control == null && packet.destinationId == ChannelCodec.BROADCAST_DESTINATION && packet.channel != null
            if (isChannelBroadcast && packet.sourceId != local) {
                packet.senderProfile?.let {
                    val signed = SignedProfile.parse(it)
                    require(signed.profile.card.id == packet.sourceId)
                    identity.learn(signed, identity.profile(currentNode.value).profile.card)
                }
                val senderCard = requireNotNull(identity.linkCard(packet.sourceId))
                require(ChannelCodec.verifyWireSignature(packet, senderCard.cert().publicKey, System.currentTimeMillis())) {
                    "Invalid channel broadcast signature"
                }
            }
            val incoming = if (packet.control == null && packet.destinationId == local) {
                packet.senderProfile?.let {
                    val signed = SignedProfile.parse(it)
                    require(signed.profile.card.id == packet.sourceId)
                    identity.learn(signed, identity.profile(currentNode.value).profile.card)
                }
                val pin = requireNotNull(identity.linkCard(packet.sourceId))
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val opened = EndToEnd.open(packet,identity.decrypting(),pin.cert().publicKey,System.currentTimeMillis())
                    if (packet.ackFor != null) check(journal.consume(packet.sourceId, packet.messageId, packet.timestamp)) { "Replayed ACK" }
                    opened.copy(senderProfile = null)
                }
            } else packet
            if (packet.control == null && packet.destinationId == local && !incomingAllowed(incoming)) return
            if (engine === aodv && bleTransport.isReadyPeer(neighbor.nodeId,fromEndpointId)) engine.receive(incoming,neighbor.nodeId)
        } catch (e: Exception) { log("SECURITY","Rejected inbound packet: " + e.javaClass.simpleName,LogLevel.WARNING) }
    }

    // =========================================================================
    // TRANSPORT EVENT HANDLING
    // =========================================================================
    private suspend fun handleTransportEvent(event: TransportEvent) {
        when (event) {
            is TransportEvent.NodeDiscovered -> {
                val node = event.node
                _discoveredNodes.update { list ->
                    val filtered = list.filter { it.nodeId != node.nodeId && it.endpointId != node.endpointId }
                    filtered + node
                }
            }
            is TransportEvent.NodeLost -> {
                _discoveredNodes.update { list ->
                    list.filter { it.endpointId != event.endpointId }
                }
            }
            is TransportEvent.NodeConnected -> {
                val node = event.node
                if (_transportMode.value == TransportMode.BLE_GATT && (!demoTopology.value.permits(node.nodeId) || !bleTransport.isReadyPeer(node.nodeId, node.endpointId))) return
                _discoveredNodes.update { list ->
                    list.filter { it.nodeId != node.nodeId && it.endpointId != node.endpointId }
                }
                _connectedNodes.update { list ->
                    val filtered = list.filter { it.nodeId != node.nodeId && it.endpointId != node.endpointId }
                    filtered + node
                }
                connectNotice.value = ""
                connectionProblem.value = false
                aodv?.neighborUp(node.nodeId)
                knownNodes.update { (it.filter { n -> n.nodeId != node.nodeId } + node).takeLast(512) }
                flushReadReceipts()
            }
            is TransportEvent.NodeDisconnected -> {
                // Keep a recently authenticated neighbor selectable during the gap before its next advertisement.
                val previous = connectedNodes.value.find { it.nodeId == event.nodeId && it.endpointId == event.endpointId }
                if (previous != null && bleTransport.isRunning.value) {
                    val nearby = previous.copy(status = NodeStatus.DISCONNECTED, lastSeenTimestamp = System.currentTimeMillis())
                    _discoveredNodes.update { nodes -> nodes.filterNot { it.nodeId == nearby.nodeId || it.endpointId == nearby.endpointId } + nearby }
                }
                if (previous != null && !bleTransport.isReadyPeer(previous.nodeId, event.endpointId)) {
                    aodv?.neighborDown(previous.nodeId)
                    _connectedNodes.update { nodes -> nodes.filterNot { it.nodeId == previous.nodeId && it.endpointId == previous.endpointId } }
                    if (aodv?.pendingDestinations()?.isNotEmpty() == true && bleTransport.isRunning.value) {
                        repositoryScope.launch {
                            kotlinx.coroutines.delay(1_500)
                            bleTransport.refreshRadioDiscovery()
                            nudgePendingReconnects(System.currentTimeMillis())
                        }
                    }
                }
                _discoveredNodes.update { nodes -> nodes.map {
                    if (it.endpointId == event.endpointId && it.status == NodeStatus.CONNECTING) it.copy(status = NodeStatus.DISCONNECTED) else it
                } }
                if (previous == null && connectNotice.value.isNotEmpty()) connectNotice.value = "Connection ended. You can try Connect again."
            }
            is TransportEvent.PacketReceived -> {
                handleIncomingPacket(event.packet, event.fromEndpointId)
            }
            is TransportEvent.PacketSent -> {
                if (_transportMode.value == TransportMode.BLE_GATT && event.packet.sourceId == _currentNode.value.nodeId && event.packet.control == null && event.packet.ackFor == null && event.packet.channel == null) {
                    aodv?.transmitted(event.packet.messageId)
                    if (!event.packet.messageId.startsWith("RR-")) {
                        deliveryStatuses.update { statuses ->
                            val current = statuses[event.packet.messageId]
                            if (current?.startsWith("Read") == true || current?.startsWith("Delivered") == true || current?.startsWith("Failed") == true) statuses
                            else statuses + (event.packet.messageId to "Next-hop ATT receipt; awaiting destination ACK")
                        }
                    }
                }
                deliveryStatuses.value[event.packet.messageId]?.let { state -> runCatching { journal.status(currentNode.value.nodeId,event.packet.messageId,state) }.onFailure { storageFailure() } }
                log(
                    tag = "TX-CONFIRM",
                    message = "Frame containing '${event.packet.messageId}' successfully transmitted to endpoint '${event.toEndpointId}'",
                    level = LogLevel.INFO
                )
            }
            is TransportEvent.LogEmitted -> {
                appendLog(event.entry)
            }
            is TransportEvent.ErrorOccurred -> {
                connectionProblem.value = true
                log(
                    tag = "ERROR",
                    message = event.message,
                    level = LogLevel.ERROR
                )
            }
            is TransportEvent.ConnectionInitiated -> {
                _discoveredNodes.update { nodes -> nodes.map { if (it.endpointId == event.endpointId) it.copy(status = NodeStatus.CONNECTING) else it } }
            }
        }
    }

    // =========================================================================
    // LOGGING HELPERS
    // =========================================================================
    private fun log(
        tag: String,
        message: String,
        level: LogLevel = LogLevel.INFO,
        packetSummary: String? = null,
        nodeId: String? = null
    ) {
        val entry = NetworkLogEntry(
            tag = tag,
            message = message,
            level = level,
            packetSummary = packetSummary,
            relatedNodeId = nodeId
        )
        appendLog(entry)
    }

    private fun appendLog(entry: NetworkLogEntry) {
        _networkLogs.update { (listOf(entry) + it).take(200) }
    }

    fun clearLogs() {
        _networkLogs.value = emptyList()
        log("LOG", "Network event log cleared", LogLevel.INFO)
    }

    fun clearMessages() {
        activeQueuedVoice?.let { canceledVoice.add(it) }; Unit /* legacy voice transfer disabled */
        historyGeneration++
        runCatching { journal.clear(currentNode.value.nodeId); receivedInbox.clearMessages(currentNode.value.nodeId) }.onFailure { storageFailure(); return }
        _messages.value = emptyList()
    }

    fun resetRoutingState() {
        routingEngine.resetSeenCache()
        log("ROUTING", "Routing engine duplicate cache reset", LogLevel.INFO)
    }
}
