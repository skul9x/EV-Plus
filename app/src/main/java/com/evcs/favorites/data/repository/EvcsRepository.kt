package com.evcs.favorites.data.repository

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.api.RateLimitException
import com.evcs.favorites.data.auth.SessionStorage
import com.evcs.favorites.data.model.FavoriteStationRaw
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.network.here.model.HereEvStation
import com.evcs.favorites.data.network.here.model.HereModelMapper
import com.evcs.favorites.domain.StationTelemetryParser
import com.evcs.favorites.domain.availability.StationAvailabilityAdapters
import com.evcs.favorites.domain.availability.StationAvailabilitySnapshot
import com.evcs.favorites.domain.availability.StationAvailabilityStore
import com.evcs.favorites.domain.location.DistanceCalculator
import com.evcs.favorites.focus.EvcsStationNameResolver
import com.evcs.favorites.util.SingleFlight
import com.evcs.favorites.util.StationNameSanitizer
import com.evcs.favorites.util.VinFastCdnUrlDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import com.evcs.favorites.data.cache.BoundedLruMap
import com.evcs.favorites.data.cache.mapValuesThreadSafe
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Coordinate pair for JSON serialization in persistent cache.
 */
@Serializable
data class CoordinatePair(val latitude: Double, val longitude: Double)

/**
 * Repository coordinating network fetch of favorite stations and
 * real-time enrichment via targeted cluster-based signed HMAC search API queries,
 * with offline caching support and station coordinate persistence.
 *
 * Implements graceful degradation: if search API fails or times out,
 * saved favorites are still returned with their basic metadata.
 * If offline or network unavailable, returns cached JSON snapshot.
 */
