# Phase 04: SettingsScreen Integration, DI Wiring & Cache Invalidation

Status: ✅ Completed  
Dependencies: Phase 01, Phase 02, Phase 03

## Objective
Integrate `SettingsCategory.ROUTING` ("Quãng đường & Dẫn đường") into `SettingsScreen` for both Portrait and Landscape Master-Detail layouts, wire `RoutingPreferencesManager` and `MultiTierRoutingCoordinator` from `MainActivity`/`AppContainer`, enforce instant auto-save with `clearRoutingCache()` and reactive recalculation in `NearbyViewModel` and `FavoritesViewModel`, extend `SettingsDefaultsHelper.resetToDefaults(...)`, and update existing Settings layout/auto-save unit tests for the 5-category contract.

## Scope
1. **Integrate `SettingsCategory.ROUTING` into `SettingsScreen` (`app/src/main/java/com/evcs/favorites/ui/screens/SettingsScreen.kt`)**:
   - Add `ROUTING("ROUTING", "Quãng đường & Dẫn đường", "Nguồn định tuyến & thứ tự dự phòng", AppIcons.Route)` to `SettingsCategory` at index 3 (order: `DISPLAY → VOICE → FILTER → ROUTING → ABOUT`).
   - Add trailing default-valued parameters to `SettingsScreen(...)`:
     - `routingPreferencesManager: RoutingPreferencesManager? = null`
     - `routingCoordinator: MultiTierRoutingCoordinator? = null`
     - `onRoutingSettingsChanged: ((RoutingSettings) -> Unit)? = null`
     - `onValidateGoogleApiKey: (suspend (String) -> Result<Boolean>)? = null`
     - `probeOriginProvider: (() -> Pair<Double, Double>?)? = null`
   - Collect `routingSettings` and `routingLiveStatus` with `collectAsStateWithLifecycle()`.
   - Manage `isProbing` + `probeJob: Job?` with `DisposableEffect(Unit) { onDispose { probeJob?.cancel() } }` so navigating away cancels active probe network requests cleanly.
   - Render `RoutingLiveStatusCard`, `RoutingModeAndFallbackCard`, and `RoutingAdvancedConfigCard` in:
     - `SettingsScreenPortrait`: ordered `Display → Voice → Filter → Routing → About → CopyrightFooter`.
     - `SettingsScreenLandscape`: under `SettingsCategory.ROUTING` in the right detail canvas.
2. **Extend Reset to Defaults (`app/src/main/java/com/evcs/favorites/ui/components/SettingsComponents.kt`)**:
   - Add optional trailing parameters `routingPrefs: RoutingPreferencesManager? = null` and `onResetRouting: (() -> Unit)? = null` to `SettingsDefaultsHelper.resetToDefaults(...)`.
   - Call `routingPrefs?.resetToDefaults()` and `onResetRouting?.invoke()`.
   - Update `ResetDefaultsConfirmationDialog` message to include the default routing summary (`• Tính quãng đường: Tự động (HERE → Valhalla → OSRM → Google)`).
