package com.evcs.favorites.data.network.here.model

import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.domain.availability.ConnectorAvailabilityState
import com.evcs.favorites.domain.availability.DepotAvailabilityStatus
import com.evcs.favorites.domain.availability.PowerClass
import com.evcs.favorites.domain.availability.formatPowerWattsLabel
import com.evcs.favorites.focus.EvcsStationNameResolver
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.roundToInt

/**
 * Token response returned by HERE OAuth 1.0a token endpoint `https://account.api.here.com/oauth2/token`.
 */
@Serializable
data class HereTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "bearer",
    @SerialName("expires_in") val expiresIn: Long = 86400L
)

/**
 * Top-level response container for HERE EV stations API `https://ev-v2.cc.api.here.com/ev/stations.json`.
 * Accommodates both standard `evStations` object wrapper and direct `stations` list.
 */
@Serializable
data class HereEvStationsResponse(
    val evStations: HereEvStationsList? = null,
    val stations: List<HereEvStation>? = null
) {
    val allStations: List<HereEvStation>
        get() = evStations?.evStation ?: stations ?: emptyList()
}

/**
 * Nested container for stations under `evStations`.
 */
@Serializable
data class HereEvStationsList(
    val evStation: List<HereEvStation> = emptyList(),
    val total: Int? = null
)

/**
 * Individual EV charging station from HERE Maps EV API.
 */
@Serializable
data class HereEvStation(
    val id: String = "",
    val cpoId: String? = null,
    val name: String = "",
    val address: HereAddress? = null,
    val position: HerePosition? = null,
    val connectors: HereConnectorsContainer? = null,
    val rawConnectors: List<HereConnector>? = null,
    val evse: List<HereEvse>? = null,
    val lastUpdateTimestamp: String? = null,
    val totalNumberOfConnectors: Int? = null
) {
    fun allConnectors(): List<HereConnector> {
        val list = mutableListOf<HereConnector>()
        connectors?.connector?.let { list.addAll(it) }
        rawConnectors?.let { list.addAll(it) }
        evse?.forEach { e -> list.addAll(e.connectors) }
        return list
    }

    /**
     * Checks whether this station possesses at least one car AC charging connector (11kW or 22kW)
     * with verified live available plugs (numberOfAvailable > 0 and status is AVAILABLE).
     * Stations where all AC ports are occupied, out-of-service, or non-car tiers (e.g. 3.5kW, 7kW) return false.
     * Directly inspects connectors across root containers and EVSE collections without invoking
     * allConnectors() or .filter { ... }.
     */
    fun hasAvailableAcConnector(): Boolean {
        connectors?.connector?.let { list ->
            for (i in list.indices) {
                val conn = list[i]
                if (conn.isCarAcCharging && conn.hasAvailableStatus()) return true
            }
        }
        rawConnectors?.let { list ->
            for (i in list.indices) {
                val conn = list[i]
                if (conn.isCarAcCharging && conn.hasAvailableStatus()) return true
            }
        }
        evse?.let { evseList ->
            for (i in evseList.indices) {
                val conns = evseList[i].connectors
                for (j in conns.indices) {
                    val conn = conns[j]
                    if (conn.isCarAcCharging && conn.hasAvailableStatus()) return true
                }
            }
        }
        return false
    }
}

/**
 * GPS coordinates of a charging station.
 */
@Serializable
data class HerePosition(
    val latitude: Double = 0.0,
    val longitude: Double = 0.0
)

/**
 * Address details of a charging station.
 */
@Serializable
data class HereAddress(
    val street: String? = null,
    val city: String? = null,
    val state: String? = null,
    val postalCode: String? = null,
    val country: String? = null
) {
    fun toFormattedAddress(): String {
        return listOfNotNull(street, city, state, country)
            .filter { it.isNotBlank() }
            .joinToString(", ")
    }
}

/**
 * Container holding a list of connectors.
 */
@Serializable
data class HereConnectorsContainer(
    val connector: List<HereConnector> = emptyList()
)

