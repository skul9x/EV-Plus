package com.evcs.favorites.domain.availability

import com.evcs.favorites.data.model.EvsePowerRaw
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.model.HereEvStation
import com.evcs.favorites.data.network.here.model.HereModelMapper
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.StationTelemetryParser

/**
 * Pure-Kotlin helper classifying exact wattage (and optional provider `powerType` hint)
 * into [PowerClass].
 *
 * In EVCS/VinFast Vietnam networks, `20kW` chargers are DC units (`chargingKw` includes `"20"`),
 * while `3.5kW`, `7kW`, `7.4kW`, `11kW`, and `22kW` are AC.
 */
internal fun classifyEvcsPowerClass(powerWatts: Long, powerTypeHint: String? = null): PowerClass {
    val hint = powerTypeHint?.trim()?.uppercase().orEmpty()
    if (hint.contains("DC")) return PowerClass.DC
    if (hint.contains("AC")) return PowerClass.AC
    if (powerWatts <= 0L) return PowerClass.UNKNOWN
    return if (powerWatts == 20_000L || powerWatts > 22_000L) PowerClass.DC else PowerClass.AC
}

/**
 * Adapter converting EVCS `POST /search` station payloads into canonical [StationAvailabilitySnapshot]s.
 */
object EvcsSearchAvailabilityAdapter {

    /**
     * Converts a raw [SearchStationRaw] payload into a [StationAvailabilitySnapshot].
     *
     * - Preserves exact `type` watts (e.g. `3500L -> "3.5kW"`, never `4000L / "4kW"`).
     * - Tags unit as [AvailabilityUnit.EVSE_PORT].
     * - Matches `chargingKw` keys by exact wattage conversion.
     * - Classifies `totalEvse - available - charging` as [ConnectorAvailabilityState.UNAVAILABLE],
     *   never as [ConnectorAvailabilityState.AVAILABLE].
     * - Returns `UNVERIFIED` with `totalPlugs == 0` when `evsePowers` is empty or all `totalEvse <= 0`.
     */
    fun fromSearchStation(
        raw: SearchStationRaw,
        fetchedAtMs: Long
    ): StationAvailabilitySnapshot {
        val displayId = raw.effectiveLocationId.trim()
        val sourceTimestampMs = AvailabilityTimestampParser.parseEvcsUTokenMs(raw.u)
        val rawDepotStatus = DepotAvailabilityStatus.fromLegacyString(raw.depotStatus)

        val chargingByWatts = parseChargingKwBreakdownByWatts(raw.chargingKwBreakdown)
        val aggregated = LinkedHashMap<Long, AggregatedSearchTier>()

        for (evse in raw.evsePowers) {
            if (evse.type <= 0L || evse.totalEvse <= 0) continue
            val existing = aggregated[evse.type]
            val clampedAvail = evse.numberOfAvailableEvse.coerceIn(0, evse.totalEvse)
            val perTierCharging = maxOf(0, evse.totalCharging ?: 0)
            if (existing == null) {
                aggregated[evse.type] = AggregatedSearchTier(
                    powerWatts = evse.type,
                    powerTypeHint = evse.powerType,
                    available = clampedAvail,
                    total = evse.totalEvse,
                    inlineCharging = perTierCharging
                )
            } else {
                val newTotal = existing.total + evse.totalEvse
                aggregated[evse.type] = existing.copy(
                    powerTypeHint = existing.powerTypeHint ?: evse.powerType,
                    available = (existing.available + clampedAvail).coerceIn(0, newTotal),
                    total = newTotal,
                    inlineCharging = existing.inlineCharging + perTierCharging
                )
            }
        }

        if (aggregated.isEmpty()) {
            return StationAvailabilitySnapshot.create(
                displayStationId = displayId,
                source = AvailabilitySource.EVCS_SEARCH,
                validity = AvailabilityValidity.UNVERIFIED,
                depotStatus = rawDepotStatus,
                tiers = emptyList(),
                serverTimestampMs = sourceTimestampMs,
                fetchedAtMs = fetchedAtMs
            )
        }

        val blocksAvail = rawDepotStatus.blocksAvailability
        val tiers = aggregated.values
            .sortedByDescending { it.powerWatts }
            .map { entry ->
                val effectiveAvail = if (blocksAvail) 0 else entry.available.coerceIn(0, entry.total)
                val remaining = maxOf(0, entry.total - effectiveAvail)
                val reportedCharging = chargingByWatts[entry.powerWatts] ?: entry.inlineCharging
                val chargingCount = minOf(maxOf(0, reportedCharging), remaining)
                val unavailableCount = maxOf(0, remaining - chargingCount)

                val stateCounts = LinkedHashMap<ConnectorAvailabilityState, Int>()
                if (effectiveAvail > 0) {
                    stateCounts[ConnectorAvailabilityState.AVAILABLE] = effectiveAvail
                }
                if (chargingCount > 0) {
                    stateCounts[ConnectorAvailabilityState.CHARGING] = chargingCount
                }
                if (unavailableCount > 0) {
                    val residualState = if (rawDepotStatus == DepotAvailabilityStatus.MAINTENANCE) {
                        ConnectorAvailabilityState.MAINTENANCE
                    } else {
                        ConnectorAvailabilityState.UNAVAILABLE
                    }
                    stateCounts[residualState] = unavailableCount
                }

                PowerTierAvailability(
                    powerWatts = entry.powerWatts,
                    label = formatPowerWattsLabel(entry.powerWatts),
                    powerClass = classifyEvcsPowerClass(entry.powerWatts, entry.powerTypeHint),
                    unit = AvailabilityUnit.EVSE_PORT,
                    source = AvailabilitySource.EVCS_SEARCH,
                    validity = AvailabilityValidity.VALID,
                    stateCounts = stateCounts,
                    reportedTotal = entry.total,
                    reportedAvailable = effectiveAvail,
                    hasVerifiedTelemetry = true,
                    sourceTimestampMs = sourceTimestampMs,
                    fetchedAtMs = fetchedAtMs
                )
            }

        val resolvedDepotStatus = resolveSearchDepotStatus(rawDepotStatus, tiers)

        return StationAvailabilitySnapshot.create(
            displayStationId = displayId,
            source = AvailabilitySource.EVCS_SEARCH,
            validity = AvailabilityValidity.VALID,
            depotStatus = resolvedDepotStatus,
            tiers = tiers,
            serverTimestampMs = sourceTimestampMs,
            fetchedAtMs = fetchedAtMs
        )
    }

