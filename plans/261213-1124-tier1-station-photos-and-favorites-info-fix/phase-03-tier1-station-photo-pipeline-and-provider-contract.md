# Phase 03: Tier 1 Station Photo Pipeline, Provider Contract & Coordinator State Protection

Status: ✅ Completed
Dependencies: Phase 01, Phase 02

## Objective
Restore reliable Tier 1 charging station photo resolution across Nearby and Favorites detail views by defining an extensible `StationPhotoProvider` contract, wiring the shared singleton resolver through dependency injection, hardening canonical HTML/cookie photo extraction, decoupling `isLoadingPhotos` from telemetry loading state, protecting resolved images from state overwrites, and persisting resolved photos for Favorites.

## Scope
1. **Extensible Photo Provider Contract** (`app/src/main/java/com/evcs/favorites/domain/photo/StationPhotoProvider.kt`):
   - Define the `StationPhotoProvider` interface and Tier 1 EVCS implementation backed by `EvcsStationNameResolver`.
2. **Tier 1 Resolver Hardening** (`app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt`):
   - Upgrade HTML photo extraction to target canonical slugged URLs via `StationUrlBuilder` (with fallback to legacy ID URLs) and attach session cookies from `SessionManager`.
3. **Coordinator State & DI Wiring**:
   - `app/src/main/java/com/evcs/favorites/ui/state/StationDetailUiState.kt` (`isLoadingPhotos`)
   - `app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt`
   - `app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt`
   - `app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt`
   - `app/src/main/java/com/evcs/favorites/di/AppContainer.kt`
   - `app/src/main/java/com/evcs/favorites/MainActivity.kt`
4. **Comprehensive Test Suite**:
   - Author exactly one comprehensive test file: `app/src/test/java/com/evcs/favorites/focus/Tier1StationPhotoPipelineAndCoordinatorTest.kt`.

## Requirements
### Functional
- **Extensible `StationPhotoProvider` Contract:** Introduce a suspending `StationPhotoProvider` abstraction accepting a `Station` and returning resolved CDN image URLs, with a Tier 1 EVCS provider wrapping `EvcsStationNameResolver`. Design the contract so future Phase 2 providers (e.g., Google Places BYOK, Firebase Storage community photos) can be composed cleanly without altering `StationDetailCoordinator`.
- **Singleton DI Wiring:** Inject `appContainer.evcsStationNameResolver` (configured with `evcsApiClient` and `sessionManager`) into both `FavoritesViewModel` and `NearbyViewModel` (via `MainActivity` and `provideFactory`), and pass it into their `StationDetailCoordinator` instances so both tabs share the app-wide in-memory photo cache and search provider.
- **Hardened Canonical HTML & Cookie Photo Extraction:** Update `EvcsStationNameResolver` photo resolution so HTML fallback constructs canonical slugged URLs via `StationUrlBuilder.buildStationDetailUrl(station)` (retaining legacy `tram-sac-vinfast-{id}.html` fallback if needed) and attaches active session cookies from `SessionManager`, preserving `VinFastCdnUrlDecoder` decoding, deduplication, and server-provided ordering.
- **Independent `isLoadingPhotos` Lifecycle State:** Add `isLoadingPhotos: Boolean = false` to `StationDetailUiState`. Set `isLoadingPhotos = true` when asynchronous photo resolution starts for a station with empty `images`, and always reset it to `false` upon resolution completion, empty result, failure, or coroutine cancellation—strictly decoupled from `isLoadingTelemetry` (including AC and HERE stations where telemetry exits early).
- **Photo Overwrite Protection in `updateStation`:** `StationDetailCoordinator.updateStation(updatedStation)` must preserve non-empty `current.station.images` and `image` whenever `updatedStation.images` is empty, while adopting `updatedStation.images` if the current state had none.
- **Favorites Photo Persistence Write-Back:** When `StationDetailCoordinator` resolves photos for a station present in Favorites, propagate the resolved `images`/`image` back to `FavoritesViewModel` state and `EvcsRepository` / `FirestoreFavoritesRepository` persistence so subsequent offline opens display photos instantaneously.

### Non-Functional
- **Immutability & Cooperative Cancellation:** Keep `StationDetailUiState` `@Immutable` and ensure switching stations or dismissing the detail sheet cleanly cancels prior photo jobs without leaking state or leaving `isLoadingPhotos` stuck `true`.
- **Backward Compatibility:** Retain default parameter fallbacks across `EvcsStationNameResolver`, `StationDetailCoordinator`, `FavoritesViewModel`, and `NearbyViewModel` constructors and factories so existing callers and tests remain compatible.

## Constraints
- Strictly Tier 1 MVP only: do NOT implement Google Places API clients, Firebase Storage uploads, or VinFast private mobile API integrations in this phase.
- Preserve existing `EvcsStationNameResolver` public method signatures and cache TTL behaviors.
- Do not modify UI Composables in `NativeStationDetailSheet.kt` or `StationPhotoViewerModal.kt` in this phase (covered in Phase 04).

## Dependencies
- Phase 01 field-level persistence and Phase 02 Favorites state synchronization.
- Existing `StationUrlBuilder`, `VinFastCdnUrlDecoder`, `SessionManager`, and `AppOkHttpClientProvider`.

## Acceptance Criteria
- [x] `StationPhotoProvider` interface exists and Tier 1 implementation delegates through `EvcsStationNameResolver`.
- [x] `AppContainer`, `MainActivity`, `FavoritesViewModel`, and `NearbyViewModel` inject the shared `EvcsStationNameResolver` into `StationDetailCoordinator`.
- [x] `EvcsStationNameResolver` extracts photos using canonical `StationUrlBuilder` URLs and `SessionManager` cookie headers when search cache misses.
- [x] `StationDetailUiState.isLoadingPhotos` tracks photo loading independently for DC, AC, and HERE stations and resets reliably on finish or cancellation.
- [x] `StationDetailCoordinator.updateStation` never wipes resolved `images` with an empty list, and resolved Favorites photos are written back to local/cloud persistence.
- [x] Single test file `Tier1StationPhotoPipelineAndCoordinatorTest.kt` passes 100% on JVM.

## Single Comprehensive Test File
- `app/src/test/java/com/evcs/favorites/focus/Tier1StationPhotoPipelineAndCoordinatorTest.kt`
  - Uses MockWebServer and test fakes to verify: `StationPhotoProvider` Tier 1 contract, shared singleton photo cache hit across Nearby and Favorites coordinators, canonical slugged HTML URL + `Cookie` header extraction, `isLoadingPhotos` lifecycle for both DC and AC/HERE stations, `images` preservation across `updateStation()` calls, job cancellation safety, and Favorites photo write-back to persistence.
