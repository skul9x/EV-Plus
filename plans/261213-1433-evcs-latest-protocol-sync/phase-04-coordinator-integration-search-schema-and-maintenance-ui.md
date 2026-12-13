# Phase 04: Coordinator Integration, Search Schema Extension & Maintenance UI
Status: ✅ Completed
Dependencies: Phase 01, Phase 02, Phase 03

## Objective
Wire the compact 24h history pipeline, DC-accurate `totalPorts` for `fillRate`, `telemetry.charging` for `/update` pings, and `parsePortsHtml` fallback into `StationDetailCoordinator`; extend `SearchStationRaw` and `Station` with `u`, `serviceInfo`, and `order` (including a pure Vietnamese amenity label mapper); and surface live `depotMaint` / `maintPorts` maintenance status in `NativeStationDetailSheet`.

## Scope
1. **Search & Domain Station Schema Extension (`StationModels.kt` & `EvcsRepository.kt`)**:
   - Add `u: String? = null`, `serviceInfo: List<String>? = null`, and `order: Double? = null` to `SearchStationRaw`.
   - Append `serviceInfo: List<String> = emptyList()` to `Station` and add `dcTotalPlugsOrFallback(): Int` on `Station`.
   - Map and normalize `serviceInfo` in `SearchStationRaw.toDomainStation()` and preserve non-empty `serviceInfo` during repository cluster/search enrichment merges.
2. **Coordinator Telemetry & 24h Pipeline Wiring (`StationDetailCoordinator.kt`)**:
   - Switch Stage 2 in `loadStationDetails()` to `telemetryRepository.fetch24hHistoryData(station.id, tokens.apiToken)` + `telemetryRepository.calculate24hStats(history, effectiveTotalPorts)` where `effectiveTotalPorts = telemetry.totalPorts.takeIf { it > 0 } ?: station.dcTotalPlugsOrFallback()`.
   - Prioritize `telemetry.charging` (when `> 0` or consistent with `telemetry.totalPorts > 0`) for Stage 3 `sendTelemetryUpdate(..., totalBusy = ...)`.
   - Fall back to `StationTelemetryParser.parsePortsHtml(telemetry.portsHtml)` when deriving `livePorts` if both `station.powers` and `station.connectors` yield empty port statuses.
3. **Maintenance Status & Amenity Helpers (`NativeStationDetailSheet.kt`)**:
   - Add pure JVM-testable helper functions to `NativeStationDetailSheetHelper`:
     - `resolveEffectiveDepotStatus(stationDepotStatus: String, telemetry: StationTelemetry?): String`
     - `buildMaintenanceNotice(telemetry: StationTelemetry?): String?`
     - `formatServiceAmenityLabel(code: String): String?`
   - Wire `resolveEffectiveDepotStatus(station.depotStatus, uiState.telemetry)` into `PortStatusPill` and display a maintenance notice chip using existing `StatusMaintaining` / `StatusMaintainingContainer` theme tokens when `buildMaintenanceNotice(uiState.telemetry) != null`.
4. **Comprehensive Test Suite**:
   - Create exactly one comprehensive file-based JVM test: `app/src/test/java/com/evcs/favorites/ui/EvcsLatestProtocolEndToEndIntegrationTest.kt`.

