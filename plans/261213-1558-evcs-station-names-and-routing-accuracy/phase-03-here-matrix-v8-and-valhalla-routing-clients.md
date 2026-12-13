# Phase 03: HERE Matrix Routing v8 & Valhalla Routing Clients
Status: ✅ Completed
Dependencies: None

## Objective
Extend the routing domain enums (`RoutingEngineType`, `RoutingEngineMode`) and implement `HereMatrixRoutingClient` (HERE Matrix Routing API v8) and `ValhallaRoutingClient` (Valhalla `sources_to_targets` API) with coordinate deduplication, strict per-call timeouts, unreachable/error-code handling, and full JVM testability.

## Scope
1. **Routing Enums & DTO Extensions (`DrivingMetrics.kt` & `RoutingModels.kt`)**:
   - Extend `RoutingEngineType` in `DrivingMetrics.kt`: `GOOGLE`, `HERE`, `VALHALLA`, `OSRM`, `HAVERSINE`.
   - Extend `RoutingEngineMode` in `RoutingModels.kt`: `AUTO`, `GOOGLE_ONLY`, `HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `HAVERSINE_ONLY`. (Leave `RoutingSettings.preferredEngine` default untouched until Phase 04 so existing default-mode tests remain green in Phase 03.)
   - Add `@Serializable` request/response DTOs in `RoutingModels.kt` for HERE Matrix Routing v8 (`HereMatrixOriginDest`, `HereMatrixRegionDefinition`, `HereMatrixRequest`, `HereMatrixPayload`, `HereMatrixResponse`) and Valhalla `sources_to_targets` (`ValhallaLocation`, `ValhallaMatrixRequest`, `ValhallaMatrixCell`, `ValhallaMatrixResponse`).
2. **HERE Matrix Routing v8 Client (`HereMatrixRoutingClient.kt`)**:
   - Create `open class HereMatrixRoutingClient` calling `POST https://matrix.router.hereapi.com/v8/matrix?async=false`.
   - Authenticate via `HereOAuthManager?.getAccessToken()` (Bearer header) with automatic fallback to `?async=false&apiKey=$apiKey` (`HereEvApiClient.VINFAST_EXTRACTED_API_KEY`) when OAuth is absent/fails or Bearer returns HTTP 401/403.
   - Deduplicate destinations by `(latitude, longitude)`, send `regionDefinition = {"type": "autoCircle"}` and `matrixAttributes = ["travelTimes", "distances"]`, parse linear `distances`/`travelTimes` arrays alongside `errorCodes` (accepting `null`, `0`, or `3`; skipping other non-zero error codes), compute `TrafficCondition`, and emit `DrivingMetrics(..., engineUsed = RoutingEngineType.HERE)`.
3. **Valhalla Matrix Client (`ValhallaRoutingClient.kt`)**:
   - Create `open class ValhallaRoutingClient` calling `POST https://valhalla1.openstreetmap.de/sources_to_targets` with `costing = "auto"` and `units = "km"`.
   - Deduplicate destinations by `(latitude, longitude)`, convert `distance` from km (or miles if response `units == "miles"`) to integer meters, skip `null`/unreachable cells (`distance == null || time == null`), compute `TrafficCondition`, and emit `DrivingMetrics(..., engineUsed = RoutingEngineType.VALHALLA)`.
4. **Comprehensive Test Suite**:
   - Create `app/src/test/java/com/evcs/favorites/data/routing/HereMatrixAndValhallaRoutingClientsTest.kt`.

## Requirements
### Functional
- [x] **HERE Matrix v8 Protocol Compliance:** `HereMatrixRoutingClient` sends `POST` JSON with `origins`, `destinations`, `regionDefinition.type == "autoCircle"`, and `matrixAttributes == ["travelTimes", "distances"]` to `/v8/matrix?async=false`.
- [x] **HERE Dual Auth & Fallback:** Uses `Authorization: Bearer <token>` when `oauthManager` provides a token; falls back cleanly to `apiKey` query parameter when `oauthManager` is null/fails OR when the Bearer request returns HTTP 401/403 and `apiKey` is non-blank.
- [x] **HERE `errorCodes` Safety:** Treats `errorCodes[i]` of `null`, `0` (success), and `3` (route with soft violation) as valid; skips any other non-zero error code (e.g., unreachable) without crashing or emitting bogus distances.
- [x] **Valhalla Protocol Compliance & Unit Conversion:** `ValhallaRoutingClient` sends `POST /sources_to_targets` with `costing = "auto"`, `units = "km"`, accurately converts `distance` (`1.648 km` -> `1648L` meters), and skips `null` unreachable cells.
- [x] **Coordinate Deduplication & Empty Input Guard:** Both clients return `Result.success(emptyMap())` immediately for empty `destinations`, and collapse co-located destinations into a single matrix target while fanning out results back to all matching `RoutingDestination.id`s.
- [x] **Failure & Cancellation Safety:** Both clients return `Result.failure(RoutingApiException(...))` on non-2xx HTTP status, malformed JSON, or when all destinations yield empty metrics, and immediately rethrow `CancellationException` while cancelling the underlying OkHttp `Call`.

