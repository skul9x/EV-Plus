# Phase 05: Three-Tier Location Fallback & Coroutine/StateFlow Safety

Status: ✅ Completed  
Dependencies: Phase 01, Phase 03, Phase 04

## Objective
Resolve `F-10` and `F-14`: repair the 3-tier `LocationService` acquisition pipeline (timeout fallback to `lastLocation` and `LocationManager`, Android 12+ coarse-only `SecurityException` recovery, monotonic `elapsedRealtimeNanos` freshness validation, and thread-safe `startLocationUpdates()`), eliminate `CancellationException` swallowing across the entire codebase, fix permanently stuck `isRoutingLoading` / `isLocating` / `isSearching` flags, add generation-guarded concurrency safety to `StationDetailCoordinator`, and make `FavoritesViewModel` / `NearbyViewModel` / `MainCarScreen` state updates atomic and main-thread safe.

## Scope
1. **Three-Tier `LocationService` Hardening (`F-10`)**:
   - Store `context?.applicationContext` to prevent Activity memory leaks.
   - Add `isLocationEnabled()` check at the start of `getFreshLocation()` to avoid an 8s timeout when system location is off.
   - Select `CurrentLocationRequest` priority adaptively: `PRIORITY_HIGH_ACCURACY` when `ACCESS_FINE_LOCATION` is granted, `PRIORITY_BALANCED_POWER_ACCURACY` when only `ACCESS_COARSE_LOCATION` is granted (avoiding Android 12+ coarse throttling timeouts).
   - Execute Tier 2 (`fusedLocationClient.lastLocation` bounded by 2000ms + `addOnCanceledListener`) and Tier 3 (`getLastKnownLocationFromFramework()`) **after** Tier 1 `withTimeoutOrNull(timeoutMs)` returns `null`.
   - In `getLastKnownLocationFromFramework()`: move `try/catch (SecurityException)` **inside** the `for (provider in providers)` loop so `"gps"` denial on coarse-only devices falls through to `"network"`/`"fused"`.
   - Add monotonic freshness validation (`isValidAndFreshLocation(loc)`) using `SystemClock.elapsedRealtimeNanos()` (injectable `elapsedNanosProvider` for JVM tests, `MAX_LOCATION_AGE_MS = 10 * 60 * 1000L`, rejecting `(0.0, 0.0)` and `NaN`) and replace the non-transitive `||` comparator with deterministic recency-first selection (tie-breaking on accuracy within 30s).
   - Synchronize `startLocationUpdates()` and `stopLocationUpdates()` under `locationUpdateLock`, reset `locationCallback = null` on failure, and attach `addOnFailureListener` on `requestLocationUpdates`.
2. **Eliminate `CancellationException` Swallowing Across Codebase (`F-14`)**:
   - Add `if (e is CancellationException) throw e` before error handling in every `catch (e: Exception)` block across: `FavoritesViewModel.kt`, `MainCarScreen.kt`, `HereOAuthManager.kt`, `HereEvApiClient.kt`, `EvcsApiClient.kt`, `AuthEngine.kt`, `FirebaseAuthManager.kt`, `FirestoreFavoritesDataSource.kt`, `RoutingPreferencesManager.kt`, `EvcsStationNameResolver.kt`, and `StationDetailCoordinator.kt` (Stage 3 ping).
