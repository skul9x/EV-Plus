# Plan: Station Availability Single Source of Truth (SSOT)

Created: 2026-12-20T11:38:53+07:00
Status: Pending Review

## Overview

Implement a real **Single Source of Truth (SSOT)** architecture for EV charging station availability across Nearby, Favorites, and Station Detail, grounded in the live API audit conducted at `(21.1533820, 106.1517591)` (Quế Võ, Bắc Ninh) on `2026-12-20` plus real EVCS captures from `Lastest-EVCS/` and `curl_capture_20261124_203142/`.

## Empirically Verified Findings Driving This Plan

1. **EVCS `chargingKw` is incomplete by design:**
   - Verified on `23` real EVCS capture stations: `10/23` (`43.5%`) diverge by `+1` to `+8` phantom free plugs when derived via `total - chargingKw`.
   - Low-wattage tiers (`7kW`, `3.5kW`) are omitted from `chargingKw` (`C.BNI0324`: `+8`, `C.BNI13760`: `+4`, `C.BNI0018`: `+4`, `C.BNI0311`: `+2`, `C.BNI0320`: `+2`, `C.BNI10054`: `+1`, `C.BNI12830`: `+1`).
   - Even when DC keys are present in `chargingKw`, `OUT_OF_SERVICE` / `UNAVAILABLE` plugs are omitted (`C.BNI0033`: `0/8` vs derived `2/8`; `C.BNI0127`: `1/4` vs derived `2/4`, confirmed live on HERE as `UNAVAILABLE: 1, OCCUPIED: 2, AVAILABLE: 1`; `C.BNI11059`: `20kW` has `1/2` free with `chargingKw["20"] == 0`).
2. **`POST /charging` `portsHtml` contains full per-tier availability (including AC 7kW):**
   - Verified on `C.BNI13294` and `C.BNI0311`, yet `StationDetailCoordinator` currently skips `parsePortsHtml()` whenever `derivedPorts` is non-empty.
   - `totalPorts`, `free`, and `charging` in `/charging` cover DC-only ports while `portsHtml` covers both DC and AC tiers.
3. **Timestamps already exist in both providers but are discarded:**
   - EVCS `POST /search` and `POST /charging` return unix epoch seconds in `"u": "<epochSec>.<sig>"`; `/charging` also returns base64url JSON in `"notify"` containing `ts`.
   - HERE EV API returns ISO-8601 UTC `lastUpdateTimestamp` at both station and connector levels (verified live across 50 stations).
4. **HERE EV API schema and mapper defects (verified live on 50 stations / 145 guns):**
   - `powerType` is always `null` in live responses; DC/AC metadata lives in `chargeCapacity` (e.g. `"400-400VDC, at max 150A"`) and `connectorType`.
   - `8/50` stations emit `depotStatus = "Out of Service"` (with spaces), failing all UI/Focus `"OutOfService"` checks.
   - `15/50` stations lose `3.7kW`, `6.9kW`, or `7.4kW` connectors under `carOnly = true` due to exact `{11.0, 22.0}` matching.
   - `totalNumberOfConnectors == sum(connectorStatuses.size)` on `50/50` stations (`0` mismatch), but mapper still fabricates `total = 1` when both fields are absent.
5. **Wattage rounding collision:**
   - EVCS `type: 3500` (`3.5kW`) is rounded via `roundToInt()` to `4kW` in `StationTelemetryParser` and `HereModelMapper`, breaking tier alignment and labels.
6. **Cross-screen desynchronization:**
   - `NearbyViewModel` lacks back-sync from `StationDetailCoordinator`.
   - `FavoritesViewModel` back-syncs even while `isLoadingTelemetry == true`, propagates synthetic `1/1` ports from `deriveInitialPortStatuses()`, and keeps stale `PowerPort` entries while summing totals only from `portStatuses`.
   - `EvcsTelemetryRepository.fetchStationTelemetrySnapshot()` omits `hasLiveTelemetry`, `depotMaint`, and `maintPorts`.
   - `FirestoreFavoritesRepository` reconciles missing powers using `maxOf(available)` / `maxOf(total)`.

## Architecture Overview

```mermaid
flowchart TD
    CH["POST /charging\n(portsHtml, notify.ts, u, maint)"] --> A1["EVCS Charging Adapter"]
    SE["POST /search\n(evsePowers, u)"] --> A2["EVCS Search Adapter"]
    HE["HERE EV API\n(connectorStatuses, lastUpdateTimestamp, chargeCapacity)"] --> A3["HERE Adapter"]
    CA["Firestore / Offline Cache\n(LOCAL_CACHE)"] --> A4["Cache Adapter"]

    A1 --> ST["StationAvailabilityStore\n(Singleton in AppContainer)"]
    A2 --> ST
    A3 --> ST
    A4 --> ST

    ST --> AR["StationAvailabilityArbitrator\n(Per-tier timestamp, validity, source priority)"]
    AR --> FL["StateFlow<Map<canonicalId, StationAvailabilitySnapshot>>"]

    FL --> NV["NearbyViewModel"]
    FL --> FV["FavoritesViewModel"]
    FL --> DC["StationDetailCoordinator"]
    FL -.-> FM["FocusModeTelemetryEngine (Out of scope — future hook)"]

    NV --> PR["AvailabilityProjector -> Station"]
    FV --> PR
    DC --> PR
```

