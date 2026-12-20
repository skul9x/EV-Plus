package com.evcs.favorites.domain

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/**
 * Ephemeral session and telemetry access tokens obtained from `POST /{slug}.html` with `X-Partial: user`.
 */
@Immutable
@Serializable
data class StationAccessTokens(
    val chargeToken: String,
    val apiToken: String,
    val rating: StationRating? = null,
    val ratingCsrf: String? = null,
    val hasGo: Boolean = false,
    val hasBiz: Boolean = false,
    val historyToken7: String? = null,
    val historyToken30: String? = null
)

/**
 * Community star rating metrics and user review state for an EVCS station.
 */
@Immutable
@Serializable
data class StationRating(
    val avg: Double = 0.0,
    val count: Int = 0,
    val mine: Int = 0
)

/**
 * Live charging telemetry payload parsed from `POST /charging`.
 */
@Immutable
@Serializable
data class StationTelemetry(
    val busyByKw: Map<Int, Int> = emptyMap(),
    val rawTicker: String? = null,
    val cleanForecast: String? = null,
    val isLocked: Boolean = false,
    val uToken: String? = null,
    val notify: String? = null,
    val sourceTimestampMs: Long? = null,
    val fetchedAtMs: Long = 0L,
    val totalPorts: Int = 0,
    val charging: Int = 0,
    val free: Int = 0,
    val maintPorts: Int = 0,
    val depotMaint: Boolean = false,
    val portsHtml: String? = null,
    val hasLiveTelemetry: Boolean = true,
    val isPartial: Boolean = false
)

/**
 * Real-time port availability per kW charging tier.
 */
@Immutable
@Serializable
data class StationPortStatus(
    val kw: Int,
    val availablePorts: Int,
    val totalPorts: Int,
    val busyCount: Int,
    val powerWatts: Long = kw * 1000L
)

/**
 * 24-hour historical usage statistics calculated from Socket.io time-series data.
 */
@Immutable
@Serializable
data class Station24hStats(
    val peakUsage: Int,
    val avgUsage: Int,
    val peakHour: String,
    val fillRate: Int
)

/**
 * Single hourly aggregated telemetry bucket from EVCS compact history (`?f=c`).
 */
@Immutable
@Serializable
data class HourlyHistoryBucket(
    val epochHour: Long,
    val sum: Long,
    val count: Int,
    val max: Int,
    val activeMeta: Int = 0
)

/**
 * Unified dual-format representation for EVCS 24-hour station occupancy history.
 */
@Immutable
@Serializable
sealed interface Station24hHistoryData {
    val isEmpty: Boolean

    @Immutable
    @Serializable
    data class CompactBuckets(
        val serverTimestampMs: Long,
        val startEpochHour: Long,
        val buckets: List<HourlyHistoryBucket>
    ) : Station24hHistoryData {
        override val isEmpty: Boolean
            get() = buckets.none { it.count > 0 }
    }

    @Immutable
    @Serializable
    data class RawPoints(
        val points: List<Pair<Long, Int>>
    ) : Station24hHistoryData {
        override val isEmpty: Boolean
            get() = points.isEmpty()
    }
}
