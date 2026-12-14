# Phase 02: Coordinator Custom Cascade, Live Status StateFlow & Connection Probe

Status: ✅ Completed  
Dependencies: Phase 01

## Objective
Upgrade `MultiTierRoutingCoordinator` to execute the user's customizable `settings.fallbackOrder` in `AUTO` mode, emit an immutable reactive `StateFlow<RoutingLiveStatus>` describing the active engine, fallback state, latency, timestamp, and per-engine attempt diagnostics, provide an on-demand `probeRoutingChain(...)` method for Settings diagnostics, and update affected legacy routing coordinator tests for the new default order (`HERE → VALHALLA → OSRM → GOOGLE`).

## Scope
1. **Live Status & Diagnostic Models (`app/src/main/java/com/evcs/favorites/data/routing/RoutingLiveStatus.kt`)**:
   - Define `RoutingAttemptOutcome` (`SUCCESS`, `FAILED`, `SKIPPED_NO_KEY`, `SKIPPED_UNAVAILABLE`).
   - Define `@Immutable data class RoutingEngineAttempt(val engine: RoutingEngineType, val outcome: RoutingAttemptOutcome, val latencyMs: Long = 0L, val detail: String? = null, val usedCustomServer: Boolean = false)`.
   - Define `@Immutable sealed interface RoutingLiveStatus`:
     - `data object Idle : RoutingLiveStatus`
     - `data class Calculating(val mode: RoutingEngineMode, val startedAtMs: Long) : RoutingLiveStatus`
     - `data class Active(...) : RoutingLiveStatus`
     - `data class Failed(...) : RoutingLiveStatus`
   - Define `@Immutable data class RoutingProbeResult(val liveStatus: RoutingLiveStatus, val attempts: List<RoutingEngineAttempt>, val totalLatencyMs: Long)`.
