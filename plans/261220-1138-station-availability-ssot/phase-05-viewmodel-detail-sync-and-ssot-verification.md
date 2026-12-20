# Phase 05: ViewModel & Detail Sync + Full SSOT Verification

Status: Completed
Dependencies: Phase 01–04 (`StationAvailabilityStore`, adapters, repository & telemetry integration)

## Objective

Complete the Single Source of Truth loop across **Nearby**, **Favorites**, and **Station Detail** by wiring the single `appContainer.stationAvailabilityStore` instance into `MainActivity`, `StationDetailCoordinator`, `FavoritesViewModel`, and `NearbyViewModel`. Eliminate all synthetic `1/1` initial ports, stale `isLoadingTelemetry == true` back-sync writes, manual diverging `updatedPowers` merges, and missing Nearby back-sync — while leaving `FocusModeTelemetryEngine` untouched (ready for future integration) and preserving existing UI layouts.

## Scope

- Pass `appContainer.stationAvailabilityStore` from `MainActivity` to `EvcsTelemetryRepository`, `FavoritesViewModel`, and `NearbyViewModel`.
- Upgrade `StationDetailCoordinator` to read immediately from `stationAvailabilityStore` (0ms), publish real `/charging` snapshots into the store, and project `station` & `portStatuses` strictly from the winning store snapshot (never fabricating `1/1`).
- Upgrade `FavoritesViewModel` to observe `stationAvailabilityStore.snapshots`, remove the buggy `isLoadingTelemetry == true` back-sync collector, and replace the manual `updatedPowers` merge with atomic projection from store snapshots.
- Upgrade `NearbyViewModel` to observe `stationAvailabilityStore.snapshots` and project atomically onto `rawStations` + `top10DisplayStations` (0 extra API calls).
- Audit (without layout edits) `StationCard.kt`, `NativeStationDetailSheet.kt`, and `CarStationFormatter.kt` to confirm zero independent free-plug recomputation.
- Run final full regression suite (`:app:testDebugUnitTest`) and lint (`:app:lintRelease`).

## Requirements

### Functional
- **Single store instance in `MainActivity.kt`:**
  - Construct `telemetryRepository` with `availabilityStore = appContainer.stationAvailabilityStore`.
  - Pass `availabilityStore = appContainer.stationAvailabilityStore` to both `FavoritesViewModel.provideFactory(...)` and `NearbyViewModel.provideFactory(...)` (which forwards it into each `StationDetailCoordinator`).
- **`StationDetailCoordinator.kt`:**
  - Inject optional `val availabilityStore: StationAvailabilityStore? = null`.
  - In `selectStationForDetail(station)`:
    - Look up `availabilityStore?.getSnapshot(station.id)`. If present and verified, project immediately onto `station` and `initialPorts = toPortStatuses(snapshot)` at 0ms.
    - If absent/unverified, fix `deriveInitialPortStatuses(station)` so that **no synthetic `1/1` is ever created**: when `station.powers` has `totalPlugs <= 0`, pass `connectors = station.connectors` and keep `totalPorts = 0`, `availablePorts = 0` when unverified (never `maxOf(0, 1)`).
    - Do **not** publish `initialPorts` to `availabilityStore`.
  - In `loadStationDetails(station)` after Stage 1b `fetchLiveCharging(...)`:
    - Build snapshot via `StationAvailabilityAdapters.fromChargingTelemetry(...)` passing `telemetry`, `baseTiers` (from current store snapshot or `station`), `baseConnectors = station.connectors`, and `fetchedAtMs`.
    - Publish into `availabilityStore` and obtain the **winning** snapshot (respecting timestamp arbitration — if an even newer `/search` snapshot arrived concurrently, Detail renders that winning snapshot!).
    - Update `StationDetailUiState` with `station = projectToStation(station, winning)`, `portStatuses = toPortStatuses(winning)`, `telemetry`, `cleanForecast`, `isLoadingTelemetry = false`.
    - On Stage 1a/1b failure or timeout: preserve existing valid snapshot/ports in UI state; never reset to `0/0`.
  - Pin the active detail station ID in `availabilityStore` while open; unpin on `dismissStationDetail()`.
  - Observe `availabilityStore.observeStation(station.id)` while the sheet is open (cancelled on dismiss/switch) so updates from background Favorites/Nearby refreshes also keep an open Detail Sheet synchronized.
