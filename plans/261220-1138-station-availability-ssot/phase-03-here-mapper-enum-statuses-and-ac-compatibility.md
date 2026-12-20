# Phase 03: HERE Mapper, Enum Statuses & AC Compatibility

Status: Completed
Dependencies: Phase 01 (`StationAvailabilityModels`, `AvailabilityTimestampParser`), Phase 02 (`StationAvailabilityAdapters.kt`)

## Objective

Harden HERE EV API DTOs, enum-based status normalization, timestamp parsing, power classification, and `carOnly` vs `all` compatibility logic based on the live 50-station audit at `(21.1533820, 106.1517591)`. Add `fromHereStation(...)` to `StationAvailabilityAdapters.kt` so HERE integrates cleanly into `StationAvailabilityStore` without synthetic counts, `"Out of Service"` string bugs, or dropped `6.9kW`/`7.4kW` connectors.

## Scope

- Extend `HereEvStation`, `HereConnector`, and `HereConnectorStatus` DTOs with `lastUpdateTimestamp`, `totalNumberOfConnectors`, and `chargeCapacity`.
- Replace stringly-typed status checks in `HereEvModels.kt` with `ConnectorAvailabilityState` and `DepotAvailabilityStatus` enums.
- Fix `"Out of Service"` (space bug) to canonical `DepotAvailabilityStatus.OUT_OF_SERVICE` projecting strictly to `"OutOfService"`.
- Classify `PowerClass` (`DC` vs `AC`) using `powerType`, `chargeCapacity` (VDC/VAC), and `connectorType` (since live HERE responses emit `powerType = null`).
- Preserve exact watt ratings (`3700L`, `6900L`, `7400L`, `11000L`, `20000L`, `22000L`, `30000L`, `60000L`, `120000L`, etc.) and stop dropping `6.9kW`/`7.4kW` solely because of `{11.0, 22.0}`.
- Remove synthetic `total = 1` fabrication when statuses and `numberOfConnectors` are missing.
- Add `fromHereStation(...)` adapter in `StationAvailabilityAdapters.kt`.

## Requirements

### Functional
- **DTO additions (all nullable with defaults for backward compatibility):**
  - `HereEvStation`: `val lastUpdateTimestamp: String? = null`, `val totalNumberOfConnectors: Int? = null`.
  - `HereConnector`: `val lastUpdateTimestamp: String? = null`, `val chargeCapacity: String? = null`.
  - `HereConnectorStatus`: `val cpoConnectorId: String? = null`, `val lastUpdateTimestamp: String? = null`.
- **Enum-based status normalization:**
  - Map HERE `state` values to `ConnectorAvailabilityState`:
    - `"AVAILABLE"` -> `AVAILABLE`
    - `"PREPARING"`, `"CHARGING_PENDING"` -> `PREPARING`
    - `"OCCUPIED"`, `"CHARGING"`, `"IN_USE"` -> `CHARGING`
    - `"RESERVED"` -> `RESERVED`
    - `"UNAVAILABLE"`, `"BLOCKED"`, `"OFFLINE"` -> `UNAVAILABLE`
    - `"FAULTED"`, `"ERROR"` -> `FAULTED`
    - `"OUT_OF_SERVICE"` -> `OUT_OF_SERVICE` mapped to `MAINTENANCE` or `OUT_OF_SERVICE` depot status (per-connector state: `UNAVAILABLE`/`MAINTENANCE`; station-level when all connectors are `OUT_OF_SERVICE` -> `DepotAvailabilityStatus.OUT_OF_SERVICE`, projecting strictly to `"OutOfService"`!)
    - `"MAINTENANCE"`, `"UNDER_MAINTENANCE"` -> `MAINTENANCE`
    - Anything else / blank -> `UNKNOWN`
  - Ensure `ConnectorAvailabilityState.AVAILABLE` is the **only** state counted as available.
  - Ensure depot-level status resolves strictly via `DepotAvailabilityStatus`:
    - All connectors `MAINTENANCE` -> `DepotAvailabilityStatus.MAINTENANCE` (`"Maintaining"`).
    - All connectors `OUT_OF_SERVICE` / `UNAVAILABLE` / `FAULTED` -> `DepotAvailabilityStatus.OUT_OF_SERVICE` (`"OutOfService"`).
    - Any connector `AVAILABLE` -> `DepotAvailabilityStatus.AVAILABLE` (`"Normal"`).
    - Verified `total > 0 && available == 0` with occupied/preparing/reserved connectors -> `DepotAvailabilityStatus.OCCUPIED` (`"Occupied"`).
    - No verified connectors -> `DepotAvailabilityStatus.UNKNOWN` (`"Unknown"`).