    private fun resolveSearchDepotStatus(
        rawDepotStatus: DepotAvailabilityStatus,
        tiers: List<PowerTierAvailability>
    ): DepotAvailabilityStatus {
        if (rawDepotStatus.blocksAvailability) return rawDepotStatus
        val totalAvail = tiers.sumOf { it.availableCount }
        return when {
            totalAvail > 0 -> DepotAvailabilityStatus.AVAILABLE
            tiers.any { it.totalCount > 0 } -> DepotAvailabilityStatus.OCCUPIED
            else -> rawDepotStatus
        }
    }

    private fun parseChargingKwBreakdownByWatts(breakdown: Map<String, Int>): Map<Long, Int> {
        if (breakdown.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Long, Int>()
        for ((key, value) in breakdown) {
            val watts = StationTelemetryParser.parseKwStringToWatts(key) ?: continue
            result[watts] = (result[watts] ?: 0) + maxOf(0, value)
        }
        return result
    }

    private data class AggregatedSearchTier(
        val powerWatts: Long,
        val powerTypeHint: String?,
        val available: Int,
        val total: Int,
        val inlineCharging: Int
    )
}

/**
 * Adapter converting EVCS `POST /charging` telemetry payloads into canonical
 * [StationAvailabilitySnapshot]s with strict source priority:
 *
 * 1. `portsHtml` parsed cleanly into valid non-empty tiers -> [AvailabilitySource.EVCS_CHARGING_PORTS_HTML]
 * 2. Fallback when `portsHtml` is absent/empty/unparseable -> [AvailabilitySource.EVCS_CHARGING_KW_FALLBACK]
 *    (strictly busy-only reference fallback; **never** derives free plugs via `total - chargingKw`).
 */
object EvcsChargingAvailabilityAdapter {

