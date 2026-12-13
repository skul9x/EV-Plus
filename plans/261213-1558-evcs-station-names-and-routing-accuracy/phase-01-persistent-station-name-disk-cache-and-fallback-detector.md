# Phase 01: Persistent Station Name Disk Cache, Fallback Detector & Bounded Concurrency
Status: ✅ Completed
Dependencies: None

## Objective
Introduce a persistent, TTL-bounded, JVM-testable disk cache (`StationNameDiskCache`) for resolved EVCS station names; add accurate HERE address-fallback detection (`needsEvcsNameEnrichment`) to `EvcsStationNameResolver`; enforce `Semaphore(4)` bounded concurrency with `CancellationException` safety in `resolveStationNamesBatch`; and wire disk cache storage into `DefaultAppContainer`.

## Scope
1. **Persistent Disk Cache (`StationNameDiskCache.kt`)**:
   - Create `StationNameDiskCache` backed by `com.evcs.favorites.data.auth.SessionStorage` (`PlainSharedPrefsStorage` on Android, `InMemorySessionStorage` in JVM tests).
   - Persist a JSON-serialized map under key `"evcs_station_name_disk_cache_v1"` mapping normalized lowercase `locationId` (stripped of `"tram-sac-vinfast-"` prefix and `".html"` suffix) to `CachedStationNameEntry(name, cachedAtMs)`.
   - Enforce 14-day TTL (`14L * 24L * 60L * 60L * 1000L`), `maxEntries = 1000` with oldest-entry eviction (`cachedAtMs`), injectable `timeProvider`, thread safety via `synchronized(lock)`, generic/blank name rejection, and malformed JSON recovery.
2. **Fallback Detector, Disk Cache Integration & Bounded Concurrency (`EvcsStationNameResolver.kt`)**:
   - Append optional `diskCache: StationNameDiskCache? = null` to `EvcsStationNameResolver` constructor.
   - Add pure companion helper `needsEvcsNameEnrichment(station: Station): Boolean` detecting generic names and `HereModelMapper` address-fallback names (`"VinFast - <address>"` or exact/normalized address duplicates).
   - Update `resolveStationSync(station)` to check `needsEvcsNameEnrichment(station)` BEFORE caching a station's name as authentic, and hydrate from `diskCache` in `0ms` when `needsEvcsNameEnrichment` is `true`.
   - Update `resolveStationNameFromHtml(...)` to consult `diskCache` after RAM `htmlTitleCache` (when `!bypassCache`) and persist newly extracted authentic titles to both RAM and disk caches.
   - Update `resolveStationNamesBatch(stations)` to throttle concurrent HTML fetches with `Semaphore(4)` (`MAX_CONCURRENT_HTML_FETCHES = 4`), skip unnecessary network calls when RAM/disk cache hits or `!needsEvcsNameEnrichment(station)`, enforce `ensureActive()`, isolate per-item exceptions, and rethrow `CancellationException`.
3. **DI Wiring (`AppContainer.kt`)**:
   - Instantiate `StationNameDiskCache` in `DefaultAppContainer.evcsStationNameResolver` using `PlainSharedPrefsStorage.getInstance(context, "evcs_station_name_cache")` (or `InMemorySessionStorage()` when `context == null`).
4. **Comprehensive Test Suite**:
   - Create `app/src/test/java/com/evcs/favorites/focus/StationNameDiskCacheAndResolverTest.kt`.

## Requirements
### Functional
- [x] **Disk Cache Persistence:** Resolved EVCS station names survive across `StationNameDiskCache` / `EvcsStationNameResolver` instances sharing the same `SessionStorage`, with normalized keys (`C.BNI13294` == `tram-sac-vinfast-c.bni13294.html`).
- [x] **TTL & Bounded Eviction:** Entries older than `ttlMs` (default 14 days) expire cleanly on read/write; inserting beyond `maxEntries` evicts oldest `cachedAtMs` entries; corrupted JSON resets safely to an empty cache.
- [x] **Generic/Fallback Guard:** `StationNameDiskCache` refuses blank or `EvcsStationNameResolver.isGenericStationName` values; `resolveStationSync` never caches `"VinFast - <address>"` HERE fallback names as authentic EVCS titles.
- [x] **HERE Address-Fallback Detection:** `needsEvcsNameEnrichment(station)` returns `true` for generic names (`"Trạm sạc VinFast"`, `"VinFast"`) and HERE fallback titles (`"VinFast - Phố Đỉnh, Huyện Quế Võ, VNM"` with address `"Phố Đỉnh, Huyện Quế Võ, VNM"`), and returns `false` for authentic EVCS titles (`"Trạm sạc Phú Quý"`), blank IDs, and `here_*` IDs.
- [x] **0ms Disk Cache Hit on HTML Resolver:** When `htmlTitleCache` (RAM) is cold but `diskCache` has a valid entry, `resolveStationNameFromHtml(..., bypassCache = false)` returns the cached name without issuing any HTTP request; `bypassCache = true` forces a fresh network fetch and updates both caches.
- [x] **Bounded Batch Concurrency:** `resolveStationNamesBatch` executes at most `4` concurrent HTML fetches (`Semaphore(4)`), skips stations already having authentic names or cache hits, isolates single-station HTTP failures, and propagates `CancellationException`.