## Requirements
### Functional
- [ ] **Search Schema Extension:** `SearchStationRaw` decodes `"u"`, `"serviceInfo"`, and `"order"` from `POST /search` responses; `toDomainStation()` normalizes `serviceInfo` (lowercase, trimmed, non-blank, distinct) into `Station.serviceInfo`.
- [ ] **Offline Cache Backward Compatibility:** Legacy cached `Station` JSON objects without `"serviceInfo"` deserialize cleanly with `serviceInfo = emptyList()`.
- [ ] **DC-Accurate `fillRate`:** `StationDetailCoordinator` computes `effectiveTotalPorts = telemetry.totalPorts.takeIf { it > 0 } ?: station.dcTotalPlugsOrFallback()`, ensuring stations with mixed AC 7kW + DC 60/120kW ports (e.g., 14 total plugs vs 10 DC `totalPorts`) compute `fillRate` against the 10 DC ports reported by `/charging`.
- [ ] **Compact History Integration:** `StationDetailCoordinator` fetches `fetch24hHistoryData(station.id, tokens.apiToken)` under the bounded `statsTimeoutMs`, updates `stats24h` via `calculate24hStats(history, effectiveTotalPorts)`, and gracefully degrades to `stats24h = null` + `isLoadingStats = false` on empty/failed/timed-out responses.
- [ ] **`parsePortsHtml` Coordinator Fallback:** When a station has empty `powers` and blank `connectors`, `StationDetailCoordinator` populates `portStatuses` using `StationTelemetryParser.parsePortsHtml(telemetry.portsHtml)`.
- [ ] **Stage 3 `totalBusy` Accuracy:** When `telemetry.totalPorts > 0`, `sendTelemetryUpdate` receives `totalBusy = telemetry.charging` (or `livePorts.sumOf { it.busyCount }` as fallback when `telemetry.totalPorts == 0` and `telemetry.charging == 0`).
- [ ] **Maintenance Status & Amenity Labels in UI Helpers:**
  - `resolveEffectiveDepotStatus` returns `"Maintaining"` when `telemetry?.depotMaint == true`, otherwise `stationDepotStatus`.
  - `buildMaintenanceNotice` returns `"Trạm đang bảo trì"` when `depotMaint == true`, `"Có ${maintPorts} cổng đang bảo trì"` when `maintPorts > 0`, and `null` otherwise.
  - `formatServiceAmenityLabel` maps all 10 observed EVCS codes (`wc`, `wifi`, `food`, `coffee`, `parking`, `mart`, `rest`, `motel`, `car_wash`, `waiting_room`) to concise Vietnamese labels and ignores unknown/blank codes cleanly (`null`).
- [ ] **Sheet UI Wiring:** `NativeStationDetailSheet` passes `resolveEffectiveDepotStatus(station.depotStatus, uiState.telemetry)` to `PortStatusPill` and renders the maintenance badge using `StatusMaintaining` / `StatusMaintainingContainer` when `buildMaintenanceNotice(uiState.telemetry)` is non-null.

