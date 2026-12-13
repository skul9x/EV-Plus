# Phase 04: Network Redirect Security, CDN Allowlist & Telemetry Truthfulness

Status: ✅ Completed  
Dependencies: Phase 02, Phase 03

## Objective
Resolve `F-08` and `F-11`: eliminate cross-origin `Cookie`, `x-t`, and `Referer` leakage across HTTP redirects, harden `saveFavorites()` response/429 handling, enforce CDN host allowlisting and `+`-safe URL decoding in `VinFastCdnUrlDecoder`, and ensure unavailable, partial, offline, and `OUT_OF_SERVICE` charging telemetry is never misreported as 100% available.

## Scope
1. **Host-Scoped Cookies, Redirect Safety & CDN Allowlist (`F-08`)**:
   - Create `EvcsHostScopedCookieJar(sessionManager, allowedHostResolver)` attaching `PHPSESSID`, `evcs`, `__Host-tp`, and `evcs_did` exclusively to requests matching the configured EVCS host (and enforcing HTTPS when `baseUrl` is `https://`), removing manual `requestBuilder.addHeader("Cookie", ...)` injection from `EvcsApiClient.kt` and `EvcsTelemetryDataSource.kt`.
   - Disable automatic redirects (`followRedirects(false)`) on credentialed EVCS endpoints (`EvcsApiClient` favorites/HTML and `EvcsTelemetryDataSource` `/charging`, `/update`) or reject cross-host 3xx redirects so custom `x-t` and `Cookie` headers never leak cross-origin.
   - Update `EvcsApiClient.saveFavorites()` to enforce HTTP 429 cooldown (`RetryAfterParser` + `globalRateLimitedUntil`), reject 3xx login redirects, and validate JSON response (`ok == true` or non-HTML JSON) instead of returning `Result.success(true)` on HTTP 200 HTML login pages.
   - Also route `EvcsTelemetryDataSource` HTTP 429 through `RetryAfterParser` / rate-limit failure signaling.
   - Change `EvPlusApplication.kt:56` from `.addInterceptor(EvcsMediaRefererInterceptor())` to `.addNetworkInterceptor(EvcsMediaRefererInterceptor())` and enforce `request.url.isHttps` inside `EvcsMediaRefererInterceptor.kt`.
   - Fix `VinFastCdnUrlDecoder.kt`: enforce `isAllowedDirectCdnUrl()` on Base64-decoded URLs as well as raw URLs; remove `URLDecoder.decode()` on full URLs (which corrupts `+` into spaces in AWS S3 paths/signatures) and percent-decode only `?file=` token in `extractToken()`; validate `isAllowedDirectCdnUrl(candidate)` *after* decoding; replace `@Volatile var cacheMisses++` with `AtomicLong`.
2. **Telemetry & Availability Truthfulness (`F-11`)**:
   - Update `StationTelemetryModels.kt` / `StationTelemetryParser.kt`:
     - Add `val hasLiveTelemetry: Boolean = true` and `val isPartial: Boolean = false` to `StationTelemetry`.
     - In `parseChargingResponse()`: inspect raw JSON before defaults — if `busyKw == null` and `ports.isNullOrBlank()` and `totalPorts <= 0` and `charging <= 0` and `free <= 0` (e.g., `{}`, `{"error":...}`, `{"busyKw":null}`), return `hasLiveTelemetry = false` (`busyKw = emptyMap()`, `derivedPorts` not synthesized as 100% free).
     - Clamp negative values in `busyKw` to `0` (`maxOf(0, count)`).
     - Propagate `partial`, `maintPorts`, and `depotMaint` into `StationTelemetry` and `derivePortStatuses()`: if `depotMaint` is true, available plugs = `0`; subtract `maintPorts` when `portsHtml` is absent; preserve `availablePlugs = 0` when `hasLiveTelemetry == false`.
     - In `derivePortStatuses(List<PowerPort>, ...)`: group by rounded kW (`(it.typeWatts / 1000.0).roundToInt()`) and sum `totalPlugs` across duplicate-kW entries instead of overwriting via `associateBy`.
     - Fix `parsePortsHtml`: support nested tags (`(?:[^<]|<[^>]+>)*?` or strip tags per pill container) and aggregate duplicate kW pills rather than dropping subsequent pills; fix `unescapeHtml` to unescape `&amp;` *last* (preventing `&amp;lt;` double-unescaping); fix `isLockedTicker` to scan all `div` elements' whitespace-split class tokens rather than only the first `<div>`.
   - Update `EvcsRepository.parseConnectorsToPowers()`: emit `PowerPort(..., availablePlugs = 0, totalPlugs = count)` so offline / failed-search fallback stations show `0` known-available plugs and `hasLiveTelemetry == false` instead of `"trống 4/4"`.
   - Update `HereEvModels.kt`:
     - Fix `powerKw`: `if (maxPowerLevel >= 1000.0) maxPowerLevel / 1000.0 else maxPowerLevel` (so `1000W` = `1kW`, not `1000kW`).
     - Read `val avail = conn.numberOfAvailable ?: conn.connectorStatuses?.numberOfAvailable ?: 0`.
     - Map stations where all EVSE connectors have status `OUT_OF_SERVICE` (when `totalPlugs > 0`) to `depotStatus = "Out of Service"` instead of `"Occupied"`.
   - Update `EvcsApiClient.searchStations()`: fail when `parsed.error != null || parsed.data == null` (never treat `{"error":"..."}` with default `code = 0` as empty success).
   - Update `NearbyStationFilter.filterSmartStations()`: honor `includeFullStations` in `SmartFilterMode.AC` and `QuickChipOption.AC` (matching DC/CUSTOM modes).
