package com.meshlink.app.security

import com.meshlink.app.data.preferences.PreferenceStorage
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.domain.routing.AodvEngine
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator

class MeshChannelTest {
    private class Memory : PreferenceStorage {
        val data = mutableMapOf<String, String>()
        override fun get(key: String) = data[key]
        override fun put(key: String, value: String) { data[key] = value }
    }

    private val aliceKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val otherKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    @Test fun normalizesValidNamesAndRejectsInvalidOnes() {
        assertEquals("#campus", ChannelCodec.normalizeName("Campus"))
        assertEquals("#trail-team", ChannelCodec.normalizeName(" #Trail Team "))
        assertEquals("#emergency_1", ChannelCodec.normalizeName("#emergency_1"))
        assertTrue(runCatching { ChannelCodec.normalizeName("#") }.isFailure)
        assertTrue(runCatching { ChannelCodec.normalizeName("bad!channel") }.isFailure)
    }

    @Test fun openChannelBroadcastSealsVerifiesAndRejectsTampering() {
        val sub = ChannelSubscription("#campus")
        val packet = MessagePacket(
            messageId = "ch-1",
            sourceId = "alice",
            sourceName = "Alice",
            destinationId = ChannelCodec.BROADCAST_DESTINATION,
            destinationName = "#campus",
            payload = "Coffee in main quad",
            ttl = 6,
            routeHistory = listOf("alice")
        )
        val wire = ChannelCodec.seal(packet, sub, aliceKey.private)
        assertEquals("", wire.payload)
        assertTrue(ChannelCodec.verifyWireSignature(wire, aliceKey.public, packet.timestamp))
        assertFalse(ChannelCodec.verifyWireSignature(wire, otherKey.public, packet.timestamp))

        val opened = ChannelCodec.open(wire, listOf(sub), aliceKey.public, packet.timestamp)
        assertNotNull(opened)
        assertEquals("#campus", opened!!.first.name)
        assertEquals("Coffee in main quad", opened.second.payload)

        // Unsubscribed user receives null
        assertNull(ChannelCodec.open(wire, listOf(ChannelSubscription("#other")), aliceKey.public, packet.timestamp))
    }

    @Test fun passphraseProtectedChannelHidesNameAndPlaintextOnWire() {
        val secretRoom = ChannelSubscription("#trail-team", "summit-42")
        val wrongPass = ChannelSubscription("#trail-team", "wrong-pass")
        val packet = MessagePacket(
            messageId = "ch-2",
            sourceId = "alice",
            sourceName = "Alice",
            destinationId = ChannelCodec.BROADCAST_DESTINATION,
            payload = "Meet at ridge marker 4",
            ttl = 6,
            routeHistory = listOf("alice")
        )
        val wire = ChannelCodec.seal(packet, secretRoom, aliceKey.private)
        assertEquals("", wire.payload)
        assertEquals("", wire.channel!!.channelName)
        assertTrue(wire.channel!!.encrypted)
        assertFalse(wire.channel!!.topicId.contains("trail-team"))
        assertFalse(wire.channel!!.body.contains("ridge"))

        // Wrong passphrase does not match topicId -> returns null
        assertNull(ChannelCodec.open(wire, listOf(wrongPass), aliceKey.public, packet.timestamp))

        // Correct passphrase opens cleanly
        val opened = ChannelCodec.open(wire, listOf(secretRoom), aliceKey.public, packet.timestamp)
        assertNotNull(opened)
        assertEquals("Meet at ridge marker 4", opened!!.second.payload)
        assertEquals("#trail-team", opened.second.channel!!.channelName)
    }

    @Test fun multiHopChannelBroadcastFloodsAcrossIntermediateRelayWithoutDuplicates() {
        val ids = listOf("A", "B", "C")
        val queue = ArrayDeque<Triple<String, String, MessagePacket>>()
        val delivered = mutableMapOf<String, MutableList<MessagePacket>>()
        val engines = ids.associateWith { id ->
            AodvEngine(
                id = id,
                name = id,
                transmit = { to, p -> queue.add(Triple(id, to, p)); true },
                delivered = { p -> delivered.getOrPut(id) { mutableListOf() }.add(p) },
                status = { _, _ -> },
                learned = { _, _ -> },
                log = {}
            )
        }
        // Linear chain: A <-> B <-> C
        engines.getValue("A").neighborUp("B")
        engines.getValue("B").neighborUp("A")
        engines.getValue("B").neighborUp("C")
        engines.getValue("C").neighborUp("B")

        val sub = ChannelSubscription("#emergency", "rescue99")
        val raw = MessagePacket(
            messageId = "ch-flood-1",
            sourceId = "A",
            sourceName = "Alice",
            destinationId = ChannelCodec.BROADCAST_DESTINATION,
            payload = "Water drop at north ridge",
            ttl = 6,
            routeHistory = listOf("A")
        )
        val sealed = ChannelCodec.seal(raw, sub, aliceKey.private)
        assertEquals(1, engines.getValue("A").broadcast(sealed))

        var steps = 0
        while (queue.isNotEmpty()) {
            check(++steps < 100)
            val (from, to, p) = queue.removeFirst()
            engines.getValue(to).receive(p, from)
        }

        // B (unsubscribed relay) still forwarded to C, and C opens the encrypted broadcast once
        val cPacket = delivered.getValue("C").single()
        assertEquals(listOf("A", "B", "C"), cPacket.routeHistory)
        val opened = ChannelCodec.open(cPacket, listOf(sub), aliceKey.public, raw.timestamp)
        assertNotNull(opened)
        assertEquals("Water drop at north ridge", opened!!.second.payload)
        assertTrue(delivered["A"].isNullOrEmpty())
    }

    @Test fun channelStorePersistsJoinUpdateAndLeave() {
        val storage = Memory()
        val store = ChannelStore(storage, "me")
        store.join("Campus", "")
        store.join("#trail-team", "secret")
        assertEquals(2, store.channels().size)

        val reloaded = ChannelStore(storage, "me")
        assertTrue(reloaded.find("#trail-team")!!.isProtected)
        assertFalse(reloaded.find("#campus")!!.isProtected)
        reloaded.leave("#campus")
        assertEquals(1, ChannelStore(storage, "me").channels().size)
    }
}
