package com.evcs.favorites.domain.availability

import androidx.compose.runtime.Immutable
import java.math.BigDecimal
import java.util.Collections

/**
 * Canonical per-connector availability states.
 * Only [AVAILABLE] counts toward free plug totals.
 */
enum class ConnectorAvailabilityState {
    AVAILABLE,
    PREPARING,
    CHARGING,
    RESERVED,
    UNAVAILABLE,
    FAULTED,
    MAINTENANCE,
    UNKNOWN;

    val isCountableAsAvailable: Boolean
        get() = this == AVAILABLE
}

/**
 * Canonical depot-level operational status with deterministic mapping to/from legacy UI strings.
 */
enum class DepotAvailabilityStatus {
    AVAILABLE,
    OCCUPIED,
    MAINTENANCE,
    OUT_OF_SERVICE,
    UNKNOWN;

    fun toLegacyStationStatus(): String = when (this) {
        AVAILABLE -> "Normal"
        OCCUPIED -> "Occupied"
        MAINTENANCE -> "Maintaining"
        OUT_OF_SERVICE -> "OutOfService"
        UNKNOWN -> "Unknown"
    }

    val blocksAvailability: Boolean
        get() = this == MAINTENANCE || this == OUT_OF_SERVICE

    companion object {
        private val TOKEN_NORMALIZATION_REGEX = Regex("""[\s_-]+""")

        /**
         * Parses provider or legacy depot status strings (including `"Out of Service"`,
         * `"OutOfService"`, `"OUT_OF_SERVICE"`, `"Maintaining"`, `"Occupied"`, `"Available"`,
         * `"Normal"`) into a canonical [DepotAvailabilityStatus].
         */
        fun fromLegacyString(raw: String?): DepotAvailabilityStatus {
            if (raw.isNullOrBlank()) return UNKNOWN
            val normalized = TOKEN_NORMALIZATION_REGEX.replace(raw.trim().lowercase(), "")
            return when (normalized) {
                "normal", "available", "ready", "open", "active", "ok" -> AVAILABLE
                "occupied", "busy", "full", "inuse", "charging" -> OCCUPIED
                "maintaining", "maintenance", "undermaintenance", "maint" -> MAINTENANCE
                "outofservice", "offline", "disabled", "closed", "unavailable", "faulted", "error" -> OUT_OF_SERVICE
                else -> UNKNOWN
            }
        }
    }
}

/**
 * Ranked availability data sources (higher [priorityRank] wins ties).
 *
 * Order:
 * 1. [EVCS_CHARGING_PORTS_HTML]
 * 2. [EVCS_SEARCH]
 * 3. [HERE_EV_API]
 * 4. [EVCS_CHARGING_KW_FALLBACK] (reference/busy-only fallback; never fabricates free plugs)
 * 5. [LOCAL_CACHE]
 */
enum class AvailabilitySource(val priorityRank: Int) {
    EVCS_CHARGING_PORTS_HTML(priorityRank = 5),
    EVCS_SEARCH(priorityRank = 4),
    HERE_EV_API(priorityRank = 3),
    EVCS_CHARGING_KW_FALLBACK(priorityRank = 2),
    LOCAL_CACHE(priorityRank = 1);

    val isLiveSource: Boolean
        get() = this != LOCAL_CACHE
}

/**
 * Data validity level used during cross-source arbitration.
 */
enum class AvailabilityValidity(val rank: Int) {
    VALID(rank = 3),
    DEGRADED_PARTIAL(rank = 2),
    UNVERIFIED(rank = 1),
    INVALID(rank = 0);

    val isLiveUsable: Boolean
        get() = this == VALID || this == DEGRADED_PARTIAL
}

/**
 * Explicit counting unit so callers never silently mix heterogeneous counts.
 */
enum class AvailabilityUnit {
    CONNECTOR,
    EVSE_PORT,
    STATION_AGGREGATE,
    UNKNOWN
}

/**
 * Charging power classification.
 */
enum class PowerClass {
    DC,
    AC,
    UNKNOWN
}

/**
 * Normalizes station IDs across casing, whitespace, and optional `"c."` prefix.
 */
fun canonicalStationId(rawId: String): String {
    val trimmed = rawId.trim().lowercase()
    return if (trimmed.startsWith("c.")) trimmed.substring(2) else trimmed
}

/**
 * Formats exact wattage in watts into a human-readable kW label without float rounding artifacts.
 * Examples: `60000L -> "60kW"`, `3500L -> "3.5kW"`, `6900L -> "6.9kW"`, `7400L -> "7.4kW"`.
 */