3. **Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/data/network/NetworkRedirectCdnAndTelemetryTruthfulnessTest.kt`.

## Requirements
### Functional
- [x] Cross-origin 3xx redirects from EVCS endpoints never transmit `Cookie` (`evcs`, `PHPSESSID`, `__Host-tp`), `x-t`, or `Referer: https://evcs.vn/`.
- [x] `EvcsApiClient.saveFavorites()` returns `Result.failure` on HTTP 429, 3xx redirect to login HTML, or non-JSON/error responses.
- [x] `VinFastCdnUrlDecoder.decode()` preserves `+` in `cpo-prod-s3.vinfastauto.com` URLs, decodes percent-encoded `?file=` tokens, and rejects Base64-decoded URLs pointing to non-allowlisted hosts (`127.0.0.1`, `evil.com`).
- [x] Empty `{}` / error `/charging` responses, `partial: true`, `depotMaint: true`, offline `parseConnectorsToPowers()`, and all-`OUT_OF_SERVICE` HERE stations never report free chargers (`availablePlugs == 0` or `hasLiveTelemetry == false`).
- [x] `EvcsApiClient.searchStations()` returns `Result.failure` when `{"error":"..."}` lacks `"code"`.
- [x] `NearbyStationFilter.filterSmartStations()` includes full AC stations when `includeFullStations == true`.

### Non-Functional
- [x] **No Header Leakage on Redirects:** `EvcsHostScopedCookieJar` enforces strict host equality (case-insensitive) and HTTPS for `__Host-tp`.
- [x] **Existing Chart Compatibility:** `StationDetailCoordinator` and `StationCard` continue rendering port pills cleanly when `hasLiveTelemetry == true` while gracefully displaying unavailable/maintenance indicators when `false` or `"Out of Service"`.

## How to Implement
1. **Create `EvcsHostScopedCookieJar.kt` (`data/network/`) & Harden OkHttp Clients**:
   - Implement OkHttp `CookieJar` taking `SessionManager` and `allowedHostProvider: () -> String?` (derived from `baseUrl.toHttpUrlOrNull()?.host`).
   - In `loadForRequest(url)`: return cookies ONLY if `url.host.equals(allowedHost, ignoreCase = true)`; include `__Host-tp` ONLY if `url.isHttps` (when `baseUrl` is HTTPS). In `saveFromResponse(url, cookies)`: save ONLY if `url.host.equals(allowedHost, ignoreCase = true)`.
   - Attach `.cookieJar(EvcsHostScopedCookieJar(sessionManager) { baseUrl.toHttpUrlOrNull()?.host })` and `.followRedirects(false)` on `EvcsApiClient` and `EvcsTelemetryDataSource` default clients, removing manual `requestBuilder.addHeader("Cookie", ...)` calls.
   - In `EvcsApiClient.saveFavorites()`: check `if (response.code == 429)` -> parse `RetryAfterParser` and throw `RateLimitException`; check `if (response.isRedirect)` -> fail with `IOException("Session expired or redirected")`; verify response `Content-Type` or JSON body (`runCatching { json.decodeFromString<SaveFavoritesResponse>(body) }` or non-HTML check).
   - In `EvPlusApplication.kt`: change `.addInterceptor(EvcsMediaRefererInterceptor())` to `.addNetworkInterceptor(EvcsMediaRefererInterceptor())`. In `EvcsMediaRefererInterceptor.kt`: add `if (!request.url.isHttps || !host.equals(targetHost, ignoreCase = true) || ...)` guard.