### Non-Functional
- [x] **Serialization Backward Compatibility:** Existing enum values (`GOOGLE`, `OSRM`, `HAVERSINE` and `AUTO`, `GOOGLE_ONLY`, `OSRM_ONLY`, `HAVERSINE_ONLY`) retain exact names.
- [x] **Open for Testability:** Both `HereMatrixRoutingClient` and `ValhallaRoutingClient` are `open class` with `open suspend fun computeMatrix(...)` and injectable `baseUrl` / `OkHttpClient`.
- [x] **Strict Phase Scope:** Do NOT modify `MultiTierRoutingCoordinator.kt`, `RoutingPreferencesManager.kt`, `RoutingSettings` default value, `AppContainer.kt`, or `MainActivity.kt` in Phase 03.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/data/routing/DrivingMetrics.kt`**:
   - Extend `RoutingEngineType`:
     ```kotlin
     @Serializable
     enum class RoutingEngineType {
         GOOGLE,
         HERE,
         VALHALLA,
         OSRM,
         HAVERSINE
     }
     ```
2. **Update `app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt`**:
   - Extend `RoutingEngineMode`:
     ```kotlin
     @Serializable
     enum class RoutingEngineMode {
         AUTO,
         GOOGLE_ONLY,
         HERE_ONLY,
         VALHALLA_ONLY,
         OSRM_ONLY,
         HAVERSINE_ONLY
     }
     ```
   - Append HERE Matrix v8 DTOs (`HereMatrixOriginDest`, `HereMatrixRegionDefinition`, `HereMatrixRequest`, `HereMatrixPayload`, `HereMatrixResponse`) and Valhalla DTOs (`ValhallaLocation`, `ValhallaMatrixRequest`, `ValhallaMatrixCell`, `ValhallaMatrixResponse`) with `@SerialName("sources_to_targets")`, `@SerialName("from_index")`, `@SerialName("to_index")`.
3. **Create `app/src/main/java/com/evcs/favorites/data/routing/HereMatrixRoutingClient.kt`**:
   - Constructor:
     ```kotlin
     open class HereMatrixRoutingClient(
         private val oauthManager: HereOAuthManager? = null,
         private val apiKey: String = HereEvApiClient.VINFAST_EXTRACTED_API_KEY,
         private val okHttpClient: OkHttpClient = defaultClient(),
         private val baseUrl: String = DEFAULT_BASE_URL
     )
     ```
   - `DEFAULT_BASE_URL = "https://matrix.router.hereapi.com/v8/matrix"`, `DEFAULT_TIMEOUT_MS = 3500L`.
   - Build request URL with `baseUrl.toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("async", "false")` (adding `apiKey` query param when not using Bearer auth).
   - Execute asynchronously via `suspendCancellableCoroutine` + `continuation.invokeOnCancellation { call.cancel() }`.
   - If Bearer attempt returns HTTP 401/403 and `apiKey.isNotBlank()`, retry once using `apiKey` query param.
   - Map `uniqueCoords` index `i` using `matrix.distances?.getOrNull(i)`, `matrix.travelTimes?.getOrNull(i)`, and `matrix.errorCodes?.getOrNull(i)`:
     - Accept cell only if `(errorCode == null || errorCode == 0 || errorCode == 3)` and `distM != null && distM >= 0L && timeSec != null && timeSec >= 0L`.
     - If `resultMap.isEmpty()`, return `Result.failure(RoutingApiException(200, "HERE Matrix returned no reachable routes"))`.
4. **Create `app/src/main/java/com/evcs/favorites/data/routing/ValhallaRoutingClient.kt`**:
   - Constructor:
     ```kotlin
     open class ValhallaRoutingClient(
         private val okHttpClient: OkHttpClient = defaultClient(),
         private val defaultBaseUrl: String = DEFAULT_BASE_URL
     )
     ```
   - `DEFAULT_BASE_URL = "https://valhalla1.openstreetmap.de/"`, `DEFAULT_TIMEOUT_MS = 3500L`, `USER_AGENT_VALUE = "EVCSFavorites-Android/1.0"`.
   - Execute `POST ${effectiveBaseUrl.trimEnd('/')}/sources_to_targets` with `ValhallaMatrixRequest` and `User-Agent` header via `suspendCancellableCoroutine` + `call.cancel()` on cancellation.
   - Parse `sourcesToTargets?.firstOrNull()`: for each cell, resolve coordinate index `val targetIdx = cell.toIndex.takeIf { it in uniqueCoords.indices } ?: posIdx`, skip `null`/negative `distance` or `time`, convert `distance` (`* 1609.344` if `units.equals("miles", ignoreCase = true)` else `* 1000.0`).roundToLong(), and populate `DrivingMetrics` with `RoutingEngineType.VALHALLA`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/routing/DrivingMetrics.kt` - Add `HERE` and `VALHALLA` to `RoutingEngineType`.
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt` - Add `HERE_ONLY` and `VALHALLA_ONLY` to `RoutingEngineMode`, plus HERE Matrix v8 and Valhalla DTOs.
- `app/src/main/java/com/evcs/favorites/data/routing/HereMatrixRoutingClient.kt` - New HERE Matrix Routing API v8 client.
- `app/src/main/java/com/evcs/favorites/data/routing/ValhallaRoutingClient.kt` - New Valhalla `sources_to_targets` matrix routing client.
- `app/src/test/java/com/evcs/favorites/data/routing/HereMatrixAndValhallaRoutingClientsTest.kt` - New single comprehensive JVM test suite for Phase 03.

## Dependencies
- Existing `HereOAuthManager`, `HereEvApiClient.VINFAST_EXTRACTED_API_KEY`, `AppOkHttpClientProvider`, `TrafficCondition`, `RoutingDestination`, `RoutingApiException`.

## Constraints
- Do not modify `RoutingSettings.preferredEngine` default until Phase 04.
- Ensure `MockWebServer` tests never touch real external networks.

## Acceptance Criteria
- [x] `HereMatrixRoutingClient` posts valid HERE Matrix v8 requests, handles coordinate deduplication, accepts `errorCode` `0`/`3`, rejects other non-zero error codes, and falls back from HTTP 401/403 Bearer to `apiKey`.
- [x] `ValhallaRoutingClient` posts valid `sources_to_targets` requests, accurately converts km to meters, skips `null` unreachable cells, and fans out deduplicated coordinates to all matching station IDs.
- [x] Both clients handle HTTP errors, timeouts, empty inputs, and coroutine cancellation cleanly.
- [ ] Full existing unit test suite passes (`./gradlew testDebugUnitTest`).

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/routing/HereMatrixAndValhallaRoutingClientsTest.kt`
Test cases to include:
1. `HereMatrixRoutingClient` happy path with `MockWebServer`: verifies `POST /v8/matrix?async=false&apiKey=...`, JSON body (`origins`, `destinations`, `regionDefinition.type == "autoCircle"`, `matrixAttributes`), coordinate deduplication across co-located stations, and `DrivingMetrics` with `engineUsed == RoutingEngineType.HERE`.
2. `HereMatrixRoutingClient` `errorCodes` handling (`0` and `3` accepted, `1`/`2` skipped) and HTTP 429/500 failure returning `Result.failure(RoutingApiException)`.
3. `HereMatrixRoutingClient` Bearer -> `apiKey` automatic fallback when OAuth Bearer receives HTTP 401.
4. `ValhallaRoutingClient` happy path with `MockWebServer`: verifies `POST /sources_to_targets`, `costing == "auto"`, `units == "km"`, exact km-to-meters conversion (`1.648 km -> 1648L` m), coordinate deduplication, and `engineUsed == RoutingEngineType.VALHALLA`.
5. `ValhallaRoutingClient` unreachable `null` cell skipping, HTTP 503 failure, empty destination guard, and coroutine cancellation propagation.
