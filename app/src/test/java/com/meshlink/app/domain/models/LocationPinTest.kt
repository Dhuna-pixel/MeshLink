package com.meshlink.app.domain.models

import org.junit.Assert.*
import org.junit.Test

class LocationPinTest {

    @Test fun encodesCompactlyUnder100BytesAndRoundTrips() {
        val pin = LocationPin(37.774929, -122.419416, "Base Camp North", accuracyMeters = 12)
        val encoded = pin.encode()
        assertTrue("Expected <100 bytes, got ${encoded.toByteArray().size}: $encoded", encoded.toByteArray().size < 100)
        assertTrue(encoded.startsWith("geo:"))

        val parsed = LocationPin.parse(encoded)
        assertNotNull(parsed)
        assertEquals(37.774929, parsed!!.latitude, 1e-6)
        assertEquals(-122.419416, parsed.longitude, 1e-6)
        assertEquals("Base Camp North", parsed.label)
        assertEquals(12, parsed.accuracyMeters)
    }

    @Test fun truncatesLongLabelToStayStrictlyWithinWireBudget() {
        val pin = LocationPin(
            -33.86882,
            151.209295,
            "Very long trail rendezvous description with emojis & special chars #1234567890",
            accuracyMeters = 250
        )
        val encoded = pin.encode()
        assertTrue("Encoded size was ${encoded.toByteArray().size}", encoded.toByteArray().size <= LocationPin.MAX_WIRE_BYTES)
        val parsed = LocationPin.parse(encoded)
        assertNotNull(parsed)
        assertEquals(-33.86882, parsed!!.latitude, 1e-6)
        assertEquals(151.209295, parsed.longitude, 1e-6)
        assertTrue(parsed.label.isNotEmpty())
    }

    @Test fun rejectsMalformedOrOutOfRangePayloads() {
        assertNull(LocationPin.parse("Hello world"))
        assertNull(LocationPin.parse("geo:91.0,10.0"))
        assertNull(LocationPin.parse("geo:10.0,-181.0"))
        assertNull(LocationPin.parse("geo:NaN,0.0"))
        assertNull(LocationPin.parse("geo:12.0"))
        assertNull(LocationPin.parse("geo:12.0,13.0;u=-5"))
    }

    @Test fun computesHaversineDistanceAndReadablePreview() {
        val sf = LocationPin(37.7749, -122.4194, "SF")
        val oakland = LocationPin(37.8044, -122.2712, "Oakland")
        val meters = sf.distanceMetersTo(oakland)
        assertTrue("Expected ~13.4 km, got $meters", meters in 12_500.0..14_500.0)
        assertTrue(LocationPin.previewOrText(sf.encode()).contains("SF"))
        assertEquals("Plain text", LocationPin.previewOrText("Plain text"))
    }
}
