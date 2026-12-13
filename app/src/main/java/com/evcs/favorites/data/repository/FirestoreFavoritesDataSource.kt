package com.evcs.favorites.data.repository

import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Interface contract for remote Firestore favorites persistence.
 * Target document: `/users/{userId}/userdata/favorites`.
 * Aggregates favorites into a single document to optimize for Free Tier quotas (1 read on load, 1 write on sync).
 */
interface FirestoreFavoritesDataSource {
    /**
     * Reads the aggregated favorites document for [userId].
     * Returns null if the document does not exist ($C = \emptyset$).
     */
    suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?>

    /**
     * Overwrites or creates the favorites document with full [favoritesMap] and [updatedAt] timestamp.
     */
    suspend fun saveAllFavorites(
        userId: String,
        favoritesMap: Map<String, Any>,
        updatedAt: Long
    ): Result<Unit>

    /**
     * Overwrites or creates the favorites document with full [favoritesMap], [updatedAt] timestamp,
     * and optional [deletedMap] tombstones.
     */
    suspend fun saveAllFavorites(
        userId: String,
        favoritesMap: Map<String, Any>,
        updatedAt: Long,
        deletedMap: Map<String, Long>
    ): Result<Unit> = saveAllFavorites(userId, favoritesMap, updatedAt)

    /**
     * Atomically adds or updates a single favorite station entry under `favorites.<stationId>`.
     * Uses [FieldPath] or SetOptions.merge() to prevent dot splitting in station IDs like `C.BNI0012`.
     */
    suspend fun updateFavorite(userId: String, stationId: String, stationData: Any, updatedAt: Long): Result<Unit>

    /**
     * Atomically deletes a single favorite station entry under `favorites.<stationId>`.
     * Uses [FieldPath.of("favorites", stationId)] and [FieldValue.delete()].
     */
    suspend fun deleteFavorite(userId: String, stationId: String, updatedAt: Long): Result<Unit>

    companion object {
        fun create(
            firestoreProvider: () -> FirebaseFirestore = { FirebaseFirestore.getInstance() },
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        ): FirestoreFavoritesDataSource = DefaultFirestoreFavoritesDataSource(firestoreProvider, ioDispatcher)
    }
}

/**
 * Production implementation of [FirestoreFavoritesDataSource] utilizing Firebase Cloud Firestore SDK.
 */
