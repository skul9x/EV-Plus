# Phase 02: Progressive HTML Name Enrichment for Nearby DC & Atomic CAS Merge
Status: ✅ Completed
Dependencies: Phase 01

## Objective
Enable zero-latency cached name hydration and non-blocking Progressive HTML Name Enrichment for Nearby DC/default stations in `NearbyViewModel` when falling back to HERE Maps EV API, and fix the routing race condition so concurrent driving route updates never overwrite enriched EVCS station names.

## Scope
1. **Job Lifecycle & Cancellation Hygiene (`NearbyViewModel.kt`)**:
   - Add tracked `private var dcNameEnrichmentJob: Job? = null`.
   - Cancel `dcNameEnrichmentJob` whenever `triggerFilterPipeline`, `executeFilterAndRoutingPipeline`, `executeAcHybridPipeline`, or `onCleared` runs, and when `top10.isEmpty()`.
2. **Stage 1 Zero-Latency Hydration & Stage 2 Progressive HTML Enrichment (`NearbyViewModel.kt`)**:
   - In `executeFilterAndRoutingPipeline`:
     - Hydrate `top10` synchronously via `nameResolver?.resolveStationSync(station) ?: station` BEFORE emitting `top10DisplayStations` (0ms disk/RAM cache hit).
     - Emit hydrated `top10DisplayStations` immediately (`isSearching = false`, `isLoading = false`).
     - Identify `stationsNeedingNames = hydratedTop10.filter { EvcsStationNameResolver.needsEvcsNameEnrichment(it) }`.
     - If `nameResolver != null && stationsNeedingNames.isNotEmpty()`, launch `dcNameEnrichmentJob` to fetch authentic EVCS names off-main via `nameResolver.resolveStationNamesBatch(stationsNeedingNames)` and apply an atomic CAS patch updating `name` across `state.top10DisplayStations` and `state.rawStations` (and updating `stationDetailCoordinator` if the active detail sheet displays an enriched station).
     - Skip background HTML fetching completely when `stationsNeedingNames` is empty (happy path where primary `evcs.vn/search` succeeded).
3. **Atomic CAS Routing Merge Fix (`NearbyViewModel.kt`)**:
   - In `calculateAndApplyRoutes()` inside `executeFilterAndRoutingPipeline` and `executeAcHybridPipeline`, and in `recalculateRouting()`:
     - Never overwrite `top10DisplayStations` from a stale captured `top10` snapshot; instead read the latest `state.top10DisplayStations` inside `_uiState.update { state -> ... }` (or preserve latest `name` values keyed by `station.id` when sorting on `defaultDispatcher`) so `drivingMetrics` and enriched `name` values compose cleanly regardless of completion order.
4. **Comprehensive Test Suite**:
   - Create `app/src/test/java/com/evcs/favorites/ui/viewmodel/NearbyProgressiveNameEnrichmentTest.kt`.

## Requirements
### Functional
- [x] **0ms Initial Render:** `executeFilterAndRoutingPipeline` emits `top10DisplayStations` immediately without blocking on HTML network requests; pre-cached stations in `StationNameDiskCache` appear with authentic EVCS names on the first emission.
- [x] **Progressive DC HTML Enrichment:** When HERE fallback returns stations with `"VinFast - <address>"` titles (e.g., `C.BNI13294`), `dcNameEnrichmentJob` resolves authentic `<title>` names from `MockWebServer` and updates `uiState.top10DisplayStations` and `uiState.rawStations`.
- [x] **Zero Overhead on Happy Path:** When primary `evcs.vn/search` already returned authentic EVCS names (`needsEvcsNameEnrichment == false`), zero HTML detail requests are sent.
- [x] **Atomic CAS Routing + Enrichment Composition:** Whether `routingCoordinator.calculateRoutes` finishes before or after `dcNameEnrichmentJob`, final `top10DisplayStations` retains BOTH the authentic EVCS station names and the computed `drivingMetrics`, properly sorted by driving distance.
- [x] **Active Detail Sheet Sync:** If `stationDetailCoordinator` is currently inspecting one of the enriched stations, `stationDetailCoordinator.updateStation` updates its name without clearing `portStatuses`, `telemetry`, or `images`.
- [x] **Graceful Failure & Cancellation Safety:** Network errors/HTTP 500 during HTML enrichment retain fallback names without setting `errorMessage`; switching filters or starting a new search cancels any in-flight `dcNameEnrichmentJob` cleanly and rethrows `CancellationException`.

