package com.meshlink.app.domain.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ReadReceipt(
    val ids: List<String>,
    val readAt: Long = System.currentTimeMillis()
) {
    fun encode(): String {
        val clean = ids.map { it.trim() }.filter { it.length in 1..128 }.distinct().take(MAX_IDS_PER_PACKET)
        require(clean.isNotEmpty()) { "Read receipt must reference at least one message ID" }
        val body = PREFIX + Json.encodeToString(copy(ids = clean))
        require(body.toByteArray(Charsets.UTF_8).size <= MAX_WIRE_BYTES) { "Read receipt payload too large" }
        return body
    }

    companion object {
        const val PREFIX = "ML_READ:v1:"
        const val MAX_IDS_PER_PACKET = 32
        const val MAX_WIRE_BYTES = 1800

        private val json = Json { ignoreUnknownKeys = true }

        fun isReceiptPayload(payload: String): Boolean = payload.startsWith(PREFIX)

        fun parse(payload: String): ReadReceipt? {
            if (!payload.startsWith(PREFIX) || payload.toByteArray(Charsets.UTF_8).size > MAX_WIRE_BYTES) return null
            return runCatching {
                val decoded = json.decodeFromString<ReadReceipt>(payload.removePrefix(PREFIX))
                val clean = decoded.ids.map { it.trim() }.filter { it.length in 1..128 }.distinct()
                if (clean.isEmpty() || clean.size > MAX_IDS_PER_PACKET) null
                else decoded.copy(ids = clean)
            }.getOrNull()
        }

        /** Status monotonicity helper: once a message is Read, delayed transport/ACK events must not downgrade it. */
        fun mergeStatus(existing: String?, incoming: String): String {
            if (existing?.startsWith("Read") == true && !incoming.startsWith("Read")) return existing
            return incoming
        }
    }
}