/**
 * EV Supply Equipment (EVSE) container holding connectors.
 */
@Serializable
data class HereEvse(
    val id: String? = null,
    val connectors: List<HereConnector> = emptyList()
)

@Serializable
data class HereConnectorType(
    val id: String? = null,
    val name: String? = null
)

/**
 * Detailed connector and charging power rating specification.
 */
@Serializable
data class HereConnector(
    val id: String? = null,
    val connectorType: HereConnectorType? = null,
    val maxPowerLevel: Double = 0.0, // in kW (e.g. 60.0) or Watts (e.g. 60000.0)
    val powerType: String? = null, // "DC", "AC_3_PHASE", "AC_1_PHASE"
    val connectorStatuses: HereConnectorStatusesContainer? = null,
    val rawStatuses: List<HereConnectorStatus>? = null,
    val numberOfAvailable: Int? = null,
    val numberOfConnectors: Int? = null,
    val lastUpdateTimestamp: String? = null,
    val chargeCapacity: String? = null
) {
    fun allStatuses(): List<HereConnectorStatus> {
        return connectorStatuses?.connectorStatus ?: rawStatuses ?: emptyList()
    }

    /**
     * Normalized power rating in kilowatts (kW).
     */
    val powerKw: Double
        get() = if (maxPowerLevel >= 1000.0) maxPowerLevel / 1000.0 else maxPowerLevel

    /**
     * Resolves [PowerClass] using:
     * 1. Explicit `powerType` (`DC` / `AC`).
     * 2. `chargeCapacity` voltage descriptor (`VDC` / `VAC`).
     * 3. `connectorType` name/id (`combo`, `CCS`, `CHAdeMO`, id `"34"` -> DC; `type 2`/`mennekes` -> AC).
     * 4. Exact wattage fallback (`>= 20_000L && != 22_000L` -> DC; `> 0L` -> AC).
     */
    fun resolvePowerClass(): PowerClass {
        val pt = powerType?.trim()?.uppercase().orEmpty()
        if (pt.isNotEmpty()) {
            if (pt.contains("DC")) return PowerClass.DC
            if (pt.contains("AC")) return PowerClass.AC
        }

        val capacity = chargeCapacity?.trim()?.uppercase().orEmpty()
        if (capacity.isNotEmpty()) {
            if (capacity.contains("VDC")) return PowerClass.DC
            if (capacity.contains("VAC")) return PowerClass.AC
        }

        val typeName = connectorType?.name?.trim()?.lowercase().orEmpty()
        val typeId = connectorType?.id?.trim().orEmpty()
        if (typeName.isNotEmpty() || typeId.isNotEmpty()) {
            if (typeName.contains("combo") ||
                typeName.contains("ccs") ||
                typeName.contains("chademo") ||
                typeId == "34"
            ) {
                return PowerClass.DC
            }
            if (typeName.contains("type 2") ||
                typeName.contains("type2") ||
                typeName.contains("mennekes")
            ) {
                return PowerClass.AC
            }
        }

        val watts = HereModelMapper.exactPowerWatts(powerKw)
        return when {
            watts >= 20_000L && watts != 22_000L -> PowerClass.DC
            watts > 0L -> PowerClass.AC
            else -> PowerClass.UNKNOWN
        }
    }

    /**
     * Identifies whether this connector represents a DC fast charger (`>= 20kW`, excluding `22kW` AC).
     */
    val isDcCharging: Boolean
        get() = resolvePowerClass() == PowerClass.DC

    /**
     * Identifies whether this connector is a car-compatible AC connector for regular nearby/favorites
     * fallback mapping: includes `6.9kW`, `7.4kW`, `11kW`, and `22kW` (or explicitly labeled Type 2 /
     * Mennekes AC connectors), while excluding low-power scooter-only outlets (`<= 3.7kW` unless
     * explicitly Type 2 / car connector).
     */
    val isCarCompatibleAcConnector: Boolean
        get() {
            if (resolvePowerClass() == PowerClass.DC) return false
            val watts = HereModelMapper.exactPowerWatts(powerKw)
            val typeName = connectorType?.name?.trim()?.lowercase().orEmpty()
            val isExplicitType2 = (typeName.contains("type 2") ||
                typeName.contains("type2") ||
                typeName.contains("mennekes")) && !typeName.contains("combo")
            if (isExplicitType2) return true
            return watts >= 6_900L && watts <= 22_000L
        }

    /**
     * Legacy helper for the dedicated `SmartFilterMode.AC` discovery endpoint
     * (`fetchNearbyAvailableAcStations`), which strictly filters for 11kW or 22kW car AC ports.
     */
    val isCarAcCharging: Boolean
        get() {
            if (resolvePowerClass() == PowerClass.DC) return false
            val kw = powerKw
            return kw == 11.0 || kw == 22.0 || maxPowerLevel == 11.0 || maxPowerLevel == 22.0
        }

    /**
     * Computes verified available slot count from explicit fields or individual statuses.
     */
    val availableCount: Int
        get() {
            if (numberOfAvailable != null) return numberOfAvailable
            if (connectorStatuses?.numberOfAvailable != null) return connectorStatuses.numberOfAvailable
            val statuses = allStatuses()
            return if (statuses.isNotEmpty()) {
                statuses.count { it.isAvailable }
            } else {
                0
            }
        }

    /**
     * Helper function to check connector availability (availableCount > 0 and status AVAILABLE)
     * without allocating temporary status lists.
     */
    fun hasAvailableStatus(): Boolean {
        val explicitAvail = numberOfAvailable ?: connectorStatuses?.numberOfAvailable
        val statuses = connectorStatuses?.connectorStatus ?: rawStatuses
        return if (!statuses.isNullOrEmpty()) {
            val hasAvailable = statuses.any { it.isAvailable }
            if (explicitAvail != null) {
                explicitAvail > 0 && hasAvailable
            } else {
                hasAvailable
            }
        } else {
            (explicitAvail ?: 0) > 0
        }
    }
}

