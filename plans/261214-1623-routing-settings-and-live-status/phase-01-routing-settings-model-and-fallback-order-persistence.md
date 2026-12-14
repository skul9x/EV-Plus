# Phase 01: Routing Settings Model & Fallback Order Persistence

Status: ✅ Completed  
Dependencies: None

## Objective
Extend the routing configuration data layer (`RoutingModels.kt`, `RoutingPreferencesManager.kt`) to store, normalize, reorder, and validate a user-configurable routing fallback priority order—defaulting to `HERE → VALHALLA → OSRM → GOOGLE` with `HAVERSINE` pinned as the offline terminal fallback—while preserving 100% backward compatibility with existing persisted settings and encrypted `KeystoreAesGcmStorage` storage for the Google BYOK API key.

## Scope
1. **Routing Models & Pure Helpers (`app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt`)**:
   - Annotate `RoutingSettings` with `@Immutable`.
   - Add `val fallbackOrder: List<RoutingEngineType> = DEFAULT_FALLBACK_ORDER` with backward-compatible default value.
   - Define `RoutingSettings.Companion`:
     - `DEFAULT_FALLBACK_ORDER = listOf(RoutingEngineType.HERE, RoutingEngineType.VALHALLA, RoutingEngineType.OSRM, RoutingEngineType.GOOGLE)`
     - `normalizeFallbackOrder(raw: List<RoutingEngineType>?): List<RoutingEngineType>`
     - `moveEngine(order: List<RoutingEngineType>, engine: RoutingEngineType, delta: Int): List<RoutingEngineType>`
     - `validateCustomOsrmUrl(rawUrl: String?): CustomOsrmUrlValidationResult`
   - Add `RoutingEngineMetadata` helper mapping every `RoutingEngineType` (`HERE`, `VALHALLA`, `OSRM`, `GOOGLE`, `HAVERSINE`) to consistent Vietnamese display titles and short capability subtitles.
2. **Preferences Persistence & Migration (`app/src/main/java/com/evcs/favorites/data/routing/RoutingPreferencesManager.kt`)**:
   - Add `KEY_FALLBACK_ORDER = "routing_fallback_order"`.
   - Serialize/deserialize `fallbackOrder` as a comma-separated canonical enum string (e.g. `"HERE,VALHALLA,OSRM,GOOGLE"`) in `PlainSharedPrefsStorage`.
   - Normalize on both `loadSettings()` and `saveSettings(...)`, gracefully recovering from absent, empty, duplicate, `HAVERSINE`-polluted, or partially corrupt values.
   - Add convenience mutators: `updateFallbackOrder(...)`, `moveFallbackEngine(...)`, `updateCustomOsrmServerUrl(...)`, and `resetToDefaults()`.
3. **Single Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/data/routing/RoutingFallbackOrderPersistenceTest.kt`.

## Requirements
### Functional
- [x] `RoutingSettings()` defaults to `preferredEngine = RoutingEngineMode.AUTO`, `autoFallbackEnabled = true`, `fallbackOrder = listOf(HERE, VALHALLA, OSRM, GOOGLE)`, `googleApiKey = ""`, `customOsrmServerUrl = null`.
- [x] `normalizeFallbackOrder` strips `HAVERSINE`, removes duplicates preserving first appearance order, and appends missing network engines from `DEFAULT_FALLBACK_ORDER` so all 4 remote engines (`HERE`, `VALHALLA`, `OSRM`, `GOOGLE`) are always present exactly once.
- [x] `moveEngine(order, engine, delta)` shifts `engine` by `delta` (`-1` up, `+1` down) within `[0, 3]` and returns an unchanged normalized list when out of bounds or unknown.
- [x] `validateCustomOsrmUrl(rawUrl)` treats blank/null input as valid cleared override (`normalizedUrl = null`), accepts valid `http://` or `https://` URLs with non-blank host (stripping trailing whitespace), and rejects malformed URLs or non-HTTP(S) schemes.
- [x] `RoutingPreferencesManager.loadSettings()` and `saveSettings()` persist `fallbackOrder` under `KEY_FALLBACK_ORDER` and migrate legacy installs seamlessly to `DEFAULT_FALLBACK_ORDER`.
- [x] `RoutingPreferencesManager.resetToDefaults()` restores `AUTO`, `autoFallbackEnabled = true`, `DEFAULT_FALLBACK_ORDER`, `customOsrmServerUrl = null`, clears `KEY_GOOGLE_API_KEY` from `secureStorage`, and emits the reset `RoutingSettings` via `settings: StateFlow<RoutingSettings>`.

