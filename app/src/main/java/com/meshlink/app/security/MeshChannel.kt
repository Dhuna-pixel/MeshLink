package com.meshlink.app.security

import com.meshlink.app.data.preferences.PreferenceStorage
import com.meshlink.app.domain.models.MessagePacket
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class ChannelSubscription(
    val name: String,
    val passphrase: String = "",
    val joinedAt: Long = System.currentTimeMillis()
) {
    val isProtected: Boolean get() = passphrase.isNotEmpty()
    val topicId: String get() = ChannelCodec.topicId(name, passphrase)
}

@Serializable
data class ChannelEnvelope(
    val version: Int = 1,
    val topicId: String,
    val channelName: String = "",
    val encrypted: Boolean = false,
    val iv: String = "",
    val body: String = "",
    val signature: String = ""
)

/**
 * Signed local broadcast channel codec supporting both open public rooms (e.g. #campus)
 * and passphrase-protected private rooms (AES-256-GCM + opaque topic hash).
 */
object ChannelCodec {
    const val BROADCAST_DESTINATION = "CHANNEL_BROADCAST"
    const val MAX_CHANNELS = 32
    val SUGGESTED_CHANNELS = listOf("#general", "#campus", "#trail-team", "#emergency")

    private val random = SecureRandom()
    private val keyCache = ConcurrentHashMap<String, SecretKeySpec>()
    private val nameRegex = Regex("^#[a-z0-9][a-z0-9_-]{0,30}$")

    fun normalizeName(raw: String): String {
        val cleaned = raw.trim().lowercase().replace(Regex("\\s+"), "-")
        val prefixed = if (cleaned.startsWith("#")) cleaned else "#$cleaned"
        require(nameRegex.matches(prefixed)) {
            "Channel name must be 2–32 characters using letters, numbers, '-' or '_'"
        }
        return prefixed
    }

    fun topicId(channelName: String, passphrase: String): String {
        val normalized = normalizeName(channelName)
        if (passphrase.isEmpty()) return "open:$normalized"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("MeshLink/ChannelTopic/1|$normalized|$passphrase".toByteArray(Charsets.UTF_8))
        return "enc:" + digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun deriveKey(channelName: String, passphrase: String): SecretKeySpec {
        val cacheKey = "$channelName\u0000$passphrase"
        return keyCache.getOrPut(cacheKey) {
            val spec = PBEKeySpec(
                passphrase.toCharArray(),
                "MeshLink/ChannelKey/1|$channelName".toByteArray(Charsets.UTF_8),
                10_000,
                256
            )
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(bytes, "AES")
        }
    }

    private fun header(p: MessagePacket, topicId: String, encrypted: Boolean): ByteArray =
        Json.encodeToString(
            listOf(
                "MeshLink/Channel/1",
                topicId,
                encrypted.toString(),
                p.messageId,
                p.sourceId,
                p.sourceName,
                p.timestamp.toString()
            )
        ).toByteArray(Charsets.UTF_8)

    private fun signatureInput(headerBytes: ByteArray, env: ChannelEnvelope): ByteArray =
        Json.encodeToString(
            listOf(headerBytes.b64(), env.topicId, env.channelName, env.encrypted.toString(), env.iv, env.body)
        ).toByteArray(Charsets.UTF_8)

    /** Seals a channel broadcast packet for wire transmission over multi-hop BLE flood. */
    fun seal(packet: MessagePacket, subscription: ChannelSubscription, signing: PrivateKey): MessagePacket {
        val normalized = normalizeName(subscription.name)
        require(packet.destinationId == BROADCAST_DESTINATION && packet.control == null && packet.ackFor == null && packet.group == null)
        val plainBytes = packet.payload.toByteArray(Charsets.UTF_8)
        require(plainBytes.size in 1..2000) { "Channel message must be 1–2,000 UTF-8 bytes" }

        val topic = topicId(normalized, subscription.passphrase)
        val hdr = header(packet, topic, subscription.isProtected)
        val unsigned = if (subscription.isProtected) {
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, deriveKey(normalized, subscription.passphrase), GCMParameterSpec(128, iv))
            cipher.updateAAD(hdr)
            val encryptedBody = cipher.doFinal(plainBytes).b64()
            ChannelEnvelope(
                version = 1,
                topicId = topic,
                channelName = "", // Never leak protected channel names on the wire
                encrypted = true,
                iv = iv.b64(),
                body = encryptedBody
            )
        } else {
            ChannelEnvelope(
                version = 1,
                topicId = topic,
                channelName = normalized,
                encrypted = false,
                iv = "",
                body = plainBytes.b64()
            )
        }

        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(signing)
            update(signatureInput(hdr, unsigned))
            sign().b64()
        }
        return packet.copy(
            payload = "",
            destinationName = if (subscription.isProtected) "" else normalized,
            channel = unsigned.copy(signature = sig)
        )
    }

    /** Verifies the sender signature on a wire channel packet (even when relaying). */
    fun verifyWireSignature(packet: MessagePacket, senderKey: PublicKey, now: Long): Boolean {
        val env = packet.channel ?: return false
        if (packet.control != null || packet.group != null || packet.destinationId != BROADCAST_DESTINATION) return false
        if (env.version != 1 || env.body.length > 8_000 || env.signature.isBlank()) return false
        if (packet.timestamp !in (now - EndToEnd.LIFETIME)..(now + 30_000)) return false
        val hdr = header(packet, env.topicId, env.encrypted)
        return runCatching {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(senderKey)
                update(signatureInput(hdr, env))
                verify(env.signature.bytes64())
            }
        }.getOrDefault(false)
    }

    /**
     * Opens an inbound channel broadcast packet if the device is subscribed to the matching topic.
     * Returns null if not subscribed; throws on invalid signature or tampered ciphertext.
     */
    fun open(
        packet: MessagePacket,
        subscriptions: List<ChannelSubscription>,
        senderKey: PublicKey,
        now: Long
    ): Pair<ChannelSubscription, MessagePacket>? {
        val env = packet.channel ?: return null
        val sub = subscriptions.firstOrNull { it.topicId == env.topicId } ?: return null
        require(env.encrypted == sub.isProtected) { "Channel encryption mode mismatch" }
        require(verifyWireSignature(packet, senderKey, now)) { "Invalid channel message signature" }

        val hdr = header(packet, env.topicId, env.encrypted)
        val plainBytes = if (env.encrypted) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(sub.name, sub.passphrase),
                GCMParameterSpec(128, env.iv.bytes64())
            )
            cipher.updateAAD(hdr)
            cipher.doFinal(env.body.bytes64())
        } else {
            require(env.channelName == sub.name) { "Open channel name mismatch" }
            env.body.bytes64()
        }
        require(plainBytes.size in 1..2000) { "Channel message payload size out of bounds" }
        val text = plainBytes.toString(Charsets.UTF_8)
        val opened = packet.copy(
            payload = text,
            destinationName = sub.name,
            senderProfile = null,
            channel = env.copy(channelName = sub.name, iv = "", body = "")
        )
        return sub to opened
    }
}

