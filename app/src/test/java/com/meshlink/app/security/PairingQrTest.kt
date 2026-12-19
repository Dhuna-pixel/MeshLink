package com.meshlink.app.security

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class PairingQrTest {

    @Test fun peerCardEncodesIntoQrMatrixAndDecodesBackExactly() {
        val card = samplePeerCard("node-qr-1", "Alice Trail")
        val payload = PairingQr.encodeCardPayload(card)
        assertTrue("Compact QR payload should shrink raw PeerCard JSON (${payload.length} vs ${card.export().length})", payload.length < card.export().length)
        assertTrue(payload.startsWith("ML2B:") || payload.startsWith("ML2Z:"))

        val matrix = PairingQr.generateMatrix(payload, 512)
        assertTrue(matrix.width in 256..512)
        assertEquals(matrix.width, matrix.height)

        // Render BitMatrix to 8-bit grayscale Y-plane (black=0, white=255) and decode via ZXing.
        val luma = ByteArray(matrix.width * matrix.height) { idx ->
            if (matrix.modules[idx]) 0.toByte() else 0xFF.toByte()
        }
        val scanned = PairingQr.decodeFromLuminance(luma, matrix.width, matrix.height)
        assertEquals(payload, scanned)

        val decodedCard = PairingQr.decodeCardPayload(scanned!!)
        assertEquals(card, decodedCard)
        assertEquals(card.fingerprint(), decodedCard.fingerprint())
    }

    @Test fun decodesRawJsonPeerCardAndRejectsGarbage() {
        val card = samplePeerCard("node-qr-2", "Bob Relay")
        assertEquals(card, PairingQr.decodeCardPayload(card.export()))
        assertTrue(runCatching { PairingQr.decodeCardPayload("ML2:not-valid-deflate") }.isFailure)
        assertTrue(runCatching { PairingQr.decodeCardPayload("https://example.com") }.isFailure)
    }

    companion object {
        fun samplePeerCard(id: String, name: String): PeerCard {
            val ec = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val certDer = buildSelfSignedEcCert(ec)
            return PeerCard(
                version = 2,
                id = id,
                name = name,
                certificate = certDer.b64(),
                encryption = rsa.public.encoded.b64()
            )
        }

        fun sampleSignedProfile(id: String, name: String): Pair<KeyPair, SignedProfile> {
            val ec = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val certDer = buildSelfSignedEcCert(ec)
            val card = PeerCard(2, id, name, certDer.b64(), rsa.public.encoded.b64())
            val signed = ParticipantProfile(card, "Ready", 1_700_000_000_000L).sign(ec.private)
            return ec to signed
        }

        /** Minimal valid DER X.509 v1 self-signed ECDSA-SHA256 certificate for JVM unit tests. */
        private fun buildSelfSignedEcCert(ec: KeyPair): ByteArray {
            val ecdsaSha256AlgId = derSeq(derOid(byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)))
            val cn = derSeq(derSet(derSeq(derOid(byteArrayOf(0x55, 0x04, 0x03)), derUtf8("MeshLinkTest"))))
            val validity = derSeq(derUtcTime("250101000000Z"), derUtcTime("350101000000Z"))
            val serial = derInt(BigInteger.valueOf(1))
            val tbs = derSeq(serial, ecdsaSha256AlgId, cn, validity, cn, ec.public.encoded)
            val sigBytes = Signature.getInstance("SHA256withECDSA").run {
                initSign(ec.private); update(tbs); sign()
            }
            return derSeq(tbs, ecdsaSha256AlgId, derBitString(sigBytes))
        }

        private fun derSeq(vararg parts: ByteArray) = derWrap(0x30, concat(*parts))
        private fun derSet(vararg parts: ByteArray) = derWrap(0x31, concat(*parts))
        private fun derOid(encoded: ByteArray) = derWrap(0x06, encoded)
        private fun derUtf8(text: String) = derWrap(0x0C, text.toByteArray(Charsets.UTF_8))
        private fun derUtcTime(text: String) = derWrap(0x17, text.toByteArray(Charsets.US_ASCII))
        private fun derInt(v: BigInteger) = derWrap(0x02, v.toByteArray())
        private fun derBitString(bytes: ByteArray) = derWrap(0x03, byteArrayOf(0) + bytes)
        private fun concat(vararg parts: ByteArray): ByteArray {
            val total = parts.sumOf { it.size }
            val out = ByteArray(total)
            var pos = 0
            for (p in parts) {
                System.arraycopy(p, 0, out, pos, p.size)
                pos += p.size
            }
            return out
        }
        private fun derWrap(tag: Int, body: ByteArray): ByteArray {
            val len = when {
                body.size < 128 -> byteArrayOf(body.size.toByte())
                body.size < 256 -> byteArrayOf(0x81.toByte(), body.size.toByte())
                else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), (body.size and 0xFF).toByte())
            }
            return byteArrayOf(tag.toByte()) + len + body
        }
    }
}
