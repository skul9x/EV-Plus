package com.evcs.favorites.domain.availability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Base64

/**
 * Pure-Kotlin timestamp parser normalizing EVCS and HERE provider timestamps
 * strictly to UTC epoch milliseconds.
 *
 * Uses `java.util.Base64` and `java.time` (natively supported on Android API 26+ and JVM 17).
 */
object AvailabilityTimestampParser {

    /**
     * Threshold distinguishing Unix epoch seconds (~1.7e9) from epoch milliseconds (~1.7e12).
     */
    private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * Parses EVCS `"u"` token timestamps (e.g. `"1797145985.<sig>"`) into UTC epoch milliseconds.
     * Already-millis values (`>= 100_000_000_000L`) are returned verbatim.
     * Returns `null` on null, blank, non-positive, or malformed input.
     */
    fun parseEvcsUTokenMs(uToken: String?): Long? {
        if (uToken.isNullOrBlank()) return null
        val prefix = uToken.trim().substringBefore('.').trim()
        if (prefix.isEmpty() || !prefix.all { it.isDigit() }) return null
        val rawValue = prefix.toLongOrNull() ?: return null
        return normalizeEpochToMs(rawValue)
    }

    /**
     * Parses EVCS `"notify"` base64url token payloads (`<base64url(json)>.<sig>`) and extracts
     * the JSON `"ts"` field as UTC epoch milliseconds.
     * Returns `null` cleanly on null, blank, malformed base64, invalid JSON, or missing `"ts"`.
     */
    fun parseEvcsNotifyTimestampMs(notifyToken: String?): Long? {
        if (notifyToken.isNullOrBlank()) return null
        val payloadSegment = notifyToken.trim().substringBefore('.').trim()
        if (payloadSegment.isEmpty()) return null

        val decodedJson = try {
            val bytes = Base64.getUrlDecoder().decode(payloadSegment)
            String(bytes, Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }

        val root = try {
            json.parseToJsonElement(decodedJson) as? JsonObject ?: return null
        } catch (_: Exception) {
            return null
        }

        val tsPrimitive = root["ts"] as? JsonPrimitive ?: return null
        val rawTs = tsPrimitive.content.trim().toLongOrNull() ?: return null
        return normalizeEpochToMs(rawTs)
    }

    /**
     * Parses ISO-8601 UTC/offset timestamps (e.g. `"2026-12-20T04:01:43.000Z"` or
     * `"2026-12-20T11:01:43+07:00"`) into UTC epoch milliseconds.
     *
     * Tries [Instant.parse] first and falls back to [OffsetDateTime.parse] for API 26–33
     * compatibility where numeric offsets (`+00:00`, `+07:00`) are rejected by `ISO_INSTANT`.
     * Returns `null` cleanly on null, blank, or malformed input.
     */
    fun parseIso8601UtcMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        return try {
            Instant.parse(trimmed).toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun normalizeEpochToMs(value: Long): Long? {
        if (value <= 0L) return null
        return if (value >= EPOCH_MILLIS_THRESHOLD) {
            value
        } else {
            try {
                Math.multiplyExact(value, 1000L)
            } catch (_: ArithmeticException) {
                null
            }
        }
    }
}
