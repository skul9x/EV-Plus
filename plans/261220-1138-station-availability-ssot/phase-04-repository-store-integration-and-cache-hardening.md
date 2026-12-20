# Phase 04: Repository Store Integration & Cache Hardening

Status: Completed
Dependencies: Phase 01 (`StationAvailabilityStore`), Phase 02 (`EVCS adapters`), Phase 03 (`HERE adapter`)

## Objective

Wire the singleton `StationAvailabilityStore` into `AppContainer`, `EvcsRepository`, `EvcsTelemetryRepository`, and `FirestoreFavoritesRepository` so that every live API result (`/search`, `/charging`, HERE fallback) publishes through the arbitrator, cache/Firestore reconciliation never overwrites fresh telemetry with stale data or `maxOf(...)`, and API errors/timeouts/403/429 strictly preserve existing valid snapshots.

## Scope

- Add `val stationAvailabilityStore: StationAvailabilityStore` singleton to `AppContainer` / `DefaultAppContainer`.
- Update `EvcsRepository` to publish snapshots from `POST /search`, `enrichFavoritesFromClusterSearch`, and HERE fallback into `stationAvailabilityStore` (and project back onto returned `Station` objects).
- Update `EvcsTelemetryRepository` to build snapshots via `StationAvailabilityAdapters.fromChargingTelemetry(...)` (prioritizing `portsHtml`, passing `depotMaint`, `maintPorts`, `hasLiveTelemetry`, `notify`, `u`, `fetchedAtMs`) and publish into `stationAvailabilityStore`.
- Harden `FirestoreFavoritesRepository` reconciliation to remove `maxOf(totalAvailablePlugs)` / `maxOf(totalPlugs)` and publish cached stations strictly as `LOCAL_CACHE`.

## Requirements

### Functional
- **`AppContainer` singleton:**
  - Expose `val stationAvailabilityStore: StationAvailabilityStore` on `AppContainer` interface and implement lazily in `DefaultAppContainer`.
  - Inject it into `DefaultAppContainer.evcsRepository`.
- **`EvcsRepository` publishing & projection:**
  - Inject optional `val availabilityStore: StationAvailabilityStore? = null` (default `null` keeps existing unit tests compiling cleanly; production `DefaultAppContainer` always passes the singleton).
  - In `searchNearbyVinFastInternal(...)`: after successful `POST /search`, publish `fromSearchStation(raw, fetchedAtMs)` for each station, and project the arbitrated snapshot back onto each domain `Station` (so a fresher `/charging` `portsHtml` snapshot already in the store is never downgraded by an older `/search` response!).
  - In `executeHereFallback(...)`: fetch raw HERE stations (or retain existing method with optional raw publish hook) and publish `fromHereStation(hereStation, dcOnly = false, carOnly = true, fetchedAtMs)` into the store, projecting arbitrated snapshots back onto returned stations.
  - In `enrichFavoritesFromClusterSearch(...)`: publish matched EVCS `/search` and HERE fallback snapshots into the store and project arbitrated snapshots onto enriched favorites.
  - In `initializeAsync` / `loadCacheInternal`: publish cached favorites strictly as `LOCAL_CACHE` (`fromCachedStation`) so live API data always overrides cached baselines.
  - On API error, timeout, HTTP 403 (WAF), HTTP 429 (rate limit), or network failure: **never** publish `0/0` or `UNVERIFIED` snapshots; keep any existing valid snapshot intact in the store.
- **`EvcsTelemetryRepository` parity (fixing missing `maintPorts`, `depotMaint`, `hasLiveTelemetry`):**
  - Inject optional `val availabilityStore: StationAvailabilityStore? = null`.
  - In `fetchStationTelemetrySnapshot(...)`: replace bare `StationTelemetryParser.derivePortStatuses(station.powers, telemetry.busyByKw)` with `StationAvailabilityAdapters.fromChargingTelemetry(...)` passing full `telemetry` (including `portsHtml`, `depotMaint`, `maintPorts`, `hasLiveTelemetry`, `notify`, `sourceTimestampMs`, `fetchedAtMs`) and station base tiers. Publish snapshot into `availabilityStore` and derive `portStatuses` via `StationAvailabilityAdapters.toPortStatuses(effectiveSnapshot)`.
  - Ensure `fetchLiveCharging(...)` attaches `fetchedAtMs = clockMs()` on parsed `StationTelemetry`.