- **Power class & connector compatibility (fixing `powerType == null` and `6.9kW` / `7.4kW`):**
  - Determine `PowerClass` via:
    1. `powerType` if non-null (`contains("DC")` -> `DC`; `contains("AC")` -> `AC`).
    2. `chargeCapacity` if non-null (`contains("VDC")` -> `DC`; `contains("VAC")` -> `AC`).
    3. `connectorType.name` / `id` if indicative (`"combo"`, `"CCS"`, `"CHAdeMO"`, `"34"` -> `DC`; `"type 2"` without `"combo"` -> `AC`).
    4. Watt fallback: `powerWatts >= 20_000L && powerWatts != 22_000L` -> `DC`; else `AC` if `powerWatts > 0L`, else `UNKNOWN`.
  - Distinguish `carOnly` vs `all` properly:
    - **`all` (`dcOnly = false, carOnly = false`):** Include all verified connectors (including `3.7kW`, `6.9kW`, `7.4kW`, `11kW`, `22kW`, DC `>= 20kW`).
    - **`carOnly` (`dcOnly = false, carOnly = true`):** Include all `DC` connectors (`>= 20kW`, excluding `22kW` AC) AND all car-compatible `AC` connectors — defined as Type 2 / Mennekes / car AC connectors **including `6.9kW`, `7.4kW`, `11kW`, and `22kW`**, while excluding low-power scooter-only outlets (`<= 3.7kW` unless explicitly Type 2 / car connector).
    - **`dcOnly` (`dcOnly = true`):** Include only `PowerClass.DC` connectors (`>= 20kW`, excluding `22kW` AC).
    - **Existing AC smart filter compatibility:** Keep `hasAvailableAcConnector()` strictly aligned with business rules for the dedicated AC discovery filter (`SmartFilterMode.AC` / `isAc()`), **while ensuring** `HereModelMapper.mapStationToDomain` / `fromHereStation` does not silently drop `6.9kW`/`7.4kW` car AC ports during regular nearby/favorites fallback!
- **Exact watts & unit discipline:**
  - Replace rounding of fractional kW in `normalizeToPowerWatts(...)` so `3.7kW` stays `3700L`, `6.9kW` stays `6900L`, `7.4kW` stays `7400L`, `11.0kW` stays `11000L`, `20.0kW` stays `20000L`, `22.0kW` stays `22000L`. Keep standard DC tier snapping strictly for VinFast DC ratings (`25..35` -> `30000L`, `50..70` -> `60000L`, `110..130` -> `120000L`, `140..170` -> `150000L`, `230..270` -> `250000L`, `340..380` -> `360000L`) **only when `powerClass == PowerClass.DC`**.
  - Tag HERE tiers with `AvailabilityUnit.CONNECTOR` (each `connectorStatus` represents a physical connector/gun, matching live `totalNumberOfConnectors == sum(statuses.size)` verification).
- **Timestamp handling:**
  - Parse connector-level `lastUpdateTimestamp` first; fall back to station-level `lastUpdateTimestamp` (normalized to UTC epoch millis via `AvailabilityTimestampParser.parseIso8601UtcMs`).
- **No synthetic `total = 1`:**
  - When a connector has empty `connectorStatuses` and `numberOfConnectors == null` and `numberOfAvailable == null`: emit `hasVerifiedTelemetry = false`, `reportedTotal = null`, `reportedAvailable = null`, `validity = UNVERIFIED` (zero fabricated plugs).
  - When `connectorStatuses` is empty but `numberOfAvailable != null && numberOfConnectors != null`: record `AVAILABLE = avail.coerceIn(0, total)`, remainder `UNKNOWN`, `validity = DEGRADED_PARTIAL`.

### Non-Functional
- Keep `HereEvApiClient` HTTP request URLs, headers, timeouts, and OAuth/apiKey fallback untouched.
- Zero new Gradle dependencies.

## How to Implement

1. **Modify `HereEvModels.kt`:**
   - Add `lastUpdateTimestamp`, `totalNumberOfConnectors`, `chargeCapacity`, and `cpoConnectorId` fields to DTOs.
   - Add `HereConnectorStatus.toAvailabilityState(): ConnectorAvailabilityState` and `HereConnector.resolvePowerClass(): PowerClass`.
   - Add `HereConnector.isCarCompatibleAcConnector` (includes `6.9kW`, `7.4kW`, `11kW`, `22kW` or Type 2 AC, excludes scooter-only `<= 3.7kW`) and keep `isCarAcCharging` / `hasAvailableAcConnector()` clearly documented for the legacy `11kW`/`22kW` SmartFilter AC mode (`fetchNearbyAvailableAcStations`).
   - Update `HereModelMapper.normalizeToPowerWatts(powerKw: Double, powerClass: PowerClass = ...)` so fractional AC tiers (`3.7kW`, `6.9kW`, `7.4kW`) preserve exact watts.
   - Update `HereModelMapper.aggregatePowerTiers(...)` to eliminate `if (avail > 0) avail else 1`, track exact `ConnectorAvailabilityState` counts, parse ISO-8601 timestamps, and respect `dcOnly` / `carOnly` / `all`.
   - Update `HereModelMapper.mapStationToDomain(...)` to delegate status derivation to `DepotAvailabilityStatus` and emit `"OutOfService"` (no spaces!) instead of `"Out of Service"`.
