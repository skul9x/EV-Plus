# Phase 01: SSOT Models, Timestamps, Arbitrator & Store

Status: Completed
Dependencies: None

## Objective

Establish the pure Kotlin Single Source of Truth (SSOT) foundation under `com.evcs.favorites.domain.availability`: immutable snapshot and tier models, canonical ID and exact wattage normalization, unified epoch-millisecond timestamp parsing, per-tier arbitration rules, and a thread-safe bounded `StationAvailabilityStore` suitable for Nearby, Favorites, Station Detail, and future `FocusModeTelemetryEngine` integration.

## Scope

- Create immutable domain models representing all 8 connector states, depot statuses, availability sources, validity levels, counting units, and power classes.
- Implement normalized timestamp extraction utilities for EVCS (`u` token, `notify.ts` base64url JSON) and HERE (`lastUpdateTimestamp` ISO-8601 UTC).
- Implement `StationAvailabilityArbitrator` handling cross-source precedence, timestamp ordering, per-tier mixed timestamps, validity/error protection, and non-destructive tier merging.
- Implement `StationAvailabilityStore` as a lock-free `StateFlow`-backed, bounded in-memory singleton store.

## Requirements

### Functional
- Support all 8 canonical connector states in `ConnectorAvailabilityState`: `AVAILABLE`, `PREPARING`, `CHARGING`, `RESERVED`, `UNAVAILABLE`, `FAULTED`, `MAINTENANCE`, `UNKNOWN`. Only `AVAILABLE` counts toward free plug totals; `UNKNOWN`, `UNAVAILABLE`, `FAULTED`, `MAINTENANCE`, `PREPARING`, `CHARGING`, and `RESERVED` must never count as available.
- Support canonical `DepotAvailabilityStatus`: `AVAILABLE`, `OCCUPIED`, `MAINTENANCE`, `OUT_OF_SERVICE`, `UNKNOWN`, with a single converter to legacy UI strings (`"Normal"`, `"Occupied"`, `"Maintaining"`, `"OutOfService"`, `"Unknown"`).
- Enforce approved `AvailabilitySource` ranking:
  1. `EVCS_CHARGING_PORTS_HTML`
  2. `EVCS_SEARCH`
  3. `HERE_EV_API`
  4. `EVCS_CHARGING_KW_FALLBACK` (reference/busy-only fallback — never allowed to fabricate free plugs)
  5. `LOCAL_CACHE`
- Support `AvailabilityUnit` (`CONNECTOR`, `EVSE_PORT`, `STATION_AGGREGATE`, `UNKNOWN`) so callers cannot silently add heterogeneous counts.
- Preserve exact `powerWatts` values (e.g., `3500L` for `3.5kW`, `3700L` for `3.7kW`, `6900L` for `6.9kW`, `7000L` for `7kW`, `7400L` for `7.4kW`, `11000L`, `20000L`, `22000L`, `30000L`, `60000L`, `80000L`, `120000L`, `150000L`, `250000L`, `360000L`). Never call `roundToInt()` to collapse `3500W` into `4000W`.
- Preserve per-tier `source`, `sourceTimestampMs`, `fetchedAtMs`, `unit`, and `validity` on every `PowerTierAvailability` entry so mixed-timestamp merges never masquerade as a single uniform timestamp.
- Canonicalize station IDs via `canonicalStationId(id)` (`trim().lowercase().removePrefix("c.")`).
- Never fabricate synthetic `total = 1` or `available = 1` when telemetry is absent (`reportedTotal = null`, `hasVerifiedTelemetry = false`, computed `totalPlugs = 0`, `totalAvailablePlugs = 0`).
- Expose `StationAvailabilitySnapshot` invariants:
  - `totalAvailablePlugs`, `totalPlugs`, `dcAvailablePlugs`, `dcTotalPlugs`, `acAvailablePlugs`, `acTotalPlugs` computed strictly from `tiers`.
  - If `depotStatus == MAINTENANCE || depotStatus == OUT_OF_SERVICE` or `!hasVerifiedTelemetry`, `totalAvailablePlugs == 0`.
  - Snapshot-level `hasMixedTierTimestamps` flag is `true` when verified tiers have distinct `sourceTimestampMs` values or distinct `source` values.
  - Snapshot-level `oldestTierTimestampMs` and `newestTierTimestampMs` expose real time span when tiers come from different moments.