    /**
     * Converts a parsed [StationTelemetry] payload from `POST /charging` into a
     * [StationAvailabilitySnapshot].
     *
     * Never computes free plugs from `total - chargingKw`.
     */
    fun fromChargingTelemetry(
        stationId: String,
        telemetry: StationTelemetry,
        baseTiers: List<PowerTierAvailability> = emptyList(),
        baseConnectors: String? = null,
        fetchedAtMs: Long = telemetry.fetchedAtMs
    ): StationAvailabilitySnapshot {
        val displayId = stationId.trim()
        val sourceTimestampMs = telemetry.sourceTimestampMs
            ?: AvailabilityTimestampParser.parseEvcsNotifyTimestampMs(telemetry.notify)
            ?: AvailabilityTimestampParser.parseEvcsUTokenMs(telemetry.uToken)
        val unallocatedMaint = maxOf(0, telemetry.maintPorts)

        val baseByWatts = LinkedHashMap<Long, PowerTierAvailability>()
        for (tier in baseTiers) {
            if (tier.powerWatts > 0L) {
                baseByWatts[tier.powerWatts] = tier
            }
        }

        // Priority 1: Structured portsHtml parsing (highest-priority complete source including AC).
        val parsedHtmlTiers = StationTelemetryParser.parsePortsHtmlTiers(telemetry.portsHtml)
        val htmlIsValid = parsedHtmlTiers.isNotEmpty() && parsedHtmlTiers.all {
            it.powerWatts > 0L && it.total > 0 && it.available in 0..it.total
        }

        if (htmlIsValid) {
            val parsedWattsSet = parsedHtmlTiers.map { it.powerWatts }.toSet()
            val missingKnownTier = baseByWatts.values.any {
                it.hasVerifiedTelemetry && it.totalCount > 0 && it.powerWatts !in parsedWattsSet
            }
            val validity = if (telemetry.isPartial || missingKnownTier) {
                AvailabilityValidity.DEGRADED_PARTIAL
            } else {
                AvailabilityValidity.VALID
            }

            val tiers = parsedHtmlTiers.map { parsed ->
                val baseClass = baseByWatts[parsed.powerWatts]?.powerClass
                val powerClass = baseClass?.takeIf { it != PowerClass.UNKNOWN }
                    ?: classifyEvcsPowerClass(parsed.powerWatts)

                val forceMaint = telemetry.depotMaint || parsed.isMaintenance
                val effectiveAvail = if (forceMaint) 0 else parsed.available.coerceIn(0, parsed.total)
                val remaining = maxOf(0, parsed.total - effectiveAvail)

                val stateCounts = LinkedHashMap<ConnectorAvailabilityState, Int>()
                if (forceMaint) {
                    stateCounts[ConnectorAvailabilityState.MAINTENANCE] = parsed.total
                } else {
                    if (effectiveAvail > 0) {
                        stateCounts[ConnectorAvailabilityState.AVAILABLE] = effectiveAvail
                    }
                    if (remaining > 0) {
                        val busyFromKw = if (parsed.powerWatts % 1000L == 0L) {
                            maxOf(0, telemetry.busyByKw[(parsed.powerWatts / 1000L).toInt()] ?: 0)
                        } else {
                            0
                        }
                        val chargingCount = minOf(busyFromKw, remaining)
                        val unknownResidual = remaining - chargingCount
                        if (chargingCount > 0) {
                            stateCounts[ConnectorAvailabilityState.CHARGING] = chargingCount
                        }
                        if (unknownResidual > 0) {
                            stateCounts[ConnectorAvailabilityState.UNKNOWN] = unknownResidual
                        }
                    }
                }

                // Do NOT subtract telemetry.maintPorts again from already-reported portsHtml tiers.
                PowerTierAvailability(
                    powerWatts = parsed.powerWatts,
                    label = parsed.label,
                    powerClass = powerClass,
                    unit = AvailabilityUnit.EVSE_PORT,
                    source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML,
                    validity = validity,
                    stateCounts = stateCounts,
                    reportedTotal = parsed.total,
                    reportedAvailable = effectiveAvail,
                    hasVerifiedTelemetry = true,
                    sourceTimestampMs = sourceTimestampMs,
                    fetchedAtMs = fetchedAtMs
                )
            }

            val depotStatus = when {
                telemetry.depotMaint -> DepotAvailabilityStatus.MAINTENANCE
                tiers.all { it.maintenanceCount >= it.totalCount && it.totalCount > 0 } ->
                    DepotAvailabilityStatus.MAINTENANCE
                tiers.any { it.availableCount > 0 } -> DepotAvailabilityStatus.AVAILABLE
                tiers.any { it.totalCount > 0 } -> DepotAvailabilityStatus.OCCUPIED
                else -> DepotAvailabilityStatus.UNKNOWN
            }

            return StationAvailabilitySnapshot.create(
                displayStationId = displayId,
                source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML,
                validity = validity,
                depotStatus = depotStatus,
                tiers = tiers,
                unallocatedMaintenanceCount = unallocatedMaint,
                serverTimestampMs = sourceTimestampMs,
                fetchedAtMs = fetchedAtMs,
                hasDcOnlyScope = false
            )
        }

        // Priority 2: Reference/busy-only fallback when portsHtml is absent, empty, or unparseable.
        if (!telemetry.hasLiveTelemetry && !telemetry.depotMaint && unallocatedMaint == 0) {
            return StationAvailabilitySnapshot.create(
                displayStationId = displayId,
                source = AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
                validity = AvailabilityValidity.UNVERIFIED,
                depotStatus = DepotAvailabilityStatus.UNKNOWN,
                tiers = emptyList(),
                unallocatedMaintenanceCount = 0,
                serverTimestampMs = sourceTimestampMs,
                fetchedAtMs = fetchedAtMs,
                hasDcOnlyScope = false
            )
        }

        val hasDcOnlyScope = telemetry.busyByKw.isNotEmpty()
        val connectorTotalsByWatts = parseConnectorTotalsByWatts(baseConnectors)

        val fallbackTiers = if (telemetry.depotMaint && telemetry.busyByKw.isEmpty()) {
            val allKnownWatts = (baseByWatts.keys + connectorTotalsByWatts.keys).distinct().sortedDescending()
            allKnownWatts.mapNotNull { watts ->
                val total = baseByWatts[watts]?.reportedTotal?.takeIf { it > 0 }
                    ?: connectorTotalsByWatts[watts]?.takeIf { it > 0 }
                    ?: return@mapNotNull null
                PowerTierAvailability(
                    powerWatts = watts,
                    label = formatPowerWattsLabel(watts),
                    powerClass = baseByWatts[watts]?.powerClass?.takeIf { it != PowerClass.UNKNOWN }
                        ?: classifyEvcsPowerClass(watts),
                    unit = AvailabilityUnit.EVSE_PORT,
                    source = AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
                    validity = AvailabilityValidity.DEGRADED_PARTIAL,
                    stateCounts = mapOf(ConnectorAvailabilityState.MAINTENANCE to total),
                    reportedTotal = total,
                    reportedAvailable = 0,
                    hasVerifiedTelemetry = true,
                    sourceTimestampMs = sourceTimestampMs,
                    fetchedAtMs = fetchedAtMs
                )
            }
        } else {
            telemetry.busyByKw.entries
                .filter { it.key > 0 }
                .sortedByDescending { it.key }
                .map { (kw, rawBusy) ->
                    val watts = kw * 1000L
                    val busy = maxOf(0, rawBusy)
                    val knownTotal = baseByWatts[watts]?.reportedTotal?.takeIf { it > 0 }
                        ?: connectorTotalsByWatts[watts]?.takeIf { it > 0 }
                    val stateCounts = LinkedHashMap<ConnectorAvailabilityState, Int>()
                    if (telemetry.depotMaint) {
                        val maintTotal = knownTotal ?: busy
                        if (maintTotal > 0) {
                            stateCounts[ConnectorAvailabilityState.MAINTENANCE] = maintTotal
                        }
                    } else {
                        if (busy > 0) {
                            stateCounts[ConnectorAvailabilityState.CHARGING] = busy
                        }
                        if (knownTotal != null && knownTotal > busy) {
                            // Remaining slots are strictly UNKNOWN, NEVER AVAILABLE.
                            stateCounts[ConnectorAvailabilityState.UNKNOWN] = knownTotal - busy
                        }
                    }
                    PowerTierAvailability(
                        powerWatts = watts,
                        label = formatPowerWattsLabel(watts),
                        powerClass = baseByWatts[watts]?.powerClass?.takeIf { it != PowerClass.UNKNOWN }
                            ?: classifyEvcsPowerClass(watts),
                        unit = AvailabilityUnit.EVSE_PORT,
                        source = AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
                        validity = AvailabilityValidity.DEGRADED_PARTIAL,
                        stateCounts = stateCounts,
                        reportedTotal = knownTotal,
                        reportedAvailable = if (telemetry.depotMaint) 0 else null,
                        hasVerifiedTelemetry = telemetry.depotMaint && knownTotal != null,
                        sourceTimestampMs = sourceTimestampMs,
                        fetchedAtMs = fetchedAtMs
                    )
                }
        }

        val fallbackDepotStatus = if (telemetry.depotMaint) {
            DepotAvailabilityStatus.MAINTENANCE
        } else {
            DepotAvailabilityStatus.UNKNOWN
        }

        return StationAvailabilitySnapshot.create(
            displayStationId = displayId,
            source = AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
            validity = AvailabilityValidity.DEGRADED_PARTIAL,
            depotStatus = fallbackDepotStatus,
            tiers = fallbackTiers,
            unallocatedMaintenanceCount = unallocatedMaint,
            serverTimestampMs = sourceTimestampMs,
            fetchedAtMs = fetchedAtMs,
            hasDcOnlyScope = hasDcOnlyScope
        )
    }

