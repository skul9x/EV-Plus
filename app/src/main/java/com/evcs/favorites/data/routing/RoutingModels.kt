package com.evcs.favorites.data.routing

import kotlinx.serialization.Serializable

/**
 * User routing preferences mode.
 */
@Serializable
enum class RoutingEngineMode {
    AUTO,
    GOOGLE_ONLY,
    HERE_ONLY,
    VALHALLA_ONLY,
    OSRM_ONLY,
    HAVERSINE_ONLY
}

/**
 * User configuration and BYOK preferences for routing calculations.
 */
@Serializable
data class RoutingSettings(
    val googleApiKey: String = "",
    val preferredEngine: RoutingEngineMode = RoutingEngineMode.AUTO,
    val autoFallbackEnabled: Boolean = true,
    val customOsrmServerUrl: String? = null
)

/**
 * Target destination point for multi-destination routing matrices.
 */
@Serializable
data class RoutingDestination(
    val id: String,
    val latitude: Double,
    val longitude: Double
)

/**
 * Exception thrown or encapsulated when routing network providers fail.
 */
class RoutingApiException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

// ==========================================
// Google Routes API v2 DTOs
// ==========================================

@Serializable
data class GoogleRouteMatrixRequest(
    val origins: List<GoogleRouteWaypointWrapper>,
    val destinations: List<GoogleRouteWaypointWrapper>,
    val travelMode: String = "DRIVE",
    val routingPreference: String = "TRAFFIC_AWARE"
)

@Serializable
data class GoogleRouteWaypointWrapper(
    val waypoint: GoogleRouteWaypoint
)

@Serializable
data class GoogleRouteWaypoint(
    val location: GoogleRouteLocation
)

@Serializable
data class GoogleRouteLocation(
    val latLng: GoogleLatLng
)

@Serializable
data class GoogleLatLng(
    val latitude: Double,
    val longitude: Double
)

@Serializable
data class GoogleRouteMatrixElement(
    val originIndex: Int = 0,
    val destinationIndex: Int = 0,
    val status: GoogleRpcStatus? = null,
    val condition: String? = null, // "ROUTE_EXISTS", "ROUTE_NOT_FOUND"
    val distanceMeters: Long? = null,
    val duration: String? = null, // e.g. "185s"
    val staticDuration: String? = null // e.g. "150s"
)

@Serializable
data class GoogleRpcStatus(
    val code: Int = 0,
    val message: String? = null
)

// ==========================================
// OSRM Table Service DTOs
// ==========================================

@Serializable
data class OsrmTableResponse(
    val code: String = "",
    val durations: List<List<Double?>>? = null,
    val distances: List<List<Double?>>? = null,
    val message: String? = null
)

// ==========================================
// HERE Matrix Routing API v8 DTOs
// ==========================================

@Serializable
data class HereMatrixOriginDest(
    val lat: Double,
    val lng: Double
)

@Serializable
data class HereMatrixRegionDefinition(
    val type: String = "autoCircle"
)

@Serializable
data class HereMatrixRequest(
    val origins: List<HereMatrixOriginDest>,
    val destinations: List<HereMatrixOriginDest>,
    val regionDefinition: HereMatrixRegionDefinition = HereMatrixRegionDefinition(),
    val matrixAttributes: List<String> = listOf("travelTimes", "distances")
)

@Serializable
data class HereMatrixPayload(
    val numOrigins: Int = 0,
    val numDestinations: Int = 0,
    val travelTimes: List<Long>? = null,
    val distances: List<Long>? = null,
    val errorCodes: List<Int>? = null
)

@Serializable
data class HereMatrixResponse(
    val matrixId: String? = null,
    val matrix: HereMatrixPayload? = null
)

// ==========================================
// Valhalla Matrix (sources_to_targets) DTOs
// ==========================================

@Serializable
data class ValhallaLocation(
    val lat: Double,
    val lon: Double
)

@Serializable
data class ValhallaMatrixRequest(
    val sources: List<ValhallaLocation>,
    val targets: List<ValhallaLocation>,
    val costing: String = "auto",
    val units: String = "km"
)

@Serializable
data class ValhallaMatrixCell(
    @kotlinx.serialization.SerialName("from_index") val fromIndex: Int = 0,
    @kotlinx.serialization.SerialName("to_index") val toIndex: Int = 0,
    val distance: Double? = null,
    val time: Long? = null
)

@Serializable
data class ValhallaMatrixResponse(
    @kotlinx.serialization.SerialName("sources_to_targets") val sourcesToTargets: List<List<ValhallaMatrixCell?>>? = null,
    val units: String? = null
)