/**
 * Container holding dynamic connector status slots.
 */
@Serializable
data class HereConnectorStatusesContainer(
    val connectorStatus: List<HereConnectorStatus> = emptyList(),
    val numberOfAvailable: Int? = null
)

/**
 * Dynamic charging gun / slot status.
 */
@Serializable
data class HereConnectorStatus(
    val cpoEvseId: String? = null,
    val cpoEvseEMI3Id: String? = null,
    val state: String = "UNKNOWN", // "AVAILABLE", "OCCUPIED", "OUT_OF_SERVICE", etc.
    val physicalReference: String? = null,
    val cpoConnectorId: String? = null,
    val lastUpdateTimestamp: String? = null
) {
    /**
     * Single canonical mapper from raw HERE connector status string to [ConnectorAvailabilityState].
     *
     * Note: `"OUT_OF_SERVICE"` maps to per-connector [ConnectorAvailabilityState.UNAVAILABLE] so
     * station-level aggregation resolves all-unavailable/out-of-service/faulted connectors strictly
     * to [DepotAvailabilityStatus.OUT_OF_SERVICE] (`"OutOfService"`), distinct from `MAINTENANCE`
     * (`"Maintaining"`).
     */
    fun toAvailabilityState(): ConnectorAvailabilityState {
        return when (state.trim().uppercase()) {
            "AVAILABLE" -> ConnectorAvailabilityState.AVAILABLE
            "PREPARING", "CHARGING_PENDING" -> ConnectorAvailabilityState.PREPARING
            "OCCUPIED", "CHARGING", "IN_USE" -> ConnectorAvailabilityState.CHARGING
            "RESERVED" -> ConnectorAvailabilityState.RESERVED
            "UNAVAILABLE", "BLOCKED", "OFFLINE", "OUT_OF_SERVICE" -> ConnectorAvailabilityState.UNAVAILABLE
            "FAULTED", "ERROR" -> ConnectorAvailabilityState.FAULTED
            "MAINTENANCE", "UNDER_MAINTENANCE" -> ConnectorAvailabilityState.MAINTENANCE
            else -> ConnectorAvailabilityState.UNKNOWN
        }
    }

    val isAvailable: Boolean
        get() = toAvailabilityState().isCountableAsAvailable

    val isOccupied: Boolean
        get() = toAvailabilityState() == ConnectorAvailabilityState.CHARGING
}