- **`FirestoreFavoritesRepository` cache hardening:**
  - In `reconcileStations(...)` (around lines 627–660): remove `maxOf(pNorm.totalAvailablePlugs, sNorm.totalAvailablePlugs)` and `maxOf(pNorm.totalPlugs, sNorm.totalPlugs)`. When both sides lack `powers`, keep `0` / `0` (`UNVERIFIED`) rather than taking the larger stale number.
  - Normalize reconciled `depotStatus` via `DepotAvailabilityStatus.fromLegacyString(...).toLegacyStationStatus()` so `"Out of Service"` cannot leak back from cache.

### Non-Functional
- Zero additional network requests! Reuse existing `/search`, `/charging`, and HERE responses verbatim.
- Preserve existing `SingleFlight`, circuit breaker (`WAF_COOLDOWN_MS`), and `RateLimitException` cooldown behavior untouched.
- Keep `EvcsRepository` and `EvcsTelemetryRepository` constructor backward-compatible with existing test fakes via default parameters.

## How to Implement

1. **Modify `AppContainer.kt`:**
   - Add `val stationAvailabilityStore: StationAvailabilityStore` to `AppContainer` and `override val stationAvailabilityStore by lazy { StationAvailabilityStore() }` in `DefaultAppContainer`.
   - Pass `availabilityStore = stationAvailabilityStore` into `EvcsRepository(...)`.
2. **Modify `HereEvApiClient.kt` (minimal additive helper only):**
   - Expose a small helper or `onRawStationsFetched: ((List<HereEvStation>) -> Unit)? = null` parameter (default `null`) on `fetchNearbyStations` / `fetchStationById`, OR call `fetchStationsRaw` directly in `EvcsRepository.executeHereFallback(...)` so `EvcsRepository` can publish `fromHereStation(...)` without adding a duplicate request or changing `HereEvApiClient`'s public behavior. Prefer calling `fetchStationsRaw` directly inside `EvcsRepository.executeHereFallback` so `HereEvApiClient` needs **zero** signature changes if `fetchStationsRaw` already returns `Result<HereEvStationsResponse>`!
3. **Modify `EvcsRepository.kt`:**
   - Add `val availabilityStore: StationAvailabilityStore? = null` constructor parameter.
   - Add `private fun publishAndProject(station: Station, candidate: StationAvailabilitySnapshot): Station`: publishes `candidate` to `availabilityStore`, retrieves the winning snapshot (which may still be the older entry if `candidate` was stale), and projects via `StationAvailabilityAdapters.projectToStation(station, winning)`.
   - Wire into `searchNearbyVinFastInternal`, `executeHereFallback`, `enrichFavoritesFromClusterSearch`, and `loadCacheInternal` (cache-only `LOCAL_CACHE`).
   - Do **not** touch `FocusModeTelemetryEngine` or routing logic.
4. **Modify `EvcsTelemetryRepository.kt`:**
   - Add `val availabilityStore: StationAvailabilityStore? = null` and `private val clockMs: () -> Long = System::currentTimeMillis`.
   - Stamp `fetchedAtMs = clockMs()` on `fetchLiveCharging(...)` success.
   - Upgrade `fetchStationTelemetrySnapshot(...)` to build snapshot with `StationAvailabilityAdapters.fromChargingTelemetry(...)`, publish to `availabilityStore`, read winning snapshot, and return `portStatuses = StationAvailabilityAdapters.toPortStatuses(winning)` (plus add `val availabilitySnapshot: StationAvailabilitySnapshot? = null` on `StationDetailTelemetrySnapshot` with default `null`).