2. **Coordinator Dynamic Cascade, Status Tracking & Probe (`app/src/main/java/com/evcs/favorites/data/routing/MultiTierRoutingCoordinator.kt`)**:
   - Add `private val _liveStatus = MutableStateFlow<RoutingLiveStatus>(RoutingLiveStatus.Idle)` and `val liveStatus: StateFlow<RoutingLiveStatus> = _liveStatus.asStateFlow()`.
   - Track `private var cachedSettings: RoutingSettings? = null` and `private var lastCacheableStatus: RoutingLiveStatus.Active? = null` under `cacheLock`:
     - On 50m/60s cache lookup in `calculateRoutes(..., forceRefresh = false)`, require `cachedSettings == settings` for a cache hit (so any change to `preferredEngine`, `fallbackOrder`, `autoFallbackEnabled`, `googleApiKey`, or `customOsrmServerUrl` automatically bypasses stale cache) and emit `lastCacheableStatus?.copy(fromCache = true, updatedAtMs = now, stationCount = validDestinations.size)` without losing the true engine/attempts/latency.
     - In `clearRoutingCache()`, clear `cachedMetrics.clear()`, `cachedOriginLat = null`, `cachedOriginLng = null`, `cacheTimestamp = 0L`, `cachedSettings = null`, and `lastCacheableStatus = null` (keeping `_liveStatus` readable until the next calculation/probe).
   - Rewrite `executeAuto(...)` to iterate dynamically over `RoutingSettings.normalizeFallbackOrder(settings.fallbackOrder)`:
     - `GOOGLE`: skip cleanly with `SKIPPED_NO_KEY` when `settings.googleApiKey.isBlank()` (does not halt even if `autoFallbackEnabled == false`), otherwise call `googleClient.computeRouteMatrix(...)`.
     - `HERE`: skip with `SKIPPED_UNAVAILABLE` when `hereClient == null`, otherwise call `hereClient.computeMatrix(...)`.
     - `VALHALLA`: skip with `SKIPPED_UNAVAILABLE` when `valhallaClient == null`, otherwise call `valhallaClient.computeMatrix(...)`.
     - `OSRM`: if `!settings.customOsrmServerUrl.isNullOrBlank()`, attempt custom OSRM first (`usedCustomServer = true`); if custom fails and `settings.autoFallbackEnabled`, attempt public OSRM (`customBaseUrl = null`, `usedCustomServer = false`) before continuing down `fallbackOrder`. If custom URL is blank, attempt public OSRM directly.
     - If an attempted remote tier fails and `!settings.autoFallbackEnabled`, stop immediately, emit `RoutingLiveStatus.Failed`, and return `emptyMap()`.
     - When all remote tiers in `fallbackOrder` fail/skip: if `settings.autoFallbackEnabled`, compute `HAVERSINE` (`isFallback = true`), emit `RoutingLiveStatus.Active`, and return metrics; otherwise emit `RoutingLiveStatus.Failed` and return `emptyMap()`.
   - Update strict single-engine modes (`HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `GOOGLE_ONLY`, `HAVERSINE_ONLY`) to emit matching `RoutingLiveStatus.Active` / `RoutingLiveStatus.Failed` transitions.
   - Add `open suspend fun probeRoutingChain(settings: RoutingSettings, originLat: Double? = null, originLng: Double? = null): RoutingProbeResult`.
3. **Update Legacy Coordinator Tests**:
   - Update `MultiTierHereValhallaRoutingIntegrationTest.kt` and `MultiTierRoutingCoordinatorTest.kt` where assertions previously assumed `GOOGLE` came before `HERE`/`OSRM` by default, passing explicit `fallbackOrder` for Google-first test cases and verifying the new `HERE → VALHALLA → OSRM → GOOGLE` default.
4. **Single Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/data/routing/RoutingCoordinatorLiveStatusAndProbeTest.kt`.

## Requirements
### Functional
- [x] `executeAuto` executes network engines strictly in the order specified by `RoutingSettings.normalizeFallbackOrder(settings.fallbackOrder)`.
- [x] Blank `googleApiKey` records `SKIPPED_NO_KEY` and continues cleanly to the next engine regardless of `autoFallbackEnabled`.
- [x] Null `hereClient` or `valhallaClient` records `SKIPPED_UNAVAILABLE` and continues cleanly.
- [x] Custom OSRM server (`customOsrmServerUrl`) executes inside the `OSRM` slot and falls back to public OSRM when `autoFallbackEnabled == true` before moving to the next engine in `fallbackOrder`.
- [x] `liveStatus` emits `Calculating` while a non-cached network arbitration runs, then transitions to `Active` (with accurate `isFallback`, `primaryExpectedEngine`, `attempts`, `latencyMs`, `stationCount`, `usedCustomOsrm`) or `Failed`.
- [x] `probeRoutingChain(settings, originLat, originLng)` resolves valid coordinates (provided origin → cached origin → safe Vietnam fallback `21.0285, 105.8542` to `21.0245, 105.8412`), runs a fresh non-cached arbitration without mutating station `cachedMetrics`, updates `_liveStatus`, and returns `RoutingProbeResult`.

### Non-Functional
- [x] **Structured Concurrency:** `CancellationException` is always rethrown immediately—never caught into `Failed` status or `emptyMap()`.
- [x] **Secret Hygiene:** `RoutingEngineAttempt.detail` and `RoutingLiveStatus.Failed.reason` never include `googleApiKey` or query secret strings.
- [x] **No Recomposition Thrash:** `RoutingLiveStatus` and `RoutingEngineAttempt` are `@Immutable` with immutable `List` snapshots.

## How to Implement
1. **Create `app/src/main/java/com/evcs/favorites/data/routing/RoutingLiveStatus.kt`**:
   - Define `RoutingAttemptOutcome`, `RoutingEngineAttempt`, `RoutingLiveStatus` (`Idle`, `Calculating`, `Active`, `Failed`), and `RoutingProbeResult`.
2. **Update `app/src/main/java/com/evcs/favorites/data/routing/MultiTierRoutingCoordinator.kt`**:
   - Define companion constants for probe fallback coordinates:
     - `const val PROBE_FALLBACK_ORIGIN_LAT = 21.0285`
     - `const val PROBE_FALLBACK_ORIGIN_LNG = 105.8542`
     - `const val PROBE_LAT_DELTA = -0.0040`
     - `const val PROBE_LNG_DELTA = -0.0130`
   - Add `internal var nanoTimeProvider: () -> Long = { System.nanoTime() }` alongside `timeProvider` for deterministic latency measurement in unit tests.
   - Add `private val _liveStatus = MutableStateFlow<RoutingLiveStatus>(RoutingLiveStatus.Idle)` and `val liveStatus: StateFlow<RoutingLiveStatus> = _liveStatus.asStateFlow()`.
   - Keep `private var cachedSettings: RoutingSettings? = null` and `private var lastCacheableStatus: RoutingLiveStatus.Active? = null` under `cacheLock`:
     - In `calculateRoutes(..., forceRefresh = false)`, check `cachedSettings == settings` alongside `displacement <= MAX_CACHE_DISPLACEMENT_METERS`, `(now - lastTime) <= CACHE_TTL_MS`, and destination containment before returning cached metrics; on hit, emit `lastCacheableStatus?.copy(fromCache = true, updatedAtMs = now, stationCount = validDestinations.size)`.
     - On successful non-cached calculation, store `cachedSettings = settings` and `lastCacheableStatus = outcome.liveStatus as? RoutingLiveStatus.Active`.
     - In `clearRoutingCache()`, reset `cachedMetrics.clear()`, `cachedOriginLat = null`, `cachedOriginLng = null`, `cacheTimestamp = 0L`, `cachedSettings = null`, and `lastCacheableStatus = null` (while keeping `_liveStatus` readable until the next calculation/probe).
   - Refactor `executeAuto` into a clean loop over `normalizedOrder = RoutingSettings.normalizeFallbackOrder(settings.fallbackOrder)`:
     - Determine `primaryExpectedEngine`: the first engine in `normalizedOrder` that is runnable (`GOOGLE` only if `googleApiKey.isNotBlank()`, `HERE` only if `hereClient != null`, `VALHALLA` only if `valhallaClient != null`, `OSRM` always runnable).
     - Execute each engine via a unified helper `attemptRemoteEngine(...)` returning metrics or error detail + latency.
     - On success (`metrics.isNotEmpty()`): set `isFallback = (engine != primaryExpectedEngine) || usedPublicOsrmAfterCustomFailure`, return `RoutingExecutionOutcome(metrics, activeStatus)`.
     - On failure (`!settings.autoFallbackEnabled`): return `RoutingExecutionOutcome(emptyMap(), failedStatus)` immediately without invoking downstream engines.
     - After loop exhaustion: if `settings.autoFallbackEnabled`, compute `HAVERSINE` with `isFallback = true` and `attempts + RoutingEngineAttempt(HAVERSINE, SUCCESS, 0L)`; else emit `Failed`.
   - Implement `executeStrictMode(...)` helper for `HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `GOOGLE_ONLY`, `HAVERSINE_ONLY` so all modes publish accurate `RoutingLiveStatus` without code duplication.
   - Implement `probeRoutingChain`:
     ```kotlin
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
             val outcome = executeEngineArbitrationWithStatus(resolvedLat, resolvedLng, listOf(probeDest), settings)
             _liveStatus.value = outcome.liveStatus
             val totalLatencyMs = ((nanoTimeProvider() - startNs) / 1_000_000L).coerceAtLeast(0L)
             val attempts = when (val st = outcome.liveStatus) {
                 is RoutingLiveStatus.Active -> st.attempts
                 is RoutingLiveStatus.Failed -> st.attempts
                 else -> emptyList()
             }
             RoutingProbeResult(outcome.liveStatus, attempts, totalLatencyMs)
         } catch (e: Throwable) {
             if (e is CancellationException) throw e
             val totalLatencyMs = ((nanoTimeProvider() - startNs) / 1_000_000L).coerceAtLeast(0L)
             val failed = RoutingLiveStatus.Failed(
                 mode = settings.preferredEngine,
                 attempts = emptyList(),
                 latencyMs = totalLatencyMs,
                 updatedAtMs = timeProvider(),
                 reason = e.message ?: "Lỗi kiểm tra kết nối"
             )
             _liveStatus.value = failed
             RoutingProbeResult(failed, emptyList(), totalLatencyMs)
         }
     }
     ```
   - Ensure `calculateRoutes(...)` still checks `hasSubclassOverridden4Arg()` first so mock subclasses in existing ViewModel tests keep working seamlessly.
3. **Update Legacy Tests**:
   - In `MultiTierHereValhallaRoutingIntegrationTest.kt`: update Test 2 (`fallbackOrder = listOf(GOOGLE, HERE, VALHALLA, OSRM)`) and Test 5D (test custom OSRM at `OSRM` slot or explicit OSRM-first order).
   - In `MultiTierRoutingCoordinatorTest.kt`: update Google-first AUTO test cases to pass `fallbackOrder = listOf(GOOGLE, OSRM, HERE, VALHALLA)` when testing Google-first priority, and verify default `AUTO` order when `hereClient == null && valhallaClient == null` starts with `OSRM`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingLiveStatus.kt` — Create `@Immutable` live status, attempt outcome, and probe result models.
