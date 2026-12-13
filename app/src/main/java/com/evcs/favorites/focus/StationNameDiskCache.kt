package com.evcs.favorites.focus

import com.evcs.favorites.data.auth.SessionStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Serializable disk-cache entry storing a resolved EVCS station name and its cache timestamp.
 */
@Serializable
data class CachedStationNameEntry(
    val name: String,
    val cachedAtMs: Long
)

/**
 * Persistent, TTL-bounded, thread-safe disk cache for resolved EVCS station names,
 * backed by [SessionStorage] (`PlainSharedPrefsStorage` on Android, `InMemorySessionStorage` on JVM).
 */
class StationNameDiskCache(
    private val storage: SessionStorage,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val timeProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, CachedStationNameEntry>()

    init {
        synchronized(lock) {
            val raw = storage.getString(STORAGE_KEY)
            if (!raw.isNullOrBlank()) {
                val decoded = runCatching {
                    json.decodeFromString<Map<String, CachedStationNameEntry>>(raw)
                }.getOrNull()

                if (decoded != null) {
                    val now = timeProvider()
                    for ((rawKey, entry) in decoded) {
                        val key = normalizeLocationKey(rawKey)
                        val cleanName = entry.name.trim()
                        if (key.isNotBlank() &&
                            cleanName.isNotBlank() &&
                            !EvcsStationNameResolver.isGenericStationName(cleanName) &&
                            (now - entry.cachedAtMs) < ttlMs
                        ) {
                            entries[key] = entry.copy(name = cleanName)
                        }
                    }
                    evictOverflowLocked()
                } else {
                    entries.clear()
                }
            }
        }
    }

    /**
     * Returns the cached authentic station name for [locationId] if present and within [ttlMs],
     * or `null` otherwise. Expired entries are removed and persisted immediately.
     */
    fun get(locationId: String): String? = synchronized(lock) {
        val key = normalizeLocationKey(locationId)
        if (key.isBlank()) return@synchronized null

        val entry = entries[key] ?: return@synchronized null
        val now = timeProvider()
        if ((now - entry.cachedAtMs) >= ttlMs) {
            entries.remove(key)
            persistLocked()
            return@synchronized null
        }
        entry.name
    }

    /**
     * Persists an authentic station [name] for [locationId], ignoring blank or generic names.
     * Prunes expired entries and evicts oldest entries when exceeding [maxEntries].
     */
    fun put(locationId: String, name: String) {
        val key = normalizeLocationKey(locationId)
        val cleanName = name.trim()
        if (key.isBlank() || cleanName.isBlank() || EvcsStationNameResolver.isGenericStationName(cleanName)) {
            return
        }

        synchronized(lock) {
            val now = timeProvider()
            pruneExpiredLocked(now)
            entries.remove(key)
            if (maxEntries > 0) {
                while (entries.size >= maxEntries) {
                    val oldestKey = entries.entries.minByOrNull { it.value.cachedAtMs }?.key ?: break
                    entries.remove(oldestKey)
                }
                entries[key] = CachedStationNameEntry(name = cleanName, cachedAtMs = now)
            }
            persistLocked()
        }
    }

    /**
     * Clears all cached station name entries from memory and persistent storage.
     */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            storage.remove(STORAGE_KEY)
        }
    }

    private fun pruneExpiredLocked(now: Long): Boolean {
        val iterator = entries.entries.iterator()
        var removed = false
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if ((now - entry.value.cachedAtMs) >= ttlMs) {
                iterator.remove()
                removed = true
            }
        }
        return removed
    }

    private fun evictOverflowLocked() {
        if (maxEntries <= 0) {
            entries.clear()
            return
        }
        while (entries.size > maxEntries) {
            val oldestKey = entries.entries.minByOrNull { it.value.cachedAtMs }?.key ?: break
            entries.remove(oldestKey)
        }
    }

    private fun persistLocked() {
        runCatching {
            val payload = json.encodeToString(entries.toMap())
            storage.putString(STORAGE_KEY, payload)
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 14L * 24L * 60L * 60L * 1000L
        const val DEFAULT_MAX_ENTRIES = 1000
        const val STORAGE_KEY = "evcs_station_name_disk_cache_v1"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun normalizeLocationKey(locationId: String): String {
            return locationId.trim()
                .lowercase()
                .removePrefix("tram-sac-vinfast-")
                .removeSuffix(".html")
        }
    }
}