    private fun parseConnectorTotalsByWatts(connectors: String?): Map<Long, Int> {
        if (connectors.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<Long, Int>()
        val parts = connectors.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        for (part in parts) {
            val kwMatch = StationTelemetryParser.KW_REGEX.find(part) ?: continue
            val watts = StationTelemetryParser.parseKwStringToWatts(kwMatch.groupValues[1]) ?: continue
            val count = StationTelemetryParser.extractMultiplierCount(part) ?: continue
            if (count > 0) {
                result[watts] = (result[watts] ?: 0) + count
            }
        }
        return result
    }
}

/**
 * Adapter converting persisted/cached [Station] models into [AvailabilitySource.LOCAL_CACHE]
 * snapshots with `serverTimestampMs = null` so live sources always supersede cache.
 */
object CachedStationAvailabilityAdapter {

    fun fromCachedStation(
        station: Station,
        fetchedAtMs: Long
    ): StationAvailabilitySnapshot {
        val depotStatus = DepotAvailabilityStatus.fromLegacyString(station.depotStatus)
        val validPowers = station.powers.filter { it.typeWatts > 0L && it.totalPlugs > 0 }
        val blocksAvail = depotStatus.blocksAvailability

        val tiers = validPowers
            .groupBy { it.typeWatts }
            .entries
            .sortedByDescending { it.key }
            .map { (watts, group) ->
                val total = group.sumOf { maxOf(0, it.totalPlugs) }
                val rawAvail = group.sumOf { maxOf(0, it.availablePlugs) }.coerceIn(0, total)
                val effectiveAvail = if (blocksAvail) 0 else rawAvail
                val remaining = maxOf(0, total - effectiveAvail)

                val stateCounts = LinkedHashMap<ConnectorAvailabilityState, Int>()
                if (effectiveAvail > 0) {
                    stateCounts[ConnectorAvailabilityState.AVAILABLE] = effectiveAvail
                }
                if (remaining > 0) {
                    val residualState = if (depotStatus == DepotAvailabilityStatus.MAINTENANCE) {
                        ConnectorAvailabilityState.MAINTENANCE
                    } else {
                        ConnectorAvailabilityState.UNKNOWN
                    }
                    stateCounts[residualState] = remaining
                }

                PowerTierAvailability(
                    powerWatts = watts,
                    label = formatPowerWattsLabel(watts),
                    powerClass = classifyEvcsPowerClass(watts),
                    unit = AvailabilityUnit.UNKNOWN,
                    source = AvailabilitySource.LOCAL_CACHE,
                    validity = AvailabilityValidity.UNVERIFIED,
                    stateCounts = stateCounts,
                    reportedTotal = total,
                    reportedAvailable = effectiveAvail,
                    hasVerifiedTelemetry = true,
                    sourceTimestampMs = null,
                    fetchedAtMs = fetchedAtMs
                )
            }

        return StationAvailabilitySnapshot.create(
            displayStationId = station.id,
            source = AvailabilitySource.LOCAL_CACHE,
            validity = AvailabilityValidity.UNVERIFIED,
            depotStatus = depotStatus,
            tiers = tiers,
            serverTimestampMs = null,
            fetchedAtMs = fetchedAtMs
        )
    }
}

/**
 * Projects canonical [StationAvailabilitySnapshot]s into legacy UI/repository models while
 * preserving exact wattage labels and sum invariants.
 */
object AvailabilityStationProjector {