- **`FavoritesViewModel.kt`:**
  - Inject optional `val availabilityStore: StationAvailabilityStore? = null` (forwarded to `stationDetailCoordinator`).
  - **Remove** the buggy collector on `stationDetailCoordinator.stationDetailState` that pushed `portStatuses` even while `isLoadingTelemetry == true`.
  - Add a collector on `availabilityStore.snapshots` (`.distinctUntilChanged()` scoped to displayed favorite IDs): atomically project winning snapshots onto `FavoritesUiState.Success.stations` and `selectedStationForDetail` so `totalAvailablePlugs`, `totalPlugs`, `powers`, and `depotStatus` always match the store.
  - Keep `updateStationWithTelemetry(...)` only as a compatibility helper for existing callers/tests, or route it cleanly through `availabilityStore` without leaving stale `PowerPort` entries whose sum disagrees with `totalAvailablePlugs` / `totalPlugs`.
  - Pin favorite station IDs in `availabilityStore` whenever favorites list changes so LRU eviction never drops user favorites.
  - In `enrichFavoritesWithTelemetry(...)`: keep TTL throttling (`Semaphore(3)`) and existing HERE fallback, publishing HERE `fetchStationsRaw` / `fetchStationById` results into `availabilityStore` with zero duplicate requests.
- **`NearbyViewModel.kt`:**
  - Inject optional `val availabilityStore: StationAvailabilityStore? = null` (forwarded to `stationDetailCoordinator`).
  - Add a collector on `availabilityStore.snapshots` (`.distinctUntilChanged()` scoped to `rawStations` and `top10DisplayStations` IDs): atomically project winning snapshots onto both `rawStations` and `top10DisplayStations`!
  - Result: opening Detail Sheet from Nearby and refreshing (or receiving a Favorites enrich update for the same station) updates Nearby cards immediately with **zero extra network calls**.
- **UI read-only verification:**
  - Verify `StationCard.kt`, `StationCardHelper.kt`, `NativeStationDetailSheet.kt`, and `CarStationFormatter.kt` only read projected `station.totalAvailablePlugs`, `station.totalPlugs`, `station.powers`, `station.depotStatus`, and `uiState.portStatuses` without computing alternative free-plug formulas.
  - Note: in `StationCard.kt` `filterDcOnly` currently only affects the power distribution summary line; do not change UI layout or unrelated filter behavior in this phase.
- **`FocusModeTelemetryEngine` boundary:**
  - Do **not** modify `FocusModeTelemetryEngine.kt`. Confirm via code review that `AppContainer.stationAvailabilityStore` is accessible if a future phase connects Focus Mode.