3. **Fix ViewModel, Coordinator & CarScreen Concurrency & State Races (`F-14`)**:
   - `NearbyViewModel.kt`:
     - Wrap `recalculateRouting()`, `calculateAndApplyRoutes()`, `scanNearbyStations()`, `refresh()`, `onLocationUpdated()`, and `triggerFilterPipeline()` state transitions in `try/finally` so `isRoutingLoading`, `isLocating`, `isSearching`, and `isLoading` are always cleared on exception or cancellation.
     - Explicitly reset `isRoutingLoading = false` whenever switching modes in `triggerFilterPipeline()` and when AC discovery returns 0 stations.
     - Add active-job deduplication / debounce to `onLocationUpdated()` so rapid GPS callbacks do not cancel/restart searches endlessly.
     - Offload `NearbyFilterPreferences` / `SmartFilterPreferences` reads/writes out of `Main` thread onto `ioDispatcher`.
   - `StationDetailCoordinator.kt`:
     - Introduce `private val detailLoadGeneration = AtomicLong(0L)`. Capture `val generation = detailLoadGeneration.incrementAndGet()` at the start of `loadStationDetails()` and guard every `_stationDetailState.update` and `finally { if (detailLoadGeneration.get() == generation) it.copy(isRefreshing = false) else it }` with both `generation` and `station.id` checks.
     - Track Stage 3 telemetry ping in an active `Job` cancelled on `dismissStationDetail()` or new station selection.
   - `FavoritesViewModel.kt`:
     - Replace all non-atomic `_uiState.value = ...` writes with atomic `_uiState.update { ... }`.
     - Offload `DistanceCalculator.sortByDistance(...)` in `updateUserLocation()` onto `defaultDispatcher` (defaulting to `Dispatchers.Default`, injectable).
     - Mark `currentCoordinates` `@Volatile`; protect `_togglingStationIds` inside `stateMutex` or atomic `.update` check-and-insert; assign `removeJobs` / `toggleJobs` safely inside `CoroutineStart.LAZY` before `.start()` so fast completions never leave stale map entries; break the redundant `stationDetailState` -> `updateStationWithTelemetry` -> `stationDetailCoordinator.updateStation` feedback loop (only update coordinator when fields outside `StationDetailState` actually changed).
   - `MainCarScreen.kt` & `SettingsComponents.kt`:
     - In `MainCarScreen.refreshStations()`: set `isLoading = false` before calling `invalidate()` when displaying pre-loaded cached stations, or emit cache cleanly without re-triggering the loading spinner; rethrow `CancellationException` before `finally`.
     - In `AutoSaveFeedbackState.trigger()`: store and cancel the previous `Job` before launching a new 1.8s hide timer.