/**
 * Aggregated live slot metrics for a specific power tier.
 */
data class HerePowerTierAggregation(
    val powerWatts: Long,
    val powerKw: Int,
    val label: String,
    val availableCount: Int,
    val totalCount: Int,
    val gunIds: List<String> = emptyList()
) {
    fun toDomainPowerPort(): PowerPort {
        val display = if (totalCount > 0) {
            "$label: trống $availableCount/$totalCount cổng"
        } else {
            label
        }
        return PowerPort(
            typeWatts = powerWatts,
            label = label,
            availablePlugs = availableCount,
            totalPlugs = totalCount,
            displayString = display
        )
    }
}

/**
 * Utilities for normalizing power levels and mapping HERE EV stations to domain models.
 */
object HereModelMapper {

    /**
     * Converts a `Double` kW value into exact watts via [BigDecimal.valueOf] (canonical decimal string
     * conversion, avoiding IEEE-754 binary constructor artifacts such as `6.9` becoming
     * `6.900000000000000355...`).
     */
    fun exactPowerWatts(powerKw: Double): Long {
        if (!powerKw.isFinite() || powerKw <= 0.0) return 0L
        return try {
            BigDecimal.valueOf(powerKw)
                .movePointRight(3)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
                .coerceAtLeast(0L)
        } catch (_: ArithmeticException) {
            0L
        }
    }

    /**
     * Quantizes DC power ratings into standard VinFast / EV DC tiers (30kW, 60kW, 120kW, 150kW,
     * 250kW, 360kW) while preserving exact watt ratings for fractional/AC tiers (`3.7kW -> 3700L`,
     * `6.9kW -> 6900L`, `7.4kW -> 7400L`, `11.0kW -> 11000L`, `20.0kW -> 20000L`, `22.0kW -> 22000L`).
     */
    fun normalizeToPowerWatts(
        powerKw: Double,
        powerClass: PowerClass = PowerClass.UNKNOWN
    ): Long {
        if (!powerKw.isFinite() || powerKw <= 0.0) return 0L
        val exact = exactPowerWatts(powerKw)
        if (powerClass != PowerClass.DC) return exact
        val rounded = powerKw.roundToInt()
        return when (rounded) {
            in 25..35 -> 30_000L
            in 50..70 -> 60_000L
            in 110..130 -> 120_000L
            in 140..170 -> 150_000L
            in 230..270 -> 250_000L
            in 340..380 -> 360_000L
            else -> exact
        }
    }

    /**
     * Returns exact display label like `"3.7kW"`, `"6.9kW"`, `"7.4kW"`, `"30kW"`, `"60kW"`, `"150kW"`.
     */
    fun getPowerLabel(powerWatts: Long): String {
        return formatPowerWattsLabel(powerWatts)
    }

    /**
     * Derives canonical [DepotAvailabilityStatus] from aggregated per-connector state counts
     * and verified total plug count.
     */
    internal fun resolveDepotStatus(
        stateCounts: Map<ConnectorAvailabilityState, Int>,
        verifiedTotal: Int
    ): DepotAvailabilityStatus {
        if (verifiedTotal <= 0) return DepotAvailabilityStatus.UNKNOWN
        val availableCount = maxOf(0, stateCounts[ConnectorAvailabilityState.AVAILABLE] ?: 0)
        if (availableCount > 0) return DepotAvailabilityStatus.AVAILABLE

        val maintenanceCount = maxOf(0, stateCounts[ConnectorAvailabilityState.MAINTENANCE] ?: 0)
        if (maintenanceCount >= verifiedTotal) return DepotAvailabilityStatus.MAINTENANCE

        val unavailableOrFaultedCount =
            maxOf(0, stateCounts[ConnectorAvailabilityState.UNAVAILABLE] ?: 0) +
                maxOf(0, stateCounts[ConnectorAvailabilityState.FAULTED] ?: 0)
        if (unavailableOrFaultedCount >= verifiedTotal) return DepotAvailabilityStatus.OUT_OF_SERVICE

        val busyOrPendingCount =
            maxOf(0, stateCounts[ConnectorAvailabilityState.CHARGING] ?: 0) +
                maxOf(0, stateCounts[ConnectorAvailabilityState.PREPARING] ?: 0) +
                maxOf(0, stateCounts[ConnectorAvailabilityState.RESERVED] ?: 0)
        if (busyOrPendingCount > 0) return DepotAvailabilityStatus.OCCUPIED

        return DepotAvailabilityStatus.OCCUPIED
    }