### Non-Functional
- [x] **No Constructor Breakage:** Reuse the existing `stationNameResolver: EvcsStationNameResolver? = null` parameter on `NearbyViewModel` and `NearbyViewModel.provideFactory`.
- [x] **Legacy Test Compatibility:** All existing `NearbyRoutingViewModelTest`, `FilterRoutingDebounceTest`, and `NearbyRoadDistanceRoutingIntegrationTest` tests pass untouched.
- [x] **Strict Phase Scope:** Do NOT modify `FavoritesViewModel`, `FocusModeTelemetryEngine`, or `data/routing/*` in Phase 02.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt`**:
   - Add field alongside `acEnrichmentJob`:
     ```kotlin
     private var dcNameEnrichmentJob: Job? = null
     ```
   - Cancel `dcNameEnrichmentJob?.cancel()` in `triggerFilterPipeline` (when switching to AC or re-running DC pipeline), in `executeAcHybridPipeline`, at the start of `executeFilterAndRoutingPipeline`, when `top10.isEmpty()`, and in `onCleared()`.
   - Inside `executeFilterAndRoutingPipeline`:
     - Synchronously hydrate `top10`:
       ```kotlin
       val hydratedTop10 = top10.map { station ->
           nameResolver?.resolveStationSync(station) ?: station
       }
       val hydratedNamesById = hydratedTop10
           .filter { !EvcsStationNameResolver.needsEvcsNameEnrichment(it) }
           .associate { it.id.trim().lowercase() to it.name }
       ```
     - Emit `hydratedTop10` (and patch `rawStations` if `hydratedNamesById` is non-empty) inside `_uiState.update { ... }`.
     - Launch progressive background enrichment when needed:
       ```kotlin
       val stationsNeedingNames = hydratedTop10.filter { EvcsStationNameResolver.needsEvcsNameEnrichment(it) }
       val resolver = nameResolver
       if (resolver != null && stationsNeedingNames.isNotEmpty()) {
           dcNameEnrichmentJob = viewModelScope.launch(dispatcher) {
               try {
                   val resolvedStations = withContext(ioDispatcher) {
                       resolver.resolveStationNamesBatch(stationsNeedingNames)
                   }
                   val resolvedNameMap = resolvedStations
                       .filter { !EvcsStationNameResolver.needsEvcsNameEnrichment(it) && it.name.isNotBlank() }
                       .associate { it.id.trim().lowercase() to it.name }
                   if (resolvedNameMap.isNotEmpty()) {
                       _uiState.update { state ->
                           state.copy(
                               top10DisplayStations = state.top10DisplayStations.map { st ->
                                   val newName = resolvedNameMap[st.id.trim().lowercase()]
                                   if (newName != null && newName != st.name) st.copy(name = newName) else st
                               },
                               rawStations = state.rawStations.map { st ->
                                   val newName = resolvedNameMap[st.id.trim().lowercase()]
                                   if (newName != null && newName != st.name) st.copy(name = newName) else st
                               }
                           )
                       }
                       val activeDetail = stationDetailCoordinator.stationDetailState.value.station
                       if (activeDetail != null) {
                           val updatedName = resolvedNameMap[activeDetail.id.trim().lowercase()]
                           if (updatedName != null && updatedName != activeDetail.name) {
                               stationDetailCoordinator.updateStation(activeDetail.copy(name = updatedName))
                           }
                       }
                   }
               } catch (e: CancellationException) {
                   throw e
               } catch (e: Exception) {
                   AppDebugLogger.log(
                       tag = DebugLogTag.FOCUS_MODE,
                       level = DebugLogLevel.WARN,
                       message = "DC progressive name enrichment error: ${e.message}"
                   )
               }
           }
       }
       ```
   - Fix `calculateAndApplyRoutes()` in `executeFilterAndRoutingPipeline`, `executeAcHybridPipeline`, and `recalculateRouting()` to merge `metrics` onto the latest `_uiState` stations inside `_uiState.update { state -> ... }`:
     - Compute `metrics` off-main (`withContext(ioDispatcher)`).
     - Inside `_uiState.update { state -> ... }`, map `state.top10DisplayStations` with `val m = metrics[st.id]; if (m != null) st.copy(drivingMetrics = m) else st`, and sort via `NearbyStationFilter.sortByDrivingDistance(...)` (for 10 items, sorting takes microseconds and guarantees pure CAS consistency with zero stale-snapshot overwrites!).

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt` - Add `dcNameEnrichmentJob`, 0ms `resolveStationSync` hydration, background `resolveStationNamesBatch`, and pure atomic CAS routing merge.
- `app/src/test/java/com/evcs/favorites/ui/viewmodel/NearbyProgressiveNameEnrichmentTest.kt` - New single comprehensive JVM test suite for Phase 02.

## Dependencies
- Phase 01 (`StationNameDiskCache`, `EvcsStationNameResolver.needsEvcsNameEnrichment`, bounded `resolveStationNamesBatch`).

## Constraints
- Never block initial `top10DisplayStations` rendering on HTML HTTP calls.
- Never overwrite `drivingMetrics` during name enrichment or overwrite enriched `name` during routing updates.
- Never swallow `CancellationException`.

## Acceptance Criteria
- [x] Nearby DC HERE-fallback stations emit immediately with fallback names and asynchronously upgrade to authentic EVCS names (`"Trạm sạc Phú Quý"`) via `MockWebServer`.
- [x] Disk-cached station names hydrate synchronously at Stage 1 with `0` HTML network calls.
- [x] Authentic EVCS search results trigger `0` HTML enrichment requests.
- [x] Concurrent routing completion and HTML enrichment completion preserve both `drivingMetrics` and authentic EVCS `name` in `top10DisplayStations` and `rawStations`.
- [x] Filter switching/re-search cancels `dcNameEnrichmentJob` cleanly; HTTP failures degrade gracefully without error UI banners.

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/ui/viewmodel/NearbyProgressiveNameEnrichmentTest.kt`
Test cases to include:
1. HERE fallback stations (`"VinFast - Phố Đỉnh, Huyện Quế Võ, VNM"`) emit immediately, then `dcNameEnrichmentJob` fetches HTML `<title>` from `MockWebServer` and patches `top10DisplayStations` and `rawStations` with `"Trạm sạc Phú Quý"`.
2. Zero-latency disk cache hydration: pre-seeded `StationNameDiskCache` hydrates authentic names synchronously with `0` `MockWebServer` requests.
3. Happy path skip: primary search stations with authentic EVCS names issue `0` HTML enrichment requests.
4. Concurrent CAS merge verification: test both orderings (routing finishes BEFORE enrichment, and routing finishes AFTER slow enrichment) to prove neither overwrites the other's `drivingMetrics` or `name`.
5. Cancellation & error resilience: switching filter/triggering new search cancels previous `dcNameEnrichmentJob`; HTTP 500 HTML failure preserves fallback names, routing metrics, and `errorMessage == null`.
