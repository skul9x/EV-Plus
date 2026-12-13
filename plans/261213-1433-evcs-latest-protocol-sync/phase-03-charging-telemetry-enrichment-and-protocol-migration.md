# Phase 03: Enriched `/charging` Telemetry, Compact History Endpoint & Canonical Referer
Status: ✅ Completed
Dependencies: Phase 01, Phase 02

## Objective
Propagate all live fields returned by `POST /charging` (`totalPorts`, `charging`, `free`, `maintPorts`, `depotMaint`, `ports` HTML) into `StationTelemetry` with a `parsePortsHtml` fallback parser, migrate `EvcsTelemetryDataSource` to `GET /history?f=c&sid=...&t=...` and canonical station detail `Referer` headers on `POST /charging`, and expose backward-compatible `fetch24hHistoryData` and `calculate24hStats(Station24hHistoryData, Int)` methods on `EvcsTelemetryRepository`.

## Scope
1. **Enriched Telemetry Domain & Parser (`StationTelemetryModels.kt` & `StationTelemetryParser.kt`)**:
   - Append `totalPorts`, `charging`, `free`, `maintPorts`, `depotMaint`, and `portsHtml` to `StationTelemetry` with safe trailing defaults.
   - Extend `ChargingResponseRaw` with `maintPorts`, `depotMaint`, and `ports`, and map all live fields inside `parseChargingResponse`.
   - Implement `StationTelemetryParser.parsePortsHtml(portsHtml: String?)` to extract `StationPortStatus` rows from HTML port pills (`✧ 120kW trống 0/4 cổng`).
2. **Network Protocol Migration (`EvcsTelemetryDataSource.kt`)**:
   - Populate a bounded LRU `stationRefererCache` (`maxCapacity = 128`) during `fetchStationTokens(station)` using `StationUrlBuilder.buildStationDetailUrl(station, baseUrl)`, and add an optional `refererUrl: String? = null` parameter on `fetchLiveCharging` while preserving the 3-parameter `open suspend fun fetchLiveCharging(stationId, chargeToken, isVin)` overload.
   - Add `open suspend fun fetch24hHistoryData(stationId: String, apiToken: String): Result<Station24hHistoryData>` calling `GET {socketBaseUrl}/history?f=c&sid=$stationId&t=$apiToken` and decoding via `StationTelemetryParser.parse24hHistoryData`.
   - Keep `fetch24hHistory(stationId, apiToken)` backward-compatible for legacy callers and existing MockWebServer assertions.
3. **Repository Orchestration & Test-Fake Compatibility (`EvcsTelemetryRepository.kt`)**:
   - Expose `open suspend fun fetch24hHistoryData(stationId: String, apiToken: String): Result<Station24hHistoryData>` and `open fun calculate24hStats(history: Station24hHistoryData, totalPorts: Int): Station24hStats`.
   - Ensure subclasses (existing test fakes) that override only `fetch24hHistory` continue to work seamlessly when `fetch24hHistoryData` is called, without reflection libraries.
4. **Comprehensive Test Suite**:
   - Create exactly one comprehensive file-based JVM test: `app/src/test/java/com/evcs/favorites/data/telemetry/EvcsLatestTelemetryProtocolMigrationTest.kt`.

