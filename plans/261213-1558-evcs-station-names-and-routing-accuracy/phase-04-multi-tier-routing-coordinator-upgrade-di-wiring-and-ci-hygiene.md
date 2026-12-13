# Phase 04: 5-Tier Routing Coordinator Upgrade, DI Wiring & CI Hygiene
Status: ✅ Completed
Dependencies: Phase 01, Phase 02, Phase 03

## Objective
Upgrade `MultiTierRoutingCoordinator` to the 5-tier accuracy cascade (`Google BYOK -> HERE Matrix v8 -> Valhalla -> OSRM -> Haversine`), switch default routing preferences to `RoutingEngineMode.AUTO`, wire the singleton coordinator through `AppContainer` and `MainActivity` into both `NearbyViewModel` and `FavoritesViewModel`, align legacy default-mode unit tests, and mark `LiveStationNameFlowDiagnosticTest` with `@Ignore` for reliable offline CI.

## Scope
1. **5-Tier Routing Coordinator (`MultiTierRoutingCoordinator.kt`)**:
   - Extend `MultiTierRoutingCoordinator` constructor with trailing defaulted `hereClient: HereMatrixRoutingClient? = null` and `valhallaClient: ValhallaRoutingClient? = null` (preserving 100% compatibility with existing 2/3-arg test callers).
   - Add `HERE_TIMEOUT_MS = 3500L` and `VALHALLA_TIMEOUT_MS = 3500L`.
   - Support `HERE_ONLY`, `VALHALLA_ONLY`, and upgraded `AUTO` cascade in `executeEngineArbitration`:
     - `AUTO`: Tier 1 `Google (BYOK)` -> Tier 2 `HERE Matrix v8` (if `hereClient != null` and `customOsrmServerUrl` blank, or try `HERE` then `Valhalla` then `OSRM` — specifically: `Google (BYOK)` -> `HERE Matrix v8` -> `Valhalla` -> `OSRM` -> `Haversine`, and if `customOsrmServerUrl` is non-blank, prefer `OsrmRoutingClient` with `customOsrmServerUrl` before `Valhalla`/`HERE` or try `Google -> HERE -> Valhalla -> OSRM`; let's explicitly honor `customOsrmServerUrl` when set by user by routing directly to `osrmClient` right after optional Google BYOK, while standard zero-config `AUTO` executes `Google (BYOK) -> HERE Matrix v8 -> Valhalla -> OSRM -> Haversine`).
     - Ensure non-empty metrics check (`result.isSuccess && result.getOrThrow().isNotEmpty()`) before returning from any remote tier so empty/all-unreachable matrices gracefully cascade down.
2. **Default Preference Migration (`RoutingModels.kt` & `RoutingPreferencesManager.kt`)**:
   - Change `RoutingSettings.preferredEngine` default from `RoutingEngineMode.OSRM_ONLY` to `RoutingEngineMode.AUTO`.
   - Update `RoutingPreferencesManager.loadSettings()` to default missing, blank, `"AUTO"`, or unrecognized stored engine values to `RoutingEngineMode.AUTO` while preserving explicit `OSRM_ONLY`, `GOOGLE_ONLY`, `HERE_ONLY`, `VALHALLA_ONLY`, and `HAVERSINE_ONLY`.
3. **Production DI Wiring (`AppContainer.kt` & `MainActivity.kt`)**:
   - Expose `hereMatrixRoutingClient`, `valhallaRoutingClient`, and `multiTierRoutingCoordinator` on `AppContainer` / `DefaultAppContainer`.
   - Inject `routingCoordinator = appContainer.multiTierRoutingCoordinator` into `FavoritesViewModel.provideFactory(...)` and `NearbyViewModel.provideFactory(...)` in `MainActivity.kt`.
4. **Legacy Default-Mode Test Alignment & CI Hygiene**:
   - Update default-mode assertions in `RoutingPreferencesManagerTest.kt` and `OsrmHaversineDefaultRoutingTest.kt` to reflect the new `RoutingEngineMode.AUTO` default while preserving all `OSRM_ONLY` and Haversine fallback coverage.
   - Add `@org.junit.Ignore("Manual live diagnostic test hitting external EVCS/HERE endpoints")` to `LiveStationNameFlowDiagnosticTest.kt` so CI builds never fail due to live network/Cloudflare variance.
5. **Comprehensive Test Suite**:
   - Create `app/src/test/java/com/evcs/favorites/data/routing/MultiTierHereValhallaRoutingIntegrationTest.kt`.

## Requirements
### Functional
- [x] **5-Tier `AUTO` Cascade:** With blank `googleApiKey`, `AUTO` queries `HERE Matrix v8` first (`RoutingEngineType.HERE`), cascades to `Valhalla` (`RoutingEngineType.VALHALLA`) on HERE failure/empty result, cascades to `OSRM` (`RoutingEngineType.OSRM`) on Valhalla failure, and cascades to `Haversine` (`RoutingEngineType.HAVERSINE`) when all network tiers fail (`autoFallbackEnabled = true`) or returns `emptyMap()` when `autoFallbackEnabled = false`.
- [x] **Google BYOK & Custom OSRM Respect:** When `googleApiKey` is non-blank in `AUTO`, Google Routes v2 runs first (Tier 1); when `customOsrmServerUrl` is non-blank in `AUTO`, `OsrmRoutingClient` is queried with the user's custom server before public fallbacks.
- [x] **Strict Engine Modes:** `HERE_ONLY` and `VALHALLA_ONLY` target their respective clients exclusively (cascading to Haversine only if `autoFallbackEnabled = true`).
- [x] **Default Mode `AUTO`:** `RoutingSettings()` and `RoutingPreferencesManager.loadSettings()` on fresh/unconfigured storage return `RoutingEngineMode.AUTO` and migrate legacy `"AUTO"` cleanly to `RoutingEngineMode.AUTO`.
- [x] **DI Singleton Wiring:** `MainActivity` wires `appContainer.multiTierRoutingCoordinator` (configured with `HereMatrixRoutingClient` + `ValhallaRoutingClient`) to both `NearbyViewModel` and `FavoritesViewModel`.
- [x] **50m / 60s Routing Cache Preserved:** Repeated calls within `50m` and `60_000ms` return cached `HERE` / `VALHALLA` metrics with `0` additional HTTP calls.

### Non-Functional
- [x] **100% Legacy Coordinator Compatibility:** Existing `MultiTierRoutingCoordinator(googleClient, osrmClient)` tests (with `hereClient = null`, `valhallaClient = null`) continue executing `Google -> OSRM -> Haversine` without modification.
- [x] **CI Offline Safety:** Full `./gradlew testDebugUnitTest` passes 100% with zero live internet dependencies (`LiveStationNameFlowDiagnosticTest` marked `@Ignore`).

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/data/routing/MultiTierRoutingCoordinator.kt`**:
   - Add optional constructor params:
     ```kotlin
     open class MultiTierRoutingCoordinator(
         private val googleClient: GoogleRoutesClient = GoogleRoutesClient(),
         private val osrmClient: OsrmRoutingClient = OsrmRoutingClient(),
         private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
         private val hereClient: HereMatrixRoutingClient? = null,
         private val valhallaClient: ValhallaRoutingClient? = null
     )
     ```
   - Add `const val HERE_TIMEOUT_MS = 3500L` and `const val VALHALLA_TIMEOUT_MS = 3500L`.
   - In `executeEngineArbitration`:
     - Handle `RoutingEngineMode.HERE_ONLY -> executeHereOnly(...)` and `RoutingEngineMode.VALHALLA_ONLY -> executeValhallaOnly(...)`.
   - In `executeAuto(...)`:
     - Tier 1: If `settings.googleApiKey.isNotBlank()`, call `googleClient.computeRouteMatrix(...)`. Return if non-empty. If failed and `!settings.autoFallbackEnabled`, return `emptyMap()`.
     - Custom OSRM Override: If `!settings.customOsrmServerUrl.isNullOrBlank()`, call `osrmClient.computeTable(..., customBaseUrl = settings.customOsrmServerUrl)`. Return if non-empty. If failed and `!settings.autoFallbackEnabled`, return `emptyMap()`.
     - Tier 2: If `hereClient != null`, call `hereClient.computeMatrix(originLat, originLng, destinations, timeoutMs = HERE_TIMEOUT_MS)`. Return if `isSuccess && getOrThrow().isNotEmpty()`.
     - Tier 3: If `valhallaClient != null`, call `valhallaClient.computeMatrix(originLat, originLng, destinations, timeoutMs = VALHALLA_TIMEOUT_MS)`. Return if `isSuccess && getOrThrow().isNotEmpty()`.
     - Tier 4: Call `osrmClient.computeTable(originLat, originLng, destinations, customBaseUrl = settings.customOsrmServerUrl, timeoutMs = OSRM_TIMEOUT_MS)`. Return if `isSuccess && getOrThrow().isNotEmpty()`.
     - Tier 5: Return `if (settings.autoFallbackEnabled) computeHaversine(originLat, originLng, destinations) else emptyMap()`.
   - Also check `autoFallbackEnabled` cleanly after Tier 2/Tier 3/Tier 4 failures: if `!settings.autoFallbackEnabled`, stop at the first attempted tier without cascading further.
2. **Update `app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt` & `RoutingPreferencesManager.kt`**:
   - In `RoutingModels.kt`: set `val preferredEngine: RoutingEngineMode = RoutingEngineMode.AUTO`.
   - In `RoutingPreferencesManager.kt`:
     ```kotlin
     val engine = when {
         engineStr.isNullOrBlank() -> RoutingEngineMode.AUTO
         else -> try {
             RoutingEngineMode.valueOf(engineStr)
         } catch (e: Exception) {
             RoutingEngineMode.AUTO
         }
     }
     ```
3. **Update `app/src/main/java/com/evcs/favorites/di/AppContainer.kt` & `MainActivity.kt`**:
   - Add `hereMatrixRoutingClient`, `valhallaRoutingClient`, and `multiTierRoutingCoordinator` properties to `AppContainer` and `DefaultAppContainer`.
   - Pass `routingCoordinator = appContainer.multiTierRoutingCoordinator` to `FavoritesViewModel.provideFactory(...)` and `NearbyViewModel.provideFactory(...)` in `MainActivity.kt`.
4. **Update `RoutingPreferencesManagerTest.kt`, `OsrmHaversineDefaultRoutingTest.kt`, and `LiveStationNameFlowDiagnosticTest.kt`**:
   - Align default-mode assertions in `RoutingPreferencesManagerTest.kt` and `OsrmHaversineDefaultRoutingTest.kt` with `RoutingEngineMode.AUTO` (keeping `OSRM_ONLY` explicit tests intact).
   - Annotate `LiveStationNameFlowDiagnosticTest` with `@org.junit.Ignore("Manual live diagnostic test hitting external EVCS/HERE endpoints")`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/routing/MultiTierRoutingCoordinator.kt` - Upgrade to 5-tier cascade with `HereMatrixRoutingClient` and `ValhallaRoutingClient`.
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt` - Default `RoutingSettings.preferredEngine` to `RoutingEngineMode.AUTO`.
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingPreferencesManager.kt` - Default blank/unrecognized/`"AUTO"` to `RoutingEngineMode.AUTO`.
- `app/src/main/java/com/evcs/favorites/di/AppContainer.kt` - Provide `hereMatrixRoutingClient`, `valhallaRoutingClient`, and `multiTierRoutingCoordinator`.
- `app/src/main/java/com/evcs/favorites/MainActivity.kt` - Wire `appContainer.multiTierRoutingCoordinator` into `FavoritesViewModel` and `NearbyViewModel`.
- `app/src/test/java/com/evcs/favorites/RoutingPreferencesManagerTest.kt` - Align default-engine expectation to `AUTO`.
- `app/src/test/java/com/evcs/favorites/data/routing/OsrmHaversineDefaultRoutingTest.kt` - Align default-engine expectation to `AUTO`.
- `app/src/test/java/com/evcs/favorites/LiveStationNameFlowDiagnosticTest.kt` - Add `@Ignore` so CI unit tests remain offline-safe.
- `app/src/test/java/com/evcs/favorites/data/routing/MultiTierHereValhallaRoutingIntegrationTest.kt` - New single comprehensive JVM test suite for Phase 04.

## Dependencies
- Phase 01 (`StationNameDiskCache`, `EvcsStationNameResolver` fallback detection).
- Phase 02 (`NearbyViewModel` progressive HTML enrichment & CAS routing merge).
- Phase 03 (`HereMatrixRoutingClient`, `ValhallaRoutingClient`, updated routing enums/DTOs).

## Constraints
- Preserve backward compatibility for existing 2/3-arg `MultiTierRoutingCoordinator` callers.
- Ensure `AUTO` mode stops immediately without cascading if `autoFallbackEnabled == false`.
- Keep all tests 100% deterministic with `MockWebServer` and `InMemorySessionStorage`.

## Acceptance Criteria
- [x] `MultiTierRoutingCoordinator` routes `AUTO` (without Google key) through `HERE Matrix v8` (`RoutingEngineType.HERE`), gracefully falling back through `Valhalla` -> `OSRM` -> `Haversine` on upstream errors or empty matrices.
- [x] `RoutingSettings()` and `RoutingPreferencesManager` default to `RoutingEngineMode.AUTO` while preserving explicit `OSRM_ONLY`, `HERE_ONLY`, `VALHALLA_ONLY`, `GOOGLE_ONLY`, and `HAVERSINE_ONLY`.
- [x] `AppContainer` and `MainActivity` inject the upgraded `MultiTierRoutingCoordinator` into `NearbyViewModel` and `FavoritesViewModel`.
- [x] `./gradlew testDebugUnitTest` passes 100% offline with zero live network calls.

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/routing/MultiTierHereValhallaRoutingIntegrationTest.kt`
Test cases to include:
1. `AUTO` mode (blank Google key): calls `HERE Matrix v8` (`MockWebServer`) and returns `RoutingEngineType.HERE` metrics (`C.BNI0311`: `1488m`, `264s`) with `0` Valhalla/OSRM requests.
2. `AUTO` cascade on failure: Google BYOK HTTP 403 -> HERE HTTP 429 -> Valhalla HTTP 200 (`RoutingEngineType.VALHALLA`) -> OSRM not called.
3. `AUTO` secondary cascade: HERE HTTP 500 -> Valhalla HTTP 503 -> OSRM HTTP 200 (`RoutingEngineType.OSRM`).
4. `AUTO` offline fallback & strict disable: all network tiers fail -> `RoutingEngineType.HAVERSINE` when `autoFallbackEnabled = true`; `emptyMap()` when `autoFallbackEnabled = false`.
5. `HERE_ONLY`, `VALHALLA_ONLY`, `customOsrmServerUrl` priority in `AUTO`, `RoutingPreferencesManager` `AUTO` default migration, and 50m/60s coordinate cache hit (`MockWebServer` hit once across two calls).