    /**
     * Projects [snapshot] atomically onto [station].
     *
     * Guarantees:
     * - `projected.totalAvailablePlugs == projected.powers.sumOf { it.availablePlugs }`
     * - `projected.totalPlugs == projected.powers.sumOf { it.totalPlugs }`
     */
    fun projectToStation(
        station: Station,
        snapshot: StationAvailabilitySnapshot
    ): Station {
        val normalized = snapshot.normalized()
        val verifiedTiers = normalized.tiers.filter { it.hasVerifiedTelemetry && it.totalCount > 0 }
        val blocksAvail = normalized.depotStatus.blocksAvailability

        if (verifiedTiers.isEmpty()) {
            val resolvedStatus = if (normalized.depotStatus != DepotAvailabilityStatus.UNKNOWN) {
                normalized.depotStatus.toLegacyStationStatus()
            } else {
                station.depotStatus
            }
            return station.copy(
                powers = emptyList(),
                totalAvailablePlugs = 0,
                totalPlugs = 0,
                depotStatus = resolvedStatus
            )
        }

        val projectedPowers = verifiedTiers.map { tier ->
            val label = tier.label.ifBlank { formatPowerWattsLabel(tier.powerWatts) }
            val total = tier.totalCount
            val avail = if (blocksAvail) 0 else tier.availableCount.coerceIn(0, total)
            PowerPort(
                typeWatts = tier.powerWatts,
                label = label,
                availablePlugs = avail,
                totalPlugs = total,
                displayString = "$label: trống $avail/$total cổng"
            )
        }

        val totalAvail = projectedPowers.sumOf { it.availablePlugs }
        val totalPlugs = projectedPowers.sumOf { it.totalPlugs }
        val projectedConnectors = projectedPowers.joinToString(", ") { "${it.label} x ${it.totalPlugs}" }

        val resolvedStatus = if (normalized.depotStatus != DepotAvailabilityStatus.UNKNOWN) {
            normalized.depotStatus.toLegacyStationStatus()
        } else {
            if (totalAvail > 0) {
                DepotAvailabilityStatus.AVAILABLE.toLegacyStationStatus()
            } else {
                DepotAvailabilityStatus.OCCUPIED.toLegacyStationStatus()
            }
        }

        return station.copy(
            powers = projectedPowers,
            totalAvailablePlugs = totalAvail,
            totalPlugs = totalPlugs,
            connectors = projectedConnectors,
            depotStatus = resolvedStatus
        )
    }

