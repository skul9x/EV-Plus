package com.evcs.favorites.domain.availability

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Collections

/**
 * Thread-safe, bounded in-memory Single Source of Truth store for station availability snapshots.
 *
 * - Read path ([snapshots], [getSnapshot], [observeStation]) is strictly lock-free.
 * - Write path synchronizes exclusively around the internal access-ordered [LinkedHashMap]
 *   to perform deterministic arbitration and pinned-aware LRU eviction, then emits an immutable
 *   snapshot map to [_snapshots] (avoiding mutating a LinkedHashMap inside StateFlow CAS retries).
 */
class StationAvailabilityStore(
    private val arbitrator: StationAvailabilityArbitrator = StationAvailabilityArbitrator(),
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    init {
        require(maxEntries > 0) { "maxEntries must be greater than 0" }
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, StationAvailabilitySnapshot>(
        minOf(maxEntries, 64),
        0.75f,
        true
    )
    private val directPinnedIds = HashSet<String>()
    private val pinnedIdsByOwner = HashMap<String, Set<String>>()

    private val _snapshots = MutableStateFlow<Map<String, StationAvailabilitySnapshot>>(emptyMap())

    /**
     * Lock-free reactive stream of all currently cached canonical station snapshots.
     */
    val snapshots: StateFlow<Map<String, StationAvailabilitySnapshot>> = _snapshots.asStateFlow()

    /**
     * Returns the current snapshot for [stationId] (normalized via [canonicalStationId]),
     * or `null` if absent. Strictly lock-free.
     */
    fun getSnapshot(stationId: String): StationAvailabilitySnapshot? {
        if (stationId.isBlank()) return null
        val key = canonicalStationId(stationId)
        return _snapshots.value[key]
    }

    /**
     * Observes availability snapshots for [stationId] with [distinctUntilChanged]. Strictly lock-free.
     */
    fun observeStation(stationId: String): Flow<StationAvailabilitySnapshot?> {
        val key = canonicalStationId(stationId)
        return _snapshots
            .map { map -> if (key.isEmpty()) null else map[key] }
            .distinctUntilChanged()
    }

    /**
     * Arbitrates and publishes a single [snapshot].
     * Returns `true` if the store state changed, or `false` if rejected/unchanged.
     */
    fun publish(snapshot: StationAvailabilitySnapshot): Boolean {
        val normalized = normalizeWithClock(snapshot)
        if (normalized.canonicalId.isBlank()) return false

        synchronized(lock) {
            val changed = applyLocked(normalized)
            if (!changed) return false
            evictIfNeededLocked()
            _snapshots.value = immutableSnapshotLocked()
        }
        return true
    }

    /**
     * Arbitrates and publishes a batch of [snapshots] atomically under a single emission.
     * Returns the count of stations whose state changed.
     */
    fun publishAll(snapshots: Iterable<StationAvailabilitySnapshot>): Int {
        var changedCount = 0
        synchronized(lock) {
            for (snapshot in snapshots) {
                val normalized = normalizeWithClock(snapshot)
                if (normalized.canonicalId.isBlank()) continue
                if (applyLocked(normalized)) {
                    changedCount++
                }
            }
            if (changedCount == 0) return 0
            evictIfNeededLocked()
            _snapshots.value = immutableSnapshotLocked()
        }
        return changedCount
    }

    /**
     * Replaces the global direct pinned ID set (protected from LRU eviction).
     */
    fun pinStationIds(ids: Set<String>) {
        val normalizedIds = normalizeIdSet(ids)
        synchronized(lock) {
            directPinnedIds.clear()
            directPinnedIds.addAll(normalizedIds)
            if (evictIfNeededLocked()) {
                _snapshots.value = immutableSnapshotLocked()
            }
        }
    }

    /**
     * Replaces the pinned ID set for a named [owner] (e.g., `"favorites"`, `"detail"`).
     * Passing an empty set removes that owner's pins.
     */
    fun setPinnedIds(owner: String, ids: Set<String>) {
        val normalizedOwner = owner.trim()
        val normalizedIds = normalizeIdSet(ids)
        synchronized(lock) {
            if (normalizedIds.isEmpty()) {
                pinnedIdsByOwner.remove(normalizedOwner)
            } else {
                pinnedIdsByOwner[normalizedOwner] = normalizedIds
            }
            if (evictIfNeededLocked()) {
                _snapshots.value = immutableSnapshotLocked()
            }
        }
    }

    /**
     * Clears all stored snapshots (preserving owner pins unless cleared separately).
     */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            _snapshots.value = emptyMap()
        }
    }

    private fun normalizeWithClock(snapshot: StationAvailabilitySnapshot): StationAvailabilitySnapshot {
        val stamped = if (snapshot.fetchedAtMs <= 0L) {
            snapshot.copy(fetchedAtMs = clockMs())
        } else {
            snapshot
        }
        return stamped.normalized()
    }

    private fun applyLocked(incoming: StationAvailabilitySnapshot): Boolean {
        val key = incoming.canonicalId
        val current = entries[key]
        val winning = arbitrator.resolve(current, incoming) ?: return false
        if (winning == current) {
            return false
        }
        entries[key] = winning
        return true
    }

    private fun evictIfNeededLocked(): Boolean {
        if (entries.size <= maxEntries) return false

        val pinned = HashSet<String>(directPinnedIds)
        for (ownerSet in pinnedIdsByOwner.values) {
            pinned.addAll(ownerSet)
        }

        var evicted = false
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in pinned) {
                iterator.remove()
                evicted = true
            }
        }
        return evicted
    }

    private fun immutableSnapshotLocked(): Map<String, StationAvailabilitySnapshot> {
        return if (entries.isEmpty()) {
            emptyMap()
        } else {
            Collections.unmodifiableMap(LinkedHashMap(entries))
        }
    }

    private fun normalizeIdSet(ids: Set<String>): Set<String> {
        if (ids.isEmpty()) return emptySet()
        val result = HashSet<String>(ids.size)
        for (id in ids) {
            val norm = canonicalStationId(id)
            if (norm.isNotEmpty()) result.add(norm)
        }
        return result
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
    }
}