### Non-Functional
- Zero additional API calls; zero recomposition storms (use `distinctUntilChanged()` projecting only when a visible station's snapshot reference actually changes).
- Preserve all existing ViewModel constructor defaults so legacy unit tests stay green or only require minimal expected updates if testing removed buggy behavior.
- Clean coroutine cancellation and `CancellationException` rethrow on all new collectors.

## How to Implement

1. **Modify `MainActivity.kt`:**
   - Pass `availabilityStore = appContainer.stationAvailabilityStore` into `EvcsTelemetryRepository`, `FavoritesViewModel.provideFactory`, and `NearbyViewModel.provideFactory`.
2. **Modify `StationDetailCoordinator.kt`:**
   - Add `private val availabilityStore: StationAvailabilityStore? = null`.
   - Fix `deriveInitialPortStatuses(station)` to eliminate synthetic `1/1` (`totalPorts = 0`, `availablePorts = 0` when unverified).
   - Hydrate synchronously from `availabilityStore` on open, pin/unpin active ID, observe active station snapshot while open, publish real `/charging` snapshots to `availabilityStore`, and project winning snapshot onto `StationDetailUiState`.
3. **Modify `FavoritesViewModel.kt`:**
   - Add `availabilityStore: StationAvailabilityStore? = null` (plus factory overload parameter with default `null`).
   - Replace the `stationDetailCoordinator.stationDetailState` back-sync collector with a clean `availabilityStore.snapshots` observer projecting atomically onto `stations` and `selectedStationForDetail`.
   - Fix `updateStationWithTelemetry(...)` so `totalAvailablePlugs` and `totalPlugs` always equal `updatedPowers.sumOf { ... }`.
   - Pin current favorite IDs in `availabilityStore`.
4. **Modify `NearbyViewModel.kt`:**
   - Add `availabilityStore: StationAvailabilityStore? = null` (plus factory overload parameter with default `null`).
   - Collect `availabilityStore.snapshots` and project atomically onto `rawStations` and `top10DisplayStations` only when an entry actually changed.
5. **Check existing unit tests impacted by removed bugs & run verification:**
   - Update only tests that explicitly asserted the old buggy behavior (e.g., synthetic `1/1`, `"Out of Service"` with space, or `maxOf` inflation), without weakening any assertions.
   - Run `./gradlew :app:testDebugUnitTest` and `./gradlew :app:lintRelease`.

## Files to Create/Modify

- Modify: `app/src/main/java/com/evcs/favorites/MainActivity.kt`
- Modify: `app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt`
- Modify: `app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt`
- Modify: `app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt`
- Create (Test): `app/src/test/java/com/evcs/favorites/domain/availability/CrossScreenAvailabilitySsotSyncTest.kt`

## Dependencies

- Phases 01, 02, 03, and 04 completed.

## Constraints

- Do **not** modify `FocusModeTelemetryEngine.kt`.
- Do **not** change visual UI layouts in `StationCard.kt`, `NativeStationDetailSheet.kt`, `NearbyScreen.kt`, `FavoritesScreen.kt`, or `SettingsScreen.kt`.
- Do **not** introduce extra network requests on tab switch or sheet open/close.
- Preserve `CancellationException` rethrow in every coroutine collector.

## Acceptance Criteria

- For any station present in Nearby, Favorites, and Station Detail at the same instant, all three read the exact same `StationAvailabilitySnapshot` and display identical `totalAvailablePlugs`, `totalPlugs`, per-tier counts, and `depotStatus`.
- Opening Station Detail from Nearby and refreshing `/charging` immediately updates Nearby cards and Favorites cards (if saved) with **zero additional API calls**.
- While `isLoadingTelemetry == true`, no stale or synthetic `1/1` port count is emitted back to Favorites or Nearby.
- A stale `/search` or `LOCAL_CACHE` emission never overwrites a newer `/charging` `portsHtml` snapshot across any screen.
- API errors / timeouts in Station Detail preserve prior valid availability across all three screens.
- `FocusModeTelemetryEngine` remains untouched and cleanly decouplable from the store for future work.
- `./gradlew :app:testDebugUnitTest` passes with 0 failures and `./gradlew :app:lintRelease` passes.

## Comprehensive File-Based Test

- **`app/src/test/java/com/evcs/favorites/domain/availability/CrossScreenAvailabilitySsotSyncTest.kt`**
  - Construct a single shared `StationAvailabilityStore` wired into `NearbyViewModel`, `FavoritesViewModel`, and `StationDetailCoordinator` (using fakes for API/telemetry/auth).
  - Verify `C.BNI0311` opened from Nearby: initial `/search` (`5/10`) -> Detail `/charging` with newer `portsHtml` (`120kW 0/4`, `60kW 0/2`, `7kW 2/4` -> `2/10`) -> Nearby card, Favorites card, and Detail Sheet all simultaneously report **`2/10`** (`dc: 0/6`, `ac: 2/4`) with zero extra `/search` calls.
  - Verify stale `/search` response arriving after newer `/charging` `portsHtml` does **not** overwrite Nearby, Favorites, or Detail.
  - Verify unverified station opened in Detail Sheet while `isLoadingTelemetry == true` produces `0/0` (never synthetic `1/1`) and does not corrupt Favorites/Nearby lists.
  - Verify `/charging` failure / timeout keeps the existing valid snapshot across all three screens.
  - Verify `C.BNI0018` (`3.5kW` / `3500L`) and `C.BNI0324` (`7kW` `0/8`) render identical totals and tier counts across Nearby, Favorites, and Detail.
  - Verify HERE `"OutOfService"` fallback station projects identically as `"OutOfService"` (`0` free) on all three screens.
  - Verify `station.totalAvailablePlugs == station.powers.sumOf { it.availablePlugs }` and `station.totalPlugs == station.powers.sumOf { it.totalPlugs }` invariant on all three screens.
