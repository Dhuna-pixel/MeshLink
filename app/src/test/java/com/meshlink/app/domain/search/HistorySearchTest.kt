package com.meshlink.app.domain.search

import com.meshlink.app.domain.models.LocationPin
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.security.ChannelCodec
import com.meshlink.app.security.ChannelEnvelope
import com.meshlink.app.security.GroupChat
import com.meshlink.app.security.GroupContext
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class HistorySearchTest {
    private val now = 1_750_000_000_000L
    private val dayMs = 24L * 60L * 60L * 1000L

    private val groupChat = GroupChat(UUID.randomUUID().toString(), "Mountain Rescue", "me", emptyList())
    private val groupMsgId = UUID.randomUUID().toString()
    private val pinPayload = LocationPin(37.7749, -122.4194, "Base Camp").encode()

    private val packets = listOf(
        MessagePacket("m1", "alice", "Alice", "me", "Me", "Bringing extra batteries", timestamp = now - 2 * dayMs),
        MessagePacket("m2", "me", "Me", "bob", "Bob", pinPayload, timestamp = now - 1 * dayMs),
        // Two outgoing fanout copies for the SAME group message -> must deduplicate to 1 search result!
        MessagePacket("g1-a", "me", "Me", "alice", "Alice", "Campfire ready at ridge", timestamp = now - 3600_000, group = GroupContext(groupChat, groupMsgId)),
        MessagePacket("g1-b", "me", "Me", "bob", "Bob", "Campfire ready at ridge", timestamp = now - 3600_000, group = GroupContext(groupChat, groupMsgId)),
        MessagePacket(
            "c1", "charlie", "Charlie", ChannelCodec.BROADCAST_DESTINATION, "#emergency",
            "Bridge closed near north trail", timestamp = now - 600_000,
            channel = ChannelEnvelope(topicId = "open:#emergency", channelName = "#emergency")
        )
    )

    @Test fun searchesAcrossAllScopesDeduplicatesGroupsAndFindsLocationPins() {
        val all = HistorySearch.filter("me", packets, HistorySearchQuery())
        assertEquals(4, all.size)

        // Group fanout deduplicated
        val camp = HistorySearch.filter("me", packets, HistorySearchQuery(query = "campfire ridge"))
        assertEquals(1, camp.size)
        assertEquals(SearchScope.GROUP, camp.single().targetType)
        assertEquals("Mountain Rescue", camp.single().targetTitle)

        // Finds GPS pin by its label
        val pinMatch = HistorySearch.filter("me", packets, HistorySearchQuery(query = "Base Camp"))
        assertEquals(1, pinMatch.size)
        assertEquals("bob", pinMatch.single().targetId)
        assertTrue(pinMatch.single().previewText.contains("Base Camp"))
    }

    @Test fun filtersByContactGroupChannelAndDateRange() {
        val aliceOnly = HistorySearch.filter("me", packets, HistorySearchQuery(scope = SearchScope.DIRECT, contactId = "alice"))
        assertEquals(1, aliceOnly.size)
        assertEquals("m1", aliceOnly.single().packet.messageId)

        val channelOnly = HistorySearch.filter("me", packets, HistorySearchQuery(scope = SearchScope.CHANNEL, channelName = "#emergency"))
        assertEquals(1, channelOnly.size)
        assertEquals("c1", channelOnly.single().packet.messageId)

        val recent = HistorySearch.filter("me", packets, HistorySearchQuery(fromTimestamp = now - 2 * 3600_000))
        assertEquals(2, recent.size)
        assertEquals(listOf("c1", "g1-a"), recent.map { it.packet.messageId })
    }
}
