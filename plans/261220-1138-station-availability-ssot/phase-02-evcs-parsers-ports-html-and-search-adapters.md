# Phase 02: EVCS Parsers, `portsHtml` Priority & Search/Charging Adapters

Status: Completed
Dependencies: Phase 01 (`StationAvailabilityModels`, `AvailabilityTimestampParser`)

## Objective

Upgrade EVCS telemetry parsing and create pure Kotlin adapters (`EvcsSearchAvailabilityAdapter`, `EvcsChargingAvailabilityAdapter`, and `AvailabilityStationProjector`) so that:
- `POST /charging` `portsHtml` is parsed as the highest-priority complete source (including AC `7kW` / `3.5kW`).
- `POST /search` `evsePowers` is the primary second source (with `u` timestamp preserved).
- `chargingKw` is strictly a reference/last-resort busy-count fallback — never used to compute free plugs via `total - chargingKw`.
- Exact wattages (especially `3500W` = `3.5kW`) are preserved without `roundToInt()` collision.

## Scope

- Extend `StationTelemetry` with `notify: String? = null`, `sourceTimestampMs: Long? = null`, and `fetchedAtMs: Long = 0L`.
- Update `StationTelemetryParser` to parse `notify`, extract `sourceTimestampMs`, parse `portsHtml` with exact watts and maintenance/off indicators, remove synthetic `maxOf(busyCount, 1)`, and stop blind top-down `maintPorts` subtraction.
- Create `StationAvailabilityAdapters.kt` containing EVCS search adapter, EVCS charging adapter, cache adapter, and `projectToStation(...)` + `toPortStatuses(...)`.

## Requirements

### Functional
- **Source priority strictly enforced inside `fromChargingTelemetry(...)`:**
  1. When `portsHtml` parses cleanly into valid non-empty tiers (all `total > 0`, `0 <= available <= total`): emit `AvailabilitySource.EVCS_CHARGING_PORTS_HTML` with `validity = VALID` (or `DEGRADED_PARTIAL` if `telemetry.isPartial == true` or known tiers from `basePowers` are missing in `portsHtml`). **Do not** subtract `maintPorts` again from already-reported `portsHtml` tiers (avoids double deduction).
  2. When `portsHtml` is absent/empty/unparseable: emit `AvailabilitySource.EVCS_CHARGING_KW_FALLBACK` with `validity = DEGRADED_PARTIAL` and `hasDcOnlyScope = true` (when `busyByKw` is non-empty). **Do not** compute `available = total - busyByKw` as verified free plugs; record `CHARGING` counts from `busyByKw` and mark remaining slots `UNKNOWN` with `reportedAvailable = null` / `hasVerifiedTelemetry = false` for free-plug purposes so `StationAvailabilityArbitrator` never fabricates free `7kW` / `3.5kW` / `UNAVAILABLE` plugs (fixing `C.BNI0311`, `C.BNI0324`, `C.BNI0033`, `C.BNI0127`, `C.BNI0018`, `C.BNI0320`, `C.BNI11059`).
  3. If `depotMaint == true`: force `DepotAvailabilityStatus.MAINTENANCE`, `available = 0` on all tiers, preserve `maintPorts` metadata.
  4. If `maintPorts > 0` without per-tier breakdown: store in `unallocatedMaintenanceCount` rather than subtracting blindly from the highest kW DC tier.
- **EVCS `fromSearchStation(raw, fetchedAtMs)`:**
  - Extract `sourceTimestampMs = AvailabilityTimestampParser.parseEvcsUTokenMs(raw.u)`.
  - Preserve exact `type` watts from `evsePowers` (e.g., `3500L` stays `3500L`, label `"3.5kW"`, never `4000L` / `"4kW"`).
  - For each tier with `totalEvse > 0`: record `AVAILABLE = numberOfAvailableEvse.coerceIn(0, totalEvse)`. If `chargingKw` has a matching exact tier key (matching exact kW or `3.5` for `3500L`), record `CHARGING = minOf(charging, totalEvse - available)`; any remaining `totalEvse - available - charging` must be recorded as `UNAVAILABLE` (or `UNKNOWN`) — never as `AVAILABLE`.
  - Tag unit as `AvailabilityUnit.EVSE_PORT` (matching EVCS `evsePowers.totalEvse` / `numberOfAvailableEvse` semantics).
  - If `evsePowers` is empty or all `totalEvse <= 0`: mark `validity = UNVERIFIED` and `totalPlugs = 0` (never synthesize `1/1`).