### Non-Functional
- [x] **100% Constructor Compatibility:** Adding `diskCache: StationNameDiskCache? = null` at the end of `EvcsStationNameResolver`'s primary constructor preserves all existing callers and test mocks.
- [x] **Pure JVM Testability:** `StationNameDiskCache` depends only on `SessionStorage` and `kotlinx.serialization.json.Json` (zero Android `Context` required).
- [x] **Strict Phase Scope:** Do NOT modify `NearbyViewModel`, `EvcsApiClient`, `HereEvApiClient`, or `data/routing/*` in Phase 01.

## How to Implement
1. **Create `app/src/main/java/com/evcs/favorites/focus/StationNameDiskCache.kt`**:
   - Define:
     ```kotlin
     @Serializable
     data class CachedStationNameEntry(
         val name: String,
         val cachedAtMs: Long
     )
     ```
   - Constructor:
     ```kotlin
     class StationNameDiskCache(
         private val storage: SessionStorage,
         private val ttlMs: Long = DEFAULT_TTL_MS,
         private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
         private val timeProvider: () -> Long = { System.currentTimeMillis() }
     )
     ```
     with `DEFAULT_TTL_MS = 14L * 24L * 60L * 60L * 1000L`, `DEFAULT_MAX_ENTRIES = 1000`, `STORAGE_KEY = "evcs_station_name_disk_cache_v1"`.
   - Normalize keys via `normalizeLocationKey(locationId: String): String = locationId.trim().lowercase().removePrefix("tram-sac-vinfast-").removeSuffix(".html")`.
   - Hydrate `LinkedHashMap<String, CachedStationNameEntry>` in `init` by decoding `storage.getString(STORAGE_KEY)` inside `runCatching` (falling back to empty map on `Exception` or corrupted JSON) and pruning expired entries where `(now - entry.cachedAtMs) >= ttlMs`.
   - Implement `get(locationId: String): String?` (thread-safe `synchronized(lock)`, removes expired entry and persists if expired) and `put(locationId: String, name: String)` (ignores blank or `EvcsStationNameResolver.isGenericStationName(name)`, prunes expired entries, evicts oldest `cachedAtMs` entries while `entries.size >= maxEntries`, inserts new entry, and writes JSON string to `storage.putString(STORAGE_KEY, ...)`).
   - Add `clear()` for deterministic test/maintenance cleanup.
2. **Update `app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt`**:
   - Add `private val diskCache: StationNameDiskCache? = null` at the end of `EvcsStationNameResolver`'s primary constructor.
   - In `companion object`:
     - Add `const val MAX_CONCURRENT_HTML_FETCHES = 4` and `const val BATCH_RESOLVE_TIMEOUT_MS = 5000L`.
     - Add:
       ```kotlin
       fun needsEvcsNameEnrichment(station: Station): Boolean {
           val cleanId = station.id.trim()
           if (cleanId.isBlank() || cleanId.startsWith("here_", ignoreCase = true)) {
               return false
           }
           val rawName = station.name.trim()
           if (isGenericStationName(rawName)) {
               return true
           }
           val addr = station.address.trim()
           if (addr.isNotBlank()) {
               val fallback = formatFallbackAddress(addr).trim()
               if (rawName.equals(fallback, ignoreCase = true) || rawName.equals(addr, ignoreCase = true)) {
                   return true
               }
               val cleanWithoutPrefix = StationNameSanitizer.sanitize(rawName).trim()
               if (cleanWithoutPrefix.isNotBlank() &&
                   (cleanWithoutPrefix.equals(addr, ignoreCase = true) ||
                       addr.startsWith(cleanWithoutPrefix, ignoreCase = true))
               ) {
                   return true
               }
           }
           return false
       }
       ```
   - Update `resolveStationSync(station: Station)`:
     - If `!needsEvcsNameEnrichment(station)`: cache authentic name in RAM (`cacheStation(station)`) and `diskCache?.put(station.id, clean)`, then return `station.copy(name = clean)`.
     - Otherwise check RAM cache (`resolveFromCache(...)` / `htmlTitleCache`) then `diskCache?.get(station.id)`; if found, return `station.copy(name = cached)`, else return `station`.
   - Update `resolveStationNameFromHtml(...)`:
     - After RAM `htmlTitleCache` check and before making an HTTP request, if `!bypassCache`, check `diskCache?.get(cleanLocationId)`; on hit, populate `htmlTitleCache[cleanLocationId]` and return `diskHit`.
     - After computing non-blank `cleanedName`, store in both `htmlTitleCache` and `diskCache?.put(cleanLocationId, cleanedName)`.
   - Update `resolveStationNamesBatch(stations: List<Station>)`:
     - Use `val semaphore = Semaphore(MAX_CONCURRENT_HTML_FETCHES)` inside `withTimeoutOrNull(BATCH_RESOLVE_TIMEOUT_MS)` (falling back to best-effort partial results or original stations if the batch times out — or wrap each `async` safely so completed stations are preserved). Specifically, wrap the `coroutineScope` with `val semaphore = Semaphore(MAX_CONCURRENT_HTML_FETCHES)`:
       - If `!needsEvcsNameEnrichment(station)`, call `resolveStationSync(station)` immediately without acquiring a semaphore permit.
       - Check RAM/disk cache first (`resolveStationSync(station)`); if already enriched (`!needsEvcsNameEnrichment(synced)`), return `synced` immediately.
       - Otherwise `semaphore.withPermit { ensureActive(); try { ... resolveStationNameFromHtml(...) } catch (e: CancellationException) { throw e } catch (_: Exception) { station } }`.
