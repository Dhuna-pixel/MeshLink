package com.meshlink.app.domain.search

import com.meshlink.app.domain.models.LocationPin
import com.meshlink.app.domain.models.MessagePacket
import java.util.Calendar

enum class SearchScope(val label: String) {
    ALL("All"),
    DIRECT("Contacts"),
    GROUP("Groups"),
    CHANNEL("Channels")
}

enum class SearchDatePreset(val label: String) {
    ANY("Any date"),
    TODAY("Today"),
    LAST_7_DAYS("Last 7 days"),
    LAST_30_DAYS("Last 30 days");

    fun startTimestamp(now: Long = System.currentTimeMillis()): Long? = when (this) {
        ANY -> null
        TODAY -> Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        LAST_7_DAYS -> now - 7L * 24L * 60L * 60L * 1000L
        LAST_30_DAYS -> now - 30L * 24L * 60L * 60L * 1000L
    }
}

data class HistorySearchQuery(
    val query: String = "",
    val scope: SearchScope = SearchScope.ALL,
    val contactId: String? = null,
    val groupId: String? = null,
    val channelName: String? = null,
    val fromTimestamp: Long? = null,
    val toTimestamp: Long? = null
)

data class HistorySearchResult(
    val packet: MessagePacket,
    val targetType: SearchScope,
    val targetId: String,
    val targetTitle: String,
    val senderLabel: String,
    val previewText: String
)

/**
 * Full-text search and filtering over decrypted local [MessagePacket] records.
 * Deduplicates outgoing group fanout copies and supports contact, group, channel, and date-range filters.
 */
object HistorySearch {

    fun filter(
        ownerId: String,
        packets: List<MessagePacket>,
        search: HistorySearchQuery,
        resolvePeerName: (String) -> String = { it }
    ): List<HistorySearchResult> {
        val tokens = search.query.trim().lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        val seenGroupMessages = mutableSetOf<Triple<String, String, String>>()
        val seenDirectOrChannel = mutableSetOf<Pair<String, String>>()
        val results = mutableListOf<HistorySearchResult>()

        val sorted = packets.sortedWith(compareByDescending<MessagePacket> { it.timestamp }.thenBy { it.messageId })

        for (packet in sorted) {
            if (search.fromTimestamp != null && packet.timestamp < search.fromTimestamp) continue
            if (search.toTimestamp != null && packet.timestamp > search.toTimestamp) continue

            val type: SearchScope
            val targetId: String
            val targetTitle: String

            when {
                packet.channel != null -> {
                    val chName = packet.channel.channelName.ifBlank { packet.destinationName }
                    if (chName.isBlank()) continue
                    if (!seenDirectOrChannel.add(packet.sourceId to packet.messageId)) continue
                    type = SearchScope.CHANNEL
                    targetId = chName
                    targetTitle = chName
                }
                packet.group != null -> {
                    val key = Triple(packet.sourceId, packet.group.chat.id, packet.group.messageId)
                    if (!seenGroupMessages.add(key)) continue
                    type = SearchScope.GROUP
                    targetId = packet.group.chat.id
                    targetTitle = packet.group.chat.name
                }
                else -> {
                    if (packet.sourceId != ownerId && packet.destinationId != ownerId) continue
                    if (!seenDirectOrChannel.add(packet.sourceId to packet.messageId)) continue
                    val peerId = if (packet.sourceId == ownerId) packet.destinationId else packet.sourceId
                    val fallbackName = if (packet.sourceId == ownerId) {
                        packet.destinationName.ifBlank { peerId }
                    } else {
                        packet.sourceName.ifBlank { peerId }
                    }
                    type = SearchScope.DIRECT
                    targetId = peerId
                    targetTitle = resolvePeerName(peerId).ifBlank { fallbackName }
                }
            }

            if (search.scope != SearchScope.ALL && search.scope != type) continue
            if (search.contactId != null && (type != SearchScope.DIRECT || targetId != search.contactId)) continue
            if (search.groupId != null && (type != SearchScope.GROUP || targetId != search.groupId)) continue
            if (search.channelName != null && (type != SearchScope.CHANNEL || !targetId.equals(search.channelName, ignoreCase = true))) continue

            val senderLabel = if (packet.sourceId == ownerId) {
                "You"
            } else {
                resolvePeerName(packet.sourceId).ifBlank { packet.sourceName.ifBlank { packet.sourceId } }
            }

            val preview = if (packet.voice != null) {
                "Historical voice message"
            } else {
                LocationPin.previewOrText(packet.payload)
            }

            if (tokens.isNotEmpty()) {
                val haystack = buildString {
                    append(packet.payload).append(' ')
                    append(preview).append(' ')
                    append(senderLabel).append(' ')
                    append(targetTitle)
                }.lowercase()
                if (tokens.any { it !in haystack }) continue
            }

            results += HistorySearchResult(
                packet = packet,
                targetType = type,
                targetId = targetId,
                targetTitle = targetTitle,
                senderLabel = senderLabel,
                previewText = preview
            )
        }
        return results
    }
}