fun formatPowerWattsLabel(powerWatts: Long): String {
    if (powerWatts <= 0L) return "0kW"
    if (powerWatts % 1000L == 0L) return "${powerWatts / 1000L}kW"
    val formatted = BigDecimal.valueOf(powerWatts)
        .divide(BigDecimal.valueOf(1000L))
        .stripTrailingZeros()
        .toPlainString()
    return "${formatted}kW"
}

/**
 * Immutable availability snapshot for a single exact power tier (`powerWatts`).
 * Preserves per-tier [source], [sourceTimestampMs], [fetchedAtMs], [unit], and [validity]
 * so mixed-timestamp merges never masquerade as a single uniform timestamp.
 */
@Immutable
data class PowerTierAvailability(
    val powerWatts: Long,
    val label: String = formatPowerWattsLabel(powerWatts),
    val powerClass: PowerClass,
    val unit: AvailabilityUnit,
    val source: AvailabilitySource,
    val validity: AvailabilityValidity,
    val stateCounts: Map<ConnectorAvailabilityState, Int> = emptyMap(),
    val reportedTotal: Int? = null,
    val reportedAvailable: Int? = null,
    val hasVerifiedTelemetry: Boolean = false,
    val sourceTimestampMs: Long? = null,
    val fetchedAtMs: Long = 0L
) {
    /**
     * Defensive immutable copy of [stateCounts] preserving Compose `@Immutable` contract.
     */
    fun immutableCopy(): PowerTierAvailability {
        val safeCounts = if (stateCounts.isEmpty()) {
            emptyMap()
        } else {
            Collections.unmodifiableMap(LinkedHashMap(stateCounts))
        }
        val safeLabel = label.ifBlank { formatPowerWattsLabel(powerWatts) }
        return if (safeCounts === stateCounts && safeLabel == label) this
        else copy(label = safeLabel, stateCounts = safeCounts)
    }

    /**
     * Verified total plug count. Returns `0` when telemetry is absent/unverified.
     */
    val totalCount: Int
        get() = if (!hasVerifiedTelemetry || reportedTotal == null || reportedTotal <= 0) {
            0
        } else {
            reportedTotal
        }

    /**
     * Free plug count derived strictly from [ConnectorAvailabilityState.AVAILABLE].
     * Never counts `UNKNOWN`, `UNAVAILABLE`, `FAULTED`, `MAINTENANCE`, `PREPARING`,
     * `CHARGING`, or `RESERVED`, and never returns > 0 when unverified.
     */
    val availableCount: Int
        get() {
            val total = totalCount
            if (!hasVerifiedTelemetry || total <= 0) return 0
            val avail = stateCounts[ConnectorAvailabilityState.AVAILABLE] ?: 0
            return avail.coerceIn(0, total)
        }

    /**
     * Count of plugs currently in [ConnectorAvailabilityState.CHARGING].
     */
    val chargingCount: Int
        get() = maxOf(0, stateCounts[ConnectorAvailabilityState.CHARGING] ?: 0)

    /**
     * Count of plugs in [ConnectorAvailabilityState.MAINTENANCE].
     */
    val maintenanceCount: Int
        get() = maxOf(0, stateCounts[ConnectorAvailabilityState.MAINTENANCE] ?: 0)

    /**
     * Count of plugs in non-available error/offline states (`UNAVAILABLE`, `FAULTED`, `MAINTENANCE`).
     */
    val outOfServiceCount: Int
        get() = maxOf(0, stateCounts[ConnectorAvailabilityState.UNAVAILABLE] ?: 0) +
            maxOf(0, stateCounts[ConnectorAvailabilityState.FAULTED] ?: 0) +
            maxOf(0, stateCounts[ConnectorAvailabilityState.MAINTENANCE] ?: 0)

    /**
     * Count of plugs in active pending/busy states (`PREPARING`, `CHARGING`, `RESERVED`).
     */
    val busyOrPendingCount: Int
        get() = maxOf(0, stateCounts[ConnectorAvailabilityState.PREPARING] ?: 0) +
            maxOf(0, stateCounts[ConnectorAvailabilityState.CHARGING] ?: 0) +
            maxOf(0, stateCounts[ConnectorAvailabilityState.RESERVED] ?: 0)
}

/**
 * Immutable Single Source of Truth availability snapshot for a single station.
 *
 * All aggregate counts (`totalAvailablePlugs`, `totalPlugs`, `dcAvailablePlugs`, `dcTotalPlugs`,
 * `acAvailablePlugs`, `acTotalPlugs`) are computed strictly from [tiers].
 */
