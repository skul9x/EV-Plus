package com.evcs.favorites.data.network.here.model

import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.focus.EvcsStationNameResolver
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
    val evse: List<HereEvse>? = null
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
    val numberOfConnectors: Int? = null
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
     * Identifies whether this connector represents a DC fast charger (>= 20kW, excluding 22kW AC).
     */
    val isDcCharging: Boolean
        get() {
            if (powerType != null && !powerType.contains("DC", ignoreCase = true)) {
                return false
            }
            return powerKw >= 20.0 && powerKw != 22.0
        }

    /**
     * Identifies whether this connector represents a standard car AC charger (11kW or 22kW).
     * Excludes low-power scooter AC chargers (e.g. 3.5kW, 7kW).
     */
    val isCarAcCharging: Boolean
        get() {
            if (powerType != null && powerType.contains("DC", ignoreCase = true)) {
                return false
            }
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
    val physicalReference: String? = null
) {
    val isAvailable: Boolean
        get() = state.equals("AVAILABLE", ignoreCase = true)

    val isOccupied: Boolean
        get() = state.equals("OCCUPIED", ignoreCase = true)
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
     * Quantizes power rating into standard VinFast / EV power tiers (30kW, 60kW, 150kW, 250kW, 360kW).
     */
    fun normalizeToPowerWatts(powerKw: Double): Long {
        val rounded = powerKw.roundToInt()
        return when (rounded) {
            in 25..35 -> 30_000L
            in 50..70 -> 60_000L
            in 110..130 -> 120_000L
            in 140..170 -> 150_000L
            in 230..270 -> 250_000L
            in 340..380 -> 360_000L
            else -> (rounded * 1000L).coerceAtLeast(0L)
        }
    }

    /**
     * Returns standard display label like "30kW", "60kW", "150kW".
     */
    fun getPowerLabel(powerWatts: Long): String {
        val kw = powerWatts / 1000L
        return "${kw}kW"
    }

    /**
     * Aggregates connectors by power tier, computing available and total slots.
     */
    fun aggregatePowerTiers(
        connectors: List<HereConnector>,
        dcOnly: Boolean = true,
        carOnly: Boolean = true
    ): List<HerePowerTierAggregation> {
        val filtered = when {
            dcOnly -> connectors.filter { it.isDcCharging }
            carOnly -> connectors.filter { it.isDcCharging || it.isCarAcCharging }
            else -> connectors
        }

        // Group connectors by normalized power tier watts
        val grouped = filtered.groupBy { normalizeToPowerWatts(it.powerKw) }

        return grouped.map { (powerWatts, tierConnectors) ->
            var availableSum = 0
            var totalSum = 0
            val guns = mutableListOf<String>()

            for (conn in tierConnectors) {
                val statuses = conn.allStatuses()
                if (statuses.isNotEmpty()) {
                    for (status in statuses) {
                        totalSum++
                        if (status.isAvailable) {
                            availableSum++
                        }
                        status.cpoEvseEMI3Id?.takeIf { it.isNotBlank() }?.let { guns.add(it) }
                            ?: status.physicalReference?.takeIf { it.isNotBlank() }?.let { guns.add(it) }
                    }
                } else {
                    val avail = conn.numberOfAvailable ?: conn.connectorStatuses?.numberOfAvailable ?: 0
                    val total = conn.numberOfConnectors ?: (if (avail > 0) avail else 1)
                    availableSum += avail
                    totalSum += total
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
        val aggregations = aggregatePowerTiers(hereStation.allConnectors(), dcOnly = dcOnly, carOnly = carOnly)
        val powerPorts = aggregations.map { it.toDomainPowerPort() }

        val totalAvailable = powerPorts.sumOf { it.availablePlugs }
        val totalPlugs = powerPorts.sumOf { it.totalPlugs }

        val connectorsString = powerPorts.joinToString(", ") { it.label }
        val allConnectors = hereStation.allConnectors()
        val relevantConnectors = when {
            dcOnly -> allConnectors.filter { it.isDcCharging }
            carOnly -> allConnectors.filter { it.isDcCharging || it.isCarAcCharging }
            else -> allConnectors
        }
        val allStatuses = relevantConnectors.flatMap { it.allStatuses() }
        val allOutOfService = totalPlugs > 0 &&
            allStatuses.isNotEmpty() &&
            allStatuses.all { it.state.equals("OUT_OF_SERVICE", ignoreCase = true) }
        val depotStatus = when {
            allOutOfService -> "Out of Service"
            totalPlugs > 0 && totalAvailable == 0 -> "Occupied"
            else -> "Normal"
        }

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