    /**
     * Converts [snapshot] tiers into [StationPortStatus] pills sorted descending by exact
     * `powerWatts` while preserving `3500L` (`3.5kW`), `6900L` (`6.9kW`), `7400L` (`7.4kW`), etc.
     */
    fun toPortStatuses(snapshot: StationAvailabilitySnapshot): List<StationPortStatus> {
        val normalized = snapshot.normalized()
        val blocksAvail = normalized.depotStatus.blocksAvailability
        return normalized.tiers.map { tier ->
            val total = tier.totalCount
            val avail = if (blocksAvail) 0 else tier.availableCount
            StationPortStatus(
                kw = (tier.powerWatts / 1000L).toInt(),
                availablePorts = avail,
                totalPorts = total,
                busyCount = tier.chargingCount,
                powerWatts = tier.powerWatts
            )
        }
    }
}

/**
 * Adapter converting HERE EV API v2 station payloads into canonical [StationAvailabilitySnapshot]s.
 */
object HereAvailabilityAdapter {

    /**
     * Converts a raw [HereEvStation] payload into a [StationAvailabilitySnapshot].
     *
     * - Reuses [HereConnector.resolvePowerClass], [HereConnectorStatus.toAvailabilityState],
     *   [HereModelMapper.normalizeToPowerWatts], and [HereModelMapper.resolveDepotStatus].
     * - Tags all tiers with [AvailabilityUnit.CONNECTOR] and [AvailabilitySource.HERE_EV_API].
     * - Prefers connector/status-level `lastUpdateTimestamp` and falls back to station-level
     *   `lastUpdateTimestamp` normalized via [AvailabilityTimestampParser.parseIso8601UtcMs].
     * - Never fabricates synthetic `total = 1` when statuses and `numberOfConnectors` are missing.
     */
    fun fromHereStation(
        hereStation: HereEvStation,
        dcOnly: Boolean = false,
        carOnly: Boolean = true,
        fetchedAtMs: Long
    ): StationAvailabilitySnapshot {
        val displayId = hereStation.cpoId?.takeIf { it.isNotBlank() } ?: hereStation.id.trim()
        val stationTimestampMs = AvailabilityTimestampParser.parseIso8601UtcMs(hereStation.lastUpdateTimestamp)

        val relevantConnectors = HereModelMapper.filterConnectors(
            connectors = hereStation.allConnectors(),
            dcOnly = dcOnly,
            carOnly = carOnly
        )

        if (relevantConnectors.isEmpty()) {
            return StationAvailabilitySnapshot.create(
                displayStationId = displayId,
                source = AvailabilitySource.HERE_EV_API,
                validity = AvailabilityValidity.UNVERIFIED,
                depotStatus = DepotAvailabilityStatus.UNKNOWN,
                tiers = emptyList(),
                serverTimestampMs = stationTimestampMs,
                fetchedAtMs = fetchedAtMs,
                hasDcOnlyScope = dcOnly
            )
        }

        val grouped = relevantConnectors.groupBy { conn ->
            val powerClass = conn.resolvePowerClass()
            HereModelMapper.normalizeToPowerWatts(conn.powerKw, powerClass) to powerClass
        }

        val tierEntries = LinkedHashMap<Long, AggregatedHereTier>()

        for ((key, tierConnectors) in grouped) {
            val (powerWatts, powerClass) = key
            if (powerWatts <= 0L) continue

            val acc = tierEntries.getOrPut(powerWatts) {
                AggregatedHereTier(
                    powerWatts = powerWatts,
                    powerClass = powerClass
                )
            }
            if (acc.powerClass == PowerClass.UNKNOWN && powerClass != PowerClass.UNKNOWN) {
                acc.powerClass = powerClass
            }

            for (conn in tierConnectors) {
                val connectorTs = AvailabilityTimestampParser.parseIso8601UtcMs(conn.lastUpdateTimestamp)
                val statuses = conn.allStatuses()
                if (statuses.isNotEmpty()) {
                    acc.hasVerified = true
                    acc.hasCompleteStatuses = true
                    for (status in statuses) {
                        val state = status.toAvailabilityState()
                        acc.stateCounts[state] = (acc.stateCounts[state] ?: 0) + 1
                        acc.total += 1
                        if (state.isCountableAsAvailable) {
                            acc.available += 1
                        }
                        val statusTs = AvailabilityTimestampParser.parseIso8601UtcMs(status.lastUpdateTimestamp)
                        val effectiveTs = statusTs ?: connectorTs ?: stationTimestampMs
                        if (effectiveTs != null) {
                            acc.newestTimestampMs = maxOf(acc.newestTimestampMs ?: effectiveTs, effectiveTs)
                        }
                    }
                } else {
                    val explicitTotal = conn.numberOfConnectors?.takeIf { it > 0 }
                    val explicitAvail = conn.numberOfAvailable ?: conn.connectorStatuses?.numberOfAvailable
                    val effectiveTs = connectorTs ?: stationTimestampMs
                    if (effectiveTs != null) {
                        acc.newestTimestampMs = maxOf(acc.newestTimestampMs ?: effectiveTs, effectiveTs)
                    }
                    if (explicitTotal != null && explicitAvail != null) {
                        val clampedAvail = explicitAvail.coerceIn(0, explicitTotal)
                        val unknownResidual = explicitTotal - clampedAvail
                        acc.hasVerified = true
                        acc.hasDegradedFallback = true
                        acc.total += explicitTotal
                        acc.available += clampedAvail
                        if (clampedAvail > 0) {
                            acc.stateCounts[ConnectorAvailabilityState.AVAILABLE] =
                                (acc.stateCounts[ConnectorAvailabilityState.AVAILABLE] ?: 0) + clampedAvail
                        }
                        if (unknownResidual > 0) {
                            acc.stateCounts[ConnectorAvailabilityState.UNKNOWN] =
                                (acc.stateCounts[ConnectorAvailabilityState.UNKNOWN] ?: 0) + unknownResidual
                        }
                    } else if (explicitTotal != null) {
                        acc.hasVerified = true
                        acc.hasDegradedFallback = true
                        acc.total += explicitTotal
                        acc.stateCounts[ConnectorAvailabilityState.UNKNOWN] =
                            (acc.stateCounts[ConnectorAvailabilityState.UNKNOWN] ?: 0) + explicitTotal
                    }
                }
            }
        }

        val tiers = tierEntries.values
            .sortedByDescending { it.powerWatts }
            .map { acc ->
                val validity = when {
                    !acc.hasVerified || acc.total <= 0 -> AvailabilityValidity.UNVERIFIED
                    acc.hasDegradedFallback -> AvailabilityValidity.DEGRADED_PARTIAL
                    else -> AvailabilityValidity.VALID
                }
                val isVerified = validity.isLiveUsable && acc.total > 0
                PowerTierAvailability(
                    powerWatts = acc.powerWatts,
                    label = formatPowerWattsLabel(acc.powerWatts),
                    powerClass = acc.powerClass,
                    unit = AvailabilityUnit.CONNECTOR,
                    source = AvailabilitySource.HERE_EV_API,
                    validity = validity,
                    stateCounts = if (isVerified) acc.stateCounts else emptyMap(),
                    reportedTotal = if (isVerified) acc.total else null,
                    reportedAvailable = if (isVerified) acc.available.coerceIn(0, acc.total) else null,
                    hasVerifiedTelemetry = isVerified,
                    sourceTimestampMs = acc.newestTimestampMs ?: stationTimestampMs,
                    fetchedAtMs = fetchedAtMs
                )
            }

        val aggregateCounts = LinkedHashMap<ConnectorAvailabilityState, Int>()
        var verifiedTotal = 0
        for (tier in tiers) {
            if (!tier.hasVerifiedTelemetry || tier.totalCount <= 0) continue
            verifiedTotal += tier.totalCount
            for ((state, count) in tier.stateCounts) {
                aggregateCounts[state] = (aggregateCounts[state] ?: 0) + count
            }
        }

        val depotStatus = HereModelMapper.resolveDepotStatus(aggregateCounts, verifiedTotal)
        val snapshotValidity = when {
            tiers.isEmpty() || tiers.none { it.hasVerifiedTelemetry } -> AvailabilityValidity.UNVERIFIED
            tiers.any { it.validity == AvailabilityValidity.DEGRADED_PARTIAL } ||
                tiers.any { it.validity == AvailabilityValidity.UNVERIFIED } -> AvailabilityValidity.DEGRADED_PARTIAL
            else -> AvailabilityValidity.VALID
        }
        val snapshotTimestampMs = tiers.mapNotNull { it.sourceTimestampMs }.maxOrNull() ?: stationTimestampMs

        return StationAvailabilitySnapshot.create(
            displayStationId = displayId,
            source = AvailabilitySource.HERE_EV_API,
            validity = snapshotValidity,
            depotStatus = depotStatus,
            tiers = tiers,
            serverTimestampMs = snapshotTimestampMs,
            fetchedAtMs = fetchedAtMs,
            hasDcOnlyScope = dcOnly
        )
    }