open class EvcsRepository(
    private val apiClient: EvcsApiClient,
    private val coordinateCache: MutableMap<String, Pair<Double, Double>> = BoundedLruMap(maxCapacity = 500),
    private val coordinateResolver: ((locationId: String) -> Pair<Double, Double>?)? = null,
    private val cacheStorage: SessionStorage? = null,
    private val legacyStorage: SessionStorage? = null,
    private val autoResolveCoordinates: Boolean = false,
    private val delayProvider: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val singleFlight: SingleFlight = SingleFlight(ioDispatcher),
    private val eagerLoadCache: Boolean = false,
    val firestoreFavoritesRepository: FirestoreFavoritesRepository? = null,
    coroutineScope: CoroutineScope? = null,
    val hereEvApiClient: HereEvApiClient? = null,
    val availabilityStore: StationAvailabilityStore? = null,
    private val clockMs: () -> Long = System::currentTimeMillis
) {

    val repositoryScope: CoroutineScope = coroutineScope ?: CoroutineScope(SupervisorJob() + ioDispatcher)
    var clusterEnrichmentJob: Job? = null
        internal set

    val globalRateLimitedUntil: AtomicLong = AtomicLong(0L)
    val evcsWafBlockedUntil: AtomicLong = AtomicLong(0L)

    fun isCircuitBreakerOpen(): Boolean {
        val blockedUntil = evcsWafBlockedUntil.get()
        return blockedUntil > 0L && System.currentTimeMillis() < blockedUntil
    }

    private fun isRecoverableSearchError(e: Throwable): Boolean {
        if (e is CancellationException) return false
        val message = e.message.orEmpty().lowercase()
        return e is RateLimitException ||
                e is java.io.IOException ||
                message.contains("403") ||
                message.contains("forbidden") ||
                message.contains("challenge") ||
                message.contains("timeout") ||
                message.contains("429") ||
                message.contains("500") ||
                message.contains("502") ||
                message.contains("503") ||
                message.contains("504")
    }

    private fun isWafBlockedError(e: Throwable): Boolean {
        val message = e.message.orEmpty().lowercase()
        return message.contains("403") || message.contains("forbidden") || message.contains("challenge")
    }

    companion object {
        // Default coordinates: Hanoi Center (Hoan Kiem)
        const val DEFAULT_LAT = 21.0285
        const val DEFAULT_LON = 105.8542
        const val KEY_OFFLINE_FAVORITES = "evcs_offline_favorites_snapshot"
        const val KEY_COORDINATE_CACHE = "evcs_station_coordinates_cache"
        const val CLUSTER_SEARCH_RADIUS_KM = 15.0
        const val WAF_COOLDOWN_MS = 10 * 60 * 1000L // 10 minutes
        const val REFRESH_ENRICHMENT_TIMEOUT_MS = 8_000L

        // Pre-compiled regex for connector power extraction (PERF-UI-02)
        val KW_REGEX = Regex("""(\d+(?:\.\d+)?)\s*kW""", RegexOption.IGNORE_CASE)

        private val parsedConnectorsCache = com.evcs.favorites.util.BoundedLruCache<String, List<PowerPort>>(256)

        /**
         * Clears parsed connectors cache. Primarily used for testing.
         */
        fun clearParsedConnectorsCache() {
            parsedConnectorsCache.clear()
        }

        /**
         * Parses connector string (e.g. "120kW, 60kW, 7kW") into fallback [PowerPort] list
         * with clean connector tags and no synthetic 0/0 counts.
         * Memoizes results to prevent redundant regex evaluation and string splitting.
         */
        fun parseConnectorsToPowers(connectors: String?): List<PowerPort> {
            if (connectors.isNullOrBlank()) return emptyList()

            return parsedConnectorsCache.computeIfAbsent(connectors) { conn ->
                conn.split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .map { part ->
                        val kwMatch = KW_REGEX.find(part)
                        val watts = kwMatch?.let {
                            (it.groupValues[1].toDoubleOrNull() ?: 0.0) * 1000.0
                        }?.toLong() ?: 0L

                        val count = StationTelemetryParser.extractMultiplierCount(part) ?: 0

                        PowerPort(
                            typeWatts = watts,
                            label = part,
                            availablePlugs = 0,
                            totalPlugs = count,
                            displayString = part
                        )
                    }
            }
        }
    }

    private val _favoritesState = MutableStateFlow<List<Station>>(emptyList())
    val favoritesState: StateFlow<List<Station>> = firestoreFavoritesRepository?.favoritesState ?: _favoritesState.asStateFlow()

    private val _favoriteIdsState = MutableStateFlow<Set<String>>(emptySet())
    val favoriteIdsState: StateFlow<Set<String>> = firestoreFavoritesRepository?.favoriteIdsState ?: _favoriteIdsState.asStateFlow()

    val isSyncing: StateFlow<Boolean> = firestoreFavoritesRepository?.isSyncing ?: MutableStateFlow(false)

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    init {
        if (eagerLoadCache) {
            loadCacheInternal()
            _isInitialized.value = true
        }
    }

    private fun loadCacheInternal() {
        val persisted = loadCachedCoordinates()
        for ((k, v) in persisted) {
            if (!coordinateCache.containsKey(k)) {
                coordinateCache[k] = v
            }
        }
        val cached = getCachedFavorites()
        if (cached.isNotEmpty()) {
            val store = availabilityStore
            if (store != null) {
                val now = clockMs()
                store.publishAll(cached.map { StationAvailabilityAdapters.fromCachedStation(it, fetchedAtMs = now) })
            }
            _favoritesState.value = cached
            _favoriteIdsState.value = cached.map { it.id }.toSet()
        }
    }

    private fun publishAndProject(station: Station, candidate: StationAvailabilitySnapshot): Station {
        val store = availabilityStore ?: return station
        store.publish(candidate)
        val winning = store.getSnapshot(candidate.canonicalId) ?: candidate
        return StationAvailabilityAdapters.projectToStation(station, winning)
    }

    private data class ClusterFetchResult(
        val evcsStations: List<SearchStationRaw>,
        val hereStations: List<Station>,
        val hereRawById: Map<String, HereEvStation> = emptyMap()
    )

    /**
     * Asynchronously loads cached coordinates and favorites from persistent storage off the main thread.
     * Populates [coordinateCache], [_favoritesState], and [_favoriteIdsState] on the specified [dispatcher].
     */
    suspend fun initializeAsync(dispatcher: CoroutineDispatcher = Dispatchers.IO) = withContext(dispatcher) {
        loadCacheInternal()
        _isInitialized.value = true
    }

    /**
     * Non-suspending helper to trigger cache initialization in the provided [CoroutineScope].
     */
    fun initialize(scope: CoroutineScope, dispatcher: CoroutineDispatcher = Dispatchers.IO): Job {
        return scope.launch(dispatcher) {
            initializeAsync(dispatcher)
        }
    }

    /**
     * Retrieves cached coordinates map from persistent storage.
     */
    fun loadCachedCoordinates(): Map<String, Pair<Double, Double>> {
        var rawJson = cacheStorage?.getString(KEY_COORDINATE_CACHE)
        if (rawJson == null && legacyStorage != null) {
            val legacyJson = legacyStorage.getString(KEY_COORDINATE_CACHE)
            if (legacyJson != null) {
                cacheStorage?.putString(KEY_COORDINATE_CACHE, legacyJson)
                legacyStorage.remove(KEY_COORDINATE_CACHE)
                rawJson = legacyJson
            }
        }
        if (rawJson == null) return emptyMap()
        return try {
            val map = EvcsApiClient.json.decodeFromString<Map<String, CoordinatePair>>(rawJson)
            map.mapValues { Pair(it.value.latitude, it.value.longitude) }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /**
     * Persists coordinateCache to storage.
     */
    fun saveCachedCoordinates() {
        try {
            val mapToSave = coordinateCache.mapValuesThreadSafe { CoordinatePair(it.value.first, it.value.second) }
            val json = EvcsApiClient.json.encodeToString(mapToSave)
            cacheStorage?.putString(KEY_COORDINATE_CACHE, json)
        } catch (e: Exception) {
            // Safe degrade
        }
    }

    /**
     * Clears cached coordinates from memory and persistent storage.
     */
    fun clearCoordinateCache() {
        coordinateCache.clear()
        cacheStorage?.remove(KEY_COORDINATE_CACHE)
    }

    /**
     * Returns an immutable copy of current coordinate cache.
     */
    fun getCachedCoordinates(): Map<String, Pair<Double, Double>> = coordinateCache.toMap()

    /**
     * Retrieves station coordinates from in-memory cache supporting both prefixed (c.xxx)
     * and un-prefixed keys, falling back to [coordinateResolver] if not found in cache.
     */
    fun getStationCoordinates(locationId: String): Pair<Double, Double>? {
        if (locationId.isBlank()) return null
        val clean = locationId.trim().lowercase()
        val unPrefixed = clean.removePrefix("c.")
        return coordinateCache[clean]
            ?: coordinateCache[unPrefixed]
            ?: coordinateCache["c.$unPrefixed"]
            ?: coordinateResolver?.invoke(locationId)
    }

    /**
     * Retrieves cached favorites list from persistent storage if available.
     */
    open fun getCachedFavorites(): List<Station> {
        if (firestoreFavoritesRepository != null) {
            return firestoreFavoritesRepository.getCachedFavorites()
        }
        var rawJson = cacheStorage?.getString(KEY_OFFLINE_FAVORITES)
        if (rawJson == null && legacyStorage != null) {
            val legacyJson = legacyStorage.getString(KEY_OFFLINE_FAVORITES)
            if (legacyJson != null) {
                cacheStorage?.putString(KEY_OFFLINE_FAVORITES, legacyJson)
                legacyStorage.remove(KEY_OFFLINE_FAVORITES)
                rawJson = legacyJson
            }
        }
        if (rawJson == null) return emptyList()
        return try {
            EvcsApiClient.json.decodeFromString<List<Station>>(rawJson)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Saves a JSON snapshot of the favorites list to offline storage.
     */
    fun saveCachedFavorites(stations: List<Station>) {
        if (firestoreFavoritesRepository != null) {
            firestoreFavoritesRepository.saveCachedFavorites(stations)
        }
        try {
            val json = EvcsApiClient.json.encodeToString(stations)
            cacheStorage?.putString(KEY_OFFLINE_FAVORITES, json)
        } catch (e: Exception) {
            // Safe degrade
        }
    }

    /**
     * Clears cached favorites snapshot and resets in-memory favorites flows.
     */
    fun clearOfflineCache() {
        cacheStorage?.remove(KEY_OFFLINE_FAVORITES)
        _favoritesState.value = emptyList()
        _favoriteIdsState.value = emptySet()
        firestoreFavoritesRepository?.clearOfflineCache()
    }

    /**
     * Fetches user's favorite stations, enriches them with real-time plug status
     * and GPS coordinates from targeted geographic cluster searches via the signed HMAC search API,
     * and handles fallbacks. If network fails, gracefully serves from offline cache.
     *
     * @param userLat User's current latitude, if available.
     * @param userLon User's current longitude, if available.
     * @param autoResolveUnknownCoordinates When true, fetches station detail HTML for stations with unknown coordinates.
     * @return Result containing list of enriched domain [Station] models.
     */
    open suspend fun getFavorites(
        userLat: Double? = null,
        userLon: Double? = null,
        autoResolveUnknownCoordinates: Boolean = autoResolveCoordinates
    ): Result<List<Station>> = getFavorites(userLat, userLon, autoResolveUnknownCoordinates, false)

    /**
     * Extended overload supporting explicit forceRefresh for cluster re-enrichment.
     */
    open suspend fun getFavorites(
        userLat: Double?,
        userLon: Double?,
        autoResolveUnknownCoordinates: Boolean,
        forceRefresh: Boolean
    ): Result<List<Station>> {
        if (firestoreFavoritesRepository != null) {
            val cached = firestoreFavoritesRepository.favoritesState.value.ifEmpty {
                firestoreFavoritesRepository.getCachedFavorites()
            }
            val withDistances = if (userLat != null && userLon != null) {
                DistanceCalculator.attachDistances(cached, userLat, userLon)
            } else {
                cached
            }

            val needsEnrichment = forceRefresh || cached.any { st ->
                val cleanName = st.name.trim()
                val isIdOnlyName = cleanName.isBlank() ||
                    cleanName.equals(st.id.trim(), ignoreCase = true) ||
                    cleanName.equals(st.id.trim().removePrefix("c."), ignoreCase = true)
                st.powers.isEmpty() ||
                    st.totalPlugs <= 0 ||
                    (st.latitude == 0.0 && st.longitude == 0.0) ||
                    isIdOnlyName ||
                    st.address.isBlank() ||
                    st.depotStatus.equals("Unknown", ignoreCase = true) ||
                    st.images.isEmpty()
            }

            if (needsEnrichment && cached.isNotEmpty()) {
                if (forceRefresh) {
                    val enriched = try {
                        withTimeoutOrNull(REFRESH_ENRICHMENT_TIMEOUT_MS) {
                            enrichFavoritesFromClusterSearch(cached, userLat, userLon)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        null
                    }
                    if (!enriched.isNullOrEmpty()) {
                        return Result.success(enriched)
                    }
                } else {
                    triggerBackgroundClusterEnrichment(cached, userLat, userLon)
                }
            }

            return Result.success(withDistances)
        }
        val latStr = "%.4f".format(Locale.US, userLat ?: 0.0)
        val lonStr = "%.4f".format(Locale.US, userLon ?: 0.0)
        val flightKey = "favorites_${latStr}_${lonStr}_$autoResolveUnknownCoordinates"
        return singleFlight.execute(flightKey) {
            getFavoritesInternal(userLat, userLon, autoResolveUnknownCoordinates)
        }
    }

    /**
     * Explicit refresh triggering full cluster re-enrichment.
     */
    open suspend fun refreshFavorites(
        userLat: Double? = null,
        userLon: Double? = null,
        autoResolveUnknownCoordinates: Boolean = autoResolveCoordinates
    ): Result<List<Station>> = getFavorites(userLat, userLon, autoResolveUnknownCoordinates, forceRefresh = true)

    /**
     * Executes non-blocking background cluster search queries to enrich favorites with live telemetry.
     */
    open fun triggerBackgroundClusterEnrichment(
        stations: List<Station>,
        userLat: Double? = null,
        userLon: Double? = null
    ): Job {
        clusterEnrichmentJob?.cancel()
        val job = repositoryScope.launch(ioDispatcher) {
            try {
                enrichFavoritesFromClusterSearch(stations, userLat, userLon)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Non-blocking graceful degrade
            }
        }
        clusterEnrichmentJob = job
        return job
    }

    /**
     * Groups station coordinates into clusters, concurrently fetches live search stations,
     * and merges telemetry and metadata into domain stations.
     */
    open suspend fun enrichFavoritesFromClusterSearch(
        stations: List<Station>,
        userLat: Double? = null,
        userLon: Double? = null
    ): List<Station> = withContext(ioDispatcher) {
        if (stations.isEmpty()) return@withContext emptyList()

        // 1. Collect coordinates
        val coordsList = mutableListOf<Pair<Double, Double>>()
        for (st in stations) {
            val favKey = st.id.trim().lowercase()
            val coords = if (st.latitude != 0.0 || st.longitude != 0.0) {
                Pair(st.latitude, st.longitude)
            } else {
                coordinateCache[favKey] ?: coordinateResolver?.invoke(st.id)
            }
            if (coords != null && (coords.first != 0.0 || coords.second != 0.0)) {
                coordsList.add(coords)
            }
        }

        // 2. Determine geographic clusters for search queries
        val pointsToCluster = if (coordsList.isEmpty() && userLat != null && userLon != null && (userLat != 0.0 || userLon != 0.0)) {
            listOf(Pair(userLat, userLon))
        } else {
            coordsList
        }

        val searchCenters = if (pointsToCluster.isNotEmpty()) {
            DistanceCalculator.clusterCoordinates(pointsToCluster, maxDistanceKm = CLUSTER_SEARCH_RADIUS_KM)
        } else {
            listOf(Pair(DEFAULT_LAT, DEFAULT_LON))
        }

        // 3. Concurrently fetch search results per cluster (with Circuit Breaker & HERE fallback)
        val clusterResults = supervisorScope {
            searchCenters.map { (lat, lon) ->
                async {
                    fetchClusterWithFallback(lat, lon)
                }
            }.awaitAll()
        }

        val evcsSearchStations = clusterResults.flatMap { it.evcsStations }
        val hereFallbackStations = clusterResults.flatMap { it.hereStations }
        val hereRawMap = buildMap<String, HereEvStation> {
            for (result in clusterResults) {
                putAll(result.hereRawById)
            }
        }
        val fetchedAtMs = clockMs()

        // Cache coordinates from both EVCS and HERE fallback stations with dual-key aliases
        for (st in evcsSearchStations) {
            cacheStationCoordinates(st.effectiveLocationId, st.latitude, st.longitude)
        }
        for (st in hereFallbackStations) {
            cacheStationCoordinates(st.id, st.latitude, st.longitude)
        }
        saveCachedCoordinates()

        // 4. Merge matched search results into domain Station models
        val evcsSearchMap = buildMap<String, SearchStationRaw> {
            for (st in evcsSearchStations) {
                val key = st.effectiveLocationId.trim().lowercase()
                if (key.isNotEmpty()) {
                    put(key, st)
                    put(key.removePrefix("c."), st)
                }
            }
        }
        val hereFallbackMap = buildMap<String, Station> {
            for (st in hereFallbackStations) {
                val key = st.id.trim().lowercase()
                if (key.isNotEmpty()) {
                    put(key, st)
                    put(key.removePrefix("c."), st)
                }
            }
        }

        val enrichedStations = stations.map { existing ->
            val favKey = existing.id.trim().lowercase()
            val favUnprefixed = favKey.removePrefix("c.")
            val matchedEvcs = evcsSearchMap[favKey] ?: evcsSearchMap[favUnprefixed]
            val merged = if (matchedEvcs != null) {
                val baseMerged = mergeSearchIntoStation(existing, matchedEvcs)
                if (availabilityStore != null) {
                    val candidate = StationAvailabilityAdapters.fromSearchStation(matchedEvcs, fetchedAtMs = fetchedAtMs)
                    publishAndProject(baseMerged, candidate)
                } else {
                    baseMerged
                }
            } else {
                val matchedHere = hereFallbackMap[favKey]
                    ?: hereFallbackMap[favUnprefixed]
                    ?: findNearestHereMatch(existing, hereFallbackStations)
                if (matchedHere != null) {
                    val baseMerged = mergeHereStationIntoFavorite(existing, matchedHere)
                    if (availabilityStore != null) {
                        val hereKey = matchedHere.id.trim().lowercase()
                        val rawHere = hereRawMap[hereKey]
                            ?: hereRawMap[hereKey.removePrefix("c.")]
                            ?: hereRawMap[favKey]
                            ?: hereRawMap[favUnprefixed]
                        if (rawHere != null) {
                            val candidate = StationAvailabilityAdapters.fromHereStation(
                                hereStation = rawHere,
                                dcOnly = false,
                                carOnly = true,
                                fetchedAtMs = fetchedAtMs
                            )
                            publishAndProject(baseMerged, candidate)
                        } else {
                            availabilityStore.getSnapshot(baseMerged.id)?.let {
                                StationAvailabilityAdapters.projectToStation(baseMerged, it)
                            } ?: baseMerged
                        }
                    } else {
                        baseMerged
                    }
                } else {
                    val baseMerged = mergeSearchIntoStation(existing, null)
                    availabilityStore?.getSnapshot(baseMerged.id)?.let {
                        StationAvailabilityAdapters.projectToStation(baseMerged, it)
                    } ?: baseMerged
                }
            }
            if (userLat != null && userLon != null && (merged.latitude != 0.0 || merged.longitude != 0.0)) {
                DistanceCalculator.attachDistance(merged, userLat, userLon)
            } else {
                merged
            }
        }

        // 5. Update state and persistence
        if (firestoreFavoritesRepository != null) {
            firestoreFavoritesRepository.updateEnrichedStations(enrichedStations)
            _favoritesState.value = enrichedStations
            _favoriteIdsState.value = enrichedStations.map { it.id }.toSet()
            saveCachedFavorites(enrichedStations)
        } else {
            _favoritesState.value = enrichedStations
            _favoriteIdsState.value = enrichedStations.map { it.id }.toSet()
            saveCachedFavorites(enrichedStations)
        }

        enrichedStations
    }

    private suspend fun getFavoritesInternal(
        userLat: Double?,
        userLon: Double?,
        autoResolveUnknownCoordinates: Boolean
    ): Result<List<Station>> {
        // 1. Fetch saved favorites from POST /favorite.html
        val favResult = apiClient.fetchFavorites()
        if (favResult.isFailure) {
            val cached = getCachedFavorites()
            if (cached.isNotEmpty()) {
                val enrichedCached = if (userLat != null && userLon != null) {
                    cached.map { st ->
                        if (st.latitude != 0.0 || st.longitude != 0.0) {
                            DistanceCalculator.attachDistance(st, userLat, userLon)
                        } else st
                    }
                } else {
                    cached
                }
                _favoritesState.value = enrichedCached
                _favoriteIdsState.value = enrichedCached.map { it.id }.toSet()
                return Result.success(enrichedCached)
            }
            return Result.failure(favResult.exceptionOrNull()!!)
        }

        val favResponse = favResult.getOrThrow()
        val rawFavorites = favResponse.server.orEmpty()
        if (rawFavorites.isEmpty()) {
            _favoritesState.value = emptyList()
            _favoriteIdsState.value = emptySet()
            saveCachedFavorites(emptyList())
            return Result.success(emptyList())
        }

        // 2. Resolve coordinates for favorite stations if auto-resolve is enabled
        if (autoResolveUnknownCoordinates) {
            val missingFavorites = rawFavorites.filter { fav ->
                val favKey = fav.locationId.trim().lowercase()
                val cached = coordinateCache[favKey] ?: coordinateResolver?.invoke(fav.locationId)
                cached == null || (cached.first == 0.0 && cached.second == 0.0)
            }.distinctBy { it.locationId.trim().lowercase() }

            if (missingFavorites.isNotEmpty()) {
                val semaphore = Semaphore(4)
                val resolvedList = coroutineScope {
                    missingFavorites.map { fav ->
                        async {
                            semaphore.withPermit {
                                val favKey = fav.locationId.trim().lowercase()
                                val resolved = try {
                                    apiClient.fetchStationCoordinates(fav.name, fav.locationId).getOrNull()
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    null
                                }
                                if (resolved != null && (resolved.first != 0.0 || resolved.second != 0.0)) {
                                    favKey to resolved
                                } else {
                                    null
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }

                for ((key, coords) in resolvedList) {
                    coordinateCache[key] = coords
                }
                saveCachedCoordinates()
            }
        }

        // 3. Collect known coordinates for favorite stations
        val knownCoords = mutableListOf<Pair<Double, Double>>()
        for (fav in rawFavorites) {
            val favKey = fav.locationId.trim().lowercase()
            val coords = coordinateCache[favKey] ?: coordinateResolver?.invoke(fav.locationId)
            if (coords != null && (coords.first != 0.0 || coords.second != 0.0)) {
                knownCoords.add(coords)
            }
        }

        // 4. Determine geographic clusters for search queries
        val pointsToCluster = if (userLat != null && userLon != null && userLat != 0.0 && userLon != 0.0) {
            knownCoords + Pair(userLat, userLon)
        } else {
            knownCoords
        }

        val searchCenters = if (pointsToCluster.isNotEmpty()) {
            DistanceCalculator.clusterCoordinates(pointsToCluster, maxDistanceKm = CLUSTER_SEARCH_RADIUS_KM)
        } else {
            listOf(Pair(DEFAULT_LAT, DEFAULT_LON))
        }

        // 5. Execute targeted search queries per cluster asynchronously in Dispatchers.IO
        val searchStations = withContext(Dispatchers.IO) {
            coroutineScope {
                searchCenters.map { (lat, lon) ->
                    async {
                        apiClient.searchStations(lat, lon).getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
        }

        // Cache coordinates from search stations
        for (st in searchStations) {
            val key = st.effectiveLocationId.trim().lowercase()
            if (key.isNotEmpty() && (st.latitude != 0.0 || st.longitude != 0.0)) {
                coordinateCache[key] = Pair(st.latitude, st.longitude)
            }
        }
        saveCachedCoordinates()

        // 6. Merge favorites with search stations
        val searchMap = searchStations.associateBy { it.effectiveLocationId.trim().lowercase() }

        var domainStations = rawFavorites.map { fav ->
            val favKey = fav.locationId.trim().lowercase()
            val matchedSearch = searchMap[favKey]

            mergeToDomainStation(fav, matchedSearch)
        }

        // 7. Attach distances if user location is available
        if (userLat != null && userLon != null) {
            domainStations = DistanceCalculator.attachDistances(domainStations, userLat, userLon)
        }

        // 8. Persist offline snapshot
        saveCachedFavorites(domainStations)
        _favoritesState.value = domainStations
        _favoriteIdsState.value = domainStations.map { it.id }.toSet()

        return Result.success(domainStations)
    }

    /**
     * Resolves center coordinates for the search API:
     * 1. User's current GPS location if provided
     * 2. First favorite with cached coordinates
     * 3. Default fallback (Hanoi)
     */
    private fun determineSearchCenter(
        userLat: Double?,
        userLon: Double?,
        favorites: List<FavoriteStationRaw>
    ): Pair<Double, Double> {
        if (userLat != null && userLon != null && userLat != 0.0 && userLon != 0.0) {
            return Pair(userLat, userLon)
        }

        for (fav in favorites) {
            val cached = coordinateCache[fav.locationId.trim().lowercase()]
                ?: coordinateResolver?.invoke(fav.locationId)
            if (cached != null && (cached.first != 0.0 || cached.second != 0.0)) {
                return cached
            }
        }

        return Pair(DEFAULT_LAT, DEFAULT_LON)
    }

    /**
     * Merges a raw favorite with matched search station details.
     * Falls back to coordinate cache and parsed connectors if search data is missing.
     */
    internal fun mergeToDomainStation(
        fav: FavoriteStationRaw,
        search: SearchStationRaw?
    ): Station {
        val favKey = fav.locationId.trim().lowercase()

        // Resolve coordinates
        val (latitude, longitude) = when {
            search != null && (search.latitude != 0.0 || search.longitude != 0.0) -> {
                coordinateCache[favKey] = Pair(search.latitude, search.longitude)
                Pair(search.latitude, search.longitude)
            }
            coordinateCache.containsKey(favKey) -> {
                coordinateCache[favKey]!!
            }
            else -> {
                coordinateResolver?.invoke(fav.locationId) ?: Pair(0.0, 0.0)
            }
        }

        return if (search != null) {
            val domainPowers = search.evsePowers.map { it.toDomainPowerPort() }
            val availablePlugs = domainPowers.sumOf { it.availablePlugs }
            val totalPlugs = domainPowers.sumOf { it.totalPlugs }
            val decodedImages = VinFastCdnUrlDecoder.decodeList(search.media)
            val fallbackFavImages = fav.image?.let { listOf(it) } ?: emptyList()
            val resolvedImages = if (decodedImages.isNotEmpty()) decodedImages else fallbackFavImages
            val resolvedImage = decodedImages.firstOrNull() ?: fav.image

            Station(
                id = fav.locationId,
                name = StationNameSanitizer.sanitize(search.stationName?.ifBlank { fav.name } ?: fav.name),
                address = search.stationAddress?.ifBlank { fav.address } ?: fav.address,
                latitude = latitude,
                longitude = longitude,
                summary = fav.summary ?: search.workingTimeDescription ?: "24/7",
                connectors = fav.connectors ?: domainPowers.joinToString(", ") { it.label },
                depotStatus = search.depotStatus ?: "Normal",
                powers = domainPowers,
                totalAvailablePlugs = availablePlugs,
                totalPlugs = totalPlugs,
                images = resolvedImages,
                image = resolvedImage,
                isPublic = search.isPublic ?: true,
                isFreeParking = search.isFreeParking ?: true,
                workingTimeDescription = search.workingTimeDescription ?: "24/7",
                evse = search.evse ?: "VinFast",
                serviceInfo = normalizeServiceInfo(search.serviceInfo)
            )
        } else {
            // Station outside search radius or search failed - graceful fallback
            val fallbackPowers = parseConnectorsToPowers(fav.connectors)
            val fallbackFavImages = fav.image?.let { listOf(it) } ?: emptyList()
            Station(
                id = fav.locationId,
                name = StationNameSanitizer.sanitize(fav.name),
                address = fav.address,
                latitude = latitude,
                longitude = longitude,
                summary = fav.summary ?: "Mở 24/7",
                connectors = fav.connectors ?: "",
                depotStatus = "Unknown",
                powers = fallbackPowers,
                totalAvailablePlugs = 0,
                totalPlugs = fallbackPowers.sumOf { it.totalPlugs },
                images = fallbackFavImages,
                image = fav.image
            )
        }
    }

    /**
     * Merges a domain [Station] with matched search station details [SearchStationRaw].
     * Preserves existing domain properties while enriching powers, totalPlugs, totalAvailablePlugs,
     * depotStatus, isFreeParking, workingTimeDescription, and coordinates.
     */
    internal fun mergeSearchIntoStation(
        existing: Station,
        search: SearchStationRaw?
    ): Station {
        val favKey = existing.id.trim().lowercase()

        // Resolve coordinates
        val (latitude, longitude) = when {
            search != null && (search.latitude != 0.0 || search.longitude != 0.0) -> {
                coordinateCache[favKey] = Pair(search.latitude, search.longitude)
                Pair(search.latitude, search.longitude)
            }
            coordinateCache.containsKey(favKey) -> {
                coordinateCache[favKey]!!
            }
            existing.latitude != 0.0 || existing.longitude != 0.0 -> {
                Pair(existing.latitude, existing.longitude)
            }
            else -> {
                coordinateResolver?.invoke(existing.id) ?: Pair(0.0, 0.0)
            }
        }

        return if (search != null) {
            val domainPowers = search.evsePowers.map { it.toDomainPowerPort() }
            val availablePlugs = domainPowers.sumOf { it.availablePlugs }
            val totalPlugs = domainPowers.sumOf { it.totalPlugs }
            val decodedImages = VinFastCdnUrlDecoder.decodeList(search.media)
            val fallbackFavImages = existing.images.ifEmpty { existing.image?.let { listOf(it) } ?: emptyList() }
            val resolvedImages = if (decodedImages.isNotEmpty()) decodedImages else fallbackFavImages
            val resolvedImage = decodedImages.firstOrNull() ?: existing.image

            val connectorsStr = if (domainPowers.isNotEmpty()) {
                domainPowers.joinToString(", ") { it.label }
            } else existing.connectors

            existing.copy(
                name = StationNameSanitizer.sanitize(search.stationName?.ifBlank { existing.name } ?: existing.name),
                address = search.stationAddress?.ifBlank { existing.address } ?: existing.address,
                latitude = latitude,
                longitude = longitude,
                summary = search.workingTimeDescription ?: existing.summary.ifBlank { "24/7" },
                connectors = connectorsStr,
                depotStatus = search.depotStatus ?: existing.depotStatus,
                powers = if (domainPowers.isNotEmpty()) domainPowers else existing.powers,
                totalAvailablePlugs = if (domainPowers.isNotEmpty()) availablePlugs else existing.totalAvailablePlugs,
                totalPlugs = if (domainPowers.isNotEmpty()) totalPlugs else existing.totalPlugs,
                images = resolvedImages,
                image = resolvedImage,
                isPublic = search.isPublic ?: existing.isPublic,
                isFreeParking = search.isFreeParking ?: existing.isFreeParking,
                workingTimeDescription = search.workingTimeDescription ?: existing.workingTimeDescription,
                evse = search.evse ?: existing.evse,
                serviceInfo = normalizeServiceInfo(search.serviceInfo).ifEmpty { existing.serviceInfo }
            )
        } else {
            val fallbackPowers = if (existing.powers.isEmpty() && existing.connectors.isNotBlank()) {
                parseConnectorsToPowers(existing.connectors)
            } else {
                existing.powers
            }
            val totalPlugs = if (existing.totalPlugs <= 0) fallbackPowers.sumOf { it.totalPlugs } else existing.totalPlugs
            existing.copy(
                latitude = latitude,
                longitude = longitude,
                powers = fallbackPowers,
                totalPlugs = totalPlugs
            )
        }
    }

    private suspend fun fetchClusterWithFallback(
        lat: Double,
        lon: Double
    ): ClusterFetchResult {
        if (hereEvApiClient != null && (isCircuitBreakerOpen() || isGlobalRateLimited())) {
            return fetchHereCluster(lat, lon, radiusMeters = 15_000)
        }

        val searchResult = try {
            apiClient.searchStations(lat, lon)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }

        if (searchResult.isSuccess) {
            if (evcsWafBlockedUntil.get() > 0L) {
                evcsWafBlockedUntil.set(0L)
            }
            return ClusterFetchResult(
                evcsStations = searchResult.getOrDefault(emptyList()),
                hereStations = emptyList()
            )
        }

        val error = searchResult.exceptionOrNull() ?: IOException("Cluster search failed")
        if (error is CancellationException) throw error

        if (hereEvApiClient != null && isRecoverableSearchError(error)) {
            if (isWafBlockedError(error)) {
                evcsWafBlockedUntil.set(System.currentTimeMillis() + WAF_COOLDOWN_MS)
            }
            return fetchHereCluster(lat, lon, radiusMeters = 15_000)
        }

        return ClusterFetchResult(emptyList(), emptyList())
    }

    private suspend fun fetchHereCluster(
        lat: Double,
        lon: Double,
        radiusMeters: Int
    ): ClusterFetchResult {
        val client = hereEvApiClient ?: return ClusterFetchResult(emptyList(), emptyList())
        return try {
            if (availabilityStore != null) {
                val rawResult = client.fetchStationsRaw(
                    latitude = lat,
                    longitude = lon,
                    radiusMeters = radiusMeters,
                    maxResults = 50
                )
                val rawStations = rawResult.getOrNull()?.allStations.orEmpty()
                val rawById = LinkedHashMap<String, HereEvStation>()
                val mapped = rawStations.map { hereStation ->
                    val domain = HereModelMapper.mapStationToDomain(hereStation, dcOnly = false)
                    val idKey = hereStation.id.trim().lowercase()
                    if (idKey.isNotEmpty()) {
                        rawById[idKey] = hereStation
                        rawById[idKey.removePrefix("c.")] = hereStation
                    }
                    val cpoKey = hereStation.cpoId?.trim()?.lowercase().orEmpty()
                    if (cpoKey.isNotEmpty()) {
                        rawById[cpoKey] = hereStation
                        rawById[cpoKey.removePrefix("c.")] = hereStation
                    }
                    val domKey = domain.id.trim().lowercase()
                    if (domKey.isNotEmpty()) {
                        rawById[domKey] = hereStation
                        rawById[domKey.removePrefix("c.")] = hereStation
                    }
                    domain
                }
                ClusterFetchResult(emptyList(), mapped, rawById)
            } else {
                val hereStations = client.fetchNearbyStations(
                    latitude = lat,
                    longitude = lon,
                    radiusMeters = radiusMeters,
                    dcOnly = false,
                    maxResults = 50
                ).getOrDefault(emptyList())
                ClusterFetchResult(emptyList(), hereStations)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            ClusterFetchResult(emptyList(), emptyList())
        }
    }

    private fun cacheStationCoordinates(stationId: String, lat: Double, lon: Double) {
        val key = stationId.trim().lowercase()
        if (key.isEmpty() || (lat == 0.0 && lon == 0.0)) return
        val coords = Pair(lat, lon)
        coordinateCache[key] = coords
        val unPrefixed = key.removePrefix("c.")
        if (unPrefixed != key) {
            coordinateCache[unPrefixed] = coords
        } else {
            coordinateCache["c.$key"] = coords
        }
    }

    private fun findNearestHereMatch(existing: Station, hereStations: List<Station>): Station? {
        if (hereStations.isEmpty() || (existing.latitude == 0.0 && existing.longitude == 0.0)) {
            return null
        }
        var best: Station? = null
        var bestDistKm = 0.3 // 300m proximity threshold
        for (candidate in hereStations) {
            if (candidate.latitude == 0.0 && candidate.longitude == 0.0) continue
            val distKm = DistanceCalculator.calculateDistanceKm(
                existing.latitude,
                existing.longitude,
                candidate.latitude,
                candidate.longitude
            )
            if (distKm <= bestDistKm) {
                bestDistKm = distKm
                best = candidate
            }
        }
        return best
    }

    internal fun mergeHereStationIntoFavorite(
        existing: Station,
        hereMatch: Station
    ): Station {
        val existingCleanName = existing.name.trim()
        val existingIdClean = existing.id.trim()
        val isExistingIdOnlyOrBlank = existingCleanName.isBlank() ||
            existingCleanName.equals(existingIdClean, ignoreCase = true) ||
            existingCleanName.equals(existingIdClean.removePrefix("c."), ignoreCase = true)
        val isExistingGeneric = isExistingIdOnlyOrBlank || EvcsStationNameResolver.isGenericStationName(existingCleanName)

        val resolvedName = when {
            !isExistingGeneric -> existing.name
            hereMatch.name.isNotBlank() && !EvcsStationNameResolver.isGenericStationName(hereMatch.name) ->
                StationNameSanitizer.sanitize(hereMatch.name)
            isExistingIdOnlyOrBlank && hereMatch.name.isNotBlank() ->
                StationNameSanitizer.sanitize(hereMatch.name)
            else -> existing.name
        }

        val resolvedAddress = existing.address.ifBlank { hereMatch.address }
        val resolvedLat = if (existing.latitude != 0.0 || existing.longitude != 0.0) existing.latitude else hereMatch.latitude
        val resolvedLon = if (existing.latitude != 0.0 || existing.longitude != 0.0) existing.longitude else hereMatch.longitude
        if (resolvedLat != 0.0 || resolvedLon != 0.0) {
            cacheStationCoordinates(existing.id, resolvedLat, resolvedLon)
        }

        val resolvedPowers = if (hereMatch.powers.isNotEmpty()) hereMatch.powers else existing.powers
        val resolvedAvailablePlugs = if (hereMatch.powers.isNotEmpty()) hereMatch.totalAvailablePlugs else existing.totalAvailablePlugs
        val resolvedTotalPlugs = if (hereMatch.powers.isNotEmpty()) hereMatch.totalPlugs else existing.totalPlugs
        val resolvedConnectors = if (resolvedPowers.isNotEmpty()) {
            resolvedPowers.joinToString(", ") { it.label }
        } else {
            existing.connectors.ifBlank { hereMatch.connectors }
        }
        val resolvedDepotStatus = if (!hereMatch.depotStatus.equals("Unknown", ignoreCase = true)) {
            hereMatch.depotStatus
        } else {
            existing.depotStatus
        }

        val preservedImages = existing.images.ifEmpty { existing.image?.let { listOf(it) } ?: emptyList() }
        val resolvedImages = preservedImages.ifEmpty { hereMatch.images }
        val resolvedImage = existing.image ?: resolvedImages.firstOrNull()

        return existing.copy(
            name = resolvedName,
            address = resolvedAddress,
            latitude = resolvedLat,
            longitude = resolvedLon,
            connectors = resolvedConnectors,
            depotStatus = resolvedDepotStatus,
            powers = resolvedPowers,
            totalAvailablePlugs = resolvedAvailablePlugs,
            totalPlugs = resolvedTotalPlugs,
            images = resolvedImages,
            image = resolvedImage,
            workingTimeDescription = existing.workingTimeDescription.ifBlank { hereMatch.workingTimeDescription.ifBlank { "24/7" } },
            summary = existing.summary.ifBlank { hereMatch.summary.ifBlank { "24/7" } }
        )
    }

    /**
     * Appends or updates a favorite station in the in-memory state and persistent cache,
     * then dispatches cloud sync via [EvcsApiClient.saveFavorites].
     * Rolls back in-memory state and persistent storage if cloud sync fails.
     */
    open suspend fun addFavoriteStation(station: Station): Result<Unit> = withContext(ioDispatcher) {
        if (firestoreFavoritesRepository != null) {
            return@withContext firestoreFavoritesRepository.addFavoriteStation(station)
        }
        val previousFavorites = _favoritesState.value
        val previousIds = _favoriteIdsState.value
        try {
            val current = previousFavorites.toMutableList()
            val existingIndex = current.indexOfFirst { it.id.equals(station.id, ignoreCase = true) }
            if (existingIndex >= 0) {
                current[existingIndex] = station
            } else {
                current.add(station)
            }
            _favoritesState.value = current
            _favoriteIdsState.value = current.map { it.id }.toSet()
            saveCachedFavorites(current)

            val rawFavorites = current.map { it.toFavoriteStationRaw() }
            val syncResult = apiClient.saveFavorites(rawFavorites)
            if (syncResult.isFailure) {
                _favoritesState.value = previousFavorites
                _favoriteIdsState.value = previousIds
                saveCachedFavorites(previousFavorites)
                return@withContext Result.failure(
                    syncResult.exceptionOrNull() ?: IOException("Failed to sync favorites to cloud")
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            _favoritesState.value = previousFavorites
            _favoriteIdsState.value = previousIds
            saveCachedFavorites(previousFavorites)
            Result.failure(e)
        }
    }

    /**
     * Persists newly resolved station photos for an existing favorite station into in-memory state,
     * local cache, and Firestore persistence (if configured). No-ops if [images] is empty or
     * [stationId] is not currently in Favorites.
     */
    open suspend fun updateFavoriteStationPhotos(
        stationId: String,
        images: List<String>
    ) = withContext(ioDispatcher) {
        if (stationId.isBlank() || images.isEmpty()) return@withContext

        val current = favoritesState.value.ifEmpty { getCachedFavorites() }
        val index = current.indexOfFirst { it.id.equals(stationId, ignoreCase = true) }
        if (index < 0) return@withContext

        val existing = current[index]
        if (existing.images == images && existing.image == images.firstOrNull()) return@withContext

        val updatedStation = existing.copy(
            images = images,
            image = existing.image ?: images.firstOrNull()
        )

        if (firestoreFavoritesRepository != null) {
            firestoreFavoritesRepository.updateEnrichedStations(listOf(updatedStation))
            return@withContext
        }

        val updatedList = current.toMutableList().apply {
            this[index] = updatedStation
        }
        _favoritesState.value = updatedList
        _favoriteIdsState.value = updatedList.map { it.id }.toSet()
        saveCachedFavorites(updatedList)
    }

    /**
     * Removes a station from the in-memory favorites state and persistent cache,
     * then dispatches cloud sync via [EvcsApiClient.saveFavorites].
     * Rolls back in-memory state and persistent storage if cloud sync fails.
     */
    open suspend fun removeFavoriteStation(locationId: String): Result<Unit> = withContext(ioDispatcher) {
        if (firestoreFavoritesRepository != null) {
            return@withContext firestoreFavoritesRepository.removeFavoriteStation(locationId)
        }
        val previousFavorites = _favoritesState.value
        val previousIds = _favoriteIdsState.value
        try {
            val current = previousFavorites.toMutableList()
            current.removeAll { it.id.equals(locationId, ignoreCase = true) }
            _favoritesState.value = current
            _favoriteIdsState.value = current.map { it.id }.toSet()
            saveCachedFavorites(current)

            val rawFavorites = current.map { it.toFavoriteStationRaw() }
            val syncResult = apiClient.saveFavorites(rawFavorites)
            if (syncResult.isFailure) {
                _favoritesState.value = previousFavorites
                _favoriteIdsState.value = previousIds
                saveCachedFavorites(previousFavorites)
                return@withContext Result.failure(
                    syncResult.exceptionOrNull() ?: IOException("Failed to sync favorites to cloud")
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            _favoritesState.value = previousFavorites
            _favoriteIdsState.value = previousIds
            saveCachedFavorites(previousFavorites)
            Result.failure(e)
        }
    }

    /**
     * Searches for nearby VinFast charging stations around the specified GPS coordinates,
     * updates the in-memory and persistent coordinate cache with any returned station positions,
     * and maps the raw search results to domain [Station] models with calculated distance.
     *
     * @param lat User's latitude
     * @param lon User's longitude
     * @return Result containing list of domain [Station] models.
     */
    open suspend fun searchNearbyVinFast(
        lat: Double,
        lon: Double
    ): Result<List<Station>> {
        if (isGlobalRateLimited()) {
            if (hereEvApiClient != null) {
                // Graceful degradation: bypass rate-limited EVCS and route to HERE fallback via singleFlight
                return singleFlight.execute("search_fallback_${"%.4f".format(Locale.US, lat)}_${"%.4f".format(Locale.US, lon)}") {
                    executeHereFallback(lat, lon)
                }
            }
            val repoBlocked = globalRateLimitedUntil.get()
            val apiBlocked = apiClient.globalRateLimitedUntil.get()
            val blockedUntil = maxOf(repoBlocked, apiBlocked)
            val remainingSeconds = ((blockedUntil - System.currentTimeMillis() + 999L) / 1000L).coerceAtLeast(1L)
            return Result.failure(
                RateLimitException(
                    retryAfterSeconds = remainingSeconds,
                    message = "Search nearby VinFast rate limited: Cooldown active for ${remainingSeconds}s"
                )
            )
        }
        return singleFlight.execute("search_${"%.4f".format(Locale.US, lat)}_${"%.4f".format(Locale.US, lon)}") {
            searchNearbyVinFastInternal(lat, lon)
        }
    }

    private suspend fun searchNearbyVinFastInternal(
        lat: Double,
        lon: Double
    ): Result<List<Station>> = withContext(ioDispatcher) {
        // 1. If circuit breaker is active or rate limited, immediately route to fallback
        if (hereEvApiClient != null && (isCircuitBreakerOpen() || isGlobalRateLimited())) {
            return@withContext executeHereFallback(lat, lon)
        }

        // 2. Attempt primary EVCS search
        val searchResult = apiClient.searchStations(latitude = lat, longitude = lon)
        if (searchResult.isFailure) {
            val error = searchResult.exceptionOrNull() ?: IOException("Failed to search nearby VinFast stations")
            if (error is CancellationException) throw error

            if (hereEvApiClient != null && isRecoverableSearchError(error)) {
                if (isWafBlockedError(error)) {
                    evcsWafBlockedUntil.set(System.currentTimeMillis() + WAF_COOLDOWN_MS)
                }
                return@withContext executeHereFallback(lat, lon)
            }
            return@withContext Result.failure(error)
        }

        // 3. On success, reset circuit breaker if it was previously set (Half-Open probe success)
        if (evcsWafBlockedUntil.get() > 0L) {
            evcsWafBlockedUntil.set(0L)
        }

        val rawStations = searchResult.getOrThrow()

        val vinFastStations = rawStations.filter { raw ->
            raw.evse?.trim()?.equals("VinFast", ignoreCase = true) == true
        }

        // Cache coordinates from search stations
        for (st in vinFastStations) {
            val key = st.effectiveLocationId.trim().lowercase()
            if (key.isNotEmpty() && (st.latitude != 0.0 || st.longitude != 0.0)) {
                val coords = Pair(st.latitude, st.longitude)
                coordinateCache[key] = coords
                val unPrefixed = key.removePrefix("c.")
                if (unPrefixed != key) {
                    coordinateCache[unPrefixed] = coords
                } else {
                    coordinateCache["c.$key"] = coords
                }
            }
        }
        saveCachedCoordinates()

        val fetchedAtMs = clockMs()
        val domainStations = vinFastStations.map { raw ->
            val domain = raw.toDomainStation(userLat = lat, userLon = lon)
            if (availabilityStore != null) {
                val candidate = StationAvailabilityAdapters.fromSearchStation(raw, fetchedAtMs = fetchedAtMs)
                publishAndProject(domain, candidate)
            } else {
                domain
            }
        }

        Result.success(domainStations)
    }

    private suspend fun executeHereFallback(lat: Double, lon: Double): Result<List<Station>> {
        val client = hereEvApiClient ?: return Result.failure(IOException("HERE EV API client unavailable"))
        val stations: List<Station> = if (availabilityStore != null) {
            val rawResult = client.fetchStationsRaw(
                latitude = lat,
                longitude = lon,
                radiusMeters = 10_000,
                maxResults = 50
            )
            if (rawResult.isFailure) {
                val error = rawResult.exceptionOrNull() ?: IOException("HERE EV API fallback failed")
                if (error is CancellationException) throw error
                return Result.failure(error)
            }
            val fetchedAtMs = clockMs()
            rawResult.getOrThrow().allStations.map { hereStation ->
                val domain = HereModelMapper.mapStationToDomain(hereStation, dcOnly = false)
                val candidate = StationAvailabilityAdapters.fromHereStation(
                    hereStation = hereStation,
                    dcOnly = false,
                    carOnly = true,
                    fetchedAtMs = fetchedAtMs
                )
                publishAndProject(domain, candidate)
            }
        } else {
            val fallbackResult = client.fetchNearbyStations(
                latitude = lat,
                longitude = lon,
                radiusMeters = 10_000,
                dcOnly = false,
                maxResults = 50
            )
            if (fallbackResult.isFailure) {
                val error = fallbackResult.exceptionOrNull() ?: IOException("HERE EV API fallback failed")
                if (error is CancellationException) throw error
                return Result.failure(error)
            }
            fallbackResult.getOrThrow()
        }

        // Attach distance and cache coordinates
        val enrichedStations = stations.map { st ->
            val cleanKey = st.id.trim().lowercase()
            if (cleanKey.isNotEmpty() && (st.latitude != 0.0 || st.longitude != 0.0)) {
                val coords = Pair(st.latitude, st.longitude)
                coordinateCache[cleanKey] = coords
                val unPrefixed = cleanKey.removePrefix("c.")
                if (unPrefixed != cleanKey) {
                    coordinateCache[unPrefixed] = coords
                } else {
                    coordinateCache["c.$cleanKey"] = coords
                }
            }
            if (st.distanceKm == null && st.latitude != 0.0 && st.longitude != 0.0) {
                st.copy(distanceKm = DistanceCalculator.calculateDistanceKm(lat, lon, st.latitude, st.longitude))
            } else {
                st
            }
        }
        saveCachedCoordinates()
        return Result.success(enrichedStations)
    }

    /**
     * Checks if an error represents a transient failure eligible for retry.
     */
    private fun isTransientFailure(throwable: Throwable): Boolean {
        if (throwable is RateLimitException) return false
        val msg = throwable.message.orEmpty()
        if (msg.contains("HTTP 400") ||
            msg.contains("HTTP 401") ||
            msg.contains("HTTP 403") ||
            msg.contains("HTTP 404") ||
            msg.contains("HTTP 429") ||
            msg.contains("1015")
        ) {
            return false
        }
        return throwable is IOException ||
                msg.contains("HTTP 5") ||
                msg.contains("timeout", ignoreCase = true)
    }

    /**
     * Checks whether global rate-limit cooldown is currently active.
     */
    fun isGlobalRateLimited(): Boolean {
        val repoBlocked = globalRateLimitedUntil.get()
        val apiBlocked = apiClient.globalRateLimitedUntil.get()
        val now = System.currentTimeMillis()
        return (repoBlocked > 0L && now < repoBlocked) || (apiBlocked > 0L && now < apiBlocked)
    }

    /**
     * Resets active global rate limit cooldown.
     */
    fun resetRateLimitCooldown() {
        globalRateLimitedUntil.set(0L)
        apiClient.resetRateLimitCooldown()
    }
}

/**
 * Transforms a raw search station [SearchStationRaw] directly to a domain [Station] model.
 */
fun SearchStationRaw.toDomainStation(
    userLat: Double? = null,
    userLon: Double? = null
): Station {
    val domainPowers = evsePowers.map { it.toDomainPowerPort() }
    val availablePlugs = domainPowers.sumOf { it.availablePlugs }
    val totalPlugs = domainPowers.sumOf { it.totalPlugs }
    val connectorsStr = domainPowers.joinToString(", ") { it.label }

    val dist = if (userLat != null && userLon != null && latitude != 0.0 && longitude != 0.0) {
        DistanceCalculator.calculateDistanceKm(userLat, userLon, latitude, longitude)
    } else {
        distance
    }

    val decodedImages = VinFastCdnUrlDecoder.decodeList(media)

    return Station(
        id = effectiveLocationId,
        name = StationNameSanitizer.sanitize(stationName),
        address = stationAddress.orEmpty(),
        latitude = latitude,
        longitude = longitude,
        summary = workingTimeDescription ?: "24/7",
        connectors = connectorsStr,
        depotStatus = depotStatus ?: "Normal",
        powers = domainPowers,
        totalAvailablePlugs = availablePlugs,
        totalPlugs = totalPlugs,
        images = decodedImages,
        image = decodedImages.firstOrNull(),
        isPublic = isPublic ?: true,
        isFreeParking = isFreeParking ?: true,
        workingTimeDescription = workingTimeDescription ?: "24/7",
        distanceKm = dist,
        evse = evse ?: "VinFast",
        serviceInfo = normalizeServiceInfo(serviceInfo)
    )
}

internal fun normalizeServiceInfo(raw: List<String>?): List<String> {
    return raw.orEmpty()
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .distinct()
}

/**
 * Transforms a domain [Station] to [FavoriteStationRaw] for cloud serialization.
 */
fun Station.toFavoriteStationRaw(): FavoriteStationRaw {
    return FavoriteStationRaw(
        locationId = id,
        name = StationNameSanitizer.sanitize(name),
        address = address,
        summary = summary.ifBlank { null },
        connectors = connectors.ifBlank { null },
        image = image
    )
}

/**
 * Typealias representing the repository per the Phase 05 specification.
 */
typealias FavoritesRepository = EvcsRepository