- **`parsePortsHtml(...)` exact wattage support:**
  - Convert matched decimal kW directly to exact watts via `(kwDouble * 1000.0).roundToLong()` (so `3.5kW` -> `3500L`, `6.9kW` -> `6900L`, `7kW` -> `7000L`, `7.4kW` -> `7400L`, `120kW` -> `120000L`).
  - Detect per-pill maintenance text (e.g., `"bảo trì"`) and map those ports to `MAINTENANCE` (`available = 0`).
  - Avoid silently dropping decimal tiers or merging `3.5kW` with `4kW`.
- **`projectToStation(station, snapshot)` and `toPortStatuses(snapshot)`:**
  - Project `powers`, `totalAvailablePlugs`, `totalPlugs`, `depotStatus`, and `connectors` atomically from `snapshot.tiers` so `station.totalAvailablePlugs == station.powers.sumOf { it.availablePlugs }` always holds.
  - Keep existing `PowerPort` compatibility (`typeWatts`, `label`, `availablePlugs`, `totalPlugs`, `displayString`).

### Non-Functional
- Maintain source compatibility with existing `StationTelemetryParser.derivePortStatuses(...)` overloads for callers/tests not yet migrated until Phase 04/05, while deprecating blind `maintPorts` subtraction and synthetic `maxOf(busyCount, 1)`.
- Zero Android framework dependencies.

## How to Implement

1. **Modify `StationTelemetryModels.kt`:**
   - Add `val notify: String? = null`, `val sourceTimestampMs: Long? = null`, `val fetchedAtMs: Long = 0L` (with default values for backward compatibility) to `StationTelemetry`.
   - Add `val powerWatts: Long = kw * 1000L` (defaulted) to `StationPortStatus` so `3500L` (`3.5kW`) is preserved when converting to/from UI pills.
2. **Modify `StationTelemetryParser.kt`:**
   - Add `val notify: String? = null` to `ChargingResponseRaw`.
   - Extract `sourceTimestampMs = AvailabilityTimestampParser.parseEvcsNotifyTimestampMs(raw.notify) ?: AvailabilityTimestampParser.parseEvcsUTokenMs(raw.u)` in `parseChargingResponse(...)`.
   - Upgrade `parsePortsHtml(...)` to populate exact `powerWatts` (`(kwDouble * 1000.0).roundToLong()`) and expose a structured helper `parsePortsHtmlTiers(portsHtml: String?)` returning parsed tier records (exact `powerWatts`, `label`, `available`, `total`, `isMaintenance`, `isOffClass`).
   - In `derivePortStatuses(...)` (legacy overloads kept for compatibility): stop collapsing `3500W` to `4kW` when matching exact watts; avoid fabricating `total = 1` when `totalFromPower == null && totalFromConnector == null && busyCount == 0`; store `maintPorts` as non-destructive metadata rather than deducting from highest kW tier.
   - Do **not** remove `parseAccessTokens`, `parse24hHistory`, `parse24hHistoryData`, `isLockedTicker`, or `sanitizeForecast`.
3. **Create `StationAvailabilityAdapters.kt`:**
   - `fromSearchStation(raw: SearchStationRaw, fetchedAtMs: Long): StationAvailabilitySnapshot`
   - `fromChargingTelemetry(stationId: String, telemetry: StationTelemetry, baseTiers: List<PowerTierAvailability> = emptyList(), baseConnectors: String? = null, fetchedAtMs: Long = telemetry.fetchedAtMs): StationAvailabilitySnapshot`
   - `fromCachedStation(station: Station, fetchedAtMs: Long): StationAvailabilitySnapshot` (always emits `LOCAL_CACHE` with `serverTimestampMs = null` so live data always supersedes cache)
   - `projectToStation(station: Station, snapshot: StationAvailabilitySnapshot): Station`
   - `toPortStatuses(snapshot: StationAvailabilitySnapshot): List<StationPortStatus>`

