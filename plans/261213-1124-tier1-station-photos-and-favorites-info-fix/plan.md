# Plan: Tier 1 Station Photo Restoration & Favorites Info Resilience

Created: 2026-12-13 11:24
Status: 📋 Planned

## Overview
Restore reliable Tier 1 EV charging station photo resolution (with an extensible provider contract for future Phase 2 photo sources) and remediate all 7 root-cause information, concurrency, fallback, and synchronization defects in the Favorites ("Yêu thích") feature while strictly preserving the **Zero-Login / Local-First** product architecture.

Confirmed architectural decisions from `docs/BRIEF.md`:
1. **Zero-Login / Local-First:** All core user journeys (Nearby discovery, Station Detail inspection, Tier 1 photo viewing, and local Favorites management) operate without mandatory authentication. Google Sign-In remains strictly optional for cross-device Cloud Firestore synchronization, and no VinFast user account or private VinFast mobile API is used.
2. **Option B MVP Scope:** Deliver complete Tier 1 station photo recovery (`EvcsStationNameResolver` DI wiring, canonical HTML/cookie extraction, independent `isLoadingPhotos` lifecycle, overwrite protection, Favorites photo persistence, Coil error/retry UX, and the `StationPhotoProvider` contract) alongside full Favorites info remediation across Data/Firestore, Repository, ViewModel, and Portrait/Landscape UI layers. Tier 2 photo providers (Google Places BYOK and Firebase Storage community photos) are explicitly deferred to Phase 2.

## Tech Stack
- **Language:** Kotlin 1.9.23 (JVM Target 17, Android `minSdk` 26 / `targetSdk` 34)
- **Architecture:** Clean Architecture, Offline-First Single Source of Truth, Repository Pattern, Multi-Tier Fallback with Circuit Breaker, MVVM + Coordinator (`StateFlow` with atomic CAS updates)
- **UI & Image Loading:** Jetpack Compose (BOM `2024.04.01`, Material 3), Coil Compose `2.6.0` (singleton `ImageLoader` in `EvPlusApplication`)
- **Networking & Serialization:** OkHttp `4.12.0`, Kotlinx Serialization `1.6.3`, Kotlinx Coroutines `1.8.0`
- **Cloud Persistence & Auth (Optional):** Firebase BoM `33.10.0` (`firebase-auth`, `firebase-firestore`), AndroidX Credentials `1.3.0`
- **Testing:** JUnit `4.13.2`, Kotlinx Coroutines Test `1.8.0`, OkHttp MockWebServer `4.12.0`, in-memory fakes (local JVM unit tests)

## Phases

| Phase | Name | Status | Progress | Single Comprehensive Test File |
|-------|------|--------|----------|--------------------------------|
| 01 | Favorites Data Normalization, Lazy Schema Migration & Field-Level Firestore Reconciliation | ⬜ Pending | 0% | `FavoritesDataReconciliationAndMigrationTest.kt` |
| 02 | Repository HERE Fallback & Favorites ViewModel Concurrency Resilience | ⬜ Pending | 0% | `FavoritesHereFallbackAndConcurrencyResilienceTest.kt` |
| 03 | Tier 1 Station Photo Pipeline, Provider Contract & Coordinator State Protection | ⬜ Pending | 0% | `Tier1StationPhotoPipelineAndCoordinatorTest.kt` |
| 04 | Favorites Sync UI Wiring, TTL Auto-Enrichment & Coil Photo UX Polish | ⬜ Pending | 0% | `FavoritesUiSyncAndStationPhotoUxContractTest.kt` |

## Execution Guidelines
- All phase specifications are written in English and define **what** must be accomplished (objectives, scope, requirements, constraints, dependencies, acceptance criteria), leaving concrete implementation design to the coding agent using existing repository conventions and modern Kotlin/Android best practices.
- Each phase defines **exactly one** comprehensive file-based JVM test verifying all functional and non-functional requirements for that phase.
- Preserve 100% source and binary backward compatibility across existing constructors, ViewModel factories, and persisted local/Firestore data schemas.
- Enforce the **Zero-Login / Local-First** invariant across all phases and avoid implementing deferred Phase 2 or Backlog features prematurely.
- Do not modify application source files or execute test suites during this planning stage.

## Quick Commands
- Start Phase 1: `/code phase-01`
- Check progress: `/next`
- Save context: `/save-brain`
