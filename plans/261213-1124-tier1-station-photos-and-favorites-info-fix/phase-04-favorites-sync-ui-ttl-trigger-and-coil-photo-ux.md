# Phase 04: Favorites Sync UI Wiring, TTL Auto-Enrichment & Coil Photo UX Polish

Status: ✅ Completed
Dependencies: Phase 02, Phase 03

## Objective
Complete user-facing UI wiring and visual resilience for Favorites cloud synchronization and station photo presentation across Portrait and Automotive Landscape screens while upholding Zero-Login ergonomics, Coil 2025–2026 best practices, and pure-Kotlin JVM testability.

## Scope
1. **Favorites Sync & Auto-Enrichment UI Wiring**:
   - `app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt` (expose repository `isSyncing` state if not already exposed)
   - `app/src/main/java/com/evcs/favorites/MainActivity.kt`
   - `app/src/main/java/com/evcs/favorites/ui/screens/FavoritesScreen.kt`
   - `app/src/main/java/com/evcs/favorites/ui/screens/landscape/FavoritesLandscapeScreen.kt`
2. **Coil Photo Carousel & Lightbox UX Polish**:
   - `app/src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt`
   - `app/src/main/java/com/evcs/favorites/ui/components/StationPhotoViewerModal.kt`
3. **Comprehensive Test Suite**:
   - Author exactly one comprehensive test file: `app/src/test/java/com/evcs/favorites/ui/FavoritesUiSyncAndStationPhotoUxContractTest.kt`.

## Requirements
### Functional
- **Live Cloud Sync Indicator Wiring:** Expose `isSyncing: StateFlow<Boolean>` from `FirestoreFavoritesRepository` through `FavoritesViewModel` / `MainActivity` and pass it via `collectAsStateWithLifecycle()` into `FavoritesScreen`, `FavoritesLandscapeScreen`, and `FavoritesProfileHeader`. Authenticated users must see accurate active-sync feedback, while guest users continue seeing the non-blocking Zero-Login CTA banner.
- **Consistent Portrait & Landscape TTL Auto-Enrichment:** Invoke `onEnrichFavorites` upon entering or activating the Favorites tab in **both** Portrait (`FavoritesScreen`) and Landscape (`FavoritesLandscapeScreen`), delegating throttling to Phase 02's TTL mechanism rather than gating only on `!station.hasLiveTelemetry` (which fails to refresh cached favorites with stale plug counts).
- **Decoupled Photo Placeholder Visibility:** Update `NativeStationDetailSheet` and `NativeStationDetailSheetHelper` so `StationPhotoPlaceholder` renders based on `uiState.isLoadingPhotos` (decoupled from `isLoadingTelemetry`), maintaining stable 16:9 placeholder framing across DC, AC, and HERE stations without premature collapse.
- **Coil Photo Carousel & Lightbox Resilience:**
  - Supply deterministic cache keys (`memoryCacheKey` and `placeholderMemoryCacheKey` scoped by station ID and photo index/URL) shared between `StationPhotoCarousel` and `StationPhotoViewerModal` for instantaneous RAM-backed transitions.
  - Retain `allowRgb565(true)` for carousel thumbnails while allowing full quality in the zoomable lightbox viewer.
  - Handle loading, empty/fallback, and network-error states gracefully in `StationPhotoCarousel` and `StationPhotoViewerModal` (e.g., via `SubcomposeAsyncImage` or explicit Coil painter state handling), presenting a clean error fallback with an automotive-sized Retry control (`painter.restart()`) on load failure.
  - Provide meaningful localized `contentDescription` values and explicit `ContentScale` (`Crop` in carousel, `Fit` in lightbox).
- **Pure-Kotlin Helper Contracts:** Encapsulate deterministic presentation rules (placeholder visibility, shared cache-key generation, error/retry UI spec, sync indicator & enrichment trigger gating) in pure Kotlin helper objects testable on local JVM without Compose instrumentation.

### Non-Functional
- **Automotive Ergonomics:** Preserve minimum `48dp` / `CAR_BUTTON_HEIGHT` touch targets on retry and action controls across Portrait and Landscape layouts.
- **Recomposition & Memory Hygiene:** Avoid recomposition storms during image state transitions and preserve the single app-wide Coil `ImageLoader` configuration in `EvPlusApplication`.
- **JVM Test Execution:** Ensure the phase test suite runs entirely on local JVM (`./gradlew testDebugUnitTest`) without Android instrumentation dependencies.

## Constraints
- Do not upgrade Coil `2.6.0` to Coil 3.x or modify Compose BOM versions (deferred to Backlog).
- Do not add `workingTimeDescription`, `isFreeParking`, or `StationRating` display sections to `NativeStationDetailContent` (deferred to Phase 2).
- Do not alter the Zero-Login user flow or introduce blocking login prompts.

## Dependencies
- Phase 02 ViewModel TTL enrichment, `isSyncing` flow, and refresh semantics.
- Phase 03 `StationDetailUiState.isLoadingPhotos` and Tier 1 photo resolution pipeline.

## Acceptance Criteria
- [x] `MainActivity` collects and passes live `isSyncing` state to `FavoritesScreen` and `FavoritesLandscapeScreen`.
- [x] Both `FavoritesScreen` (Portrait) and `FavoritesLandscapeScreen` (Landscape) trigger `onEnrichFavorites` on tab activation/entry without being blocked by stale `hasLiveTelemetry == true` flags.
- [x] `NativeStationDetailSheet` drives `StationPhotoPlaceholder` via `uiState.isLoadingPhotos`.
- [x] `StationPhotoCarousel` and `StationPhotoViewerModal` share deterministic `memoryCacheKey`s, handle loading/empty/error states cleanly, and provide a functional Retry action on image load failure.
- [x] Single test file `FavoritesUiSyncAndStationPhotoUxContractTest.kt` passes 100% on JVM alongside existing UI contract tests.

## Single Comprehensive Test File
- `app/src/test/java/com/evcs/favorites/ui/FavoritesUiSyncAndStationPhotoUxContractTest.kt`
  - Verifies: `isLoadingPhotos`-driven placeholder visibility for DC/AC/HERE stations, deterministic shared carousel/lightbox cache-key generation, Coil error/retry/fallback helper contracts, Portrait & Landscape enrichment trigger logic, and `isSyncing` state propagation for guest vs. authenticated modes.