### Approved Source Priority Order

1. **`EVCS_CHARGING_PORTS_HTML`** (`POST /charging` → `portsHtml` when parsed cleanly, complete, and valid)
2. **`EVCS_SEARCH`** (`POST /search` → `evsePowers[].numberOfAvailableEvse / totalEvse`)
3. **`HERE_EV_API`** (HERE → `connectorStatuses` with ISO-8601 `lastUpdateTimestamp`)
4. **`EVCS_CHARGING_KW_FALLBACK`** (`chargingKw` reference/fallback only — **never** used to derive free plugs via `total - chargingKw`)
5. **`LOCAL_CACHE`** (offline/Firestore baseline only — never overwrites valid live telemetry)

### Counting Unit Discipline

- Explicit `AvailabilityUnit` per tier/snapshot (`CONNECTOR`, `EVSE_PORT`, `STATION_AGGREGATE`, `UNKNOWN`).
- Never sum incompatible units blindly; preserve `unit` metadata alongside `powerWatts`, `source`, and `sourceTimestampMs`.

### Out of Scope

- `FocusModeTelemetryEngine` runtime refactor (deferred; keep `StationAvailabilityStore` API clean for future integration).
- Unrelated UI redesign, layout changes, routing, auth, or TTS changes.

## Phases

| Phase | File | Name | Status |
|---|---|---|---|
| 01 | [phase-01-ssot-models-timestamps-and-arbitration-store.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/plans/261220-1138-station-availability-ssot/phase-01-ssot-models-timestamps-and-arbitration-store.md) | SSOT Models, Timestamps, Arbitrator & Store | Completed |
| 02 | [phase-02-evcs-parsers-ports-html-and-search-adapters.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/plans/261220-1138-station-availability-ssot/phase-02-evcs-parsers-ports-html-and-search-adapters.md) | EVCS Parsers, `portsHtml` Priority & Search/Charging Adapters | Completed |
| 03 | [phase-03-here-mapper-enum-statuses-and-ac-compatibility.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/plans/261220-1138-station-availability-ssot/phase-03-here-mapper-enum-statuses-and-ac-compatibility.md) | HERE Mapper, Enum Statuses & AC Compatibility | Completed |
| 04 | [phase-04-repository-store-integration-and-cache-hardening.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/plans/261220-1138-station-availability-ssot/phase-04-repository-store-integration-and-cache-hardening.md) | Repository Store Integration & Cache Hardening | Pending |
| 05 | [phase-05-viewmodel-detail-sync-and-ssot-verification.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/plans/261220-1138-station-availability-ssot/phase-05-viewmodel-detail-sync-and-ssot-verification.md) | ViewModel & Detail Sync + Full SSOT Verification | Completed |

## Regression Test Matrix (1 File-Based Test Per Phase)

| Phase | Test File | Key Scenarios Covered |
|---|---|---|
| 01 | `StationAvailabilityStoreAndArbitrationTest.kt` | Exact `3500W` preservation, 8 connector states, timestamp parsing & skew, per-tier mixed timestamps, concurrency CAS, cache/error protection, future hook |
| 02 | `EvcsAvailabilityAdaptersAndPortsHtmlTest.kt` | `C.BNI0311`, `C.BNI0324`, `C.BNI0033`, `C.BNI0127`, `C.BNI0018`, `C.BNI0320`, `portsHtml` priority, no `total - chargingKw` free-plug inference, `maintPorts`/`depotMaint`, unit labels |
| 03 | `HereAvailabilityAdapterAndStatusNormalizationTest.kt` | HERE `Out of Service` enum normalization, `6.9kW`/`7.4kW`/`3.7kW`, `powerType=null` + `chargeCapacity`, `carOnly` vs `all`, no synthetic `total=1`, ISO-8601 timestamp |
| 04 | `RepositoryAvailabilityStoreIntegrationTest.kt` | `EvcsRepository` `/search` + HERE fallback, `EvcsTelemetryRepository` parity with `portsHtml`/`depotMaint`/`maintPorts`, API errors/403/429/timeout keeping snapshot, Firestore no `maxOf` |
| 05 | `CrossScreenAvailabilitySsotSyncTest.kt` | Shared `StationAvailabilityStore` across Nearby, Favorites, and Station Detail; zero synthetic `1/1`; no stale back-sync during loading; zero redundant API calls |

## Verification Gate (After Implementation)

- `./gradlew :app:testDebugUnitTest`
- `./gradlew :app:lintRelease`