    private data class AggregatedHereTier(
        val powerWatts: Long,
        var powerClass: PowerClass,
        val stateCounts: LinkedHashMap<ConnectorAvailabilityState, Int> = LinkedHashMap(),
        var total: Int = 0,
        var available: Int = 0,
        var hasVerified: Boolean = false,
        var hasCompleteStatuses: Boolean = false,
        var hasDegradedFallback: Boolean = false,
        var newestTimestampMs: Long? = null
    )
}

/**
 * Convenience facade grouping all EVCS and cache availability adapters and projectors.
 */
object StationAvailabilityAdapters {
    fun fromSearchStation(raw: SearchStationRaw, fetchedAtMs: Long): StationAvailabilitySnapshot =
        EvcsSearchAvailabilityAdapter.fromSearchStation(raw, fetchedAtMs)

    fun fromChargingTelemetry(
        stationId: String,
        telemetry: StationTelemetry,
        baseTiers: List<PowerTierAvailability> = emptyList(),
        baseConnectors: String? = null,
        fetchedAtMs: Long = telemetry.fetchedAtMs
    ): StationAvailabilitySnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
        stationId = stationId,
        telemetry = telemetry,
        baseTiers = baseTiers,
        baseConnectors = baseConnectors,
        fetchedAtMs = fetchedAtMs
    )

    fun fromHereStation(
        hereStation: HereEvStation,
        dcOnly: Boolean = false,
        carOnly: Boolean = true,
        fetchedAtMs: Long
    ): StationAvailabilitySnapshot = HereAvailabilityAdapter.fromHereStation(
        hereStation = hereStation,
        dcOnly = dcOnly,
        carOnly = carOnly,
        fetchedAtMs = fetchedAtMs
    )

    fun fromCachedStation(station: Station, fetchedAtMs: Long): StationAvailabilitySnapshot =
        CachedStationAvailabilityAdapter.fromCachedStation(station, fetchedAtMs)

    fun projectToStation(station: Station, snapshot: StationAvailabilitySnapshot): Station =
        AvailabilityStationProjector.projectToStation(station, snapshot)

    fun toPortStatuses(snapshot: StationAvailabilitySnapshot): List<StationPortStatus> =
        AvailabilityStationProjector.toPortStatuses(snapshot)
}