- Expose `StationAvailabilityStore` API ready for future `FocusModeTelemetryEngine` integration (`snapshots: StateFlow<Map<String, StationAvailabilitySnapshot>>`, `getSnapshot(stationId)`, `observeStation(stationId)`, `publish(snapshot)`, `publishAll(snapshots)`, `clear()`).

### Non-Functional
- Pure Kotlin (no Android framework dependencies) for fast JVM unit testing.
- All Compose-observed models annotated `@Immutable`.
- Zero blocking locks on the read path; updates use `MutableStateFlow.update` CAS semantics with deterministic arbitration.
- Bounded memory capacity (default `500` entries with LRU eviction protecting optional pinned station IDs such as active detail / favorites).

## How to Implement

1. **Create `StationAvailabilityModels.kt`:**
   - Define enums: `ConnectorAvailabilityState`, `DepotAvailabilityStatus`, `AvailabilitySource`, `AvailabilityValidity`, `AvailabilityUnit`, `PowerClass` (`DC`, `AC`, `UNKNOWN`).
   - Define `canonicalStationId(rawId: String): String`.
   - Define `formatPowerWattsLabel(powerWatts: Long): String` that prints integer kW when divisible by `1000L` (e.g., `60000L` -> `"60kW"`) and trims trailing decimals otherwise (e.g., `3500L` -> `"3.5kW"`, `6900L` -> `"6.9kW"`, `7400L` -> `"7.4kW"`, `3700L` -> `"3.7kW"`).
   - Define `PowerTierAvailability` with `powerWatts: Long`, `label: String`, `powerClass: PowerClass`, `unit: AvailabilityUnit`, `source: AvailabilitySource`, `validity: AvailabilityValidity`, `stateCounts: Map<ConnectorAvailabilityState, Int>`, `reportedTotal: Int?`, `reportedAvailable: Int?`, `hasVerifiedTelemetry: Boolean`, `sourceTimestampMs: Long?`, `fetchedAtMs: Long`.
   - Define `StationAvailabilitySnapshot` with `canonicalId`, `displayStationId`, `source`, `validity`, `depotStatus`, `tiers` (sorted descending by `powerWatts`), `unallocatedMaintenanceCount: Int = 0`, `serverTimestampMs: Long?`, `fetchedAtMs: Long`, `hasDcOnlyScope: Boolean = false`, `rawNotice: String? = null`, plus derived aggregate properties and `hasMixedTierTimestamps` / `oldestTierTimestampMs` / `newestTierTimestampMs`.
   - Include `DepotAvailabilityStatus.fromLegacyString(raw: String?): DepotAvailabilityStatus` and `toLegacyStationStatus(): String`.
2. **Create `AvailabilityTimestampParser.kt`:**
   - `parseEvcsUTokenMs(uToken: String?): Long?`: extract numeric prefix before `.`, convert epoch seconds to epoch millis (guarding against already-millis values `>= 100_000_000_000L`).
   - `parseEvcsNotifyTimestampMs(notifyToken: String?): Long?`: base64url-decode payload segment before `.` (no Android `Base64` dependency — use `java.util.Base64.getUrlDecoder()` with padding), parse JSON `"ts"` field, convert seconds to millis. Return `null` cleanly on malformed input without throwing.
   - `parseIso8601UtcMs(raw: String?): Long?`: parse ISO-8601 UTC strings like `"2026-12-20T04:01:43.000Z"` via `java.time.Instant.parse` (with `OffsetDateTime` fallback) returning epoch millis, or `null` on failure.
   - Normalize all timestamps strictly to UTC epoch milliseconds.