3. **Wire DI & Reactive Recalculation (`MainActivity.kt`, `NearbyViewModel.kt`, `FavoritesViewModel.kt`)**:
   - In `MainActivity.kt`: add trailing `routingCoordinator: MultiTierRoutingCoordinator? = null` to `FavoritesApp(...)`, pass `routingCoordinator = appContainer.multiTierRoutingCoordinator` from `MainActivity.onCreate(...)`, resolve `effectiveRoutingPrefs = remember(routingPreferencesManager, context) { routingPreferencesManager ?: RoutingPreferencesManager.create(context) }`, and in `AppTab.SETTINGS` pass `routingPreferencesManager = effectiveRoutingPrefs`, `routingCoordinator = routingCoordinator`, `onRoutingSettingsChanged = { updated -> effectiveRoutingPrefs.saveSettings(updated); routingCoordinator?.clearRoutingCache() }` (without redundantly invoking `nearbyViewModel?.recalculateRouting(...)` or `viewModel.refreshRouting()`, letting the ViewModels' `prefsManager.settings` collectors serve as the single trigger), `onValidateGoogleApiKey`, and `probeOriginProvider`.
   - In `NearbyViewModel.kt`: add `val fallbackOrderChanged = newSettings.fallbackOrder != previousRoutingSettings.fallbackOrder` to the `prefsManager.settings.collect` change detector and call `routingCoordinator.clearRoutingCache()` before `recalculateRouting(...)` (both in the collector and in `updateRoutingSettings`) so stale 60s/50m cached distances from the old engine are never reused.
   - Ensure `FavoritesViewModel` observes `prefsManager.settings` changes (`drop(1)` + `distinctUntilChanged()`) with `invalidateRoutingCache()` + `refreshRouting()` cleanly without cancelling its own coroutine or triggering network calls when `currentCoordinates == null` or favorites list is empty.
4. **Update Existing Settings Tests & Create Comprehensive Integration Test**:
   - Update `SettingsScreenAdaptiveLayoutTest.kt` for the 5-category `SettingsCategory` sequence and `MainActivity` routing DI wiring.
   - Update `SettingsScreenComponentsAndAutoSaveTest.kt` to cover `SettingsDefaultsHelper.resetToDefaults` resetting `RoutingPreferencesManager`.
   - Create `app/src/test/java/com/evcs/favorites/ui/screens/SettingsRoutingIntegrationAndResetTest.kt`.

## Requirements
### Functional
- [x] `SettingsCategory.entries` contains exactly 5 categories in order: `DISPLAY`, `VOICE`, `FILTER`, `ROUTING`, `ABOUT`.
- [x] Both `SettingsScreenPortrait` and `SettingsScreenLandscape` render `RoutingLiveStatusCard`, `RoutingModeAndFallbackCard`, and `RoutingAdvancedConfigCard` cleanly inside a single root `verticalScroll` per pane.
- [x] Every routing preference change immediately persists via `RoutingPreferencesManager`, clears `MultiTierRoutingCoordinator.clearRoutingCache()`, triggers `SettingsAutoSaveBadge`, and triggers recalculation in active ViewModels.
- [x] Clicking **"Kiểm tra kết nối ngay"** runs `routingCoordinator.probeRoutingChain(routingSettings, coords?.first, coords?.second)` once (click-spam guarded by `isProbing`), updates `RoutingLiveStatusCard` live via `StateFlow`, and cancels cleanly in `DisposableEffect` if the user leaves Settings.
- [x] Clicking **"Đặt lại mặc định"** resets orientation, voice alerts, power filter, and routing preferences (`AUTO`, `DEFAULT_FALLBACK_ORDER`, `autoFallbackEnabled = true`, cleared key/URL) and clears routing cache.

### Non-Functional
- [x] **No Modal/Scrim Regression:** `SettingsScreen.kt` remains 100% free of `ModalBottomSheet`, dim backdrop scrims (`0.54f`), and `DebugLogViewerCard`.
- [x] **Backward Compatibility:** Existing 4-argument calls to `SettingsDefaultsHelper.resetToDefaults(...)` and existing minimal calls to `SettingsScreen(...)` remain source-compatible.
- [x] **Full Suite & Lint Gate:** Full `./gradlew :app:testDebugUnitTest` and `./gradlew :app:lintRelease` pass with 0 failures after completion.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/ui/components/SettingsComponents.kt`**:
   - Extend `SettingsDefaultsHelper.resetToDefaults`:
     ```kotlin
     fun resetToDefaults(
         orientationPrefs: OrientationPreferences?,
         focusPrefs: FocusModePreferences?,
         onSaveCustomFilter: ((CustomFilterConfig) -> Unit)?,
         onAutoSaveTriggered: (() -> Unit)? = null,
         routingPrefs: RoutingPreferencesManager? = null,
         onResetRouting: (() -> Unit)? = null
     ) {
         orientationPrefs?.setStartupOrientation(DEFAULT_ORIENTATION)
         focusPrefs?.setVoiceAlertEnabled(DEFAULT_VOICE_ALERT_ENABLED)
         onSaveCustomFilter?.invoke(DEFAULT_CUSTOM_FILTER)
         routingPrefs?.resetToDefaults()
         onResetRouting?.invoke()
         onAutoSaveTriggered?.invoke()
     }
     ```
   - Update `ResetDefaultsConfirmationDialog` text bullet list to include routing defaults.
2. **Update `app/src/main/java/com/evcs/favorites/ui/screens/SettingsScreen.kt`**:
   - Add `ROUTING("ROUTING", "Quãng đường & Dẫn đường", "Nguồn định tuyến & thứ tự dự phòng", AppIcons.Route)` to `SettingsCategory`.
   - In `SettingsScreen(...)`:
     - Resolve `effectiveRoutingPrefs = remember(routingPreferencesManager, context) { routingPreferencesManager ?: RoutingPreferencesManager.create(context) }`.
     - Collect `routingSettings by effectiveRoutingPrefs.settings.collectAsStateWithLifecycle()`.
     - Collect `liveStatus` unconditionally (no branching composable calls):
       ```kotlin
       val fallbackLiveStatusFlow = remember { MutableStateFlow<RoutingLiveStatus>(RoutingLiveStatus.Idle) }
       val routingLiveStatus by (routingCoordinator?.liveStatus ?: fallbackLiveStatusFlow)
           .collectAsStateWithLifecycle()
       ```
     - Manage `var isProbing by remember { mutableStateOf(false) }` and `var probeJob by remember { mutableStateOf<Job?>(null) }` with `DisposableEffect(Unit) { onDispose { probeJob?.cancel() } }`.
     - Define `applyRoutingUpdate: (RoutingSettings) -> Unit`:
       ```kotlin
       val applyRoutingUpdate: (RoutingSettings) -> Unit = { updated ->
           if (onRoutingSettingsChanged != null) {
               onRoutingSettingsChanged(updated)
           } else {
               effectiveRoutingPrefs.saveSettings(updated)
               routingCoordinator?.clearRoutingCache()
           }
           onAutoSave()
       }
       ```
     - Define `triggerProbe: () -> Unit`:
       ```kotlin
       val triggerProbe: () -> Unit = {
           if (!isProbing && routingCoordinator != null) {
               probeJob?.cancel()
               probeJob = scope.launch {
                   isProbing = true
                   try {
                       val coords = probeOriginProvider?.invoke()
                       routingCoordinator.probeRoutingChain(
                           settings = routingSettings,
                           originLat = coords?.first,
                           originLng = coords?.second
                       )
                   } finally {
                       isProbing = false
                   }
               }
           }
       }
       ```
     - Pass routing callbacks/state cleanly into `SettingsScreenPortrait` and `SettingsScreenLandscape`.
     - Preserve legacy source-contract anchors in `SettingsScreenLandscape`: retain the exact comment `// Right Detail Content Canvas`, keep `fun SettingsCategoryTile` immediately after `fun SettingsScreenLandscape`, and keep `SettingsCategory.ABOUT -> { ... }` free of nested braces so `SettingsCopyrightCanvasPlacementTest` and `CommercialBrandingAndCopyrightContractTest` pass unchanged.
3. **Update `NearbyViewModel.kt`, `FavoritesViewModel.kt`, and `MainActivity.kt`**:
   - In `NearbyViewModel.kt` (around lines 232–246): inside `prefsManager.settings.collect`, add `val fallbackOrderChanged = newSettings.fallbackOrder != previousRoutingSettings.fallbackOrder` alongside `engineChanged`, `keyChanged`, `osrmUrlChanged`, and `fallbackChanged`, and call `routingCoordinator.clearRoutingCache()` before `recalculateRouting(newSettings)` (and also inside `updateRoutingSettings(...)`).
   - In `FavoritesViewModel.kt`: inside `updateRoutingSettings(settings)`, keep `invalidateRoutingCache()` calling `routingCoordinator.clearRoutingCache()`, and collect `prefsManager.settings.drop(1).distinctUntilChanged()` safely so changes made directly from `SettingsScreen` invalidate cache and call `refreshRouting()` when coordinates & stations exist.
   - In `MainActivity.kt`: add trailing `routingCoordinator: MultiTierRoutingCoordinator? = null` to `FavoritesApp(...)`, pass `routingCoordinator = appContainer.multiTierRoutingCoordinator` from `MainActivity.onCreate(...)`, resolve `effectiveRoutingPrefs = remember(routingPreferencesManager, context) { routingPreferencesManager ?: RoutingPreferencesManager.create(context) }`, and in `AppTab.SETTINGS` pass `routingPreferencesManager = effectiveRoutingPrefs`, `routingCoordinator = routingCoordinator`, `onRoutingSettingsChanged = { updated -> effectiveRoutingPrefs.saveSettings(updated); routingCoordinator?.clearRoutingCache() }` (avoiding double recalculation), `onValidateGoogleApiKey = { effectiveRoutingPrefs.validateGoogleApiKey(it) }`, and `probeOriginProvider`.
4. **Update Legacy Settings Tests**:
   - Update `SettingsScreenAdaptiveLayoutTest.kt` (5 categories, `ROUTING` at index 3, `ABOUT` at index 4, `Display < Voice < Filter < Routing < About` in portrait, `MainActivity` passing `routingPreferencesManager` & `routingCoordinator`).
   - Update `SettingsScreenComponentsAndAutoSaveTest.kt` to verify `routingPrefs?.resetToDefaults()` integration.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/ui/components/SettingsComponents.kt` — Extend `SettingsDefaultsHelper.resetToDefaults` and `ResetDefaultsConfirmationDialog`.
- `app/src/main/java/com/evcs/favorites/ui/screens/SettingsScreen.kt` — Add `SettingsCategory.ROUTING`, state collection, probe lifecycle, and Portrait/Landscape integration.
- `app/src/main/java/com/evcs/favorites/MainActivity.kt` — Wire `routingPreferencesManager`, `multiTierRoutingCoordinator`, validation, and `probeOriginProvider` into `AppTab.SETTINGS`.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt` — Ensure `routingCoordinator.clearRoutingCache()` runs on settings changes before recalculating.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt` — Observe `prefsManager.settings` updates cleanly with cache invalidation when applicable.
- `app/src/test/java/com/evcs/favorites/ui/screens/SettingsScreenAdaptiveLayoutTest.kt` — Update assertions for 5 categories and `MainActivity` routing DI wiring.
- `app/src/test/java/com/evcs/favorites/ui/screens/SettingsScreenComponentsAndAutoSaveTest.kt` — Extend reset verification with `RoutingPreferencesManager`.
- `app/src/test/java/com/evcs/favorites/ui/screens/SettingsRoutingIntegrationAndResetTest.kt` — Create single comprehensive verification test.

## Dependencies
- Phase 01, Phase 02, Phase 03.

## Constraints
- Keep `SettingsScreen.kt` free of `ModalBottomSheet`, `0.54f` dim scrims, and `DebugLogViewerCard`.
- Preserve `SettingsScreen.kt` source-test anchors: exact comment `// Right Detail Content Canvas`, `fun SettingsCategoryTile` immediately following `fun SettingsScreenLandscape`, and no nested `{}` inside `SettingsCategory.ABOUT -> { ... }`.
- Preserve `56.dp` minimum touch targets on `SettingsCategoryTile` and Reset button in `SettingsScreenLandscape`.
- Always rethrow `CancellationException` in any coroutine catch block and ensure `isProbing` resets in `finally`.

## Acceptance Criteria
- [x] Navigating to `AppTab.SETTINGS` in Portrait or Landscape shows the new `Quãng đường & Dẫn đường` section with live status, mode/order controls, and collapsible advanced config.
- [x] Reordering fallback priority or switching modes immediately clears `MultiTierRoutingCoordinator` cache and triggers recalculation once (no duplicate network dispatch) with updated `liveStatus`.
- [x] Resetting defaults restores routing defaults alongside display, voice, and power filter settings.
- [x] `SettingsRoutingIntegrationAndResetTest`, `SettingsScreenAdaptiveLayoutTest`, `SettingsScreenComponentsAndAutoSaveTest`, `SettingsCopyrightCanvasPlacementTest`, `CommercialBrandingAndCopyrightContractTest`, `:app:testDebugUnitTest`, and `:app:lintRelease` all pass 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/ui/screens/SettingsRoutingIntegrationAndResetTest.kt`  
**Verification Scenarios:**
1. `SettingsCategory.entries` 5-item order, titles, subtitles, and `56.dp` automotive touch target contract.
2. End-to-end ViewModel + Coordinator cache invalidation test: initial `NearbyViewModel` calculation hits `HERE` (`liveStatus` = `Active(HERE)`), updating `RoutingPreferencesManager` fallback order to `[VALHALLA, HERE, OSRM, GOOGLE]` clears cache and forces `NearbyViewModel` recalculation onto `VALHALLA` (`liveStatus` = `Active(VALHALLA)`).
3. `FavoritesViewModel` settings change reaction test: saving updated `RoutingSettings` invalidates cache and refreshes Favorites driving metrics without self-cancellation.
4. `SettingsDefaultsHelper.resetToDefaults(...)` test verifying orientation, voice alerts, custom filter, `RoutingPreferencesManager` (`AUTO`, `DEFAULT_FALLBACK_ORDER`, cleared key/URL), and `onResetRouting` callback all execute.
5. Source-level integration assertions on `SettingsScreen.kt` and `MainActivity.kt` verifying `collectAsStateWithLifecycle`, `DisposableEffect` probe cancellation, `FavoritesApp` `routingCoordinator` parameter & `AppTab.SETTINGS` DI wiring, single-trigger `onRoutingSettingsChanged`, and absence of `ModalBottomSheet` / `DebugLogViewerCard`.  
**Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.ui.screens.SettingsRoutingIntegrationAndResetTest" --tests "com.evcs.favorites.ui.screens.SettingsScreenAdaptiveLayoutTest" --tests "com.evcs.favorites.ui.screens.SettingsScreenComponentsAndAutoSaveTest" --tests "com.evcs.favorites.ui.screens.SettingsCopyrightCanvasPlacementTest" --tests "com.evcs.favorites.ui.screens.CommercialBrandingAndCopyrightContractTest"` followed by `./gradlew :app:testDebugUnitTest :app:lintRelease --console=plain`