### Non-Functional
- [x] **Backward Compatibility:** All existing 0/1/2/3/4-argument `RoutingSettings(...)` constructor calls compile unchanged because `fallbackOrder` has a default parameter value.
- [x] **Security:** `googleApiKey` continues to be stored exclusively in `secureStorage` (`KeystoreAesGcmStorage`) and never written to `PlainSharedPrefsStorage` or logged.
- [x] **Compose Stability:** `RoutingSettings` is `@Immutable` and uses immutable `List<RoutingEngineType>` copies (`toList()`) so Compose skips unnecessary recompositions.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt`**:
   - Import `androidx.compose.runtime.Immutable` and `java.net.URI`.
   - Define `CustomOsrmUrlValidationResult`:
     ```kotlin
     @Immutable
     data class CustomOsrmUrlValidationResult(
         val isValid: Boolean,
         val normalizedUrl: String? = null,
         val errorMessage: String? = null
     )
     ```
   - Define `RoutingEngineMetadata` (or `RoutingEngineDisplayInfo`) with `title` and `subtitle` for each `RoutingEngineType`:
     - `HERE` -> `"HERE Matrix v8"`, `"Đường bộ thực tế • Khuyên dùng"`
     - `VALHALLA` -> `"Valhalla OSM"`, `"Đường bộ OSM • Miễn phí"`
     - `OSRM` -> `"OSRM"`, `"Đường bộ OSM • Miễn phí"`
     - `GOOGLE` -> `"Google Routes v2"`, `"Lưu lượng thực tế • Cần API Key"`
     - `HAVERSINE` -> `"Haversine"`, `"Đường chim bay offline (chốt cuối)"`
   - Update `RoutingSettings`:
     ```kotlin
     @Immutable
     @Serializable
     data class RoutingSettings(
         val googleApiKey: String = "",
         val preferredEngine: RoutingEngineMode = RoutingEngineMode.AUTO,
         val autoFallbackEnabled: Boolean = true,
         val customOsrmServerUrl: String? = null,
         val fallbackOrder: List<RoutingEngineType> = DEFAULT_FALLBACK_ORDER
     ) {
         companion object {
             val DEFAULT_FALLBACK_ORDER: List<RoutingEngineType> = listOf(
                 RoutingEngineType.HERE,
                 RoutingEngineType.VALHALLA,
                 RoutingEngineType.OSRM,
                 RoutingEngineType.GOOGLE
             )

             fun normalizeFallbackOrder(raw: List<RoutingEngineType>?): List<RoutingEngineType> {
                 val seen = LinkedHashSet<RoutingEngineType>(4)
                 raw.orEmpty().forEach { engine ->
                     if (engine != RoutingEngineType.HAVERSINE) {
                         seen.add(engine)
                     }
                 }
                 DEFAULT_FALLBACK_ORDER.forEach { defaultEngine ->
                     seen.add(defaultEngine)
                 }
                 return seen.toList()
             }

             fun moveEngine(
                 order: List<RoutingEngineType>,
                 engine: RoutingEngineType,
                 delta: Int
             ): List<RoutingEngineType> {
                 val normalized = normalizeFallbackOrder(order).toMutableList()
                 val currentIndex = normalized.indexOf(engine)
                 if (currentIndex == -1 || delta == 0) return normalized.toList()
                 val targetIndex = (currentIndex + delta).coerceIn(0, normalized.lastIndex)
                 if (targetIndex == currentIndex) return normalized.toList()
                 normalized.removeAt(currentIndex)
                 normalized.add(targetIndex, engine)
                 return normalized.toList()
             }

             fun validateCustomOsrmUrl(rawUrl: String?): CustomOsrmUrlValidationResult {
                 val trimmed = rawUrl?.trim().orEmpty()
                 if (trimmed.isEmpty()) {
                     return CustomOsrmUrlValidationResult(isValid = true, normalizedUrl = null)
                 }
                 return try {
                     val uri = URI(trimmed)
                     val scheme = uri.scheme?.lowercase()
                     val host = uri.host
                     if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank()) {
                         CustomOsrmUrlValidationResult(isValid = true, normalizedUrl = trimmed)
                     } else {
                         CustomOsrmUrlValidationResult(
                             isValid = false,
                             errorMessage = "URL OSRM phải bắt đầu bằng http:// hoặc https:// và có tên miền hợp lệ."
                         )
                     }
                 } catch (_: Exception) {
                     CustomOsrmUrlValidationResult(
                         isValid = false,
                         errorMessage = "Định dạng URL OSRM không hợp lệ."
                     )
                 }
             }
         }
     }
     ```
2. **Update `app/src/main/java/com/evcs/favorites/data/routing/RoutingPreferencesManager.kt`**:
   - Add `const val KEY_FALLBACK_ORDER = "routing_fallback_order"`.
   - In `loadSettings()`:
     - Parse `storage.getString(KEY_FALLBACK_ORDER)` by splitting on `','`, trimming each token, mapping via `runCatching { RoutingEngineType.valueOf(token) }.getOrNull()`, and passing to `RoutingSettings.normalizeFallbackOrder(...)`.
     - Normalize `customOsrm = storage.getString(KEY_CUSTOM_OSRM_URL)?.trim()?.takeIf { it.isNotBlank() }`.
   - In `saveSettings(newSettings: RoutingSettings)`:
     - Construct `normalizedSettings = newSettings.copy(googleApiKey = newSettings.googleApiKey.trim(), customOsrmServerUrl = newSettings.customOsrmServerUrl?.trim()?.takeIf { it.isNotBlank() }, fallbackOrder = RoutingSettings.normalizeFallbackOrder(newSettings.fallbackOrder))`.
     - Persist `KEY_FALLBACK_ORDER` as `normalizedSettings.fallbackOrder.joinToString(",") { it.name }`.
     - Persist `KEY_GOOGLE_API_KEY` solely to `secureStorage` (removing any legacy plaintext key from `storage`).
     - Update `_settings.value = normalizedSettings` (emitting the normalized copy guarantees deterministic structural equality `newSettings.fallbackOrder != previousRoutingSettings.fallbackOrder` in ViewModel collectors).
   - Implement `updateFallbackOrder(order: List<RoutingEngineType>)`, `moveFallbackEngine(engine: RoutingEngineType, delta: Int)`, `updateCustomOsrmServerUrl(url: String?)`, and `resetToDefaults()`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt` — Add `@Immutable`, `fallbackOrder`, `DEFAULT_FALLBACK_ORDER`, normalization/reorder/URL validation helpers, and `RoutingEngineMetadata`.
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingPreferencesManager.kt` — Persist & migrate `KEY_FALLBACK_ORDER` and add mutator/reset helpers.
- `app/src/test/java/com/evcs/favorites/data/routing/RoutingFallbackOrderPersistenceTest.kt` — Create single comprehensive verification test.

## Dependencies
- None.

## Constraints
- Do NOT modify `MultiTierRoutingCoordinator.kt` or UI files in Phase 01.
- Do NOT break existing `RoutingSettings(...)` constructor calls in tests or ViewModels.
- Do NOT introduce external JSON or serialization dependencies beyond existing `kotlinx.serialization`.

## Acceptance Criteria
- [x] `RoutingSettings().fallbackOrder` equals `[HERE, VALHALLA, OSRM, GOOGLE]`.
- [x] `RoutingSettings.normalizeFallbackOrder` handles empty, partial, duplicate, and `HAVERSINE`-containing inputs deterministically.
- [x] `RoutingSettings.moveEngine` handles valid up/down swaps and boundary no-ops without exceptions.
- [x] `RoutingPreferencesManager` persists custom fallback order across reloads, recovers cleanly from corrupt `KEY_FALLBACK_ORDER` strings, keeps `googleApiKey` exclusively in `secureStorage`, and resets cleanly via `resetToDefaults()`.
- [x] `RoutingFallbackOrderPersistenceTest`, `RoutingPreferencesManagerTest`, and `SecretsRedactionAndEncryptedStorageTest` all pass 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/routing/RoutingFallbackOrderPersistenceTest.kt`  
**Verification Scenarios:**
1. Default `RoutingSettings` values and `DEFAULT_FALLBACK_ORDER` verification (`HERE → VALHALLA → OSRM → GOOGLE`).
2. `normalizeFallbackOrder` edge cases: null/empty list, partial subset (`[OSRM]`), duplicate entries (`[GOOGLE, GOOGLE, VALHALLA]`), and `HAVERSINE` stripping.
3. `moveEngine` boundary tests: move index 0 up (no-op), move last index down (no-op), swap middle elements up/down, and `moveFallbackEngine` via `RoutingPreferencesManager`.
4. `validateCustomOsrmUrl` validation tests: blank/null clears override, valid `http`/`https` accepted and trimmed, `ftp://` / invalid host / malformed strings rejected.
5. Round-trip persistence & corrupt storage recovery in `RoutingPreferencesManager` using `InMemorySessionStorage` (custom order, corrupt tokens `"FOO,VALHALLA,HAVERSINE,BAR"` normalizing to `[VALHALLA, HERE, OSRM, GOOGLE]`, and `secureStorage` isolation of `KEY_GOOGLE_API_KEY`).
6. `resetToDefaults()` verifying all preferences and `KEY_GOOGLE_API_KEY` are reset and emitted on `settings` `StateFlow`.  
**Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.data.routing.RoutingFallbackOrderPersistenceTest" --tests "com.evcs.favorites.RoutingPreferencesManagerTest" --tests "com.evcs.favorites.data.security.SecretsRedactionAndEncryptedStorageTest"`