class DefaultFirestoreFavoritesDataSource(
    private val firestoreProvider: () -> FirebaseFirestore = { FirebaseFirestore.getInstance() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : FirestoreFavoritesDataSource {

    constructor(firestore: FirebaseFirestore, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(
        firestoreProvider = { firestore },
        ioDispatcher = ioDispatcher
    )

    private fun getFavoritesDocumentRef(userId: String) = firestoreProvider()
        .collection("users").document(userId)
        .collection("userdata").document("favorites")

    override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> = withContext(ioDispatcher) {
        try {
            val snapshot = getFavoritesDocumentRef(userId).get().await()
            if (!snapshot.exists()) {
                Result.success(null)
            } else {
                Result.success(snapshot.data)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }

    override suspend fun saveAllFavorites(
        userId: String,
        favoritesMap: Map<String, Any>,
        updatedAt: Long
    ): Result<Unit> = saveAllFavorites(userId, favoritesMap, updatedAt, emptyMap())

    override suspend fun saveAllFavorites(
        userId: String,
        favoritesMap: Map<String, Any>,
        updatedAt: Long,
        deletedMap: Map<String, Long>
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val payload = mutableMapOf<String, Any>(
                "favorites" to favoritesMap,
                "updated_at" to updatedAt
            )
            if (deletedMap.isNotEmpty()) {
                payload["deleted"] = deletedMap
            }
            getFavoritesDocumentRef(userId).set(payload).await()
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }

    override suspend fun updateFavorite(
        userId: String,
        stationId: String,
        stationData: Any,
        updatedAt: Long
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            // SetOptions.merge() merges nested maps without destroying other keys and creates doc if missing
            val payload = mapOf(
                "favorites" to mapOf(stationId to stationData),
                "updated_at" to updatedAt
            )
            getFavoritesDocumentRef(userId).set(payload, SetOptions.merge()).await()
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }

    override suspend fun deleteFavorite(
        userId: String,
        stationId: String,
        updatedAt: Long
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            // FieldPath.of("favorites", stationId) safely targets station ID with dots (e.g. C.BNI0012)
            getFavoritesDocumentRef(userId).update(
                FieldPath.of("favorites", stationId), FieldValue.delete(),
                FieldPath.of("updated_at"), updatedAt
            ).await()
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }
}

/**
 * In-memory implementation of [FirestoreFavoritesDataSource] for JVM testing and preview environments.
 */
class FakeFirestoreFavoritesDataSource(
    initialDocuments: Map<String, Map<String, Any>> = emptyMap()
) : FirestoreFavoritesDataSource {

    private val documents = mutableMapOf<String, MutableMap<String, Any>>()

    init {
        initialDocuments.forEach { (userId, data) ->
            documents[userId] = deepCopyMap(data)
        }
    }

    override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> {
        val doc = documents[userId]
        return Result.success(doc?.let { deepCopyMap(it) })
    }

    override suspend fun saveAllFavorites(
        userId: String,
        favoritesMap: Map<String, Any>,
        updatedAt: Long
    ): Result<Unit> = saveAllFavorites(userId, favoritesMap, updatedAt, emptyMap())

    override suspend fun saveAllFavorites(
        userId: String,
        favoritesMap: Map<String, Any>,
        updatedAt: Long,
        deletedMap: Map<String, Long>
    ): Result<Unit> {
        val doc = documents.getOrPut(userId) { mutableMapOf() }
        doc["favorites"] = favoritesMap.toMutableMap()
        doc["updated_at"] = updatedAt
        if (deletedMap.isNotEmpty()) {
            doc["deleted"] = deletedMap.toMutableMap()
        } else {
            doc.remove("deleted")
        }
        return Result.success(Unit)
    }

    override suspend fun updateFavorite(
        userId: String,
        stationId: String,
        stationData: Any,
        updatedAt: Long
    ): Result<Unit> {
        val doc = documents.getOrPut(userId) { mutableMapOf() }
        @Suppress("UNCHECKED_CAST")
        val favs = (doc["favorites"] as? MutableMap<String, Any>) ?: mutableMapOf<String, Any>().also {
            doc["favorites"] = it
        }
        favs[stationId] = stationData
        doc["updated_at"] = updatedAt
        return Result.success(Unit)
    }

    override suspend fun deleteFavorite(
        userId: String,
        stationId: String,
        updatedAt: Long
    ): Result<Unit> {
        val doc = documents[userId] ?: return Result.success(Unit)
        @Suppress("UNCHECKED_CAST")
        val favs = doc["favorites"] as? MutableMap<String, Any>
        favs?.remove(stationId)
        doc["updated_at"] = updatedAt
        return Result.success(Unit)
    }

    fun getRawDocument(userId: String): Map<String, Any>? = documents[userId]?.let { deepCopyMap(it) }

    @Suppress("UNCHECKED_CAST")
    private fun deepCopyMap(map: Map<String, Any>): MutableMap<String, Any> {
        val copy = mutableMapOf<String, Any>()
        for ((k, v) in map) {
            copy[k] = when (v) {
                is Map<*, *> -> deepCopyMap(v as Map<String, Any>)
                is List<*> -> v.toMutableList()
                else -> v
            }
        }
        return copy
    }
}

private const val MILLIS_THRESHOLD_SECONDS = 10_000_000_000L

/**
 * Normalizes a Unix timestamp to seconds. Legacy records emitted in milliseconds
 * (exceeding [MILLIS_THRESHOLD_SECONDS]) are safely converted to seconds.
 */
internal fun normalizeTimestampSeconds(rawTimestamp: Long): Long {
    if (rawTimestamp <= 0L) return 0L
    return if (rawTimestamp > MILLIS_THRESHOLD_SECONDS) rawTimestamp / 1000L else rawTimestamp
}

/**
 * Detects legacy volatile availability strings previously written into `summary`
 * (e.g. `"Trống 3/4 cổng sạc DC"`, `"Không có súng sạc DC"`).
 */
internal fun isVolatileAvailabilitySummary(value: String?): Boolean {
    val trimmed = value?.trim().orEmpty()
    if (trimmed.isEmpty()) return false
    return (trimmed.startsWith("Trống ", ignoreCase = true) && trimmed.contains("cổng", ignoreCase = true)) ||
        trimmed.startsWith("Không có súng sạc", ignoreCase = true)
}

/**
 * Normalizes `summary` and `workingTimeDescription` into coherent operating-hours metadata,
 * degrading legacy volatile slot-count summaries to `"24/7"` when `working_time` is absent.
 */
internal fun normalizeOperatingSummary(
    rawSummary: String?,
    rawWorkingTime: String?
): Pair<String, String> {
    val cleanWorking = rawWorkingTime?.trim()?.takeIf { it.isNotEmpty() && !isVolatileAvailabilitySummary(it) }
    val cleanSummary = rawSummary?.trim()?.takeIf { it.isNotEmpty() && !isVolatileAvailabilitySummary(it) }
    val resolvedSummary = cleanSummary ?: cleanWorking ?: "24/7"
    val resolvedWorking = cleanWorking ?: resolvedSummary.ifBlank { "24/7" }
    return resolvedSummary to resolvedWorking
}

/**
 * Returns true if the raw Firestore document contains unmigrated legacy entries
 * (scalar timestamps, millisecond `added_at`, missing `is_public`, or volatile `summary`).
 */
internal fun hasLegacyFavoritesFields(documentData: Map<String, Any>?): Boolean {
    if (documentData == null) return false
    @Suppress("UNCHECKED_CAST")
    val rawFavorites = documentData["favorites"] as? Map<String, Any> ?: return false
    return rawFavorites.values.any { value ->
        when (value) {
            is Number -> true
            is Map<*, *> -> {
                val rawAddedAt = (value["added_at"] as? Number)?.toLong() ?: 0L
                val rawSummary = value["summary"] as? String
                rawAddedAt > MILLIS_THRESHOLD_SECONDS ||
                    !value.containsKey("is_public") ||
                    isVolatileAvailabilitySummary(rawSummary)
            }
            else -> false
        }
    }
}

/**
 * Converts a domain [Station] to a map suitable for Cloud Firestore storage.
 */
fun Station.toFirestoreMap(fallbackTimestamp: Long = System.currentTimeMillis() / 1000L): Map<String, Any> {
    val normalizedAddedAt = normalizeTimestampSeconds(addedAt)
    val normalizedFallback = normalizeTimestampSeconds(fallbackTimestamp).takeIf { it > 0L }
        ?: (System.currentTimeMillis() / 1000L)
    val timestamp = if (normalizedAddedAt > 0L) normalizedAddedAt else normalizedFallback
    val (cleanSummary, cleanWorkingTime) = normalizeOperatingSummary(summary, workingTimeDescription)
    return mapOf(
        "added_at" to timestamp,
        "name" to name,
        "address" to address,
        "lat" to latitude,
        "lon" to longitude,
        "summary" to cleanSummary,
        "connectors" to connectors,
        "images" to images,
        "total_plugs" to totalPlugs,
        "total_available_plugs" to totalAvailablePlugs,
        "depot_status" to depotStatus,
        "is_public" to isPublic,
        "is_free_parking" to isFreeParking,
        "working_time" to cleanWorkingTime,
        "evse" to evse,
        "powers" to powers.map { power ->
            mapOf(
                "type_watts" to power.typeWatts,
                "label" to power.label,
                "available_plugs" to power.availablePlugs,
                "total_plugs" to power.totalPlugs,
                "display_string" to power.displayString
            )
        }
    )
}

/**
 * Parses deletion tombstones (`deleted` map of `stationId -> deletedAtEpochSeconds`)
 * from a raw Firestore favorites document.
 */
fun parseDeletedTombstones(documentData: Map<String, Any>?): Map<String, Long> {
    if (documentData == null) return emptyMap()
    val rawDeleted = documentData["deleted"] as? Map<*, *> ?: return emptyMap()
    val result = mutableMapOf<String, Long>()
    for ((key, value) in rawDeleted) {
        val stationId = key as? String ?: continue
        val rawTs = (value as? Number)?.toLong() ?: continue
        val normalized = normalizeTimestampSeconds(rawTs)
        if (normalized > 0L) {
            result[stationId] = normalized
        }
    }
    return result
}

/**
 * Parses the raw Firestore document data into a list of [Station]s.
 * Supports dual parsing:
 * - Map: rich station metadata.
 * - Number: scalar timestamp with fallback to [localCacheFallback] for metadata enrichment.
 */
fun parseFirestoreFavoritesDocument(
    documentData: Map<String, Any>?,
    localCacheFallback: Map<String, Station> = emptyMap()
): List<Station> {
    if (documentData == null) return emptyList()
    @Suppress("UNCHECKED_CAST")
    val rawFavorites = documentData["favorites"] as? Map<String, Any> ?: return emptyList()

    return rawFavorites.mapNotNull { (stationId, value) ->
        when (value) {
            is Map<*, *> -> {
                val addedAt = normalizeTimestampSeconds((value["added_at"] as? Number)?.toLong() ?: 0L)
                val name = value["name"] as? String ?: stationId
                val address = value["address"] as? String ?: ""
                val lat = (value["lat"] as? Number)?.toDouble()
                    ?: (value["latitude"] as? Number)?.toDouble() ?: 0.0
                val lon = (value["lon"] as? Number)?.toDouble()
                    ?: (value["longitude"] as? Number)?.toDouble() ?: 0.0
                val (summary, workingTime) = normalizeOperatingSummary(
                    rawSummary = value["summary"] as? String,
                    rawWorkingTime = value["working_time"] as? String
                )
                val connectors = value["connectors"] as? String ?: ""
                val images = (value["images"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()

                val depotStatus = value["depot_status"] as? String ?: "Normal"
                val isPublic = value["is_public"] as? Boolean ?: true
                val isFreeParking = value["is_free_parking"] as? Boolean ?: true
                val evse = value["evse"] as? String ?: "VinFast"

                val rawPowers = value["powers"] as? List<*>
                val powers = if (rawPowers != null) {
                    rawPowers.mapNotNull { p ->
                        if (p is Map<*, *>) {
                            PowerPort(
                                typeWatts = (p["type_watts"] as? Number)?.toLong() ?: 0L,
                                label = p["label"] as? String ?: "",
                                availablePlugs = (p["available_plugs"] as? Number)?.toInt() ?: 0,
                                totalPlugs = (p["total_plugs"] as? Number)?.toInt() ?: 0,
                                displayString = p["display_string"] as? String ?: ""
                            )
                        } else null
                    }
                } else {
                    EvcsRepository.parseConnectorsToPowers(connectors)
                }

                val totalPlugs = (value["total_plugs"] as? Number)?.toInt()
                    ?: powers.sumOf { it.totalPlugs }
                val totalAvailablePlugs = (value["total_available_plugs"] as? Number)?.toInt()
                    ?: powers.sumOf { it.availablePlugs }

                Station(
                    id = stationId,
                    name = name,
                    address = address,
                    latitude = lat,
                    longitude = lon,
                    summary = summary,
                    connectors = connectors,
                    depotStatus = depotStatus,
                    powers = powers,
                    totalAvailablePlugs = totalAvailablePlugs,
                    totalPlugs = totalPlugs,
                    images = images,
                    image = images.firstOrNull(),
                    addedAt = addedAt,
                    isPublic = isPublic,
                    isFreeParking = isFreeParking,
                    workingTimeDescription = workingTime,
                    evse = evse
                )
            }
            is Number -> {
                val addedAt = normalizeTimestampSeconds(value.toLong())
                val cached = localCacheFallback[stationId]
                if (cached != null) {
                    val (cleanSummary, cleanWorking) = normalizeOperatingSummary(cached.summary, cached.workingTimeDescription)
                    cached.copy(
                        addedAt = addedAt,
                        summary = cleanSummary,
                        workingTimeDescription = cleanWorking
                    )
                } else {
                    Station(
                        id = stationId,
                        name = stationId,
                        address = "",
                        latitude = 0.0,
                        longitude = 0.0,
                        summary = "24/7",
                        connectors = "",
                        depotStatus = "Unknown",
                        addedAt = addedAt
                    )
                }
            }
            else -> null
        }
    }
}
