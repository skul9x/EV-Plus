package com.evcs.favorites.data.routing

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.net.URI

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
 * Result of validating a user-supplied Custom OSRM server URL.
 */
@Immutable
data class CustomOsrmUrlValidationResult(
    val isValid: Boolean,
    val normalizedUrl: String? = null,
    val errorMessage: String? = null
)

/**
 * Display metadata for a routing engine in settings and live diagnostics UI.
 */
@Immutable
data class RoutingEngineDisplayInfo(
    val engine: RoutingEngineType,
    val title: String,
    val subtitle: String
)

/**
 * Maps every [RoutingEngineType] to consistent Vietnamese display titles and capability subtitles.
 */
object RoutingEngineMetadata {
    fun getDisplayInfo(engine: RoutingEngineType): RoutingEngineDisplayInfo = when (engine) {
        RoutingEngineType.HERE -> RoutingEngineDisplayInfo(
            engine = RoutingEngineType.HERE,
            title = "HERE Matrix v8",
            subtitle = "Đường bộ thực tế • Khuyên dùng"
        )
        RoutingEngineType.VALHALLA -> RoutingEngineDisplayInfo(
            engine = RoutingEngineType.VALHALLA,
            title = "Valhalla OSM",
            subtitle = "Đường bộ OSM • Miễn phí"
        )
        RoutingEngineType.OSRM -> RoutingEngineDisplayInfo(
            engine = RoutingEngineType.OSRM,
            title = "OSRM",
            subtitle = "Đường bộ OSM • Miễn phí"
        )
        RoutingEngineType.GOOGLE -> RoutingEngineDisplayInfo(
            engine = RoutingEngineType.GOOGLE,
            title = "Google Routes v2",
            subtitle = "Lưu lượng thực tế • Cần API Key"
        )
        RoutingEngineType.HAVERSINE -> RoutingEngineDisplayInfo(
            engine = RoutingEngineType.HAVERSINE,
            title = "Haversine",
            subtitle = "Đường chim bay offline (chốt cuối)"
        )
    }
}

/**
 * User configuration and BYOK preferences for routing calculations.
 */
@Immutable
@Serializable
data class RoutingSettings(
    val googleApiKey: String = "",
    val preferredEngine: RoutingEngineMode = RoutingEngineMode.AUTO,
    val autoFallbackEnabled: Boolean = true,
    val customOsrmServerUrl: String? = null,
    val fallbackOrder: List<RoutingEngineType> = DEFAULT_FALLBACK_ORDER
) {
    companion object {
        val DEFAULT_FALLBACK_ORDER: List<RoutingEngineType> = listOf(
            RoutingEngineType.HERE,
            RoutingEngineType.VALHALLA,
            RoutingEngineType.OSRM,
            RoutingEngineType.GOOGLE
        )

        /**
         * Normalizes a routing fallback order by stripping [RoutingEngineType.HAVERSINE],
         * deduplicating while preserving first-seen order, and appending any missing remote
         * engines from [DEFAULT_FALLBACK_ORDER].
         */
        fun normalizeFallbackOrder(raw: List<RoutingEngineType>?): List<RoutingEngineType> {
            val seen = LinkedHashSet<RoutingEngineType>(DEFAULT_FALLBACK_ORDER.size)
            raw.orEmpty().forEach { engine ->
                if (engine != RoutingEngineType.HAVERSINE) {
                    seen.add(engine)
                }
            }
            DEFAULT_FALLBACK_ORDER.forEach { defaultEngine ->
                seen.add(defaultEngine)
            }
            return seen.toList()
        }

        /**
         * Moves [engine] by [delta] positions within the normalized 4-engine fallback order.
         * Returns an unchanged normalized list when [delta] is 0, at bounds, or [engine] is absent.
         */
        fun moveEngine(
            order: List<RoutingEngineType>,
            engine: RoutingEngineType,
            delta: Int
        ): List<RoutingEngineType> {
            val normalized = normalizeFallbackOrder(order).toMutableList()
            val currentIndex = normalized.indexOf(engine)
            if (currentIndex == -1 || delta == 0) return normalized.toList()
            val targetIndex = (currentIndex + delta).coerceIn(0, normalized.lastIndex)
            if (targetIndex == currentIndex) return normalized.toList()
            normalized.removeAt(currentIndex)
            normalized.add(targetIndex, engine)
            return normalized.toList()
        }

        /**
         * Validates a custom OSRM server URL. Blank/null input clears the override cleanly.
         */
        fun validateCustomOsrmUrl(rawUrl: String?): CustomOsrmUrlValidationResult {
            val trimmed = rawUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                return CustomOsrmUrlValidationResult(isValid = true, normalizedUrl = null)
            }
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase()
                val host = uri.host
                if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank()) {
                    CustomOsrmUrlValidationResult(isValid = true, normalizedUrl = trimmed)
                } else {
                    CustomOsrmUrlValidationResult(
                        isValid = false,
                        errorMessage = "URL OSRM phải bắt đầu bằng http:// hoặc https:// và có tên miền hợp lệ."
                    )
                }
            } catch (_: Exception) {
                CustomOsrmUrlValidationResult(
                    isValid = false,
                    errorMessage = "Định dạng URL OSRM không hợp lệ."
                )
            }
        }
    }
}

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
