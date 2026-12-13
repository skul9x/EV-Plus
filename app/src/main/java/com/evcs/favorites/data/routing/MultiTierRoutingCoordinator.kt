package com.evcs.favorites.data.routing

import com.evcs.favorites.domain.location.DistanceCalculator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToLong

/**
 * Central orchestrator and fallback arbitrator for the 5-Tier Multi-Engine Routing System.
 *
 * Tier 1: Google Routes API v2 (live traffic aware, requires user BYOK API Key)
 * Tier 2: HERE Matrix Routing API v8 (road-network driving distance & duration, OAuth/apiKey)
 * Tier 3: Valhalla Matrix API (OSM road-network driving distance & duration, zero key required)
 * Tier 4: OSRM Table Service (free road network driving distance & duration, zero key required)
 * Tier 5: Local Haversine Calculation (offline, 0ms, straight-line distance baseline)
 *
 * Sanitizes input coordinates, honors mode configuration, and safely cascades to lower tiers
 * upon upstream network errors, quota limits, empty matrices, or authentication failures.
 */
open class MultiTierRoutingCoordinator(
    private val googleClient: GoogleRoutesClient = GoogleRoutesClient(),
    private val osrmClient: OsrmRoutingClient = OsrmRoutingClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hereClient: HereMatrixRoutingClient? = null,
    private val valhallaClient: ValhallaRoutingClient? = null
) {

    companion object {
        const val GOOGLE_TIMEOUT_MS = 3500L
        const val HERE_TIMEOUT_MS = 3500L
        const val VALHALLA_TIMEOUT_MS = 3500L
        const val OSRM_TIMEOUT_MS = 3500L
        const val AUTO_ARBITRATION_TIMEOUT_MS = 5000L
        const val CACHE_TTL_MS = 60_000L
        const val MAX_CACHE_DISPLACEMENT_METERS = 50.0
    }

    private val cacheLock = Any()
    internal val cachedMetrics = java.util.concurrent.ConcurrentHashMap<String, DrivingMetrics>()
    var cachedOriginLat: Double? = null
        internal set
    var cachedOriginLng: Double? = null
        internal set
    var cacheTimestamp: Long = 0L
        internal set

    internal var timeProvider: () -> Long = { System.currentTimeMillis() }

    /**
     * Clears all in-memory routing cache entries and origin state.
     */
    fun clearRoutingCache() {
        synchronized(cacheLock) {
            cachedMetrics.clear()
            cachedOriginLat = null
            cachedOriginLng = null
            cacheTimestamp = 0L
        }
    }

    /**
     * Backward-compatible 4-parameter calculateRoutes delegating to the cached 5-parameter method.
     */
    open suspend fun calculateRoutes(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        return calculateRoutes(originLat, originLng, destinations, settings, forceRefresh = false)
    }

    /**
     * Calculates driving metrics from origin to given destination stations according to user settings,
     * applying coordinate displacement and TTL caching.
     *
     * @param originLat Origin latitude in degrees.
     * @param originLng Origin longitude in degrees.
     * @param destinations List of target destinations with IDs and coordinates.
     * @param settings User routing preferences, BYOK Google key, and fallback switches.
     * @param forceRefresh When true, bypasses in-memory cache and performs remote calculation.
     * @return Map of stationId -> DrivingMetrics.
     */
    open suspend fun calculateRoutes(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings,
        forceRefresh: Boolean
    ): Map<String, DrivingMetrics> = withContext(ioDispatcher) {
        try {
            // 1. Input Sanitization & Validation
            if (!isValidCoordinate(originLat, originLng)) {
                return@withContext emptyMap()
            }

            val validDestinations = destinations
                .filter { isValidCoordinate(it.latitude, it.longitude) }
                .distinctBy { it.id }
            if (validDestinations.isEmpty()) {
                return@withContext emptyMap()
            }

            // 2. Coordinate Displacement & TTL Cache Check
            synchronized(cacheLock) {
                if (!forceRefresh) {
                    val lastLat = cachedOriginLat
                    val lastLng = cachedOriginLng
                    val lastTime = cacheTimestamp
                    val now = timeProvider()
                    if (lastLat != null && lastLng != null && (now - lastTime) <= CACHE_TTL_MS) {
                        val displacement = DistanceCalculator.calculateDistanceMeters(lastLat, lastLng, originLat, originLng)
                        if (displacement <= MAX_CACHE_DISPLACEMENT_METERS && validDestinations.all { cachedMetrics.containsKey(it.id) }) {
                            return@withContext validDestinations.associate { it.id to cachedMetrics[it.id]!! }
                        }
                    }
                }
            }

            // 3. Execution (Subclass override or engine arbitration)
            val results = if (hasSubclassOverridden4Arg()) {
                calculateRoutes(originLat, originLng, validDestinations, settings)
            } else {
                executeEngineArbitration(originLat, originLng, validDestinations, settings)
            }

            // 4. Update Cache on Successful Calculations
            if (results.isNotEmpty()) {
                synchronized(cacheLock) {
                    val lastLat = cachedOriginLat
                    val lastLng = cachedOriginLng
                    val now = timeProvider()
                    val isDisplaced = lastLat == null || lastLng == null ||
                        DistanceCalculator.calculateDistanceMeters(lastLat, lastLng, originLat, originLng) > MAX_CACHE_DISPLACEMENT_METERS
                    val isExpired = (now - cacheTimestamp) > CACHE_TTL_MS

                    if (isDisplaced || isExpired || forceRefresh) {
                        cachedMetrics.clear()
                    }
                    cachedMetrics.putAll(results)
                    cachedOriginLat = originLat
                    cachedOriginLng = originLng
                    cacheTimestamp = now
                }
            }

            results
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            emptyMap()
        }
    }

    private fun hasSubclassOverridden4Arg(): Boolean {
        return try {
            val method = this.javaClass.getMethod(
                "calculateRoutes",
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                List::class.java,
                RoutingSettings::class.java,
                kotlin.coroutines.Continuation::class.java
            )
            method.declaringClass != MultiTierRoutingCoordinator::class.java
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun executeEngineArbitration(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        return when (settings.preferredEngine) {
            RoutingEngineMode.HAVERSINE_ONLY -> {
                computeHaversine(originLat, originLng, destinations)
            }
            RoutingEngineMode.OSRM_ONLY -> {
                executeOsrm(originLat, originLng, destinations, settings)
            }
            RoutingEngineMode.GOOGLE_ONLY -> {
                executeGoogleOnly(originLat, originLng, destinations, settings)
            }
            RoutingEngineMode.HERE_ONLY -> {
                executeHereOnly(originLat, originLng, destinations, settings)
            }
            RoutingEngineMode.VALHALLA_ONLY -> {
                executeValhallaOnly(originLat, originLng, destinations, settings)
            }
            RoutingEngineMode.AUTO -> {
                executeAuto(originLat, originLng, destinations, settings)
            }
        }
    }

    /**
     * Executes Tier 1 (Google Routes API v2) exclusively without fallback cascades.
     */
    private suspend fun executeGoogleOnly(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        if (settings.googleApiKey.isBlank()) {
            return emptyMap()
        }

        val result = googleClient.computeRouteMatrix(
            apiKey = settings.googleApiKey,
            originLat = originLat,
            originLng = originLng,
            destinations = destinations,
            timeoutMs = GOOGLE_TIMEOUT_MS
        )

        return result.getOrElse { emptyMap() }
    }

    private suspend fun executeWithOptionalHaversineFallback(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings,
        block: suspend () -> Result<Map<String, DrivingMetrics>>?
    ): Map<String, DrivingMetrics> {
        val result = block()
        if (result != null && result.isSuccess) {
            val metrics = result.getOrThrow()
            if (metrics.isNotEmpty()) {
                return metrics
            }
        }
        return if (settings.autoFallbackEnabled) {
            computeHaversine(originLat, originLng, destinations)
        } else {
            emptyMap()
        }
    }

    /**
     * Executes HERE Matrix Routing v8 directly.
     * Falls back to Haversine only if autoFallbackEnabled is true.
     */
    private suspend fun executeHereOnly(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        return executeWithOptionalHaversineFallback(originLat, originLng, destinations, settings) {
            hereClient?.computeMatrix(
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                timeoutMs = HERE_TIMEOUT_MS
            )
        }
    }

    /**
     * Executes Valhalla Matrix Routing directly.
     * Falls back to Haversine only if autoFallbackEnabled is true.
     */
    private suspend fun executeValhallaOnly(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        return executeWithOptionalHaversineFallback(originLat, originLng, destinations, settings) {
            valhallaClient?.computeMatrix(
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                timeoutMs = VALHALLA_TIMEOUT_MS
            )
        }
    }

    /**
     * Executes OSRM Table Service directly, skipping higher tiers even if keys are present.
     * Falls back to Haversine only if autoFallbackEnabled is true.
     */
    private suspend fun executeOsrm(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        return executeWithOptionalHaversineFallback(originLat, originLng, destinations, settings) {
            osrmClient.computeTable(
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                customBaseUrl = settings.customOsrmServerUrl,
                timeoutMs = OSRM_TIMEOUT_MS
            )
        }
    }

    /**
     * Executes 5-tier AUTO arbitration:
     * 1. Attempts Tier 1 (Google) if googleApiKey is present.
     * 2. If customOsrmServerUrl is configured, attempts custom OSRM server before public fallbacks.
     * 3. Attempts Tier 2 (HERE Matrix v8) if hereClient is configured.
     * 4. Attempts Tier 3 (Valhalla) if valhallaClient is configured.
     * 5. Attempts Tier 4 (Public OSRM Table Service).
     * 6. Falls back to Tier 5 (Local Haversine) if autoFallbackEnabled is true.
     */
    private suspend fun executeAuto(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): Map<String, DrivingMetrics> {
        // Tier 1: Google Routes v2 if key is configured
        if (settings.googleApiKey.isNotBlank()) {
            val googleResult = googleClient.computeRouteMatrix(
                apiKey = settings.googleApiKey,
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                timeoutMs = GOOGLE_TIMEOUT_MS
            )
            if (googleResult.isSuccess && googleResult.getOrThrow().isNotEmpty()) {
                return googleResult.getOrThrow()
            }
            if (!settings.autoFallbackEnabled) {
                return emptyMap()
            }
        }

        // Custom OSRM Override: honor explicit user custom server before public fallbacks
        if (!settings.customOsrmServerUrl.isNullOrBlank()) {
            val customOsrmResult = osrmClient.computeTable(
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                customBaseUrl = settings.customOsrmServerUrl,
                timeoutMs = OSRM_TIMEOUT_MS
            )
            if (customOsrmResult.isSuccess && customOsrmResult.getOrThrow().isNotEmpty()) {
                return customOsrmResult.getOrThrow()
            }
            if (!settings.autoFallbackEnabled) {
                return emptyMap()
            }
        }

        // Tier 2: HERE Matrix Routing API v8
        if (hereClient != null) {
            val hereResult = hereClient.computeMatrix(
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                timeoutMs = HERE_TIMEOUT_MS
            )
            if (hereResult.isSuccess && hereResult.getOrThrow().isNotEmpty()) {
                return hereResult.getOrThrow()
            }
            if (!settings.autoFallbackEnabled) {
                return emptyMap()
            }
        }

        // Tier 3: Valhalla Matrix Routing API
        if (valhallaClient != null) {
            val valhallaResult = valhallaClient.computeMatrix(
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                timeoutMs = VALHALLA_TIMEOUT_MS
            )
            if (valhallaResult.isSuccess && valhallaResult.getOrThrow().isNotEmpty()) {
                return valhallaResult.getOrThrow()
            }
            if (!settings.autoFallbackEnabled) {
                return emptyMap()
            }
        }

        // Tier 4: Public OSRM Table Service
        val osrmResult = osrmClient.computeTable(
            originLat = originLat,
            originLng = originLng,
            destinations = destinations,
            customBaseUrl = null,
            timeoutMs = OSRM_TIMEOUT_MS
        )
        if (osrmResult.isSuccess && osrmResult.getOrThrow().isNotEmpty()) {
            return osrmResult.getOrThrow()
        }

        // Tier 5: Local Haversine baseline calculation
        return if (settings.autoFallbackEnabled) {
            computeHaversine(originLat, originLng, destinations)
        } else {
            emptyMap()
        }
    }

    /**
     * Computes local straight-line distances using the Haversine formula (Tier 3).
     * 100% offline, zero latency, and zero network calls.
     */
    fun computeHaversine(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>
    ): Map<String, DrivingMetrics> {
        return destinations.associate { dest ->
            val distanceM = DistanceCalculator.calculateDistanceMeters(
                lat1 = originLat,
                lon1 = originLng,
                lat2 = dest.latitude,
                lon2 = dest.longitude
            ).roundToLong()

            val duration = if (distanceM > 0) {
                (distanceM / (30.0 * 1000.0 / 3600.0)).roundToLong().coerceAtLeast(60L)
            } else {
                0L
            }

            dest.id to DrivingMetrics(
                distanceMeters = distanceM,
                durationSeconds = duration,
                staticDurationSeconds = null,
                trafficCondition = TrafficCondition.UNKNOWN,
                engineUsed = RoutingEngineType.HAVERSINE
            )
        }
    }

    /**
     * Validates that coordinate values are numeric, within GPS ranges, and not unresolved (0.0, 0.0).
     */
    private fun isValidCoordinate(lat: Double, lng: Double): Boolean {
        if (lat.isNaN() || lng.isNaN()) return false
        if (lat == 0.0 && lng == 0.0) return false
        return lat in -90.0..90.0 && lng in -180.0..180.0
    }
}