3. **Create `StationAvailabilityArbitrator.kt`:**
   - Implement `resolve(current: StationAvailabilitySnapshot?, incoming: StationAvailabilitySnapshot, freshTieWindowMs: Long = 15_000L): StationAvailabilitySnapshot?` (returns `null` if `incoming` is `INVALID` and `current` is `null`).
   - Rules:
     1. Reject `incoming.validity == INVALID`.
     2. If `current == null`, accept `incoming`.
     3. Never let `LOCAL_CACHE` or `UNVERIFIED` overwrite `VALID` or `DEGRADED_PARTIAL` live snapshots.
     4. Always allow valid live snapshots to overwrite `LOCAL_CACHE` or `UNVERIFIED`.
     5. For two live snapshots, perform **per-tier arbitration** keyed by exact `powerWatts`:
        - Compare `effectiveTimestampMs`: when both tiers have `sourceTimestampMs`, strictly newer timestamp wins; equal timestamps tie-break by `validity` -> `sourceRank` (`EVCS_CHARGING_PORTS_HTML` > `EVCS_SEARCH` > `HERE_EV_API` > `EVCS_CHARGING_KW_FALLBACK` > `LOCAL_CACHE`).
        - When one or both lack `sourceTimestampMs`, compare `fetchedAtMs` only if difference `> freshTieWindowMs`; within the tie window prefer `validity` -> `sourceRank`.
        - Never drop a valid existing tier just because `incoming` omitted it (e.g., `hasDcOnlyScope == true` or partial payload), **unless** `incoming` is a strictly newer, complete full-station source (`EVCS_CHARGING_PORTS_HTML` or `EVCS_SEARCH` with `hasDcOnlyScope == false` and `validity == VALID`).
        - Never add tiers from incompatible `AvailabilityUnit`s without keeping unit tags explicit on each tier.
     6. Recompute snapshot-level `depotStatus`, `validity`, `source`, `serverTimestampMs`, and `fetchedAtMs` faithfully from the winning/merged tiers. Preserve per-tier `source` and `sourceTimestampMs` verbatim (do not overwrite an older tier's timestamp with a newer tier's timestamp).
4. **Create `StationAvailabilityStore.kt`:**
   - Constructor accepts `arbitrator: StationAvailabilityArbitrator = StationAvailabilityArbitrator()`, `maxEntries: Int = 500`, `clockMs: () -> Long = System::currentTimeMillis`.
   - Maintain internal `LinkedHashMap<String, StationAvailabilitySnapshot>` (access-ordered or updated on publish) protected by a tiny synchronized block exclusively around map mutation/eviction, publishing immutable snapshots to `MutableStateFlow<Map<String, StationAvailabilitySnapshot>>`.
   - Expose `pinStationIds(ids: Set<String>)` or `setPinnedIds(owner: String, ids: Set<String>)` so active detail/favorite stations are not evicted under churn.
   - Expose `publish(snapshot): Boolean` (returns `true` if state changed), `publishAll(snapshots): Int`, `getSnapshot(stationId): StationAvailabilitySnapshot?`, `observeStation(stationId): Flow<StationAvailabilitySnapshot?>` (with `distinctUntilChanged()`), `clear()`.

## Files to Create/Modify

- Create: `app/src/main/java/com/evcs/favorites/domain/availability/StationAvailabilityModels.kt`
- Create: `app/src/main/java/com/evcs/favorites/domain/availability/AvailabilityTimestampParser.kt`
- Create: `app/src/main/java/com/evcs/favorites/domain/availability/StationAvailabilityArbitrator.kt`
- Create: `app/src/main/java/com/evcs/favorites/domain/availability/StationAvailabilityStore.kt`
- Create (Test): `app/src/test/java/com/evcs/favorites/domain/availability/StationAvailabilityStoreAndArbitrationTest.kt`

## Dependencies

