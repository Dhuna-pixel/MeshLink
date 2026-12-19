package com.meshlink.app.domain.models

import com.meshlink.app.data.preferences.AppPreferencesStore
import com.meshlink.app.data.preferences.PreferenceStorage
import com.meshlink.app.security.EndToEnd
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator

class ReadReceiptTest {
    private class Memory : PreferenceStorage {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
    }

    @Test fun encodesDecodesAndTravelsThroughEndToEndEncryption() {
        val receipt = ReadReceipt(listOf("MSG-1", "MSG-2", "MSG-1"), readAt = 1_750_000_000_000L)
        val encoded = receipt.encode()
        assertTrue(ReadReceipt.isReceiptPayload(encoded))

        val parsed = ReadReceipt.parse(encoded)
        assertNotNull(parsed)
        assertEquals(listOf("MSG-1", "MSG-2"), parsed!!.ids)
        assertEquals(1_750_000_000_000L, parsed.readAt)

        // Verify full EndToEnd AES-GCM + RSA-OAEP + ECDSA compatibility
        val sign = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val wrap = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val packet = MessagePacket("RR-test", "bob", "Bob", "alice", "Alice", encoded, routeHistory = listOf("bob"))
        val sealed = EndToEnd.seal(packet, sign.private, wrap.public)
        assertFalse(sealed.payload.contains("ML_READ"))
        val opened = EndToEnd.open(sealed, wrap.private, sign.public, packet.timestamp)
        assertEquals(parsed, ReadReceipt.parse(opened.payload))
    }

    @Test fun rejectsInvalidOrOrdinaryPayloads() {
        assertNull(ReadReceipt.parse("Hello world"))
        assertNull(ReadReceipt.parse("ML_READ:v1:not-json"))
        assertNull(ReadReceipt.parse("ML_READ:v1:{\"ids\":[]}"))
    }

    @Test fun mergeStatusPreventsReadFromDowngradingToDelivered() {
        assertEquals("Read", ReadReceipt.mergeStatus("Delivered (destination ACK)", "Read"))
        assertEquals("Read", ReadReceipt.mergeStatus("Read", "Delivered (destination ACK)"))
        assertEquals("Read", ReadReceipt.mergeStatus("Read", "Next-hop ATT receipt; awaiting destination ACK"))
        assertEquals("Delivered (destination ACK)", ReadReceipt.mergeStatus("Sending over Bluetooth", "Delivered (destination ACK)"))
    }

    @Test fun readReceiptsPreferenceDefaultsTrueAndPersists() {
        val storage = Memory()
        val store = AppPreferencesStore(storage)
        assertTrue(store.state.value.readReceiptsEnabled)
        store.setReadReceipts(false)
        assertFalse(AppPreferencesStore(storage).state.value.readReceiptsEnabled)
        store.setReadReceipts(true)
        assertTrue(AppPreferencesStore(storage).state.value.readReceiptsEnabled)
    }
}