- `app/src/main/java/com/evcs/favorites/data/routing/MultiTierRoutingCoordinator.kt` — Dynamic `fallbackOrder` cascade, `liveStatus: StateFlow`, cache-hit status preservation, and `probeRoutingChain`.
- `app/src/test/java/com/evcs/favorites/data/routing/MultiTierHereValhallaRoutingIntegrationTest.kt` — Align Google-first and custom-OSRM integration tests with customizable `fallbackOrder`.
- `app/src/test/java/com/evcs/favorites/MultiTierRoutingCoordinatorTest.kt` — Align Google-first unit tests with customizable `fallbackOrder`.
- `app/src/test/java/com/evcs/favorites/data/routing/RoutingCoordinatorLiveStatusAndProbeTest.kt` — Create single comprehensive verification test.

## Dependencies
- Phase 01 (`RoutingSettings.fallbackOrder`, `normalizeFallbackOrder`).

## Constraints
- Preserve backward-compatible 4-arg and 5-arg `calculateRoutes(...)` method signatures and `hasSubclassOverridden4Arg()` behavior.
- Never catch and swallow `CancellationException`.
- Never pollute station `cachedMetrics` during `probeRoutingChain(...)`.

## Acceptance Criteria
- [x] `MultiTierRoutingCoordinator.executeAuto` honors any permutation of `fallbackOrder` (defaulting to `HERE → VALHALLA → OSRM → GOOGLE → HAVERSINE`).
- [x] `liveStatus` accurately distinguishes primary (`isFallback = false`) vs fallback (`isFallback = true`) and populates `attempts` for every skipped/failed/succeeded engine.
- [x] `probeRoutingChain` updates `liveStatus`, handles missing GPS gracefully via Vietnam fallback coordinates, and isolates probe results from station `cachedMetrics`.
- [x] `RoutingCoordinatorLiveStatusAndProbeTest`, `MultiTierRoutingCoordinatorTest`, and `MultiTierHereValhallaRoutingIntegrationTest` all pass 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/routing/RoutingCoordinatorLiveStatusAndProbeTest.kt`  
**Verification Scenarios:**
1. Default `AUTO` cascade (`HERE → VALHALLA → OSRM → GOOGLE → HAVERSINE`) with `MockWebServer` call-order counters verifying `HERE` succeeds with `isFallback = false` and `attempts` contains `HERE(SUCCESS)`.
2. Reordered `fallbackOrder = [VALHALLA, GOOGLE, HERE, OSRM]` with blank `googleApiKey` and Valhalla HTTP 500: verifies `VALHALLA(FAILED) → GOOGLE(SKIPPED_NO_KEY) → HERE(SUCCESS)` and `liveStatus` is `Active(engineUsed = HERE, isFallback = true, primaryExpectedEngine = VALHALLA)`.
3. Custom OSRM server at `OSRM` tier: succeeds with `usedCustomOsrm = true`, and falls back to public OSRM (`usedCustomOsrm = false`) when custom OSRM returns HTTP 503 with `autoFallbackEnabled = true`, while halting immediately when `autoFallbackEnabled = false`.
4. Strict single-engine modes (`HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `GOOGLE_ONLY`, `HAVERSINE_ONLY`) emitting `Active` / `Failed` statuses cleanly.
5. `probeRoutingChain(...)` with null GPS falling back to safe Vietnam coordinates, not overwriting station `cachedMetrics`, updating `liveStatus`, and rethrowing `CancellationException` when cancelled.
6. Settings-aware cache invalidation: calling `calculateRoutes(..., forceRefresh = false)` twice at the same coordinates within 60s hits cache when `settings` is unchanged (`fromCache = true`), and automatically misses cache and runs the newly prioritized engine when `settings.fallbackOrder` changes.  
**Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.data.routing.RoutingCoordinatorLiveStatusAndProbeTest" --tests "com.evcs.favorites.data.routing.MultiTierHereValhallaRoutingIntegrationTest" --tests "com.evcs.favorites.MultiTierRoutingCoordinatorTest"`
