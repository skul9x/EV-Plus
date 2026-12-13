package com.evcs.favorites.data.repository

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthService
import com.evcs.favorites.data.auth.SessionStorage
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.domain.model.AuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * Strategy for resolving conflicts when local favorites and cloud favorites diverge on login.
 */
enum class ConflictResolutionStrategy {
    /**
     * Union of all stations ($L \cup C$), preserving the earliest added_at timestamp.
     * Writes union to both local cache and Cloud Firestore.
     */
    MERGE,

    /**
     * Overwrites local cache with cloud data ($L \leftarrow C$).
     */
    PREFER_CLOUD,

    /**
     * Overwrites cloud document with local data ($C \leftarrow L$).
     */
    PREFER_LOCAL
}

/**
 * Result data class returned by login synchronization.
 */
data class FavoritesSyncResult(
    val branch: Int,
    val strategyApplied: ConflictResolutionStrategy? = null,
    val stations: List<Station> = emptyList()
)

/**
 * Local-First repository coordinating instant 0ms offline favorites caching
 * and Cloud Firestore synchronization under `/users/{userId}/userdata/favorites`.
 */
class FirestoreFavoritesRepository(
    private val remoteDataSource: FirestoreFavoritesDataSource,
    private val localStorage: SessionStorage? = null,
    private val authService: AuthService? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    coroutineScope: CoroutineScope? = null
) {
    private val scope = coroutineScope ?: CoroutineScope(SupervisorJob() + ioDispatcher)

    companion object {
        const val KEY_OFFLINE_FAVORITES = "evcs_offline_favorites_snapshot"
    }

    private val _favoritesState = MutableStateFlow<List<Station>>(emptyList())
    val favoritesState: StateFlow<List<Station>> = _favoritesState.asStateFlow()

    private val _favoriteIdsState = MutableStateFlow<Set<String>>(emptySet())
    val favoriteIdsState: StateFlow<Set<String>> = _favoriteIdsState.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    val currentUserId: String?
        get() = authService?.currentUser?.takeIf { !it.isAnonymous }?.uid

    private val stateMutex = Mutex()

    init {
        // Step 1: Asynchronously load cache off caller/main thread
        scope.launch(ioDispatcher) {
            stateMutex.withLock {
                val cached = getCachedFavorites()
                if (cached.isNotEmpty() && _favoritesState.value.isEmpty()) {
                    _favoritesState.value = cached
                    _favoriteIdsState.value = cached.map { it.id }.toSet()
                }
            }
        }

        // Step 2: Observe auth changes to automatically trigger login sync pipeline
        if (authService != null) {
            scope.launch {
                authService.authState.collect { authState ->
                    if (authState is AuthState.Authenticated && !authState.user.isAnonymous) {
                        syncOnLogin(authState.user.uid)
                    }
                }
            }
        }
    }

    /**
     * Retrieves cached favorites list from persistent storage, lazily normalizing legacy timestamps and summaries.
     */
    fun getCachedFavorites(): List<Station> {
        val rawJson = localStorage?.getString(KEY_OFFLINE_FAVORITES) ?: return emptyList()
        return try {
            EvcsApiClient.json.decodeFromString<List<Station>>(rawJson).map { station ->
                normalizeStationForPersistence(station, fallbackNow = 0L)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Saves a JSON snapshot of the favorites list to local storage.
     */
    fun saveCachedFavorites(stations: List<Station>) {
        try {
            val json = EvcsApiClient.json.encodeToString(stations)
            localStorage?.putString(KEY_OFFLINE_FAVORITES, json)
        } catch (e: Exception) {
            // Safe degrade
        }
    }

    /**
     * Clears local offline cache.
     */
    fun clearOfflineCache() {
        localStorage?.remove(KEY_OFFLINE_FAVORITES)
        _favoritesState.value = emptyList()
        _favoriteIdsState.value = emptySet()
    }

    /**
     * Executes the Login Sync Decision Matrix (adhering to thuattoan.txt and docs/BRIEF.md):
     * - Branch 1 ($L = \emptyset, C = \emptyset$): Stop, no action.
     * - Branch 2 ($L \neq \emptyset, C = \emptyset$): Auto-upload $L \rightarrow C$.
     * - Branch 3 ($L = \emptyset, C \neq \emptyset$): Auto-download $C \rightarrow L$.
     * - Branch 4 ($L \neq \emptyset, C \neq \emptyset$): Execute conflict resolution strategy.
     */
    suspend fun syncOnLogin(
        userId: String,
        strategy: ConflictResolutionStrategy = ConflictResolutionStrategy.MERGE
    ): Result<FavoritesSyncResult> = withContext(ioDispatcher) {
        stateMutex.withLock {
            _isSyncing.value = true
            try {
                val localFavorites = _favoritesState.value.ifEmpty { getCachedFavorites() }
                val localMap = localFavorites.associateBy { it.id }

                val cloudDocResult = remoteDataSource.getFavoritesDocument(userId)
                if (cloudDocResult.isFailure) {
                    _isSyncing.value = false
                    return@withLock Result.failure(cloudDocResult.exceptionOrNull()!!)
                }

                val cloudDoc = cloudDocResult.getOrNull()
                val cloudFavorites = parseFirestoreFavoritesDocument(cloudDoc, localMap)

                val now = System.currentTimeMillis() / 1000L
                val normalizedLocalFavorites = localFavorites.map { normalizeStationForPersistence(it, now) }
                val normalizedLocalMap = normalizedLocalFavorites.associateBy { it.id }

                when {
                    // Branch 1: L = ∅ and C = ∅
                    normalizedLocalFavorites.isEmpty() && cloudFavorites.isEmpty() -> {
                        _isSyncing.value = false
                        Result.success(FavoritesSyncResult(branch = 1, stations = emptyList()))
                    }

                    // Branch 2: L ≠ ∅ and C = ∅ -> Auto-Upload L -> C
                    normalizedLocalFavorites.isNotEmpty() && cloudFavorites.isEmpty() -> {
                        val uploadMap = normalizedLocalFavorites.associate { it.id to it.toFirestoreMap(now) }
                        remoteDataSource.saveAllFavorites(userId, uploadMap, now)
                        _isSyncing.value = false
                        Result.success(FavoritesSyncResult(branch = 2, stations = normalizedLocalFavorites))
                    }

                    // Branch 3: L = ∅ and C ≠ ∅ -> Auto-Download C -> L
                    normalizedLocalFavorites.isEmpty() && cloudFavorites.isNotEmpty() -> {
                        saveCachedFavorites(cloudFavorites)
                        _favoritesState.value = cloudFavorites
                        _favoriteIdsState.value = cloudFavorites.map { it.id }.toSet()
                        if (hasLegacyFavoritesFields(cloudDoc)) {
                            val migratedCloudMap = cloudFavorites.associate { it.id to it.toFirestoreMap(now) }
                            remoteDataSource.saveAllFavorites(userId, migratedCloudMap, now)
                        }
                        _isSyncing.value = false
                        Result.success(FavoritesSyncResult(branch = 3, stations = cloudFavorites))
                    }

                    // Branch 4: L ≠ ∅ and C ≠ ∅ -> Conflict resolution
                    else -> {
                        val resultStations = when (strategy) {
                            ConflictResolutionStrategy.MERGE -> {
                                val allIds = (normalizedLocalFavorites.map { it.id } + cloudFavorites.map { it.id }).distinct()
                                val cloudMap = cloudFavorites.associateBy { it.id }

                                val mergedList = allIds.map { id ->
                                    val l = normalizedLocalMap[id]
                                    val c = cloudMap[id]
                                    when {
                                        l != null && c != null -> mergeStationFields(
                                            primary = l,
                                            secondary = c,
                                            fallbackNow = now
                                        )
                                        l != null -> normalizeStationForPersistence(l, now)
                                        c != null -> normalizeStationForPersistence(c, now)
                                        else -> throw IllegalStateException("Unexpected null station")
                                    }
                                }

                                // Write merged union to local cache
                                saveCachedFavorites(mergedList)
                                _favoritesState.value = mergedList
                                _favoriteIdsState.value = mergedList.map { it.id }.toSet()

                                // Write merged union to Cloud Firestore if cloud has legacy fields or differs from merged metadata
                                val requiresCloudWriteBack = hasLegacyFavoritesFields(cloudDoc) ||
                                    mergedList.size != cloudFavorites.size ||
                                    mergedList.any { st ->
                                        val c = cloudMap[st.id]
                                        c == null || !hasEquivalentPersistedFields(st, c)
                                    }
                                if (requiresCloudWriteBack) {
                                    val mergedCloudMap = mergedList.associate { it.id to it.toFirestoreMap(now) }
                                    remoteDataSource.saveAllFavorites(userId, mergedCloudMap, now)
                                }

                                mergedList
                            }

                            ConflictResolutionStrategy.PREFER_CLOUD -> {
                                // Overwrite local cache with cloud data
                                saveCachedFavorites(cloudFavorites)
                                _favoritesState.value = cloudFavorites
                                _favoriteIdsState.value = cloudFavorites.map { it.id }.toSet()
                                cloudFavorites
                            }

                            ConflictResolutionStrategy.PREFER_LOCAL -> {
                                // Overwrite cloud document with local data
                                val localCloudMap = normalizedLocalFavorites.associate { it.id to it.toFirestoreMap(now) }
                                remoteDataSource.saveAllFavorites(userId, localCloudMap, now)
                                normalizedLocalFavorites
                            }
                        }

                        _isSyncing.value = false
                        Result.success(
                            FavoritesSyncResult(
                                branch = 4,
                                strategyApplied = strategy,
                                stations = resultStations
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                _isSyncing.value = false
                if (e is CancellationException) throw e
                Result.failure(e)
            }
        }
    }

    /**
     * Adds or updates a favorite station.
     * Performs optimistic local update for 0ms UI reactivity, followed by asynchronous cloud update if authenticated.
     */
    suspend fun addFavoriteStation(
        station: Station,
        userId: String? = currentUserId
    ): Result<Unit> = withContext(ioDispatcher) {
        stateMutex.withLock {
            val now = System.currentTimeMillis() / 1000L
            val normalizedInput = normalizeStationForPersistence(station, now)
            val updatedStation = normalizedInput.copy(addedAt = if (normalizedInput.addedAt > 0L) normalizedInput.addedAt else now)

            val current = _favoritesState.value.toMutableList()
            val index = current.indexOfFirst { it.id.equals(station.id, ignoreCase = true) }
            if (index >= 0) {
                current[index] = updatedStation
            } else {
                current.add(updatedStation)
            }

            // 1. Optimistic local-first update (0ms UI feedback)
            _favoritesState.value = current
            _favoriteIdsState.value = current.map { it.id }.toSet()
            saveCachedFavorites(current)

            // 2. Cloud update if authenticated
            val targetUserId = userId ?: currentUserId
            if (targetUserId != null) {
                try {
                    remoteDataSource.updateFavorite(
                        userId = targetUserId,
                        stationId = station.id,
                        stationData = updatedStation.toFirestoreMap(now),
                        updatedAt = now
                    )
                } catch (e: Exception) {
                    // In local-first architecture, retain local state offline
                }
            }

            Result.success(Unit)
        }
    }

    /**
     * Removes a favorite station by [stationId].
     * Performs optimistic local update for 0ms UI reactivity, followed by asynchronous cloud update if authenticated.
     */
    suspend fun removeFavoriteStation(
        stationId: String,
        userId: String? = currentUserId
    ): Result<Unit> = withContext(ioDispatcher) {
        stateMutex.withLock {
            val current = _favoritesState.value.toMutableList()
            current.removeAll { it.id.equals(stationId, ignoreCase = true) }

            // 1. Optimistic local-first update (0ms UI feedback)
            _favoritesState.value = current
            _favoriteIdsState.value = current.map { it.id }.toSet()
            saveCachedFavorites(current)

            // 2. Cloud update if authenticated
            val targetUserId = userId ?: currentUserId
            val now = System.currentTimeMillis() / 1000L
            if (targetUserId != null) {
                try {
                    remoteDataSource.deleteFavorite(
                        userId = targetUserId,
                        stationId = stationId,
                        updatedAt = now
                    )
                } catch (e: Exception) {
                    // In local-first architecture, retain local state offline
                }
            }

            Result.success(Unit)
        }
    }

    /**
     * Updates enriched favorite stations in-memory, local cache, and syncs to Firestore if authenticated.
     */
    suspend fun updateEnrichedStations(
        stations: List<Station>,
        userId: String? = currentUserId
    ): Result<Unit> = withContext(ioDispatcher) {
        stateMutex.withLock {
            val now = System.currentTimeMillis() / 1000L
            val current = _favoritesState.value.ifEmpty { getCachedFavorites() }.toMutableList()
            var modified = false
            for (st in stations) {
                val index = current.indexOfFirst { it.id.equals(st.id, ignoreCase = true) }
                if (index >= 0) {
                    val existing = current[index]
                    val updated = mergeStationFields(primary = st, secondary = existing, fallbackNow = now)
                    current[index] = updated
                    modified = true
                }
            }
            if (modified) {
                _favoritesState.value = current
                _favoriteIdsState.value = current.map { it.id }.toSet()
                saveCachedFavorites(current)

                val targetUserId = userId ?: currentUserId
                if (targetUserId != null) {
                    try {
                        for (st in current) {
                            if (stations.any { it.id.equals(st.id, ignoreCase = true) }) {
                                remoteDataSource.updateFavorite(
                                    userId = targetUserId,
                                    stationId = st.id,
                                    stationData = st.toFirestoreMap(now),
                                    updatedAt = now
                                )
                            }
                        }
                    } catch (e: Exception) {
                        // In local-first architecture, retain local state offline
                    }
                }
            }
            Result.success(Unit)
        }
    }

    private fun normalizeStationForPersistence(station: Station, fallbackNow: Long): Station {
        val normalizedAddedAt = normalizeTimestampSeconds(station.addedAt).let {
            if (it > 0L) it else fallbackNow
        }
        val (cleanSummary, cleanWorking) = normalizeOperatingSummary(
            rawSummary = station.summary,
            rawWorkingTime = station.workingTimeDescription
        )
        return station.copy(
            addedAt = normalizedAddedAt,
            summary = cleanSummary,
            workingTimeDescription = cleanWorking
        )
    }

    /**
     * Reconciles two representations of the same [Station] at field granularity, preserving
     * the earliest normalized `addedAt` and the richest non-default metadata from both sides.
     */
    private fun mergeStationFields(primary: Station, secondary: Station, fallbackNow: Long): Station {
        val pNorm = normalizeStationForPersistence(primary, fallbackNow = 0L)
        val sNorm = normalizeStationForPersistence(secondary, fallbackNow = 0L)

        val earliestAddedAt = minOf(
            if (pNorm.addedAt > 0L) pNorm.addedAt else Long.MAX_VALUE,
            if (sNorm.addedAt > 0L) sNorm.addedAt else Long.MAX_VALUE
        ).takeIf { it != Long.MAX_VALUE } ?: fallbackNow

        val resolvedName = pNorm.name.takeIf { it.isNotBlank() && !it.equals(pNorm.id, ignoreCase = true) }
            ?: sNorm.name.takeIf { it.isNotBlank() && !it.equals(sNorm.id, ignoreCase = true) }
            ?: pNorm.name.ifBlank { sNorm.name }.ifBlank { pNorm.id }

        val resolvedAddress = pNorm.address.takeIf { it.isNotBlank() } ?: sNorm.address

        val (resolvedLat, resolvedLon) = when {
            pNorm.latitude != 0.0 || pNorm.longitude != 0.0 -> pNorm.latitude to pNorm.longitude
            sNorm.latitude != 0.0 || sNorm.longitude != 0.0 -> sNorm.latitude to sNorm.longitude
            else -> 0.0 to 0.0
        }

        val (resolvedPowers, resolvedAvailable, resolvedTotal) = when {
            pNorm.powers.isNotEmpty() -> Triple(
                pNorm.powers,
                if (pNorm.totalPlugs > 0) pNorm.totalAvailablePlugs else pNorm.powers.sumOf { it.availablePlugs },
                if (pNorm.totalPlugs > 0) pNorm.totalPlugs else pNorm.powers.sumOf { it.totalPlugs }
            )
            sNorm.powers.isNotEmpty() -> Triple(
                sNorm.powers,
                if (sNorm.totalPlugs > 0) sNorm.totalAvailablePlugs else sNorm.powers.sumOf { it.availablePlugs },
                if (sNorm.totalPlugs > 0) sNorm.totalPlugs else sNorm.powers.sumOf { it.totalPlugs }
            )
            else -> Triple(
                emptyList(),
                maxOf(pNorm.totalAvailablePlugs, sNorm.totalAvailablePlugs),
                maxOf(pNorm.totalPlugs, sNorm.totalPlugs)
            )
        }

        val resolvedImages = when {
            pNorm.images.isNotEmpty() && sNorm.images.isNotEmpty() -> (pNorm.images + sNorm.images).distinct()
            pNorm.images.isNotEmpty() -> pNorm.images
            else -> sNorm.images
        }
        val resolvedImage = resolvedImages.firstOrNull() ?: pNorm.image ?: sNorm.image

        val resolvedConnectors = pNorm.connectors.takeIf { it.isNotBlank() }
            ?: sNorm.connectors.takeIf { it.isNotBlank() }
            ?: resolvedPowers.joinToString(", ") { it.label }

        val resolvedDepotStatus = pNorm.depotStatus.takeIf {
            it.isNotBlank() && !it.equals("Unknown", ignoreCase = true)
        } ?: sNorm.depotStatus.takeIf {
            it.isNotBlank() && !it.equals("Unknown", ignoreCase = true)
        } ?: "Unknown"

        val resolvedWorkingTime = pNorm.workingTimeDescription.takeIf {
            it.isNotBlank() && it != "24/7"
        } ?: sNorm.workingTimeDescription.takeIf {
            it.isNotBlank() && it != "24/7"
        } ?: "24/7"

        val resolvedSummary = pNorm.summary.takeIf {
            it.isNotBlank() && it != "24/7"
        } ?: sNorm.summary.takeIf {
            it.isNotBlank() && it != "24/7"
        } ?: resolvedWorkingTime

        val resolvedEvse = pNorm.evse.takeIf {
            it.isNotBlank() && !it.equals("VinFast", ignoreCase = true)
        } ?: sNorm.evse.takeIf {
            it.isNotBlank() && !it.equals("VinFast", ignoreCase = true)
        } ?: pNorm.evse.ifBlank { sNorm.evse }.ifBlank { "VinFast" }

        return pNorm.copy(
            name = resolvedName,
            address = resolvedAddress,
            latitude = resolvedLat,
            longitude = resolvedLon,
            summary = resolvedSummary,
            connectors = resolvedConnectors,
            depotStatus = resolvedDepotStatus,
            powers = resolvedPowers,
            totalAvailablePlugs = resolvedAvailable,
            totalPlugs = resolvedTotal,
            images = resolvedImages,
            image = resolvedImage,
            addedAt = earliestAddedAt,
            isPublic = pNorm.isPublic && sNorm.isPublic,
            isFreeParking = pNorm.isFreeParking && sNorm.isFreeParking,
            workingTimeDescription = resolvedWorkingTime,
            distanceKm = pNorm.distanceKm ?: sNorm.distanceKm,
            drivingMetrics = pNorm.drivingMetrics ?: sNorm.drivingMetrics,
            evse = resolvedEvse
        )
    }

    private fun hasEquivalentPersistedFields(a: Station, b: Station): Boolean {
        return a.addedAt == b.addedAt &&
            a.name == b.name &&
            a.address == b.address &&
            a.latitude == b.latitude &&
            a.longitude == b.longitude &&
            a.summary == b.summary &&
            a.connectors == b.connectors &&
            a.depotStatus == b.depotStatus &&
            a.powers == b.powers &&
            a.totalAvailablePlugs == b.totalAvailablePlugs &&
            a.totalPlugs == b.totalPlugs &&
            a.images == b.images &&
            a.isPublic == b.isPublic &&
            a.isFreeParking == b.isFreeParking &&
            a.workingTimeDescription == b.workingTimeDescription &&
            a.evse == b.evse
    }
}