3. **Update `app/src/main/java/com/evcs/favorites/di/AppContainer.kt`**:
   - In `DefaultAppContainer.evcsStationNameResolver`:
     ```kotlin
     override val evcsStationNameResolver: EvcsStationNameResolver by lazy {
         val nameCacheStorage = context?.let {
             PlainSharedPrefsStorage.getInstance(it, "evcs_station_name_cache")
         } ?: InMemorySessionStorage()
         EvcsStationNameResolver(
             apiClient = evcsApiClient,
             sessionManager = sessionManager,
             diskCache = StationNameDiskCache(storage = nameCacheStorage)
         )
     }
     ```

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/focus/StationNameDiskCache.kt` - New persistent TTL-bounded EVCS station name disk cache backed by `SessionStorage`.
- `app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt` - Add `diskCache`, `needsEvcsNameEnrichment`, disk cache hydration/write-through, and `Semaphore(4)` bounded concurrency in `resolveStationNamesBatch`.
- `app/src/main/java/com/evcs/favorites/di/AppContainer.kt` - Wire `StationNameDiskCache` into `DefaultAppContainer.evcsStationNameResolver`.
- `app/src/test/java/com/evcs/favorites/focus/StationNameDiskCacheAndResolverTest.kt` - New single comprehensive JVM test suite for Phase 01.

## Dependencies
- Reuses `com.evcs.favorites.data.auth.SessionStorage`, `PlainSharedPrefsStorage`, and `InMemorySessionStorage`.

## Constraints
- Preserve existing `resolveStationNameFromHtml` streaming `<title>` extraction and `1800ms` per-request timeout.
- Do not break any existing `EvcsStationNameResolver` unit tests (e.g., `EvcsMultiCdnPhotoAndRefererTest`, `FocusModeTelemetryEngineTest`).
- Never swallow `CancellationException` inside `semaphore.withPermit`.

## Acceptance Criteria
- [x] `StationNameDiskCache` persists and restores normalized entries across instances, enforces 14-day TTL and `maxEntries` eviction, rejects generic/blank names, and recovers from malformed JSON.
- [x] `EvcsStationNameResolver.needsEvcsNameEnrichment` accurately distinguishes HERE address-fallback titles (`"VinFast - Phố Đỉnh, Huyện Quế Võ, VNM"`) from authentic EVCS titles (`"Trạm sạc Phú Quý"`).
- [x] `resolveStationSync` hydrates `"VinFast - Phố Đỉnh, Huyện Quế Võ, VNM"` to `"Trạm sạc Phú Quý"` in `0ms` from `diskCache` and never pollutes `diskCache` with fallback address strings.
- [x] `resolveStationNamesBatch` caps concurrent HTTP requests at `<= 4` via `Semaphore(4)` and handles per-station failures and coroutine cancellation cleanly.
- [ ] All existing unit tests continue passing (`./gradlew testDebugUnitTest`).

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/focus/StationNameDiskCacheAndResolverTest.kt`
Test cases to include:
1. `StationNameDiskCache` round-trip persistence across cold-start instances sharing `InMemorySessionStorage`, key normalization (`C.BNI13294` vs `tram-sac-vinfast-c.bni13294.html`), and rejection of blank/generic names (`"Trạm sạc VinFast"`, `"VinFast"`).
2. TTL expiration (14 days via injectable `timeProvider`), bounded eviction (`maxEntries = 3` evicts oldest `cachedAtMs`), and malformed JSON corruption recovery.
3. `EvcsStationNameResolver.needsEvcsNameEnrichment` across generic names, HERE fallback address titles, authentic EVCS names, blank IDs, and `here_*` IDs; plus `resolveStationSync` 0ms hydration without polluting disk cache with fallback titles.
4. `resolveStationNameFromHtml` disk cache hit (`MockWebServer.requestCount == 0` on second resolver instance) and `bypassCache = true` network refresh updating disk cache.
5. `resolveStationNamesBatch` bounded concurrency (`peakInFlight <= 4` across 10 fallback stations using `MockWebServer` + `AtomicInteger`), skipping authentic/cached stations, single-item HTTP 500 isolation, and `CancellationException` propagation.
