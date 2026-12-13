# Phase 02: Repository HERE Fallback & Favorites ViewModel Concurrency Resilience

Status: ✅ Completed
Dependencies: Phase 01

## Objective
Eliminate stale-snapshot overwrites, missing HERE fallback paths, inconsistent power-chip vs. total-plug metrics, dropped state emissions, and premature pull-to-refresh completion in Favorites by unifying EVCS-to-HERE resilience in `EvcsRepository` and enforcing atomic CAS state merges, per-station HERE telemetry fallback, and TTL-governed enrichment in `FavoritesViewModel`.

## Scope
1. **Repository Fallback & Awaited Refresh** (`app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt`):
   - Integrate Circuit Breaker and HERE EV API fallback into `enrichFavoritesFromClusterSearch`.
   - Broaden `needsEnrichment` detection and provide an awaited enrichment path for explicit `refreshFavorites` calls.
2. **ViewModel Concurrency, Telemetry Reconciliation & HERE Fallback** (`app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt`):
   - Convert `executeRoutingPipeline` to atomic CAS patch merging on the latest `UiState`.
   - Reconcile all power tiers and `depotStatus` consistently in `updateStationWithTelemetry`.
   - Add per-station HERE EV API fallback and TTL-based freshness gating in `enrichFavoritesWithTelemetry`.
   - Harden the `repository.favoritesState` collector against loading-state drops, enrichment regressions, and newly added stations.
3. **Comprehensive Test Suite**:
   - Author exactly one comprehensive test file: `app/src/test/java/com/evcs/favorites/ui/viewmodel/FavoritesHereFallbackAndConcurrencyResilienceTest.kt`.

## Requirements
### Functional
- **Unified Cluster Enrichment Fallback (`EvcsRepository`):** `enrichFavoritesFromClusterSearch` must honor the repository's WAF Circuit Breaker and global rate-limit state (`CLOSED` / `OPEN` / `HALF_OPEN`), degrading seamlessly to `hereEvApiClient.fetchNearbyStations` whenever `apiClient.searchStations` fails with recoverable errors (HTTP 403/429/5xx/IOException) or while the breaker is open. Match fallback results by ID/cpoId or close geographic proximity while preserving authentic non-generic station names and existing photos.
- **Comprehensive Enrichment Trigger & Awaited Refresh (`EvcsRepository`):** Expand `needsEnrichment` in `getFavorites` to flag stations with blank or ID-only names, blank addresses, `"Unknown"` `depotStatus`, or empty `images` in addition to missing plugs/coordinates. When `refreshFavorites` (or `forceRefresh = true`) is invoked explicitly, await cluster enrichment within a bounded timeout (with graceful fallback on timeout/failure) before returning so pull-to-refresh reflects updated station info.
- **Atomic CAS Patch Merge for Routing (`FavoritesViewModel`):** `executeRoutingPipeline` must never replace `_uiState.stations` with the pre-routing `stations` snapshot. Once `metricsMap` resolves, atomically patch `drivingMetrics` per `stationId` directly onto `currentState.stations` inside `_uiState.update { ... }`, preserving concurrent telemetry, power, `depotStatus`, and photo updates, and keeping the CAS transform pure and side-effect-free.
- **Complete Power-Tier & `depotStatus` Synchronization (`FavoritesViewModel`):** `updateStationWithTelemetry` must reconcile every kW tier reported in `portStatuses`—updating matching tiers in `station.powers` and appending any newly reported kW tiers in descending kW order—so the displayed power chips always sum consistently with `totalAvailablePlugs` and `totalPlugs`. Update `depotStatus` coherently (`"Normal"` when plugs are available; `"Occupied"` when `totalPlugs > 0 && totalAvailablePlugs == 0`; preserve `"Maintaining"` and `"OutOfService"`).
- **Per-Station HERE Fallback & TTL Freshness (`FavoritesViewModel`):** `enrichFavoritesWithTelemetry` must fall back to `hereEvApiClient.fetchStationById` when EVCS telemetry fails (e.g., WAF 403/network error) or when a favorite is a HERE/AC station, preserving `Semaphore(3)` concurrency throttling. Maintain in-memory per-station or batch enrichment timestamps using a configurable freshness TTL (default 60–90 seconds) driven by `timeProvider` so tab activation refreshes stale data without redundant network churn, while explicit user refresh bypasses the TTL.
- **Resilient `repository.favoritesState` Collector (`FavoritesViewModel`):** Do not silently discard repository favorites emissions that arrive while `_uiState` is `Loading`; reconcile cleanly once data is ready or emit `Success` appropriately. When merging `repoStations` with existing in-memory UI stations, retain fresher live `powers`, `totalAvailablePlugs`, `totalPlugs`, `depotStatus`, `images`, `drivingMetrics`, and `distanceKm`, and automatically trigger telemetry enrichment when `hasNewStations` is detected.

### Non-Functional
- **Structured Concurrency & Determinism:** Use structured concurrency (`supervisorScope` / `withTimeoutOrNull`) and injected dispatchers/`timeProvider` hooks so all concurrency, timeout, and TTL behaviors are deterministic under virtual-time JVM tests.
- **Offline-First Resilience:** Ensure total network failure never clears existing cached stations or throws unhandled exceptions to the UI.
- **Backward Compatibility:** Preserve existing `EvcsRepository` and `FavoritesViewModel` primary/secondary constructor signatures and `provideFactory` defaults.

## Constraints
- Keep `.update { ... }` CAS lambdas strictly pure (no I/O, no blocking calls, no side effects).
- Retain the existing `Semaphore(3)` cellular bandwidth guard for background telemetry requests.
- Do not modify Compose UI files or `StationDetailCoordinator` photo logic in this phase (covered in Phases 03 and 04).

## Dependencies
- Phase 01 normalized station mapping and field-level Firestore persistence.
- Existing `HereEvApiClient`, `MultiTierRoutingCoordinator`, `EvcsTelemetryRepository`, and `DistanceCalculator`.

## Acceptance Criteria
- [x] `enrichFavoritesFromClusterSearch` falls back to `HereEvApiClient` on EVCS 403/429/5xx or open Circuit Breaker, and `refreshFavorites` awaits bounded enrichment before completing.
- [x] Concurrent execution of `executeRoutingPipeline` and `enrichFavoritesWithTelemetry` preserves both `drivingMetrics` and live port counts with zero lost-update overwrites.
- [x] `updateStationWithTelemetry` reconciles newly discovered kW tiers alongside existing tiers and updates `depotStatus` accurately.
- [x] `enrichFavoritesWithTelemetry` falls back to HERE `fetchStationById` for 403-blocked, `here_`, and AC stations while enforcing TTL throttling and explicit refresh bypass.
- [x] `repository.favoritesState` collector handles emissions during `Loading`, preserves fresher in-memory metrics/photos, and enriches newly added favorites.
- [x] Single test file `FavoritesHereFallbackAndConcurrencyResilienceTest.kt` passes 100% on JVM.

## Single Comprehensive Test File
- `app/src/test/java/com/evcs/favorites/ui/viewmodel/FavoritesHereFallbackAndConcurrencyResilienceTest.kt`
  - Verifies: Routing vs. Telemetry concurrent race safety (delayed routing cannot wipe live ports), EVCS 403 → HERE cluster fallback and per-station `fetchStationById` fallback, AC/`here_` favorite enrichment, new kW tier insertion + `depotStatus` transition, `favoritesState` collector during `Loading` and `hasNewStations`, TTL throttle vs. `forceRefresh` bypass, and awaited `refreshFavorites`.