@Serializable
private data class SavedChannels(val subscriptions: List<ChannelSubscription> = emptyList())

/** Encrypted persistence for joined local channels and optional passphrases. */
class ChannelStore(private val storage: PreferenceStorage, private val owner: String) {
    private val json = Json { ignoreUnknownKeys = true }
    private var state = runCatching {
        json.decodeFromString<SavedChannels>(storage.get(owner) ?: "{}")
    }.getOrDefault(SavedChannels())

    @Synchronized fun channels(): List<ChannelSubscription> = state.subscriptions

    @Synchronized fun find(name: String): ChannelSubscription? {
        val normalized = runCatching { ChannelCodec.normalizeName(name) }.getOrNull() ?: return null
        return state.subscriptions.firstOrNull { it.name == normalized }
    }

    @Synchronized fun findByTopic(topicId: String): ChannelSubscription? =
        state.subscriptions.firstOrNull { it.topicId == topicId }

    @Synchronized fun join(rawName: String, passphrase: String = ""): ChannelSubscription {
        val name = ChannelCodec.normalizeName(rawName)
        val cleanPass = passphrase.trim().take(128)
        val existing = state.subscriptions.firstOrNull { it.name == name }
        val sub = ChannelSubscription(name = name, passphrase = cleanPass, joinedAt = existing?.joinedAt ?: System.currentTimeMillis())
        val updated = if (existing != null) {
            state.subscriptions.map { if (it.name == name) sub else it }
        } else {
            require(state.subscriptions.size < ChannelCodec.MAX_CHANNELS) { "Channel limit reached (${ChannelCodec.MAX_CHANNELS})" }
            state.subscriptions + sub
        }
        save(SavedChannels(updated))
        return sub
    }

    @Synchronized fun leave(name: String) {
        val normalized = runCatching { ChannelCodec.normalizeName(name) }.getOrNull() ?: name
        save(SavedChannels(state.subscriptions.filterNot { it.name == normalized }))
    }

    private fun save(next: SavedChannels) {
        storage.put(owner, Json.encodeToString(next))
        state = next
    }
}