    /**
     * Filters connectors according to `dcOnly` / `carOnly` / `all` modes.
     */
    internal fun filterConnectors(
        connectors: List<HereConnector>,
        dcOnly: Boolean,
        carOnly: Boolean
    ): List<HereConnector> = when {
        dcOnly -> connectors.filter { it.isDcCharging }
        carOnly -> connectors.filter { it.isDcCharging || it.isCarCompatibleAcConnector }
        else -> connectors
    }

    /**
     * Aggregates connectors by exact normalized power tier, computing verified available and total
     * slots without fabricating synthetic `total = 1` counts.
     */
    fun aggregatePowerTiers(
        connectors: List<HereConnector>,
        dcOnly: Boolean = true,
        carOnly: Boolean = true
    ): List<HerePowerTierAggregation> {
        val filtered = filterConnectors(connectors, dcOnly = dcOnly, carOnly = carOnly)

        val grouped = filtered.groupBy { conn ->
            normalizeToPowerWatts(conn.powerKw, conn.resolvePowerClass())
        }

        return grouped.map { (powerWatts, tierConnectors) ->
            var availableSum = 0
            var totalSum = 0
            val guns = mutableListOf<String>()

            for (conn in tierConnectors) {
                val statuses = conn.allStatuses()
                if (statuses.isNotEmpty()) {
                    for (status in statuses) {
                        totalSum++
                        if (status.toAvailabilityState().isCountableAsAvailable) {
                            availableSum++
                        }
                        status.cpoEvseEMI3Id?.takeIf { it.isNotBlank() }?.let { guns.add(it) }
                            ?: status.physicalReference?.takeIf { it.isNotBlank() }?.let { guns.add(it) }
                            ?: status.cpoConnectorId?.takeIf { it.isNotBlank() }?.let { guns.add(it) }
                    }
                } else {
                    val explicitTotal = conn.numberOfConnectors?.takeIf { it > 0 }
                    val explicitAvail = conn.numberOfAvailable ?: conn.connectorStatuses?.numberOfAvailable
                    if (explicitTotal != null) {
                        totalSum += explicitTotal
                        if (explicitAvail != null) {
                            availableSum += explicitAvail.coerceIn(0, explicitTotal)
                        }
                    }
                }
            }

            val kw = (powerWatts / 1000L).toInt()
            val label = getPowerLabel(powerWatts)

            HerePowerTierAggregation(
                powerWatts = powerWatts,
                powerKw = kw,
                label = label,
                availableCount = availableSum,
                totalCount = totalSum,
                gunIds = guns
            )
        }.sortedByDescending { it.powerWatts }
    }