## Requirements
### Functional
- [x] **Full `/charging` Field Mapping:** `StationTelemetryParser.parseChargingResponse` populates `totalPorts`, `charging`, `free`, `maintPorts`, `depotMaint`, and `portsHtml` on `StationTelemetry` (clamping integer counts to `>= 0` and defaulting cleanly when absent).
- [x] **`ports` HTML Fallback Parser:** `StationTelemetryParser.parsePortsHtml` parses `<span class="port-pill ...">✧ 120kW trống 0/4 cổng</span> <span class="port-pill">✧ 60kW trống 3/6 cổng</span>` into `List<StationPortStatus>` sorted descending by `kw`, supporting integer or decimal kW values, clamping `available <= total`, and returning `emptyList()` for null/blank HTML.
- [x] **Canonical `Referer` on `POST /charging`:** When `fetchStationTokens(station)` succeeds (or builds the station detail URL) and `fetchLiveCharging(station.id, chargeToken)` follows, `POST /charging` sends `Referer: https://evcs.vn/tram-sac-vinfast-...html` instead of `"https://evcs.vn/"`. An explicit `refererUrl` argument overrides the cached value, and uncached calls fall back cleanly to `"$baseUrl/"`.
- [x] **Compact History Endpoint (`?f=c`):** `EvcsTelemetryDataSource.fetch24hHistoryData` issues `GET {socketBaseUrl}/history?f=c&sid=$stationId&t=$apiToken` with `User-Agent`, `Origin`, and `Referer` headers (and zero `__Host-tp` host-only cookie leakage), returning `Result<Station24hHistoryData>` supporting both compact `{z, h, b}` and legacy `[[ts, count]]` responses.
- [x] **100% Test-Fake Subclass Compatibility:**
  - Any existing test fake overriding `EvcsTelemetryRepository.fetchLiveCharging(stationId, chargeToken, isVin)` or `sendTelemetryUpdate(stationId, apiToken, totalBusy)` continues to be invoked identically.
  - Any existing test fake subclassing `EvcsTelemetryRepository` and overriding `fetch24hHistory(stationId, apiToken)` (without overriding `fetch24hHistoryData`) automatically delegates `fetch24hHistoryData` to `fetch24hHistory(...).map { Station24hHistoryData.RawPoints(it) }`.

