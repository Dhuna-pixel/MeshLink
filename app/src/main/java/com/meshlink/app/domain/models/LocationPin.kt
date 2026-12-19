package com.meshlink.app.domain.models

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.*

/**
 * Compact offline GPS coordinate / pin payload encoded as an RFC 5870 `geo:` URI.
 * Always fits strictly under 100 UTF-8 bytes so it travels efficiently over BLE mesh hops
 * inside standard end-to-end encrypted unicast, group, and channel messages.
 */
data class LocationPin(
    val latitude: Double,
    val longitude: Double,
    val label: String = "",
    val accuracyMeters: Int? = null
) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "Latitude must be between -90 and 90" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "Longitude must be between -180 and 180" }
        require(accuracyMeters == null || accuracyMeters >= 0) { "Accuracy must be non-negative" }
    }

    /** Encodes to a compact `geo:` URI strictly within [MAX_WIRE_BYTES] (<100 UTF-8 bytes). */
    fun encode(): String {
        val base = buildString {
            append(PREFIX)
            append(formatCoord(latitude))
            append(',')
            append(formatCoord(longitude))
            accuracyMeters?.takeIf { it in 1..99_999 }?.let {
                append(";u=")
                append(it)
            }
        }
        val cleanLabel = sanitizeLabel(label)
        if (cleanLabel.isEmpty()) return base
        val budget = MAX_WIRE_BYTES - base.toByteArray(Charsets.UTF_8).size - 3 // "?q="
        if (budget <= 0) return base
        val encodedLabel = fitEncodedLabel(cleanLabel, budget)
        return if (encodedLabel.isEmpty()) base else "$base?q=$encodedLabel"
    }

    fun formattedCoordinates(): String {
        val ns = if (latitude >= 0) "N" else "S"
        val ew = if (longitude >= 0) "E" else "W"
        return String.format(Locale.US, "%.6f° %s, %.6f° %s", abs(latitude), ns, abs(longitude), ew)
    }

    fun shortCoordinates(): String =
        String.format(Locale.US, "%.5f, %.5f", latitude, longitude)

    fun previewText(): String =
        if (label.isNotBlank()) "Location: $label (${shortCoordinates()})"
        else "Location: ${shortCoordinates()}"

    /** Standard Android geo: intent URI compatible with offline map apps (Organic Maps, OsmAnd, Google Maps). */
    fun mapsIntentUri(): String {
        val coords = "${formatCoord(latitude)},${formatCoord(longitude)}"
        val clean = sanitizeLabel(label)
        return if (clean.isEmpty()) "geo:$coords?q=$coords"
        else "geo:$coords?q=$coords(${URLEncoder.encode(clean, "UTF-8")})"
    }

    /** Haversine distance in meters to another coordinate pin. */
    fun distanceMetersTo(other: LocationPin): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(other.latitude - latitude)
        val dLon = Math.toRadians(other.longitude - longitude)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(latitude)) * cos(Math.toRadians(other.latitude)) * sin(dLon / 2).pow(2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    companion object {
        const val PREFIX = "geo:"
        const val MAX_WIRE_BYTES = 96

        fun parse(payload: String): LocationPin? {
            val trimmed = payload.trim()
            if (!trimmed.startsWith(PREFIX) || trimmed.toByteArray(Charsets.UTF_8).size > 256) return null
            val body = trimmed.removePrefix(PREFIX)
            val querySplit = body.indexOf('?')
            val coordAndParams = if (querySplit >= 0) body.substring(0, querySplit) else body
            val queryPart = if (querySplit >= 0) body.substring(querySplit + 1) else ""

            val paramSplit = coordAndParams.indexOf(';')
            val coordPart = if (paramSplit >= 0) coordAndParams.substring(0, paramSplit) else coordAndParams
            val paramsPart = if (paramSplit >= 0) coordAndParams.substring(paramSplit + 1) else ""

            val coords = coordPart.split(',')
            if (coords.size != 2) return null
            val lat = coords[0].toDoubleOrNull() ?: return null
            val lon = coords[1].toDoubleOrNull() ?: return null
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null

            var accuracy: Int? = null
            if (paramsPart.isNotEmpty()) {
                paramsPart.split(';').forEach { param ->
                    val kv = param.split('=', limit = 2)
                    if (kv.size == 2 && kv[0] == "u") {
                        val parsed = kv[1].toIntOrNull() ?: return null
                        if (parsed < 0) return null
                        accuracy = parsed
                    }
                }
            }

            var label = ""
            if (queryPart.isNotEmpty()) {
                val qValue = queryPart.split('&').firstOrNull { it.startsWith("q=") }?.removePrefix("q=")
                if (qValue != null) {
                    label = runCatching { URLDecoder.decode(qValue, "UTF-8") }.getOrDefault("")
                        .let(::sanitizeLabel)
                }
            }
            return LocationPin(lat, lon, label, accuracy)
        }

        fun previewOrText(payload: String): String = parse(payload)?.previewText() ?: payload

        private fun formatCoord(value: Double): String {
            val rounded = String.format(Locale.US, "%.6f", value)
            val trimmed = rounded.trimEnd('0').trimEnd('.')
            return if (trimmed == "-0" || trimmed.isEmpty()) "0" else trimmed
        }

        private fun sanitizeLabel(raw: String): String =
            raw.filter { !it.isISOControl() }.trim().take(48)

        private fun fitEncodedLabel(clean: String, maxBytes: Int): String {
            var end = clean.length
            while (end > 0) {
                val candidate = URLEncoder.encode(clean.substring(0, end), "UTF-8")
                if (candidate.toByteArray(Charsets.UTF_8).size <= maxBytes) return candidate
                end--
            }
            return ""
        }
    }
}