## Files to Create/Modify

- Modify: `app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt`
- Modify: `app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt`
- Create: `app/src/main/java/com/evcs/favorites/domain/availability/StationAvailabilityAdapters.kt`
- Create (Test): `app/src/test/java/com/evcs/favorites/domain/availability/EvcsAvailabilityAdaptersAndPortsHtmlTest.kt`

## Dependencies

- Phase 01 completed (`StationAvailabilityModels`, `AvailabilityTimestampParser`, `StationAvailabilityArbitrator`).

## Constraints

- Never derive free plugs from `total - chargingKw` in `fromChargingTelemetry(...)` or `StationAvailabilityAdapters`.
- Never alter `POST /search` or `POST /charging` request payloads, HMAC signing, headers, or URLs.
- Keep `StationDetail` UI layout and `StationCard` layout untouched.
- Never log tokens, cookies, or raw `u`/`notify` signatures.

## Acceptance Criteria

- `C.BNI0311` (`portsHtml` with `120kW 0/4`, `60kW 0/2`, `7kW 2/4`, `totalPorts=6`, `chargingKw={60:2,120:4}`) produces `totalAvailablePlugs == 2`, `totalPlugs == 10`, `dcAvailable == 0`, `dcTotal == 6`, `acAvailable == 2`, `acTotal == 4` with source `EVCS_CHARGING_PORTS_HTML`.
- When `portsHtml` is missing, `chargingKw` fallback does **not** report phantom free `7kW` (`4/4`) or phantom free `80kW` (`2/6`) or phantom free `60kW` (`2/4`).
- `C.BNI0018` and `C.BNI0320` preserve exact `3500L` (`"3.5kW"`) tier identity and labels end-to-end.
- `C.BNI0324`, `C.BNI0033`, and `C.BNI0127` produce exact server-reported `evsePowers` free counts (`4/16`, `0/8`, `1/4`) with non-available remainder classified as `UNAVAILABLE`/`UNKNOWN` rather than free.
- `depotMaint == true` forces `MAINTENANCE` and `0` free across all tiers; `maintPorts > 0` without per-tier breakdown populates `unallocatedMaintenanceCount` without corrupting high-kW DC tiers.
- `projectToStation(...)` guarantees `totalAvailablePlugs == powers.sumOf { it.availablePlugs }` and `totalPlugs == powers.sumOf { it.totalPlugs }`.
- All tests in `EvcsAvailabilityAdaptersAndPortsHtmlTest.kt` pass.

## Comprehensive File-Based Test

- **`app/src/test/java/com/evcs/favorites/domain/availability/EvcsAvailabilityAdaptersAndPortsHtmlTest.kt`**
  - Replay real redacted `C.BNI0311` `/search` + `/charging` payloads (both missing `7kW` in `chargingKw` and full `portsHtml`).
  - Replay real redacted `C.BNI13294` `/search` + `/charging` payloads verifying `notify.ts` / `u` timestamp extraction and DC-only `totalPorts=10` vs full `portsHtml` total `14`.
  - Replay `C.BNI0324` (`7kW` `0/8` missing from `chargingKw`, verify `4/16`, never `12/16`).
  - Replay `C.BNI0033` (`150kW 0/2`, `80kW 0/6`, `chargingKw={80:4,150:2}`, verify `0/8`, never `2/8`).
  - Replay `C.BNI0127` (`60kW 1/4`, `chargingKw={60:2}`, verify `1/4` with 1 `UNAVAILABLE` plug, never `2/4`).
  - Replay `C.BNI0018` and `C.BNI0320` verifying `3500L` (`"3.5kW"`) is never collapsed to `4000L` (`"4kW"`).
  - Verify `portsHtml` missing / malformed / `partial=true` falls back to `EVCS_CHARGING_KW_FALLBACK` (`DEGRADED_PARTIAL`, `hasDcOnlyScope=true`) without fabricating free plugs.
  - Verify `depotMaint == true` forces `0` free and `MAINTENANCE`, and `maintPorts > 0` populates `unallocatedMaintenanceCount` without double-deducting `portsHtml` or corrupting DC tiers.
  - Verify `projectToStation(...)` invariants and `AvailabilityUnit.EVSE_PORT` tagging.