    /**
     * Maps a HERE station DTO to the app's [Station] domain model.
     */
    fun mapStationToDomain(
        hereStation: HereEvStation,
        dcOnly: Boolean = true,
        carOnly: Boolean = true
    ): Station {
        val allConnectors = hereStation.allConnectors()
        val relevantConnectors = filterConnectors(allConnectors, dcOnly = dcOnly, carOnly = carOnly)
        val aggregations = aggregatePowerTiers(allConnectors, dcOnly = dcOnly, carOnly = carOnly)
        val powerPorts = aggregations.map { it.toDomainPowerPort() }

        val totalAvailable = powerPorts.sumOf { it.availablePlugs }
        val totalPlugs = powerPorts.sumOf { it.totalPlugs }

        val connectorsString = powerPorts.joinToString(", ") { it.label }

        val aggregateStateCounts = LinkedHashMap<ConnectorAvailabilityState, Int>()
        var verifiedTotal = 0
        for (conn in relevantConnectors) {
            val statuses = conn.allStatuses()
            if (statuses.isNotEmpty()) {
                for (status in statuses) {
                    val state = status.toAvailabilityState()
                    aggregateStateCounts[state] = (aggregateStateCounts[state] ?: 0) + 1
                    verifiedTotal++
                }
            } else {
                val explicitTotal = conn.numberOfConnectors?.takeIf { it > 0 } ?: continue
                val explicitAvail = conn.numberOfAvailable ?: conn.connectorStatuses?.numberOfAvailable
                verifiedTotal += explicitTotal
                val avail = (explicitAvail ?: 0).coerceIn(0, explicitTotal)
                if (avail > 0) {
                    aggregateStateCounts[ConnectorAvailabilityState.AVAILABLE] =
                        (aggregateStateCounts[ConnectorAvailabilityState.AVAILABLE] ?: 0) + avail
                }
                val unknownResidual = explicitTotal - avail
                if (unknownResidual > 0) {
                    aggregateStateCounts[ConnectorAvailabilityState.UNKNOWN] =
                        (aggregateStateCounts[ConnectorAvailabilityState.UNKNOWN] ?: 0) + unknownResidual
                }
            }
        }
        val depotStatus = resolveDepotStatus(aggregateStateCounts, verifiedTotal).toLegacyStationStatus()

        val domainId = hereStation.cpoId?.takeIf { it.isNotBlank() }
            ?: hereStation.id.ifBlank { "here_${hereStation.name.hashCode()}" }

        // 1. Resolve authentic or address-enriched station name
        val rawName = hereStation.name.trim()
        val formattedAddress = hereStation.address?.toFormattedAddress().orEmpty()
        val resolvedName = when {
            rawName.isBlank() || EvcsStationNameResolver.isGenericStationName(rawName) -> {
                if (formattedAddress.isNotBlank()) {
                    EvcsStationNameResolver.formatFallbackAddress(formattedAddress)
                } else {
                    if (rawName.isNotBlank()) rawName else "Trạm sạc VinFast"
                }
            }
            else -> rawName
        }

        // 2. Resolve EVSE operator ensuring VinFast filter compatibility
        val cleanCpo = hereStation.cpoId?.trim().orEmpty()
        val resolvedEvse = when {
            cleanCpo.isNotEmpty() -> {
                if (cleanCpo.contains("vinfast", ignoreCase = true) || cleanCpo.startsWith("c.", ignoreCase = true)) {
                    "VinFast"
                } else if (resolvedName.contains("vinfast", ignoreCase = true)) {
                    "VinFast"
                } else {
                    cleanCpo
                }
            }
            resolvedName.contains("vinfast", ignoreCase = true) || rawName.contains("vinfast", ignoreCase = true) -> "VinFast"
            powerPorts.isNotEmpty() && powerPorts.all { it.typeWatts <= 22000L } -> "AC"
            else -> "Partner"
        }

        return Station(
            id = domainId,
            name = resolvedName,
            address = formattedAddress,
            latitude = hereStation.position?.latitude ?: 0.0,
            longitude = hereStation.position?.longitude ?: 0.0,
            summary = "24/7",
            connectors = connectorsString,
            depotStatus = depotStatus,
            powers = powerPorts,
            totalAvailablePlugs = totalAvailable,
            totalPlugs = totalPlugs,
            images = emptyList(),
            image = null,
            addedAt = System.currentTimeMillis() / 1000L,
            isPublic = true,
            isFreeParking = true,
            workingTimeDescription = "24/7",
            distanceKm = null,
            drivingMetrics = null,
            evse = resolvedEvse
        )
    }
}