- Existing Kotlin stdlib, `kotlinx.coroutines.flow`, `androidx.compose.runtime.Immutable`, `kotlinx.serialization.json`.
- Zero new Gradle dependencies. Note: `java.util.Base64` and `java.time.Instant` — check `minSdk` compatibility (use core library desugaring if enabled, or verify `app/build.gradle.kts` `minSdk` before using `java.time`; if `minSdk < 26` without desugaring, use a lightweight RFC-3339 parser via `SimpleDateFormat` UTC with `TimeZone.getTimeZone("UTC")` and `android`/pure-JVM safe Base64 decoder).

## Constraints

- Do not modify any existing source files in this phase.
- Do not add any network or persistence code in this phase.
- Keep `3500L`, `3700L`, `6900L`, `7000L`, `7400L` exact; no `roundToInt()` collapsing.
- Zero synthetic `1/1` plug fabrication.

## Acceptance Criteria

- All 8 `ConnectorAvailabilityState` values are modeled and only `AVAILABLE` contributes to `availableCount`.
- `AvailabilityTimestampParser` correctly parses EVCS `u`, EVCS `notify.ts`, and HERE ISO-8601 UTC strings into epoch milliseconds and returns `null` safely on malformed/blank input.
- `StationAvailabilityArbitrator` rejects stale/older/invalid/cache overwrites, preserves missing tiers during partial merges, keeps distinct per-tier timestamps and sources intact, and enforces strict source priority on ties.
- `StationAvailabilityStore` normalizes station IDs (`"C.BNI13294"`, `"c.bni13294"`, `"bni13294"` -> single key), supports concurrent coroutine publishes without losing newer updates, respects `maxEntries` eviction while retaining pinned IDs.
- All tests in `StationAvailabilityStoreAndArbitrationTest.kt` pass.

## Comprehensive File-Based Test

- **`app/src/test/java/com/evcs/favorites/domain/availability/StationAvailabilityStoreAndArbitrationTest.kt`**
  - Verify canonical ID normalization across `"C.BNI13294"`, `"c.bni13294"`, `"bni13294"`, whitespace.
  - Verify exact wattage preservation & label formatting for `3500L` (`"3.5kW"`), `3700L` (`"3.7kW"`), `6900L` (`"6.9kW"`), `7000L` (`"7kW"`), `7400L` (`"7.4kW"`), `11000L`, `60000L`, `120000L` (no `3.5kW` -> `4kW` collapse).
  - Verify all 8 `ConnectorAvailabilityState` counts: only `AVAILABLE` counts as free; `UNKNOWN`, `UNAVAILABLE`, `FAULTED`, `MAINTENANCE`, `PREPARING`, `CHARGING`, `RESERVED` yield `0` free.
  - Verify `DepotAvailabilityStatus.fromLegacyString` handles `"Out of Service"`, `"OutOfService"`, `"Maintaining"`, `"Occupied"`, `"Available"`, `"Normal"`, `null`, and maps back deterministically.
  - Verify timestamp parsing for EVCS `u` (`"1797145985.redacted"`), EVCS `notify` base64url JSON (`ts: 1797146003`), HERE ISO-8601 (`"2026-12-20T04:01:43.000Z"`), and invalid inputs.
  - Verify arbitration: newer `/search` beats older `/charging`; equal timestamp breaks ties by approved source order; `LOCAL_CACHE`/`UNVERIFIED`/`INVALID` never overwrite valid live data; partial merge preserves omitted tiers AND retains distinct per-tier `source` and `sourceTimestampMs` (`hasMixedTierTimestamps == true`, accurate `oldestTierTimestampMs` / `newestTierTimestampMs`).
  - Verify `MAINTENANCE` and `OUT_OF_SERVICE` force `totalAvailablePlugs == 0`, `dcAvailablePlugs == 0`, `acAvailablePlugs == 0`.
  - Verify unverified tier (`reportedTotal = null`) yields `totalPlugs == 0` and `totalAvailablePlugs == 0`.
  - Verify concurrent publishes from multiple coroutines always converge to the newest valid snapshot, and bounded LRU eviction preserves pinned IDs.
