package com.evcs.favorites.data.routing

import com.evcs.favorites.domain.location.DistanceCalculator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

/**
 * Central orchestrator and fallback arbitrator for the 5-Tier Multi-Engine Routing System.
 *
 * Supports user-customizable fallback priority order in [RoutingEngineMode.AUTO]
 * (default: HERE -> VALHALLA -> OSRM -> GOOGLE -> HAVERSINE), strict single-engine modes,
 * reactive [liveStatus] diagnostics, and on-demand [probeRoutingChain] health checks.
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
        const val CIRCUIT_BREAKER_AUTH_COOLDOWN_MS = 120_000L
        const val CIRCUIT_BREAKER_TRANSIENT_COOLDOWN_MS = 60_000L
        const val CIRCUIT_BREAKER_FAILURE_THRESHOLD = 3

        const val PROBE_FALLBACK_ORIGIN_LAT = 21.0285
        const val PROBE_FALLBACK_ORIGIN_LNG = 105.8542
        const val PROBE_LAT_DELTA = -0.0040
        const val PROBE_LNG_DELTA = -0.0130

        private val SECRET_QUERY_PARAM_REGEX = Regex(
            pattern = "([?&](?:apiKey|key|t|token|sig|access_token)=)[^&\\s]+",
            option = RegexOption.IGNORE_CASE
        )
    }

    private data class RoutingExecutionOutcome(
        val metrics: Map<String, DrivingMetrics>,
        val liveStatus: RoutingLiveStatus
    )

    private data class EngineAttemptResult(
        val metrics: Map<String, DrivingMetrics>,
        val attempt: RoutingEngineAttempt
    )

    private val cacheLock = Any()
    internal val cachedMetrics = java.util.concurrent.ConcurrentHashMap<String, DrivingMetrics>()
    private val engineCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<RoutingEngineType, Long>()
    private val engineConsecutiveFailures = java.util.concurrent.ConcurrentHashMap<RoutingEngineType, Int>()
    var cachedOriginLat: Double? = null
        internal set
    var cachedOriginLng: Double? = null
        internal set
    var cacheTimestamp: Long = 0L
        internal set
    private var cachedSettings: RoutingSettings? = null
    private var lastCacheableStatus: RoutingLiveStatus.Active? = null

    internal var timeProvider: () -> Long = { System.currentTimeMillis() }
    internal var nanoTimeProvider: () -> Long = { System.nanoTime() }

    private val _liveStatus = MutableStateFlow<RoutingLiveStatus>(RoutingLiveStatus.Idle)
    val liveStatus: StateFlow<RoutingLiveStatus> = _liveStatus.asStateFlow()

    /**
     * Clears all in-memory routing cache entries, origin state, and cached settings metadata.
     * Keeps [liveStatus] readable until the next calculation or probe.
     */
    fun clearRoutingCache() {
        synchronized(cacheLock) {
            cachedMetrics.clear()
            cachedOriginLat = null
            cachedOriginLng = null
            cacheTimestamp = 0L
            cachedSettings = null
            lastCacheableStatus = null
        }
        engineCooldownUntilMs.clear()
        engineConsecutiveFailures.clear()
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
     * applying coordinate displacement, settings-equality, and TTL caching.
     */
    open suspend fun calculateRoutes(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings,
        forceRefresh: Boolean
    ): Map<String, DrivingMetrics> = withContext(ioDispatcher) {
        val startedAtMs = timeProvider()
        val startNs = nanoTimeProvider()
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

            // 2. Coordinate Displacement, Settings Equality & TTL Cache Check
            synchronized(cacheLock) {
                if (!forceRefresh) {
                    val lastLat = cachedOriginLat
                    val lastLng = cachedOriginLng
                    val lastTime = cacheTimestamp
                    val now = timeProvider()
                    if (lastLat != null && lastLng != null &&
                        (now - lastTime) <= CACHE_TTL_MS &&
                        cachedSettings == settings
                    ) {
                        val displacement = DistanceCalculator.calculateDistanceMeters(
                            lastLat, lastLng, originLat, originLng
                        )
                        if (displacement <= MAX_CACHE_DISPLACEMENT_METERS &&
                            validDestinations.all { cachedMetrics.containsKey(it.id) }
                        ) {
                            val cachedHit = validDestinations.associate { it.id to cachedMetrics[it.id]!! }
                            lastCacheableStatus?.let { active ->
                                _liveStatus.value = active.copy(
                                    fromCache = true,
                                    updatedAtMs = now,
                                    stationCount = validDestinations.size
                                )
                            }
                            return@withContext cachedHit
                        }
                    }
                }
            }

            // 3. Execution (Subclass override or engine arbitration)
            if (hasSubclassOverridden4Arg()) {
                val results = calculateRoutes(originLat, originLng, validDestinations, settings)
                if (results.isNotEmpty()) {
                    updateCache(originLat, originLng, results, settings, null, forceRefresh)
                }
                return@withContext results
            }

            _liveStatus.value = RoutingLiveStatus.Calculating(settings.preferredEngine, startedAtMs)
            val outcome = executeEngineArbitrationWithStatus(
                originLat = originLat,
                originLng = originLng,
                destinations = validDestinations,
                settings = settings,
                bypassCircuitBreaker = forceRefresh
            )
            _liveStatus.value = outcome.liveStatus

            // 4. Update Cache on Successful Calculations
            if (outcome.metrics.isNotEmpty()) {
                updateCache(
                    originLat = originLat,
                    originLng = originLng,
                    results = outcome.metrics,
                    settings = settings,
                    activeStatus = outcome.liveStatus as? RoutingLiveStatus.Active,
                    forceRefresh = forceRefresh
                )
            }

            outcome.metrics
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            val totalLatencyMs = elapsedMillis(startNs)
            _liveStatus.value = RoutingLiveStatus.Failed(
                mode = settings.preferredEngine,
                attempts = emptyList(),
                latencyMs = totalLatencyMs,
                updatedAtMs = timeProvider(),
                reason = sanitizeErrorDetail(e.message, settings.googleApiKey) ?: "Lỗi tính toán lộ trình"
            )
            emptyMap()
        }
    }

    /**
     * Runs an on-demand diagnostic probe across the active routing configuration without mutating
     * station [cachedMetrics], updating [liveStatus] with the resulting diagnostic snapshot.
     */
    open suspend fun probeRoutingChain(
        settings: RoutingSettings,
        originLat: Double? = null,
        originLng: Double? = null
    ): RoutingProbeResult = withContext(ioDispatcher) {
        val resolvedLat: Double
        val resolvedLng: Double
        if (originLat != null && originLng != null && isValidCoordinate(originLat, originLng)) {
            resolvedLat = originLat
            resolvedLng = originLng
        } else {
            val cached = synchronized(cacheLock) {
                val cLat = cachedOriginLat
                val cLng = cachedOriginLng
                if (cLat != null && cLng != null && isValidCoordinate(cLat, cLng)) Pair(cLat, cLng) else null
            }
            resolvedLat = cached?.first ?: PROBE_FALLBACK_ORIGIN_LAT
            resolvedLng = cached?.second ?: PROBE_FALLBACK_ORIGIN_LNG
        }
        val probeDest = RoutingDestination(
            id = "probe_target",
            latitude = resolvedLat + PROBE_LAT_DELTA,
            longitude = resolvedLng + PROBE_LNG_DELTA
        )
        val startedAtMs = timeProvider()
        val startNs = nanoTimeProvider()
        _liveStatus.value = RoutingLiveStatus.Calculating(settings.preferredEngine, startedAtMs)
        try {
            val outcome = executeEngineArbitrationWithStatus(
                originLat = resolvedLat,
                originLng = resolvedLng,
                destinations = listOf(probeDest),
                settings = settings,
                bypassCircuitBreaker = true
            )
            _liveStatus.value = outcome.liveStatus
            val totalLatencyMs = elapsedMillis(startNs)
            val attempts = when (val st = outcome.liveStatus) {
                is RoutingLiveStatus.Active -> st.attempts
                is RoutingLiveStatus.Failed -> st.attempts
                else -> emptyList()
            }
            RoutingProbeResult(outcome.liveStatus, attempts, totalLatencyMs)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            val totalLatencyMs = elapsedMillis(startNs)
            val failed = RoutingLiveStatus.Failed(
                mode = settings.preferredEngine,
                attempts = emptyList(),
                latencyMs = totalLatencyMs,
                updatedAtMs = timeProvider(),
                reason = sanitizeErrorDetail(e.message, settings.googleApiKey) ?: "Lỗi kiểm tra kết nối"
            )
            _liveStatus.value = failed
            RoutingProbeResult(failed, emptyList(), totalLatencyMs)
        }
    }

    private fun updateCache(
        originLat: Double,
        originLng: Double,
        results: Map<String, DrivingMetrics>,
        settings: RoutingSettings,
        activeStatus: RoutingLiveStatus.Active?,
        forceRefresh: Boolean
    ) {
        synchronized(cacheLock) {
            val lastLat = cachedOriginLat
            val lastLng = cachedOriginLng
            val now = timeProvider()
            val isDisplaced = lastLat == null || lastLng == null ||
                DistanceCalculator.calculateDistanceMeters(lastLat, lastLng, originLat, originLng) > MAX_CACHE_DISPLACEMENT_METERS
            val isExpired = (now - cacheTimestamp) > CACHE_TTL_MS
            val isSettingsChanged = cachedSettings != settings

            if (isDisplaced || isExpired || isSettingsChanged || forceRefresh) {
                cachedMetrics.clear()
            }
            cachedMetrics.putAll(results)
            cachedOriginLat = originLat
            cachedOriginLng = originLng
            cacheTimestamp = now
            cachedSettings = settings
            lastCacheableStatus = activeStatus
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
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun executeEngineArbitrationWithStatus(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings,
        bypassCircuitBreaker: Boolean = false
    ): RoutingExecutionOutcome {
        return when (settings.preferredEngine) {
            RoutingEngineMode.HAVERSINE_ONLY -> {
                val startNs = nanoTimeProvider()
                val metrics = computeHaversine(originLat, originLng, destinations)
                val latencyMs = elapsedMillis(startNs)
                val attempt = RoutingEngineAttempt(
                    engine = RoutingEngineType.HAVERSINE,
                    outcome = RoutingAttemptOutcome.SUCCESS,
                    latencyMs = latencyMs
                )
                RoutingExecutionOutcome(
                    metrics = metrics,
                    liveStatus = RoutingLiveStatus.Active(
                        mode = RoutingEngineMode.HAVERSINE_ONLY,
                        engineUsed = RoutingEngineType.HAVERSINE,
                        isFallback = false,
                        primaryExpectedEngine = RoutingEngineType.HAVERSINE,
                        attempts = listOf(attempt),
                        latencyMs = latencyMs,
                        updatedAtMs = timeProvider(),
                        stationCount = destinations.size
                    )
                )
            }
            RoutingEngineMode.GOOGLE_ONLY -> {
                executeGoogleOnly(originLat, originLng, destinations, settings)
            }
            RoutingEngineMode.HERE_ONLY -> {
                executeStrictMode(
                    mode = RoutingEngineMode.HERE_ONLY,
                    engine = RoutingEngineType.HERE,
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    settings = settings
                )
            }
            RoutingEngineMode.VALHALLA_ONLY -> {
                executeStrictMode(
                    mode = RoutingEngineMode.VALHALLA_ONLY,
                    engine = RoutingEngineType.VALHALLA,
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    settings = settings
                )
            }
            RoutingEngineMode.OSRM_ONLY -> {
                executeStrictMode(
                    mode = RoutingEngineMode.OSRM_ONLY,
                    engine = RoutingEngineType.OSRM,
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    settings = settings
                )
            }
            RoutingEngineMode.AUTO -> {
                executeAuto(
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    settings = settings,
                    bypassCircuitBreaker = bypassCircuitBreaker
                )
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
    ): RoutingExecutionOutcome {
        val totalStartNs = nanoTimeProvider()
        if (settings.googleApiKey.isBlank()) {
            val detail = "Chưa cấu hình Google API Key"
            val attempt = RoutingEngineAttempt(
                engine = RoutingEngineType.GOOGLE,
                outcome = RoutingAttemptOutcome.SKIPPED_NO_KEY,
                detail = detail
            )
            return RoutingExecutionOutcome(
                metrics = emptyMap(),
                liveStatus = RoutingLiveStatus.Failed(
                    mode = RoutingEngineMode.GOOGLE_ONLY,
                    attempts = listOf(attempt),
                    latencyMs = 0L,
                    updatedAtMs = timeProvider(),
                    reason = detail
                )
            )
        }

        val result = attemptRemoteEngine(
            engine = RoutingEngineType.GOOGLE,
            originLat = originLat,
            originLng = originLng,
            destinations = destinations,
            settings = settings,
            useCustomOsrm = false
        )
        val totalLatencyMs = elapsedMillis(totalStartNs)
        return if (result.metrics.isNotEmpty()) {
            RoutingExecutionOutcome(
                metrics = result.metrics,
                liveStatus = RoutingLiveStatus.Active(
                    mode = RoutingEngineMode.GOOGLE_ONLY,
                    engineUsed = RoutingEngineType.GOOGLE,
                    isFallback = false,
                    primaryExpectedEngine = RoutingEngineType.GOOGLE,
                    attempts = listOf(result.attempt),
                    latencyMs = totalLatencyMs,
                    updatedAtMs = timeProvider(),
                    stationCount = destinations.size
                )
            )
        } else {
            RoutingExecutionOutcome(
                metrics = emptyMap(),
                liveStatus = RoutingLiveStatus.Failed(
                    mode = RoutingEngineMode.GOOGLE_ONLY,
                    attempts = listOf(result.attempt),
                    latencyMs = totalLatencyMs,
                    updatedAtMs = timeProvider(),
                    reason = result.attempt.detail ?: "Google Routes không trả về kết quả"
                )
            )
        }
    }

    private suspend fun executeStrictMode(
        mode: RoutingEngineMode,
        engine: RoutingEngineType,
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings
    ): RoutingExecutionOutcome {
        val totalStartNs = nanoTimeProvider()
        val attempts = mutableListOf<RoutingEngineAttempt>()
        val useCustomOsrm = engine == RoutingEngineType.OSRM && !settings.customOsrmServerUrl.isNullOrBlank()

        val missingCredentialAttempt = when (engine) {
            RoutingEngineType.HERE -> if (hereClient != null && !hereClient.hasCredentials()) {
                RoutingEngineAttempt(
                    engine = engine,
                    outcome = RoutingAttemptOutcome.SKIPPED_NO_KEY,
                    detail = "Chưa cấu hình HERE API Key"
                )
            } else {
                null
            }
            else -> null
        }

        val unavailableDetail = when (engine) {
            RoutingEngineType.HERE -> if (hereClient == null) "HERE client chưa sẵn sàng" else null
            RoutingEngineType.VALHALLA -> if (valhallaClient == null) "Valhalla client chưa sẵn sàng" else null
            else -> null
        }

        if (missingCredentialAttempt != null) {
            attempts.add(missingCredentialAttempt)
        } else if (unavailableDetail != null) {
            attempts.add(
                RoutingEngineAttempt(
                    engine = engine,
                    outcome = RoutingAttemptOutcome.SKIPPED_UNAVAILABLE,
                    detail = unavailableDetail
                )
            )
        } else {
            val result = attemptRemoteEngine(
                engine = engine,
                originLat = originLat,
                originLng = originLng,
                destinations = destinations,
                settings = settings,
                useCustomOsrm = useCustomOsrm
            )
            attempts.add(result.attempt)
            if (result.metrics.isNotEmpty()) {
                val totalLatencyMs = elapsedMillis(totalStartNs)
                return RoutingExecutionOutcome(
                    metrics = result.metrics,
                    liveStatus = RoutingLiveStatus.Active(
                        mode = mode,
                        engineUsed = engine,
                        isFallback = false,
                        primaryExpectedEngine = engine,
                        attempts = attempts.toList(),
                        latencyMs = totalLatencyMs,
                        updatedAtMs = timeProvider(),
                        stationCount = destinations.size,
                        usedCustomOsrm = result.attempt.usedCustomServer
                    )
                )
            }

            if (engine == RoutingEngineType.OSRM && useCustomOsrm && settings.autoFallbackEnabled) {
                val publicResult = attemptRemoteEngine(
                    engine = RoutingEngineType.OSRM,
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    settings = settings,
                    useCustomOsrm = false
                )
                attempts.add(publicResult.attempt)
                if (publicResult.metrics.isNotEmpty()) {
                    val totalLatencyMs = elapsedMillis(totalStartNs)
                    return RoutingExecutionOutcome(
                        metrics = publicResult.metrics,
                        liveStatus = RoutingLiveStatus.Active(
                            mode = mode,
                            engineUsed = RoutingEngineType.OSRM,
                            isFallback = true,
                            primaryExpectedEngine = RoutingEngineType.OSRM,
                            attempts = attempts.toList(),
                            latencyMs = totalLatencyMs,
                            updatedAtMs = timeProvider(),
                            stationCount = destinations.size,
                            usedCustomOsrm = false
                        )
                    )
                }
            }
        }

        if (settings.autoFallbackEnabled) {
            val haversineStartNs = nanoTimeProvider()
            val haversineMetrics = computeHaversine(originLat, originLng, destinations)
            val haversineLatency = elapsedMillis(haversineStartNs)
            attempts.add(
                RoutingEngineAttempt(
                    engine = RoutingEngineType.HAVERSINE,
                    outcome = RoutingAttemptOutcome.SUCCESS,
                    latencyMs = haversineLatency
                )
            )
            return RoutingExecutionOutcome(
                metrics = haversineMetrics,
                liveStatus = RoutingLiveStatus.Active(
                    mode = mode,
                    engineUsed = RoutingEngineType.HAVERSINE,
                    isFallback = true,
                    primaryExpectedEngine = engine,
                    attempts = attempts.toList(),
                    latencyMs = elapsedMillis(totalStartNs),
                    updatedAtMs = timeProvider(),
                    stationCount = destinations.size
                )
            )
        }

        val reason = attempts.lastOrNull()?.detail ?: "$engine không khả dụng"
        return RoutingExecutionOutcome(
            metrics = emptyMap(),
            liveStatus = RoutingLiveStatus.Failed(
                mode = mode,
                attempts = attempts.toList(),
                latencyMs = elapsedMillis(totalStartNs),
                updatedAtMs = timeProvider(),
                reason = reason
            )
        )
    }

    /**
     * Executes dynamic AUTO arbitration in the order defined by [RoutingSettings.normalizeFallbackOrder].
     */
    private suspend fun executeAuto(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings,
        bypassCircuitBreaker: Boolean = false
    ): RoutingExecutionOutcome {
        val totalStartNs = nanoTimeProvider()
        val normalizedOrder = RoutingSettings.normalizeFallbackOrder(settings.fallbackOrder)
        val primaryExpectedEngine = normalizedOrder.firstOrNull { engine ->
            when (engine) {
                RoutingEngineType.GOOGLE -> settings.googleApiKey.isNotBlank()
                RoutingEngineType.HERE -> hereClient != null && hereClient.hasCredentials()
                RoutingEngineType.VALHALLA -> valhallaClient != null
                RoutingEngineType.OSRM -> true
                RoutingEngineType.HAVERSINE -> false
            }
        }

        val attempts = mutableListOf<RoutingEngineAttempt>()
        var lastFailureReason: String? = null

        for (engine in normalizedOrder) {
            when (engine) {
                RoutingEngineType.GOOGLE -> {
                    if (settings.googleApiKey.isBlank()) {
                        attempts.add(
                            RoutingEngineAttempt(
                                engine = RoutingEngineType.GOOGLE,
                                outcome = RoutingAttemptOutcome.SKIPPED_NO_KEY,
                                detail = "Chưa cấu hình Google API Key"
                            )
                        )
                        continue
                    }
                    val cbDetail = recordCircuitOpenIfTripped(RoutingEngineType.GOOGLE, bypassCircuitBreaker, attempts)
                    if (cbDetail != null) {
                        lastFailureReason = cbDetail
                        if (!settings.autoFallbackEnabled) {
                            return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                        }
                        continue
                    }
                    val result = attemptRemoteEngine(
                        engine = RoutingEngineType.GOOGLE,
                        originLat = originLat,
                        originLng = originLng,
                        destinations = destinations,
                        settings = settings,
                        useCustomOsrm = false
                    )
                    attempts.add(result.attempt)
                    if (result.metrics.isNotEmpty()) {
                        return buildAutoSuccess(
                            engine = RoutingEngineType.GOOGLE,
                            isFallback = RoutingEngineType.GOOGLE != primaryExpectedEngine,
                            primaryExpectedEngine = primaryExpectedEngine,
                            attempts = attempts,
                            metrics = result.metrics,
                            totalStartNs = totalStartNs,
                            stationCount = destinations.size,
                            usedCustomOsrm = false
                        )
                    }
                    lastFailureReason = result.attempt.detail
                    if (!settings.autoFallbackEnabled) {
                        return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                    }
                }
                RoutingEngineType.HERE -> {
                    if (hereClient == null) {
                        attempts.add(
                            RoutingEngineAttempt(
                                engine = RoutingEngineType.HERE,
                                outcome = RoutingAttemptOutcome.SKIPPED_UNAVAILABLE,
                                detail = "HERE client chưa sẵn sàng"
                            )
                        )
                        continue
                    }
                    if (!hereClient.hasCredentials()) {
                        attempts.add(
                            RoutingEngineAttempt(
                                engine = RoutingEngineType.HERE,
                                outcome = RoutingAttemptOutcome.SKIPPED_NO_KEY,
                                detail = "Chưa cấu hình HERE API Key"
                            )
                        )
                        continue
                    }
                    val cbDetail = recordCircuitOpenIfTripped(RoutingEngineType.HERE, bypassCircuitBreaker, attempts)
                    if (cbDetail != null) {
                        lastFailureReason = cbDetail
                        if (!settings.autoFallbackEnabled) {
                            return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                        }
                        continue
                    }
                    val result = attemptRemoteEngine(
                        engine = RoutingEngineType.HERE,
                        originLat = originLat,
                        originLng = originLng,
                        destinations = destinations,
                        settings = settings,
                        useCustomOsrm = false
                    )
                    attempts.add(result.attempt)
                    if (result.metrics.isNotEmpty()) {
                        return buildAutoSuccess(
                            engine = RoutingEngineType.HERE,
                            isFallback = RoutingEngineType.HERE != primaryExpectedEngine,
                            primaryExpectedEngine = primaryExpectedEngine,
                            attempts = attempts,
                            metrics = result.metrics,
                            totalStartNs = totalStartNs,
                            stationCount = destinations.size,
                            usedCustomOsrm = false
                        )
                    }
                    lastFailureReason = result.attempt.detail
                    if (!settings.autoFallbackEnabled) {
                        return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                    }
                }
                RoutingEngineType.VALHALLA -> {
                    if (valhallaClient == null) {
                        attempts.add(
                            RoutingEngineAttempt(
                                engine = RoutingEngineType.VALHALLA,
                                outcome = RoutingAttemptOutcome.SKIPPED_UNAVAILABLE,
                                detail = "Valhalla client chưa sẵn sàng"
                            )
                        )
                        continue
                    }
                    val cbDetail = recordCircuitOpenIfTripped(RoutingEngineType.VALHALLA, bypassCircuitBreaker, attempts)
                    if (cbDetail != null) {
                        lastFailureReason = cbDetail
                        if (!settings.autoFallbackEnabled) {
                            return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                        }
                        continue
                    }
                    val result = attemptRemoteEngine(
                        engine = RoutingEngineType.VALHALLA,
                        originLat = originLat,
                        originLng = originLng,
                        destinations = destinations,
                        settings = settings,
                        useCustomOsrm = false
                    )
                    attempts.add(result.attempt)
                    if (result.metrics.isNotEmpty()) {
                        return buildAutoSuccess(
                            engine = RoutingEngineType.VALHALLA,
                            isFallback = RoutingEngineType.VALHALLA != primaryExpectedEngine,
                            primaryExpectedEngine = primaryExpectedEngine,
                            attempts = attempts,
                            metrics = result.metrics,
                            totalStartNs = totalStartNs,
                            stationCount = destinations.size,
                            usedCustomOsrm = false
                        )
                    }
                    lastFailureReason = result.attempt.detail
                    if (!settings.autoFallbackEnabled) {
                        return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                    }
                }
                RoutingEngineType.OSRM -> {
                    val hasCustomOsrm = !settings.customOsrmServerUrl.isNullOrBlank()
                    if (hasCustomOsrm) {
                        val customResult = attemptRemoteEngine(
                            engine = RoutingEngineType.OSRM,
                            originLat = originLat,
                            originLng = originLng,
                            destinations = destinations,
                            settings = settings,
                            useCustomOsrm = true
                        )
                        attempts.add(customResult.attempt)
                        if (customResult.metrics.isNotEmpty()) {
                            return buildAutoSuccess(
                                engine = RoutingEngineType.OSRM,
                                isFallback = RoutingEngineType.OSRM != primaryExpectedEngine,
                                primaryExpectedEngine = primaryExpectedEngine,
                                attempts = attempts,
                                metrics = customResult.metrics,
                                totalStartNs = totalStartNs,
                                stationCount = destinations.size,
                                usedCustomOsrm = true
                            )
                        }
                        lastFailureReason = customResult.attempt.detail
                        if (!settings.autoFallbackEnabled) {
                            return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                        }

                        // Fall back to public OSRM after custom OSRM failure
                        val cbDetail = recordCircuitOpenIfTripped(RoutingEngineType.OSRM, bypassCircuitBreaker, attempts)
                        if (cbDetail != null) {
                            lastFailureReason = cbDetail
                            continue
                        }
                        val publicResult = attemptRemoteEngine(
                            engine = RoutingEngineType.OSRM,
                            originLat = originLat,
                            originLng = originLng,
                            destinations = destinations,
                            settings = settings,
                            useCustomOsrm = false
                        )
                        attempts.add(publicResult.attempt)
                        if (publicResult.metrics.isNotEmpty()) {
                            return buildAutoSuccess(
                                engine = RoutingEngineType.OSRM,
                                isFallback = true,
                                primaryExpectedEngine = primaryExpectedEngine,
                                attempts = attempts,
                                metrics = publicResult.metrics,
                                totalStartNs = totalStartNs,
                                stationCount = destinations.size,
                                usedCustomOsrm = false
                            )
                        }
                        lastFailureReason = publicResult.attempt.detail
                    } else {
                        val cbDetail = recordCircuitOpenIfTripped(RoutingEngineType.OSRM, bypassCircuitBreaker, attempts)
                        if (cbDetail != null) {
                            lastFailureReason = cbDetail
                            if (!settings.autoFallbackEnabled) {
                                return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                            }
                            continue
                        }
                        val publicResult = attemptRemoteEngine(
                            engine = RoutingEngineType.OSRM,
                            originLat = originLat,
                            originLng = originLng,
                            destinations = destinations,
                            settings = settings,
                            useCustomOsrm = false
                        )
                        attempts.add(publicResult.attempt)
                        if (publicResult.metrics.isNotEmpty()) {
                            return buildAutoSuccess(
                                engine = RoutingEngineType.OSRM,
                                isFallback = RoutingEngineType.OSRM != primaryExpectedEngine,
                                primaryExpectedEngine = primaryExpectedEngine,
                                attempts = attempts,
                                metrics = publicResult.metrics,
                                totalStartNs = totalStartNs,
                                stationCount = destinations.size,
                                usedCustomOsrm = false
                            )
                        }
                        lastFailureReason = publicResult.attempt.detail
                        if (!settings.autoFallbackEnabled) {
                            return buildAutoFailure(attempts, totalStartNs, lastFailureReason)
                        }
                    }
                }
                RoutingEngineType.HAVERSINE -> Unit
            }
        }

        return if (settings.autoFallbackEnabled) {
            val haversineStartNs = nanoTimeProvider()
            val haversineMetrics = computeHaversine(originLat, originLng, destinations)
            val haversineLatency = elapsedMillis(haversineStartNs)
            attempts.add(
                RoutingEngineAttempt(
                    engine = RoutingEngineType.HAVERSINE,
                    outcome = RoutingAttemptOutcome.SUCCESS,
                    latencyMs = haversineLatency
                )
            )
            buildAutoSuccess(
                engine = RoutingEngineType.HAVERSINE,
                isFallback = true,
                primaryExpectedEngine = primaryExpectedEngine,
                attempts = attempts,
                metrics = haversineMetrics,
                totalStartNs = totalStartNs,
                stationCount = destinations.size,
                usedCustomOsrm = false
            )
        } else {
            buildAutoFailure(attempts, totalStartNs, lastFailureReason)
        }
    }

    private fun buildAutoSuccess(
        engine: RoutingEngineType,
        isFallback: Boolean,
        primaryExpectedEngine: RoutingEngineType?,
        attempts: List<RoutingEngineAttempt>,
        metrics: Map<String, DrivingMetrics>,
        totalStartNs: Long,
        stationCount: Int,
        usedCustomOsrm: Boolean
    ): RoutingExecutionOutcome {
        return RoutingExecutionOutcome(
            metrics = metrics,
            liveStatus = RoutingLiveStatus.Active(
                mode = RoutingEngineMode.AUTO,
                engineUsed = engine,
                isFallback = isFallback,
                primaryExpectedEngine = primaryExpectedEngine,
                attempts = attempts.toList(),
                latencyMs = elapsedMillis(totalStartNs),
                updatedAtMs = timeProvider(),
                stationCount = stationCount,
                usedCustomOsrm = usedCustomOsrm
            )
        )
    }

    private fun buildAutoFailure(
        attempts: List<RoutingEngineAttempt>,
        totalStartNs: Long,
        reason: String?
    ): RoutingExecutionOutcome {
        return RoutingExecutionOutcome(
            metrics = emptyMap(),
            liveStatus = RoutingLiveStatus.Failed(
                mode = RoutingEngineMode.AUTO,
                attempts = attempts.toList(),
                latencyMs = elapsedMillis(totalStartNs),
                updatedAtMs = timeProvider(),
                reason = reason ?: "Tất cả bộ định tuyến đều thất bại"
            )
        )
    }

    private suspend fun attemptRemoteEngine(
        engine: RoutingEngineType,
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        settings: RoutingSettings,
        useCustomOsrm: Boolean
    ): EngineAttemptResult {
        val startNs = nanoTimeProvider()
        val result: Result<Map<String, DrivingMetrics>> = try {
            when (engine) {
                RoutingEngineType.GOOGLE -> googleClient.computeRouteMatrix(
                    apiKey = settings.googleApiKey,
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    timeoutMs = GOOGLE_TIMEOUT_MS
                )
                RoutingEngineType.HERE -> hereClient!!.computeMatrix(
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    timeoutMs = HERE_TIMEOUT_MS
                )
                RoutingEngineType.VALHALLA -> valhallaClient!!.computeMatrix(
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    timeoutMs = VALHALLA_TIMEOUT_MS
                )
                RoutingEngineType.OSRM -> osrmClient.computeTable(
                    originLat = originLat,
                    originLng = originLng,
                    destinations = destinations,
                    customBaseUrl = if (useCustomOsrm) settings.customOsrmServerUrl else null,
                    timeoutMs = OSRM_TIMEOUT_MS
                )
                RoutingEngineType.HAVERSINE -> Result.success(
                    computeHaversine(originLat, originLng, destinations)
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }

        val latencyMs = elapsedMillis(startNs)
        val metrics = result.getOrNull().orEmpty()
        return if (result.isSuccess && metrics.isNotEmpty()) {
            if (!useCustomOsrm && engine != RoutingEngineType.HAVERSINE) {
                recordEngineSuccess(engine)
            }
            EngineAttemptResult(
                metrics = metrics,
                attempt = RoutingEngineAttempt(
                    engine = engine,
                    outcome = RoutingAttemptOutcome.SUCCESS,
                    latencyMs = latencyMs,
                    usedCustomServer = useCustomOsrm
                )
            )
        } else {
            if (!useCustomOsrm && engine != RoutingEngineType.HAVERSINE) {
                recordEngineFailure(engine, result.exceptionOrNull())
            }
            val rawDetail = result.exceptionOrNull()?.message ?: "Không có dữ liệu tuyến đường"
            EngineAttemptResult(
                metrics = emptyMap(),
                attempt = RoutingEngineAttempt(
                    engine = engine,
                    outcome = RoutingAttemptOutcome.FAILED,
                    latencyMs = latencyMs,
                    detail = sanitizeErrorDetail(rawDetail, settings.googleApiKey),
                    usedCustomServer = useCustomOsrm
                )
            )
        }
    }

    private fun recordCircuitOpenIfTripped(
        engine: RoutingEngineType,
        bypassCircuitBreaker: Boolean,
        attempts: MutableList<RoutingEngineAttempt>
    ): String? {
        if (bypassCircuitBreaker || !isCircuitOpen(engine)) return null
        val detail = "Tạm bỏ qua do lỗi gần đây (circuit breaker)"
        attempts.add(
            RoutingEngineAttempt(
                engine = engine,
                outcome = RoutingAttemptOutcome.SKIPPED_UNAVAILABLE,
                detail = detail
            )
        )
        return detail
    }

    private fun isCircuitOpen(engine: RoutingEngineType): Boolean {
        val cooldownUntil = engineCooldownUntilMs[engine] ?: return false
        val now = timeProvider()
        if (now >= cooldownUntil) {
            engineCooldownUntilMs.remove(engine, cooldownUntil)
            engineConsecutiveFailures.remove(engine)
            return false
        }
        return true
    }

    private fun recordEngineSuccess(engine: RoutingEngineType) {
        engineCooldownUntilMs.remove(engine)
        engineConsecutiveFailures.remove(engine)
    }

    private fun recordEngineFailure(engine: RoutingEngineType, error: Throwable?) {
        val now = timeProvider()
        if (error is RoutingApiException && error.statusCode in setOf(401, 403, 429)) {
            engineCooldownUntilMs[engine] = now + CIRCUIT_BREAKER_AUTH_COOLDOWN_MS
            engineConsecutiveFailures.remove(engine)
            return
        }
        val count = engineConsecutiveFailures.compute(engine) { _, prev -> (prev ?: 0) + 1 } ?: 1
        if (count >= CIRCUIT_BREAKER_FAILURE_THRESHOLD) {
            engineCooldownUntilMs[engine] = now + CIRCUIT_BREAKER_TRANSIENT_COOLDOWN_MS
            engineConsecutiveFailures.remove(engine)
        }
    }

    private fun elapsedMillis(startNs: Long): Long {
        return ((nanoTimeProvider() - startNs) / 1_000_000L).coerceAtLeast(0L)
    }

    private fun sanitizeErrorDetail(raw: String?, googleApiKey: String): String? {
        if (raw.isNullOrBlank()) return null
        var sanitized = raw.trim()
        if (googleApiKey.isNotBlank()) {
            sanitized = sanitized.replace(googleApiKey, "[REDACTED]")
        }
        sanitized = SECRET_QUERY_PARAM_REGEX.replace(sanitized, "$1[REDACTED]")
        return if (sanitized.length > 200) sanitized.take(200) + "…" else sanitized
    }

    /**
     * Computes local straight-line distances using the Haversine formula (Tier 5).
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