### Non-Functional
- [ ] **100% Legacy Test Compatibility:** All existing `StationDetailCoordinator` tests (including `StationDetailTelemetryAnd24hHistoryIntegrationTest` and `StationDetailViewModelPipelineTest`) continue passing with zero breaking signature changes.
- [ ] **Main-Safety & Pure Helpers:** UI state derivation helpers live in `NativeStationDetailSheetHelper` with zero Compose runtime coupling, allowing instant JVM unit testing.
- [ ] **Strict Scope Boundary:** Do NOT implement Phase 2 Backlog features (`www1.evcs.vn/l.json`, `POST /location/cafe`, or post-search batch `/update`).

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/data/model/StationModels.kt`**:
   - Append to `SearchStationRaw`:
     ```kotlin
     val u: String? = null,
     val serviceInfo: List<String>? = null,
     val order: Double? = null
     ```
   - Append to `Station` (at end with default):
     ```kotlin
     val serviceInfo: List<String> = emptyList()
     ```
   - Add helper on `Station`:
     ```kotlin
     /**
      * Returns total DC charging plug count (> 22kW) when present, falling back to [totalPlugs].
      */
     fun dcTotalPlugsOrFallback(): Int {
         val dcPlugs = powers.filter { it.typeWatts > 22_000L }.sumOf { it.totalPlugs }
         return if (dcPlugs > 0) dcPlugs else totalPlugs
     }
     ```

2. **Update `app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt`**:
   - In `SearchStationRaw.toDomainStation()`:
     ```kotlin
     serviceInfo = serviceInfo.orEmpty()
         .map { it.trim().lowercase() }
         .filter { it.isNotBlank() }
         .distinct()
     ```
   - In `mergeFavoriteWithSearchResult` / cluster enrichment merge helpers inside `EvcsRepository.kt`, preserve `serviceInfo = searchStation.serviceInfo.ifEmpty { station.serviceInfo }` so cached favorites pick up amenities during enrichment without overwriting existing values with empty lists.

3. **Update `app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt`**:
   - In `loadStationDetails()`:
     - After `val telemetry = chargingResult.getOrThrow()`, compute:
       ```kotlin
       val derivedPorts = if (station.powers.isNotEmpty()) {
           StationTelemetryParser.derivePortStatuses(station.powers, telemetry.busyByKw)
       } else {
           StationTelemetryParser.derivePortStatuses(station.connectors, telemetry.busyByKw)
       }
       val livePorts = if (derivedPorts.isEmpty() && !telemetry.portsHtml.isNullOrBlank()) {
           StationTelemetryParser.parsePortsHtml(telemetry.portsHtml)
       } else {
           derivedPorts
       }
       ```
     - For Stage 3 `sendTelemetryUpdate`:
       ```kotlin
       val totalBusy = if (telemetry.totalPorts > 0 || telemetry.charging > 0) {
           telemetry.charging
       } else {
           livePorts.sumOf { it.busyCount }
       }
       ```
     - For Stage 2 24h history:
       ```kotlin
       val historyResult = withContext(ioDispatcher) {
           telemetryRepository.fetch24hHistoryData(station.id, tokens.apiToken)
       }
       if (historyResult.isSuccess) {
           val history = historyResult.getOrThrow()
           if (!history.isEmpty) {
               val effectiveTotalPorts = telemetry.totalPorts.takeIf { it > 0 }
                   ?: station.dcTotalPlugsOrFallback()
               val stats = telemetryRepository.calculate24hStats(history, effectiveTotalPorts)
               _stationDetailState.update {
                   it.copy(
                       isLoadingStats = false,
                       stats24h = stats
                   )
               }
           } else {
               _stationDetailState.update { it.copy(isLoadingStats = false, stats24h = null) }
           }
       } else {
           _stationDetailState.update { it.copy(isLoadingStats = false, stats24h = null) }
       }
       ```

4. **Update `app/src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt`**:
   - Inside `object NativeStationDetailSheetHelper` (or alongside `shouldAnimateShimmer`):
     - Add `AMENITY_LABELS` map (`wc` -> `"WC"`, `wifi` -> `"Wi-Fi"`, `food` -> `"Ăn uống"`, `coffee` -> `"Cà phê"`, `parking` -> `"Đỗ xe"`, `mart` -> `"Cửa hàng"`, `rest` -> `"Nghỉ ngơi"`, `motel` -> `"Lưu trú"`, `car_wash` -> `"Rửa xe"`, `waiting_room` -> `"Phòng chờ"`).
     - Implement `fun formatServiceAmenityLabel(code: String): String? = AMENITY_LABELS[code.trim().lowercase()]`.
     - Implement `fun resolveEffectiveDepotStatus(stationDepotStatus: String, telemetry: StationTelemetry?): String = if (telemetry?.depotMaint == true) "Maintaining" else stationDepotStatus`.
     - Implement `fun buildMaintenanceNotice(telemetry: StationTelemetry?): String?`:
       - Return `"Trạm đang bảo trì"` when `telemetry?.depotMaint == true`.
       - Return `"Có ${telemetry.maintPorts} cổng đang bảo trì"` when `(telemetry?.maintPorts ?: 0) > 0`.
       - Else return `null`.
   - In the Charging Ports section (around line 1163–1185):
     - Compute `val effectiveDepotStatus = remember(station.depotStatus, uiState.telemetry) { NativeStationDetailSheetHelper.resolveEffectiveDepotStatus(station.depotStatus, uiState.telemetry) }` and pass `depotStatus = effectiveDepotStatus` to `PortStatusPill`.
     - Compute `val maintenanceNotice = remember(uiState.telemetry) { NativeStationDetailSheetHelper.buildMaintenanceNotice(uiState.telemetry) }`; when non-null, render a compact rounded badge (`Surface` with `color = StatusMaintainingContainer`, text color `StatusMaintaining`) directly above or below the port pills.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/model/StationModels.kt` - Add `u`, `serviceInfo`, `order` to `SearchStationRaw`; add `serviceInfo` and `dcTotalPlugsOrFallback()` to `Station`.