### Non-Functional
- [x] **Bounded Memory:** `stationRefererCache` in `EvcsTelemetryDataSource` uses `BoundedLruCache<String, String>(128)` (or `BoundedLruMap(128)`) so long-running sessions never leak memory.
- [x] **RFC 6265bis Compliance:** Host-only `__Host-tp` cookie is still attached only to `evcs.vn` calls and never sent to `www2.evcs.vn/history`.
- [x] **Trailing Defaults:** All new properties on `StationTelemetry` are appended at the end of the primary constructor with defaults so positional call sites (e.g., `StationTelemetry(mapOf(120 to 2), "Live", "Live", false)`) compile unmodified.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt`**:
   - Append trailing fields to `StationTelemetry`:
     ```kotlin
     @Immutable
     @Serializable
     data class StationTelemetry(
         val busyByKw: Map<Int, Int> = emptyMap(),
         val rawTicker: String? = null,
         val cleanForecast: String? = null,
         val isLocked: Boolean = false,
         val uToken: String? = null,
         val totalPorts: Int = 0,
         val charging: Int = 0,
         val free: Int = 0,
         val maintPorts: Int = 0,
         val depotMaint: Boolean = false,
         val portsHtml: String? = null
     )
     ```

2. **Update `app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt`**:
   - Update `ChargingResponseRaw`:
     ```kotlin
     @OptIn(ExperimentalSerializationApi::class)
     @Serializable
     private data class ChargingResponseRaw(
         val ticker: String? = null,
         @JsonNames("chargingKw", "busyKw")
         val busyKw: Map<String, Int>? = emptyMap(),
         val partial: Boolean = false,
         val u: String? = null,
         val totalPorts: Int = 0,
         val charging: Int = 0,
         val free: Int = 0,
         val maintPorts: Int = 0,
         val depotMaint: Boolean = false,
         val ports: String? = null
     )
     ```
   - Map all new fields inside `parseChargingResponse(jsonString: String)` with `maxOf(0, ...)` on numeric counts and `raw.ports?.takeIf { it.isNotBlank() }`.
   - Add pre-compiled regex `private val PORTS_PILL_REGEX = Regex("""(\d+(?:\.\d+)?)\s*kW[^<]*?(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)` and implement `fun parsePortsHtml(portsHtml: String?): List<StationPortStatus>`:
     - Return `emptyList()` if `portsHtml.isNullOrBlank()`.
     - Match all occurrences via `PORTS_PILL_REGEX`, parse `kw = group1.toDoubleOrNull()?.toInt()`, `rawAvail = group2.toIntOrNull()`, `total = group3.toIntOrNull()` (skip if `kw <= 0 || total <= 0`).
     - Deduplicate by `kw` (keeping first or summing if needed—EVCS emits one pill per kW tier), clamp `available = rawAvail.coerceIn(0, total)`, `busy = total - available`, and return `.sortedByDescending { it.kw }`.

3. **Update `app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt`**:
   - Add `private val stationRefererCache = BoundedLruCache<String, String>(maxSize = 128)`.
   - Inside `fetchStationTokens(station: Station)`: store `stationRefererCache.put(station.id.trim().lowercase(), url)` right after `val url = StationUrlBuilder.buildStationDetailUrl(station, baseUrl)`.
   - Keep existing 3-parameter `open suspend fun fetchLiveCharging(stationId: String, chargeToken: String, isVin: Boolean = true): Result<StationTelemetry>` delegating to a new 4-parameter `open suspend fun fetchLiveCharging(stationId: String, chargeToken: String, isVin: Boolean = true, refererUrl: String? = null): Result<StationTelemetry>`.
   - Inside the 4-parameter `fetchLiveCharging`: resolve `val effectiveReferer = refererUrl?.takeIf { it.isNotBlank() } ?: stationRefererCache.get(stationId.trim().lowercase()) ?: "$baseUrl/"` and set `.addHeader("Referer", effectiveReferer)`.
   - Add `open suspend fun fetch24hHistoryData(stationId: String, apiToken: String): Result<Station24hHistoryData>`:
     - Issue `GET "${socketBaseUrl.trimEnd('/')}/history?f=c&sid=$stationId&t=$apiToken"` with `User-Agent`, `Origin`, and `Referer` headers.
     - On HTTP 2xx, return `StationTelemetryParser.parse24hHistoryData(body)`.
   - Retain `fetch24hHistory(stationId, apiToken)` with its existing URL `/history?sid=$stationId&t=$apiToken` and `StationTelemetryParser.parse24hHistory(body)` so existing callers/tests stay untouched.

4. **Update `app/src/main/java/com/evcs/favorites/data/repository/EvcsTelemetryRepository.kt`**:
   - Add:
     ```kotlin
     open fun calculate24hStats(
         history: Station24hHistoryData,
         totalPorts: Int
     ): Station24hStats {
         return statsCalculator.calculate(history, totalPorts)
     }

     open suspend fun fetch24hHistoryData(
         stationId: String,
         apiToken: String
     ): Result<Station24hHistoryData> {
         return if (this::class == EvcsTelemetryRepository::class) {
             dataSource.fetch24hHistoryData(stationId, apiToken)
         } else {
             fetch24hHistory(stationId, apiToken).map { points ->
                 Station24hHistoryData.RawPoints(points)
             }
         }
     }
     ```
   - Retain all existing methods (`fetchStationTokens`, `fetchLiveCharging`, `fetch24hHistory`, `calculate24hStats(List<Pair<Long, Int>>, Int)`, both `sendTelemetryUpdate` overloads, `sendBatchTelemetryUpdate`, `fetchStationTelemetrySnapshot`) with identical signatures.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt` - Append `totalPorts`, `charging`, `free`, `maintPorts`, `depotMaint`, `portsHtml` to `StationTelemetry`.
- `app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt` - Parse full `/charging` fields and implement `parsePortsHtml`.
- `app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt` - Cache canonical station `Referer`, add 4-arg `fetchLiveCharging`, and implement `fetch24hHistoryData` (`?f=c`).
- `app/src/main/java/com/evcs/favorites/data/repository/EvcsTelemetryRepository.kt` - Expose `fetch24hHistoryData` and `calculate24hStats(Station24hHistoryData, Int)` with O(1) subclass compatibility.
- `app/src/test/java/com/evcs/favorites/data/telemetry/EvcsLatestTelemetryProtocolMigrationTest.kt` - New single comprehensive JVM test suite for Phase 03.

## Dependencies
- Phase 01 (`Station24hHistoryData`, `StationTelemetryParser.parse24hHistoryData`, `Station24hStatsCalculator.calculate(Station24hHistoryData, Int)`).
- Phase 02 (recommended sequential order; no hard compile dependency).

## Constraints
- Do not change the positional order of existing parameters in `StationTelemetry(...)` or existing `open suspend fun` signatures on `EvcsTelemetryDataSource` / `EvcsTelemetryRepository`.
- Do not break any assertions in `EvcsTelemetryProtocolDataSourceAndRepositoryTest` or `StationTelemetryParserAndCookieSessionTest`.
- Do not inject `__Host-tp` or `evcs` cookies on `www2.evcs.vn` requests.

## Acceptance Criteria
- [x] `StationTelemetryParser.parseChargingResponse` on the real `C.BNI13294` `/charging` capture yields `totalPorts == 10`, `charging == 7`, `free == 3`, `maintPorts == 0`, `depotMaint == false`, `busyByKw == mapOf(60 to 3, 120 to 4)`, `uToken != null`, and `portsHtml != null`.
- [x] `StationTelemetryParser.parsePortsHtml` on `"<span class=\"port-pill off\">✧ 120kW trống 0/4 cổng</span> <span class=\"port-pill\">✧ 60kW trống 3/6 cổng</span> <span class=\"port-pill\">✧ 7kW trống 4/4 cổng</span>"` returns `[120kW(0/4, busy=4), 60kW(3/6, busy=3), 7kW(4/4, busy=0)]`.
- [x] `MockWebServer` confirms `fetchStationTokens(station)` followed by `fetchLiveCharging(station.id, token)` sends `Referer: https://evcs.vn/tram-sac-vinfast-...html` on `POST /charging`, and an explicit `refererUrl` overrides it.
- [x] `MockWebServer` confirms `fetch24hHistoryData` hits `/history?f=c&sid=...&t=...` without cookies and returns `CompactBuckets` or `RawPoints`.
- [x] A subclass of `EvcsTelemetryRepository` overriding only `fetch24hHistory` routes `fetch24hHistoryData` through its overridden `fetch24hHistory` and wraps the result in `Station24hHistoryData.RawPoints`.

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/telemetry/EvcsLatestTelemetryProtocolMigrationTest.kt`
Test cases to include:
1. Full `/charging` capture parsing (`totalPorts`, `charging`, `free`, `maintPorts`, `depotMaint = true/false`, `portsHtml`) and positional backward-compatibility check on `StationTelemetry(mapOf(60 to 1))`.
2. `StationTelemetryParser.parsePortsHtml` covering real capture HTML (120kW/60kW/7kW), decimal kW (`7.4kW`), out-of-range clamping (`5/4` -> `4/4`), blank/malformed HTML.
3. `MockWebServer` flow: `fetchStationTokens(station)` -> `fetchLiveCharging(station.id, chargeToken)` verifying canonical `Referer` header, plus explicit `refererUrl` override and uncached fallback `"$baseUrl/"`.
4. `MockWebServer` `fetch24hHistoryData`: verifying `?f=c&sid=...&t=...` query params, absent `Cookie` header even when `__Host-tp` is stored in `SessionManager`, compact `{z, h, b}` response decoding, legacy `[[ts, count]]` response decoding, and HTTP 403/500 failure handling.
5. `EvcsTelemetryRepository.fetch24hHistoryData` and `calculate24hStats(Station24hHistoryData, Int)` tested both with the real `EvcsTelemetryRepository` instance (returning `CompactBuckets`) and with a test subclass overriding only `fetch24hHistory` (verifying `RawPoints` fallback).

---
Next Phase: [phase-04-coordinator-integration-search-schema-and-maintenance-ui.md](./phase-04-coordinator-integration-search-schema-and-maintenance-ui.md)
