package com.meshlink.app.security

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Pure-Kotlin QR encoding & decoding helper for [PeerCard] in-person pairing and verification.
 * Packs raw X.509/RSA DER bytes directly (avoiding double-Base64 expansion) and applies deflate
 * compression (`ML2Z:` / `ML2B:`) to minimize QR density for fast camera scanning, while remaining
 * 100% compatible with raw JSON pairing cards.
 */
object PairingQr {
    private const val BINARY_PREFIX = "ML2B:"
    private const val DEFLATED_BINARY_PREFIX = "ML2Z:"
    private const val MAX_DECOMPRESSED_BYTES = 12_000

    data class QrMatrix(val width: Int, val height: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * width + x]
    }

    fun encodeCardPayload(card: PeerCard): String {
        val rawJson = card.export()
        val packed = packBinary(card)
        val deflated = deflate(packed)
        val binaryCandidate = BINARY_PREFIX + packed.b64()
        val deflatedCandidate = DEFLATED_BINARY_PREFIX + deflated.b64()
        return listOf(deflatedCandidate, binaryCandidate, rawJson).minBy { it.length }
    }

    fun decodeCardPayload(raw: String): PeerCard {
        val trimmed = raw.trim()
        require(trimmed.length in 1..8_000) { "Pairing payload size out of bounds" }
        return when {
            trimmed.startsWith(DEFLATED_BINARY_PREFIX) -> {
                val compressed = trimmed.removePrefix(DEFLATED_BINARY_PREFIX).bytes64()
                val packed = inflateBounded(compressed, MAX_DECOMPRESSED_BYTES)
                unpackBinary(packed)
            }
            trimmed.startsWith(BINARY_PREFIX) -> {
                val packed = trimmed.removePrefix(BINARY_PREFIX).bytes64()
                unpackBinary(packed)
            }
            else -> PeerCard.parse(trimmed)
        }
    }

    private fun packBinary(card: PeerCard): ByteArray {
        val certBytes = card.certificate.bytes64()
        val encBytes = card.encryption.bytes64()
        val idBytes = card.id.toByteArray(Charsets.UTF_8)
        val nameBytes = card.name.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(16 + idBytes.size + nameBytes.size + certBytes.size + encBytes.size)
        DataOutputStream(out).use { dos ->
            dos.writeByte(card.version)
            dos.writeShort(idBytes.size)
            dos.write(idBytes)
            dos.writeShort(nameBytes.size)
            dos.write(nameBytes)
            dos.writeShort(certBytes.size)
            dos.write(certBytes)
            dos.writeShort(encBytes.size)
            dos.write(encBytes)
        }
        return out.toByteArray()
    }

    private fun unpackBinary(bytes: ByteArray): PeerCard {
        require(bytes.size in 10..MAX_DECOMPRESSED_BYTES) { "Binary pairing card out of bounds" }
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val version = dis.readUnsignedByte()
        val idLen = dis.readUnsignedShort()
        require(idLen in 1..80)
        val id = ByteArray(idLen).also { dis.readFully(it) }.toString(Charsets.UTF_8)
        val nameLen = dis.readUnsignedShort()
        require(nameLen in 0..256)
        val name = ByteArray(nameLen).also { dis.readFully(it) }.toString(Charsets.UTF_8)
        val certLen = dis.readUnsignedShort()
        require(certLen in 1..4096)
        val cert = ByteArray(certLen).also { dis.readFully(it) }
        val encLen = dis.readUnsignedShort()
        require(encLen in 1..4096)
        val enc = ByteArray(encLen).also { dis.readFully(it) }
        require(dis.read() == -1) { "Trailing bytes in binary pairing card" }
        val card = PeerCard(version, id, name, cert.b64(), enc.b64())
        // Re-validate through PeerCard.parse invariants (key types, lengths, RSA >= 2048-bit).
        return PeerCard.parse(card.export())
    }

    fun generateMatrix(payload: String, size: Int = 512): QrMatrix {
        require(payload.isNotBlank() && size in 64..2048)
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.MARGIN to 4
        )
        // Encode at native 1-pixel-per-module resolution first, then integer-upscale for zero aliasing.
        val raw = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
        val scale = maxOf(1, size / maxOf(raw.width, raw.height))
        val w = raw.width * scale
        val h = raw.height * scale
        val modules = BooleanArray(w * h)
        for (ry in 0 until raw.height) {
            for (rx in 0 until raw.width) {
                if (raw.get(rx, ry)) {
                    for (dy in 0 until scale) {
                        val rowOffset = (ry * scale + dy) * w + rx * scale
                        for (dx in 0 until scale) {
                            modules[rowOffset + dx] = true
                        }
                    }
                }
            }
        }
        return QrMatrix(w, h, modules)
    }

    /** Decodes a QR code directly from an 8-bit grayscale / YUV Y-plane buffer (zero Play Services needed). */
    fun decodeFromLuminance(luma: ByteArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || luma.size < width * height) return null
        val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
        val hints = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.CHARACTER_SET to "UTF-8",
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
        )
        val reader = QRCodeReader()
        return runCatching {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        }.recoverCatching {
            reader.reset()
            reader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), hints).text
        }.getOrNull()
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        val out = ByteArrayOutputStream(input.size)
        try {
            deflater.setInput(input)
            deflater.finish()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) out.write(buf, 0, count) else break
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateBounded(input: ByteArray, maxBytes: Int): ByteArray {
        val inflater = Inflater()
        val out = ByteArrayOutputStream()
        try {
            inflater.setInput(input)
            val buf = ByteArray(1024)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += count
                    require(total <= maxBytes) { "Decompressed pairing card exceeds limit" }
                    out.write(buf, 0, count)
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