- `app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt` - Map/normalize `serviceInfo` in `toDomainStation()` and preserve it during merge.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt` - Use `fetch24hHistoryData`, DC-accurate `effectiveTotalPorts`, `telemetry.charging`, and `parsePortsHtml` fallback.
- `app/src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt` - Add maintenance & amenity helpers in `NativeStationDetailSheetHelper` and wire `depotMaint` / `maintPorts` into the sheet UI.
- `app/src/test/java/com/evcs/favorites/ui/EvcsLatestProtocolEndToEndIntegrationTest.kt` - New single comprehensive JVM test suite for Phase 04.

## Dependencies
- Phase 01 (`Station24hHistoryData`, `Station24hStatsCalculator.calculate(Station24hHistoryData, Int)`).
- Phase 02 (Multi-CDN `media.evcs.vn` photo pipeline).
- Phase 03 (`StationTelemetry` extended fields, `parsePortsHtml`, `EvcsTelemetryRepository.fetch24hHistoryData`).

## Constraints
- Preserve backward compatibility for persisted `Station` JSON lacking `serviceInfo`.
- Keep all UI helper logic pure Kotlin (no Android `Context` or Compose state dependencies) so JVM unit tests run without Robolectric.
- Do not modify `AppTab`, `FavoritesViewModel` routing/sync logic, or Phase 2 Backlog endpoints.

## Acceptance Criteria
- [ ] `StationDetailCoordinator` loads real `C.BNI13294` compact 24h history + `/charging` telemetry (`totalPorts = 10` DC vs `station.totalPlugs = 14` with 4 AC 7kW ports) and produces `stats24h` with `fillRate == 39` (instead of `28%` from dividing by 14), `peakUsage == 9`, `avgUsage == 4`, and `peakHour == "9-10h"`.
- [ ] `StationDetailCoordinator` dispatches `totalBusy = telemetry.charging` (`7`) to `sendTelemetryUpdate` even when `station.powers` differs or uses `portsHtml` fallback.
- [ ] When `station.powers` is empty and `station.connectors` is blank, `StationDetailCoordinator` derives `portStatuses` from `telemetry.portsHtml`.
- [ ] `SearchStationRaw.toDomainStation()` maps `u`, `order`, and normalized `serviceInfo`, while legacy JSON without `serviceInfo` decodes cleanly to `emptyList()`.
- [ ] `NativeStationDetailSheetHelper` resolves `"Maintaining"` when `depotMaint == true`, produces localized maintenance notices for both `depotMaint` and `maintPorts > 0`, and formats all 10 EVCS amenity codes.
- [ ] Full regression suite (`./gradlew testDebugUnitTest` run by the coding agent during implementation) passes 100%.

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/ui/EvcsLatestProtocolEndToEndIntegrationTest.kt`
Test cases to include:
1. End-to-end `StationDetailCoordinator.selectStationForDetail` with `CompactBuckets` 24h history and `/charging` `totalPorts = 10` on a station whose static `powers` has 14 total plugs (10 DC + 4 AC 7kW): verifying `stats24h.fillRate == 39`, `peakUsage == 9`, `avgUsage == 4`, `peakHour == "9-10h"`, and `sendTelemetryUpdate` receiving `totalBusy == telemetry.charging`.
2. `StationDetailCoordinator` `parsePortsHtml` fallback when `station.powers` is empty and `station.connectors` is blank, verifying derived `portStatuses`.
3. `StationDetailCoordinator` graceful degradation on empty `CompactBuckets` (`count == 0`) or history timeout (`stats24h == null`, `isLoadingStats == false`, `isLoadingTelemetry == false`).
4. `SearchStationRaw` deserialization with `"u"`, `"serviceInfo"`, `"order"` from `Lastest-EVCS` payload, `toDomainStation()` normalization/deduplication, `Station.dcTotalPlugsOrFallback()`, and legacy `Station` JSON deserialization compatibility.
5. `NativeStationDetailSheetHelper` tests for `resolveEffectiveDepotStatus`, `buildMaintenanceNotice` (`depotMaint = true`, `maintPorts = 2`, healthy `null`), and `formatServiceAmenityLabel` for all 10 known codes plus unknown/blank codes.
