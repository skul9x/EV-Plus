# Plan: Routing Settings, Custom Fallback Priority Order & Live Routing Status

Created: 2026-12-14  
Source Brief: `docs/BRIEF_ROUTING_SETTINGS_AND_LIVE_STATUS.md`  
Status: ✅ Completed

## Overview
Add a dedicated **Routing & Navigation (`SettingsCategory.ROUTING`)** section to EV-Plus `SettingsScreen` (supporting both Portrait smartphone layout and Landscape Master-Detail Carlinkit automotive layout). Users can inspect the **real-time active routing engine, latency, fallback state, and skipped-tier diagnostics** via a reactive `RoutingLiveStatusCard`, switch between **Custom-Ordered Auto Fallback (`AUTO`)** and **Strict Single-Engine** modes, reorder the fallback priority list (`HERE → VALHALLA → OSRM → GOOGLE`, with offline `HAVERSINE` pinned last) using `48dp–56dp` Up/Down buttons, run an on-demand connection probe, and configure **Google Routes API Key (BYOK)** and **Custom OSRM Server URL** inside a collapsible **Advanced Configuration** card with instant auto-save and routing cache invalidation.

## Tech Stack & Architecture
- **Language & UI:** Kotlin 1.9.23, Jetpack Compose Material 3 (BOM `2024.04.01`), `collectAsStateWithLifecycle()`, `@Immutable` state models, lightweight custom `AppIcons` vector registry.
- **State & Storage:**
  - `RoutingPreferencesManager` (`PlainSharedPrefsStorage` for `KEY_PREFERRED_ENGINE`, `KEY_AUTO_FALLBACK`, `KEY_CUSTOM_OSRM_URL`, `KEY_FALLBACK_ORDER`; `KeystoreAesGcmStorage` for encrypted `KEY_GOOGLE_API_KEY`).
  - `MultiTierRoutingCoordinator` singleton (`AppContainer.multiTierRoutingCoordinator`) exposing `liveStatus: StateFlow<RoutingLiveStatus>`, `probeRoutingChain(...)`, and `clearRoutingCache()`.
- **Automotive & Compose Best Practices:**
  - Explicit `48dp` Up/Down buttons (`56dp` rows) instead of drag-and-drop (Android Automotive OS & WCAG 2.5.7 compliant).
  - Single root vertical scroll container per pane (regular `Column` for the 4-item engine priority list — zero nested `LazyColumn` or inner `verticalScroll`).
  - Progressive disclosure (`AnimatedVisibility` collapsed by default) for Google BYOK key & Custom OSRM URL.

## Architecture Data Flow

```mermaid
flowchart LR
    UI["SettingsScreen (Portrait / Landscape)"] -->|saveSettings / resetToDefaults| Prefs["RoutingPreferencesManager (StateFlow<RoutingSettings>)"]
    UI -->|probeRoutingChain / clearRoutingCache| Coord["MultiTierRoutingCoordinator (StateFlow<RoutingLiveStatus>)"]
    Coord -->|liveStatus| UI
    Prefs -->|settings Flow| NearbyVM["NearbyViewModel"]
    Prefs -->|settings Flow| FavVM["FavoritesViewModel"]
    NearbyVM -->|calculateRoutes| Coord
    FavVM -->|calculateRoutes| Coord
    Prefs -->|KEY_GOOGLE_API_KEY| Keystore["KeystoreAesGcmStorage"]
    Prefs -->|non-sensitive keys| Plain["PlainSharedPrefsStorage"]
```

## Phases

| Phase | Name | Status | File |
|---|---|---|---|
| 01 | Routing Settings Model & Fallback Order Persistence | ✅ Completed | [phase-01-routing-settings-model-and-fallback-order-persistence.md](./phase-01-routing-settings-model-and-fallback-order-persistence.md) |
| 02 | Coordinator Custom Cascade, Live Status StateFlow & Connection Probe | ✅ Completed | [phase-02-coordinator-custom-cascade-live-status-and-probe.md](./phase-02-coordinator-custom-cascade-live-status-and-probe.md) |
| 03 | Routing Settings UI Components & Automotive UX | ✅ Completed | [phase-03-routing-settings-ui-components-and-automotive-ux.md](./phase-03-routing-settings-ui-components-and-automotive-ux.md) |
| 04 | SettingsScreen Integration, DI Wiring & Cache Invalidation | ✅ Completed | [phase-04-settings-screen-integration-di-wiring-and-cache-invalidation.md](./phase-04-settings-screen-integration-di-wiring-and-cache-invalidation.md) |

## Cross-Cutting Decisions & Legacy Test Updates
1. **New Default Fallback Order:** `HERE → VALHALLA → OSRM → GOOGLE` (with `HAVERSINE` terminal fallback). Legacy tests that assumed `GOOGLE → HERE → VALHALLA → OSRM` (`MultiTierHereValhallaRoutingIntegrationTest.kt`, `MultiTierRoutingCoordinatorTest.kt`) will be updated in Phase 02 to pass explicit `fallbackOrder` where Google-first is tested while also verifying the new default order.
2. **5-Category Settings Contract:** Adding `SettingsCategory.ROUTING` changes `SettingsCategory.entries.size` from `4` to `5` (`DISPLAY`, `VOICE`, `FILTER`, `ROUTING`, `ABOUT`). `SettingsScreenAdaptiveLayoutTest.kt` and `SettingsScreenComponentsAndAutoSaveTest.kt` will be updated in Phase 04.
3. **Zero Nested Scrollables & Zero New Dependencies:** No third-party DnD or icon libraries are added; all priority rows render inside a standard `Column` and all new icons are added as lightweight vectors in `AppIcons.kt`.
4. **Settings-Aware Routing Cache & Single-Trigger Reactivity:** `MultiTierRoutingCoordinator` stores `cachedSettings: RoutingSettings?` alongside origin/TTL under `cacheLock` so changing `preferredEngine`, `fallbackOrder`, `autoFallbackEnabled`, `googleApiKey`, or `customOsrmServerUrl` invalidates the 50m/60s cache automatically; `NearbyViewModel` adds `fallbackOrderChanged` to its `prefsManager.settings` collector and `MainActivity` delegates through `RoutingPreferencesManager.saveSettings(...)` without double-triggering recalculation.
5. **Legacy Source-Contract Anchors Preserved:** `SettingsScreen.kt` preserves the exact comment `// Right Detail Content Canvas`, keeps `fun SettingsCategoryTile` immediately after `fun SettingsScreenLandscape`, and keeps `SettingsCategory.ABOUT -> { ... }` free of nested braces so `SettingsCopyrightCanvasPlacementTest` and `CommercialBrandingAndCopyrightContractTest` pass unchanged.