2. **Fix `VinFastCdnUrlDecoder.kt`**:
   - Replace `@Volatile private var cacheMisses: Long = 0` with `AtomicLong(0L)`.
   - In `extractToken(urlString)`: URL-decode only the extracted `file=` query parameter value (handling `%2B`/`%2F`/`%3D`) using `URLDecoder.decode(rawParam, UTF_8)` *before* `Base64.decode`, **never** decoding `+` on raw S3 URLs.
   - In Pass 1 & Pass 2: validate the decoded candidate string with `isAllowedDirectCdnUrl(decodedUrl)` (never skip allowlist for Base64 payloads), and do NOT call `URLDecoder.decode()` on the final `http(s)://...` URL.
3. **Fix Telemetry Truthfulness (`StationTelemetryParser.kt`, `StationTelemetryModels.kt`, `StationDetailCoordinator.kt`)**:
   - Inspect raw `JsonObject` in `parseChargingResponse(jsonString)` alongside `ChargingResponseRaw`: if `"busyKw"` and `"chargingKw"` and `"ports"` and `"totalPorts"` are absent or null (`rawObj["busyKw"] is JsonNull`), set `hasLiveTelemetry = false`.
   - Clamp `raw.busyKw` entries via `mapValues { maxOf(0, it.value) }`.
   - In `derivePortStatuses()`: if `depotMaint` or `!hasLiveTelemetry`, return `availablePlugs = 0` (`status = PortStatus.MAINTENANCE` or `UNKNOWN`); otherwise group `powers` by `(it.typeWatts / 1000.0).roundToInt()` summing `totalPlugs` and deduct `busyCount` (and `maintPorts` when applicable).
   - Fix `parsePortsHtml`: match pill containers/stripped HTML (`Regex("<[^>]+>")` stripped per pill block or `(\d+(?:\.\d+)?)\s*kW(?:\s|<[^>]*>)*?(\d+)\s*/\s*(\d+)`) and merge duplicate kW entries by summing `available` and `total`.
   - Fix `unescapeHtml` order: decode `&quot;`, `&#39;`, `&lt;`, `&gt;` **before** `&amp;`.
   - Fix `isLockedTicker`: iterate all `<div[^>]*class=["']([^"']+)["']` matches and split classes on `\s+`.
4. **Fix `EvcsRepository.kt`, `HereEvModels.kt`, `EvcsApiClient.kt`, `NearbyStationFilter.kt`**:
   - `EvcsRepository.parseConnectorsToPowers()`: construct `PowerPort(..., availablePlugs = 0, totalPlugs = count)`.
   - `HereEvModels.kt`: change `maxPowerLevel > 1000.0` -> `>= 1000.0`; read `conn.numberOfAvailable ?: conn.connectorStatuses?.numberOfAvailable ?: 0`; compute `allOutOfService = totalPlugs > 0 && connectors.all { it.status.equals("OUT_OF_SERVICE", ignoreCase = true) }`, setting `depotStatus = when { allOutOfService -> "Out of Service"; totalPlugs > 0 && totalAvailable == 0 -> "Occupied"; else -> "Normal" }`.
   - `EvcsApiClient.searchStations()`: fail if `parsed.error != null || (parsed.code != 200000 && parsed.data == null)`.
   - `NearbyStationFilter.filterSmartStations()`: in `SmartFilterMode.AC` and `QuickChipOption.AC`, check `station.powers.any { it.isAc() && (includeFullStations || it.availablePlugs > 0) }`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/network/EvcsHostScopedCookieJar.kt` — Host-scoped `CookieJar` replacing manual `Cookie` header injection.
- `app/src/main/java/com/evcs/favorites/data/api/EvcsApiClient.kt` — Use `EvcsHostScopedCookieJar`, `followRedirects(false)`, `saveFavorites()` 429/HTML validation, `searchStations()` error/null-data check.
- `app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt` — Use `EvcsHostScopedCookieJar`, `followRedirects(false)`, HTTP 429 handling.
- `app/src/main/java/com/evcs/favorites/EvPlusApplication.kt` & `EvcsMediaRefererInterceptor.kt` — Move to `.addNetworkInterceptor(...)` and require HTTPS.
- `app/src/main/java/com/evcs/favorites/util/VinFastCdnUrlDecoder.kt` — Enforce `isAllowedDirectCdnUrl()` on Base64 outputs, preserve `+` in S3 URLs, `AtomicLong` metrics.
- `app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt` & `StationTelemetryParser.kt` — `hasLiveTelemetry`, `partial`/`maintPorts`/`depotMaint`, negative clamping, duplicate kW aggregation, HTML/entity/ticker fixes.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt` — Surface `hasLiveTelemetry` / `isPartial` / maintenance safely.
- `app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt` — `parseConnectorsToPowers` sets `availablePlugs = 0`.
- `app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt` — `>= 1000.0` W->kW fix, `connectorStatuses.numberOfAvailable`, `"Out of Service"` mapping.
- `app/src/main/java/com/evcs/favorites/domain/filter/NearbyStationFilter.kt` — Honor `includeFullStations` in AC modes.
- `app/src/test/java/com/evcs/favorites/data/network/NetworkRedirectCdnAndTelemetryTruthfulnessTest.kt` — Single comprehensive test file.