@Immutable
data class StationAvailabilitySnapshot(
    val canonicalId: String,
    val displayStationId: String,
    val source: AvailabilitySource,
    val validity: AvailabilityValidity,
    val depotStatus: DepotAvailabilityStatus,
    val tiers: List<PowerTierAvailability>,
    val unallocatedMaintenanceCount: Int = 0,
    val serverTimestampMs: Long? = null,
    val fetchedAtMs: Long,
    val hasDcOnlyScope: Boolean = false,
    val rawNotice: String? = null
) {
    /**
     * Ensures canonical ID, defensive immutable sorted tiers (descending by exact `powerWatts`),
     * and non-negative unallocated maintenance count.
     */
    fun normalized(): StationAvailabilitySnapshot {
        val normId = canonicalStationId(canonicalId.ifBlank { displayStationId })
        val sortedTiers = if (tiers.isEmpty()) {
            emptyList()
        } else {
            Collections.unmodifiableList(
                tiers.map { it.immutableCopy() }.sortedByDescending { it.powerWatts }
            )
        }
        val safeMaint = maxOf(0, unallocatedMaintenanceCount)
        return copy(
            canonicalId = normId,
            tiers = sortedTiers,
            unallocatedMaintenanceCount = safeMaint
        )
    }

    private val verifiedTiers: List<PowerTierAvailability>
        get() = tiers.filter { it.hasVerifiedTelemetry && it.totalCount > 0 }

    val hasVerifiedTelemetry: Boolean
        get() = tiers.any { it.hasVerifiedTelemetry && it.totalCount > 0 }

    val totalPlugs: Int
        get() = tiers.sumOf { it.totalCount }

    val dcTotalPlugs: Int
        get() = tiers.filter { it.powerClass == PowerClass.DC }.sumOf { it.totalCount }

    val acTotalPlugs: Int
        get() = tiers.filter { it.powerClass == PowerClass.AC }.sumOf { it.totalCount }

    val totalAvailablePlugs: Int
        get() = if (depotStatus.blocksAvailability || !hasVerifiedTelemetry) {
            0
        } else {
            tiers.sumOf { it.availableCount }
        }

    val dcAvailablePlugs: Int
        get() = if (depotStatus.blocksAvailability || !hasVerifiedTelemetry) {
            0
        } else {
            tiers.filter { it.powerClass == PowerClass.DC }.sumOf { it.availableCount }
        }

    val acAvailablePlugs: Int
        get() = if (depotStatus.blocksAvailability || !hasVerifiedTelemetry) {
            0
        } else {
            tiers.filter { it.powerClass == PowerClass.AC }.sumOf { it.availableCount }
        }

    /**
     * `true` when verified tiers originate from distinct [PowerTierAvailability.sourceTimestampMs]
     * values or distinct [PowerTierAvailability.source] values.
     */
    val hasMixedTierTimestamps: Boolean
        get() {
            val verified = verifiedTiers
            if (verified.size < 2) return false
            val distinctTimestamps = verified.map { it.sourceTimestampMs }.toSet()
            val distinctSources = verified.map { it.source }.toSet()
            return distinctTimestamps.size > 1 || distinctSources.size > 1
        }

    /**
     * Earliest known `sourceTimestampMs` among verified tiers, or `null` if none carry a server timestamp.
     */
    val oldestTierTimestampMs: Long?
        get() = verifiedTiers.mapNotNull { it.sourceTimestampMs }.minOrNull()

    /**
     * Latest known `sourceTimestampMs` among verified tiers, or `null` if none carry a server timestamp.
     */
    val newestTierTimestampMs: Long?
        get() = verifiedTiers.mapNotNull { it.sourceTimestampMs }.maxOrNull()

    companion object {
        /**
         * Creates a canonically normalized, defensively copied [StationAvailabilitySnapshot].
         */
        fun create(
            displayStationId: String,
            source: AvailabilitySource,
            validity: AvailabilityValidity,
            depotStatus: DepotAvailabilityStatus,
            tiers: List<PowerTierAvailability>,
            unallocatedMaintenanceCount: Int = 0,
            serverTimestampMs: Long? = null,
            fetchedAtMs: Long,
            hasDcOnlyScope: Boolean = false,
            rawNotice: String? = null,
            canonicalId: String = canonicalStationId(displayStationId)
        ): StationAvailabilitySnapshot {
            return StationAvailabilitySnapshot(
                canonicalId = canonicalId,
                displayStationId = displayStationId.trim(),
                source = source,
                validity = validity,
                depotStatus = depotStatus,
                tiers = tiers,
                unallocatedMaintenanceCount = unallocatedMaintenanceCount,
                serverTimestampMs = serverTimestampMs,
                fetchedAtMs = fetchedAtMs,
                hasDcOnlyScope = hasDcOnlyScope,
                rawNotice = rawNotice
            ).normalized()
        }
    }
}