5. **Modify `FirestoreFavoritesRepository.kt`:**
   - Replace `maxOf` fallback in station reconciliation with strict unverified `0 / 0` when both sides lack `powers`, and canonicalize `depotStatus` via `DepotAvailabilityStatus`.

## Files to Create/Modify

- Modify: `app/src/main/java/com/evcs/favorites/di/AppContainer.kt`
- Modify: `app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt`
- Modify: `app/src/main/java/com/evcs/favorites/data/repository/EvcsTelemetryRepository.kt`
- Modify: `app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesRepository.kt`
- Create (Test): `app/src/test/java/com/evcs/favorites/domain/availability/RepositoryAvailabilityStoreIntegrationTest.kt`

## Dependencies

- Phase 01 completed (`StationAvailabilityStore`, `StationAvailabilityArbitrator`).
- Phase 02 completed (`EvcsSearchAvailabilityAdapter`, `EvcsChargingAvailabilityAdapter`, `projectToStation`).
- Phase 03 completed (`fromHereStation`, `DepotAvailabilityStatus` normalization in HERE).

## Constraints

- Zero extra API calls (do not call `fetchStationsRaw` and `fetchNearbyStations` twice for the same query).
- Do not modify `FocusModeTelemetryEngine` or `MainActivity` yet (Phase 05 handles ViewModel/MainActivity wiring).
- On API error / 403 / 429 / timeout, never clear or zero out valid snapshots already inside `StationAvailabilityStore`.
- Preserve 100% compatibility with existing repository constructor calls in unit tests.

## Acceptance Criteria

- `EvcsRepository.searchNearbyVinFast()` publishes `/search` snapshots and does not downgrade a fresher `/charging` `portsHtml` snapshot already present in the store.
- `EvcsRepository` HERE fallback publishes full `fromHereStation(...)` snapshots (with enum statuses, `6.9kW`/`7.4kW` preserved, `"OutOfService"` fixed, ISO-8601 timestamps) in a single HTTP request.
- `EvcsTelemetryRepository.fetchStationTelemetrySnapshot()` produces identical `portStatuses` to `fromChargingTelemetry(...)` including `portsHtml`, `depotMaint`, `maintPorts`, and `hasLiveTelemetry`.
- When `/search` returns 403/429/timeout or `/charging` fails, existing valid snapshots in `StationAvailabilityStore` remain untouched.
- `FirestoreFavoritesRepository` reconciliation never uses `maxOf` to inflate free plug counts and never overwrites live snapshots with `LOCAL_CACHE`.
- All tests in `RepositoryAvailabilityStoreIntegrationTest.kt` pass.

## Comprehensive File-Based Test

- **`app/src/test/java/com/evcs/favorites/domain/availability/RepositoryAvailabilityStoreIntegrationTest.kt`**
  - Verify `EvcsRepository.searchNearbyVinFast()` publishes `/search` snapshots (`u` timestamp preserved) and projects winning snapshot from store (including keeping fresher `portsHtml` over older `/search`).
  - Verify `EvcsRepository` 403/WAF fallback calls `HereEvApiClient.fetchStationsRaw` **exactly once**, publishes HERE snapshot with `"OutOfService"` and `6.9kW`, and returns projected stations.
  - Verify `EvcsRepository` error/timeout/429 preserves prior valid snapshot in `StationAvailabilityStore` (never zeroed to `0/0`).
  - Verify `EvcsTelemetryRepository.fetchStationTelemetrySnapshot()` prioritizes `portsHtml` (`C.BNI0311` keeps `7kW: 2/4`), respects `depotMaint = true` (`0` free), tracks `maintPorts > 0` in `unallocatedMaintenanceCount`, and publishes to store.
  - Verify `FirestoreFavoritesRepository` reconciliation never inflates plugs via `maxOf` when `powers` are empty and normalizes `"Out of Service"` -> `"OutOfService"`.
  - Verify `LOCAL_CACHE` loaded at startup is immediately superseded by live `/search` or HERE data.