## Dependencies
- Phase 02, Phase 03.

## Constraints
- Preserve existing `StationTelemetryParser` method signatures with default parameter values so existing callers compile without breakage.
- Do NOT break existing `MockWebServer` tests using `http://localhost` for EVCS endpoints (`__Host-tp` HTTPS check should apply when `baseUrl` scheme is `https`, or test cookies cleanly against `EvcsHostScopedCookieJar`).

## Acceptance Criteria
- [x] Cross-origin 302 redirect test confirms zero `Cookie`, `x-t`, or `Referer` headers sent to the second host.
- [x] `saveFavorites()` returns `Result.failure` on HTTP 302 redirect, 200 HTML body, and HTTP 429.
- [x] `VinFastCdnUrlDecoder` retains `+` in S3 URLs and rejects Base64 `http://127.0.0.1/x`.
- [x] `{}` / `{"partial":true}` / `depotMaint:true` / offline `parseConnectorsToPowers` / HERE `OUT_OF_SERVICE` never falsely display available chargers.
- [x] `NetworkRedirectCdnAndTelemetryTruthfulnessTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/network/NetworkRedirectCdnAndTelemetryTruthfulnessTest.kt`  
**Verification Scenarios:**
1. Two `MockWebServer` origins verifying 302 cross-host redirect from Server A to Server B does NOT leak `Cookie`, `x-t`, or `Referer: https://evcs.vn/`.
2. `EvcsApiClient.saveFavorites()` against `MockWebServer` returning HTTP 200 HTML login page, 302 redirect, and HTTP 429 asserts `Result.failure` and rate-limit cooldown.
3. `VinFastCdnUrlDecoder` verifies S3 URLs containing `+` stay intact, percent-encoded `?file=` decodes cleanly, and Base64-encoded non-allowlisted hosts (`http://127.0.0.1`, `https://evil.com`) return `null`.
4. `StationTelemetryParser` asserts `{}` sets `hasLiveTelemetry == false`, negative `busyKw` clamps to `0`, `depotMaint == true` yields `0` available, `7400W` & duplicate 60kW ports aggregate accurately, `parsePortsHtml` handles nested tags, `unescapeHtml` does not double-unescape `&amp;lt;`, and `isLockedTicker` finds `amd-locked` inside wrapper `<div>`s.
5. `EvcsRepository.parseConnectorsToPowers("60kW x 4")` asserts `availablePlugs == 0` and `totalPlugs == 4`; `HereModelMapper` asserts `1000W` -> `1kW`, `connectorStatuses.numberOfAvailable` read, and all-`OUT_OF_SERVICE` -> `"Out of Service"`; `EvcsApiClient.searchStations` fails on `{"error":"invalid signature"}`; `NearbyStationFilter` includes full AC stations when `includeFullStations = true`.
6. **Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.data.network.NetworkRedirectCdnAndTelemetryTruthfulnessTest"`