4. **Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/ui/viewmodel/LocationFallbackAndCoroutineSafetyTest.kt`.

## Requirements
### Functional
- [x] `LocationService.getFreshLocation()` falls back to `lastLocation` and `LocationManager` when Tier 1 times out after `timeoutMs`.
- [x] `LocationService.getLastKnownLocationFromFramework()` continues to `"network"` when `"gps"` throws `SecurityException`, rejects fixes older than 10 minutes (`elapsedRealtimeNanos`), and rejects `(0.0, 0.0)`.
- [x] `LocationService.startLocationUpdates()` is idempotent and thread-safe under concurrent calls.
- [x] Cancelling any ViewModel/repository/network coroutine propagates `CancellationException` cleanly and never overwrites `FavoritesUiState` or `AuthState` with `Error`.
- [x] `NearbyViewModel` never leaves `isRoutingLoading = true` when switching DC -> AC mid-debounce or when routing fails.
- [x] `StationDetailCoordinator` rapid `selectStationForDetail(A)` -> `selectStationForDetail(B)` never leaks A's telemetry or clears B's `isRefreshing` prematurely.

### Non-Functional
- [x] **Main Thread Hygiene:** `FavoritesViewModel.updateUserLocation()` sorting and `NearbyViewModel` preference persistence execute off `Dispatchers.Main`.
- [x] **Deterministic Testing:** `LocationService` accepts injectable `elapsedNanosProvider` / `wallTimeProvider` and `CoroutineDispatcher`s for zero-flakiness JVM tests.

## How to Implement
1. **Refactor `LocationService.kt`**:
   - Add optional injectable `elapsedNanosProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() }` and `wallTimeProvider: () -> Long = { System.currentTimeMillis() }` with `context?.applicationContext`.
   - Split `getFreshLocation(timeoutMs)`:
     - Check `hasLocationPermission()` and `isLocationEnabled()`.
     - Attempt Tier 1 (`getCurrentLocation` with `CurrentLocationRequest` choosing `PRIORITY_BALANCED_POWER_ACCURACY` if coarse-only) inside `withTimeoutOrNull(timeoutMs)` (attaching `addOnSuccessListener`, `addOnFailureListener`, `addOnCanceledListener`).
     - If Tier 1 returns `null` (timeout or null fix), execute Tier 2 (`lastLocation` with 2s timeout + freshness check) and, if still null/stale, Tier 3 (`getLastKnownLocationFromFramework()`).
   - Add `isFreshLocation(loc: Location): Boolean` validating non-`(0.0, 0.0)`, `isFinite()`, and `(elapsedNanosProvider() - loc.elapsedRealtimeNanos) <= MAX_LOCATION_AGE_NANOS` (falling back to `wallTimeProvider() - loc.time` only when `elapsedRealtimeNanos <= 0`).
   - In `getLastKnownLocationFromFramework()`: wrap `lm.getLastKnownLocation(provider)` in individual `try/catch (SecurityException)` inside the loop and pick the freshest valid location (preferring newer timestamp; accuracy breaks ties within 30s).
   - Wrap `startLocationUpdates()` and `stopLocationUpdates()` in `synchronized(locationUpdateLock)`, clearing `locationCallback = null` and `isUpdatingLocation = false` on exception or `addOnFailureListener`.
2. **Audit & Fix `CancellationException` Across All 12+ Catch Blocks**:
   - Systematically add `if (e is CancellationException) throw e` as the first line in every `catch (e: Exception)` inside `FavoritesViewModel`, `MainCarScreen`, `HereOAuthManager`, `HereEvApiClient`, `EvcsApiClient`, `AuthEngine`, `FirebaseAuthManager`, `FirestoreFavoritesDataSource`, `RoutingPreferencesManager`, `EvcsStationNameResolver`, and `StationDetailCoordinator`.
3. **Harden `NearbyViewModel.kt`, `StationDetailCoordinator.kt`, `FavoritesViewModel.kt`, `MainCarScreen.kt`, `SettingsComponents.kt`**:
   - In `NearbyViewModel`: wrap `calculateAndApplyRoutes()` and `recalculateRouting()` in `try { ... } finally { _uiState.update { it.copy(isRoutingLoading = false) } }`; reset `isRoutingLoading = false` at the start of `triggerFilterPipeline()`; wrap `scanNearbyStations`/`refresh`/`onLocationUpdated` location/search blocks in `try/finally`; add `val isSearchActive = activeSearchJob?.isActive == true` / distance-threshold deduplication in `onLocationUpdated()`; move preference writes to `viewModelScope.launch(ioDispatcher)`.
   - In `StationDetailCoordinator`: add `detailLoadGeneration: AtomicLong`, check `if (detailLoadGeneration.get() != generation || _stationDetailState.value.station?.id?.equals(station.id, ignoreCase = true) != true) return@update state` on every `.update` inside `loadStationDetails()`, and track `telemetryPingJob` in `dismissStationDetail()`.
   - In `FavoritesViewModel`: convert all `_uiState.value =` mutations to `_uiState.update { ... }`; inject `defaultDispatcher: CoroutineDispatcher = Dispatchers.Default` and run `sortByDistance` inside `withContext(defaultDispatcher)`; mark `@Volatile private var currentCoordinates`; use `CoroutineStart.LAZY` for `removeJobs`/`toggleJobs` map registration before `.start()`.
   - In `MainCarScreen`: only call `invalidate()` with cached stations after setting `isLoading = false` (or show cached list immediately while keeping non-blocking refresh state), and rethrow `CancellationException`.
   - In `SettingsComponents.kt`: track `private var activeJob: Job? = null` in `AutoSaveFeedbackState` and cancel it before `scope.launch`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/domain/location/LocationService.kt` — Timeout fallback, per-provider `SecurityException`, `elapsedRealtimeNanos` freshness, synchronized updates, `.applicationContext`.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt` — `isRoutingLoading`/`isLocating`/`isSearching` `try/finally` & mode-switch resets, `onLocationUpdated` deduplication, IO preferences offload.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt` — `detailLoadGeneration` guard across all updates/`finally`, tracked Stage 3 ping job.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt` — Rethrow `CancellationException`, atomic `_uiState.update`, `defaultDispatcher` sorting, `@Volatile currentCoordinates`, safe job maps, break redundant detail loop.
- `app/src/main/java/com/evcs/favorites/car/MainCarScreen.kt` — Rethrow `CancellationException`, fix cached station display vs `isLoading`.
- `app/src/main/java/com/evcs/favorites/ui/components/SettingsComponents.kt` — Cancel prior job in `AutoSaveFeedbackState.trigger()`.
- `HereOAuthManager.kt`, `HereEvApiClient.kt`, `EvcsApiClient.kt`, `AuthEngine.kt`, `FirebaseAuthManager.kt`, `FirestoreFavoritesDataSource.kt`, `RoutingPreferencesManager.kt`, `EvcsStationNameResolver.kt` — Rethrow `CancellationException` in all catch blocks.
- `app/src/test/java/com/evcs/favorites/ui/viewmodel/LocationFallbackAndCoroutineSafetyTest.kt` — Single comprehensive test file.

## Dependencies
- Phase 01, Phase 03, Phase 04.

## Constraints
- Preserve all default parameter signatures on `LocationService`, `FavoritesViewModel`, `NearbyViewModel`, and `StationDetailCoordinator` so existing test callers compile unchanged.
- Do NOT swallow `CancellationException` inside any helper or retry wrapper.

## Acceptance Criteria
- [x] `LocationService` Tier 1 timeout reliably falls back to Tier 2 (`lastLocation`) and Tier 3 (`LocationManager`), skips `"gps"` `SecurityException` to `"network"`, and rejects stale fixes (> 10 min).
- [x] Cancelling `FavoritesViewModel.refresh()`, `AuthEngine`, `FirebaseAuthManager`, `EvcsApiClient`, and `MainCarScreen.refreshStations()` propagates `CancellationException` without emitting error UI states.
- [x] `NearbyViewModel` mode switch DC -> AC during debounce clears `isRoutingLoading` when 0 AC stations or error occurs.
- [x] `StationDetailCoordinator` rapid A -> B selection never leaks A's telemetry or clears B's `isRefreshing`.
- [x] `LocationFallbackAndCoroutineSafetyTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/ui/viewmodel/LocationFallbackAndCoroutineSafetyTest.kt`  
**Verification Scenarios:**
1. `LocationService`: Tier 1 timeout triggers Tier 2/3 fallback; `"gps"` throwing `SecurityException` still resolves valid `"network"` fix; fix older than 10 min via `elapsedNanosProvider` is rejected; `(0.0, 0.0)` rejected; concurrent `startLocationUpdates` invokes underlying request once.
2. `CancellationException` propagation: cancelling `FavoritesViewModel.refresh()`, `FirebaseAuthManager.signInWithGoogleCredential()`, `EvcsApiClient.searchStations()`, `HereOAuthManager.getAccessToken()`, and `MainCarScreen.refreshStations()` does NOT produce `FavoritesUiState.Error` or `AuthState.Error`.
3. `NearbyViewModel`: switching DC -> AC mid-debounce with empty AC response resets `isRoutingLoading == false`; routing exception resets `isRoutingLoading == false`.
4. `StationDetailCoordinator`: rapid `selectStationForDetail(A)` followed by `selectStationForDetail(B)` where A finishes slowly never overwrites B's state or clears B's `isRefreshing`.
5. `AutoSaveFeedbackState`: rapid consecutive `trigger()` calls cancel the first job so badge stays visible for full duration of the second change.
6. **Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.ui.viewmodel.LocationFallbackAndCoroutineSafetyTest"`