2. **Modify `StationAvailabilityAdapters.kt`:**
   - Add `fromHereStation(hereStation: HereEvStation, dcOnly: Boolean = false, carOnly: Boolean = true, fetchedAtMs: Long): StationAvailabilitySnapshot` reusing the exact enum mapping, power class inference, `AvailabilityUnit.CONNECTOR`, and ISO-8601 timestamp parsing.
   - Set `hasDcOnlyScope = dcOnly`.
   - Set `displayStationId` to `hereStation.cpoId?.takeIf { it.isNotBlank() } ?: hereStation.id`.

## Files to Create/Modify

- Modify: `app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt`
- Modify: `app/src/main/java/com/evcs/favorites/domain/availability/StationAvailabilityAdapters.kt`
- Create (Test): `app/src/test/java/com/evcs/favorites/domain/availability/HereAvailabilityAdapterAndStatusNormalizationTest.kt`

## Dependencies

- Phase 01 completed (`StationAvailabilityModels`, `AvailabilityTimestampParser`).
- Phase 02 completed (`StationAvailabilityAdapters.kt`).

## Constraints

- Do not alter `HereEvApiClient` auth flow, endpoints, or timeouts.
- Do not break existing `SmartFilterMode.AC` (`11kW`/`22kW`) business semantics in `SmartFilterModels.kt` or `fetchNearbyAvailableAcStations`.
- Never compare raw status strings outside the single enum mapper helper in `HereEvModels.kt`.
- Never return `"Out of Service"` (with spaces) anywhere from `HereModelMapper`.

## Acceptance Criteria

- Live-captured `C.BNI5132` (`6.9kW`, `OUT_OF_SERVICE: 1`, `lastUpdateTimestamp = "2026-12-18T20:55:30.000Z"`) maps to `DepotAvailabilityStatus.OUT_OF_SERVICE` -> `"OutOfService"`, `powerWatts = 6900L`, `totalPlugs = 1` under `carOnly = true` (and `all`), `totalAvailablePlugs = 0`.
- Live-captured `C.BNI0504` (`powerType = null`, `chargeCapacity = "400-400VDC, at max 150A"`, `AVAILABLE: 11, OCCUPIED: 3, OUT_OF_SERVICE: 12`, `lastUpdateTimestamp = "2026-12-20T04:01:43.000Z"`) classifies as `PowerClass.DC`, `11/26` available, `totalPlugs = 26`, `AvailabilityUnit.CONNECTOR`, and exact epoch-ms timestamp.
- Live-captured `C.BNI0127` (`AVAILABLE: 1, OCCUPIED: 2, UNAVAILABLE: 1`) classifies `UNAVAILABLE: 1` distinctly and reports `1/4` available.
- `7.4kW` AC connector is retained under both `carOnly = true` and `all` with exact `7400L` watts.
- `3.7kW` scooter outlet is excluded under `carOnly = true` (non-Type-2) and retained under `all` with exact `3700L` watts.
- Missing `connectorStatuses` + missing `numberOfConnectors` yields `hasVerifiedTelemetry = false`, `totalPlugs = 0`, `totalAvailablePlugs = 0` (no synthetic `1/1`).
- All tests in `HereAvailabilityAdapterAndStatusNormalizationTest.kt` pass.

## Comprehensive File-Based Test

- **`app/src/test/java/com/evcs/favorites/domain/availability/HereAvailabilityAdapterAndStatusNormalizationTest.kt`**
  - Verify all 8 `ConnectorAvailabilityState` mappings plus `OUT_OF_SERVICE` and unknown/blank strings.
  - Replay `C.BNI5132` (`6.9kW` + `OUT_OF_SERVICE` + `"OutOfService"` projection, fixing the space bug).
  - Replay `C.BNI0504` (`powerType = null`, `chargeCapacity = "400-400VDC, at max 150A"`, `11/26`, `OUT_OF_SERVICE: 12`, ISO-8601 UTC timestamp).
  - Replay `C.BNI0127` (`UNAVAILABLE: 1`, `OCCUPIED: 2`, `AVAILABLE: 1` -> `1/4`).
  - Replay `C.BNI0012` (all 8 guns `OUT_OF_SERVICE` across `30kW`/`20kW`/`3.7kW` -> `"OutOfService"`, `carOnly` retains `30kW`/`20kW` = `0/6`, `all` retains `0/8`).
  - Verify `7.4kW` (`7400L`) and `6.9kW` (`6900L`) are preserved under `carOnly = true` and `all`, while scooter-only `3.7kW` (`3700L`) is excluded under `carOnly = true` and included under `all`.
  - Verify `dcOnly = true` strictly excludes AC tiers (`6.9kW`, `7.4kW`, `11kW`, `22kW`) and sets `hasDcOnlyScope = true`.
  - Verify missing statuses and missing counts produce `UNVERIFIED` / `0/0` (no synthetic `1/1`).
  - Verify `AvailabilityUnit.CONNECTOR` tagging and exact ISO-8601 UTC millisecond conversion (including connector timestamp overriding older station timestamp).
