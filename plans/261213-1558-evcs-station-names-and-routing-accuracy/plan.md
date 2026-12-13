# Plan: Authentic EVCS Station Names (Progressive HTML + Disk Cache) & High-Accuracy Multi-Tier Routing (HERE Matrix v8 + Valhalla/OSRM)

Created: 2026-12-13 15:58
Status: ✅ Completed

## Overview
Resolve two high-impact accuracy gaps identified via live runtime tracing around `21.154042, 106.151743` (documented in `docs/BRIEF_EVCS_STATION_NAMES_AND_ROUTING_ACCURACY.md` and `docs/BRIEF.md`):
1. **Authentic EVCS Station Names (Progressive HTML + Persistent Disk Cache):** When `POST https://evcs.vn/search` is blocked by Cloudflare WAF (HTTP 403) and `EvcsRepository` degrades to HERE Maps EV API (`executeHereFallback`), `HereModelMapper` converts generic HERE titles into address-based strings (`"VinFast - <address>"`). However, `GET https://evcs.vn/tram-sac-vinfast-{locationId.lowercase()}.html` remains accessible (HTTP 200 OK) with the authentic Vietnamese station name in `<title>`. This plan adds a persistent, TTL-bounded disk cache (`StationNameDiskCache`), a precise HERE address-fallback detector (`needsEvcsNameEnrichment`), `Semaphore(4)` bounded concurrency in `EvcsStationNameResolver`, and non-blocking Progressive HTML Name Enrichment for Nearby DC/default stations in `NearbyViewModel` with atomic CAS merge safety.
2. **High-Accuracy Multi-Tier Routing (`HERE Matrix v8` + `Valhalla` + `OSRM`):** Live benchmarking around Quế Võ showed public OSRM (`router.project-osrm.org`) misrouting local urban roads by +56% (`2.326 km` vs `1.488 km` on HERE Matrix v8 for `C.BNI0311`) and underestimating driving ETAs by 40–60%. This plan introduces `HereMatrixRoutingClient` (`POST https://matrix.router.hereapi.com/v8/matrix?async=false`, zero-config with existing HERE credentials) and `ValhallaRoutingClient` (`POST https://valhalla1.openstreetmap.de/sources_to_targets`), upgrades `MultiTierRoutingCoordinator` to a 5-tier cascade (`Google BYOK -> HERE Matrix v8 -> Valhalla -> OSRM -> Haversine`) defaulting to `RoutingEngineMode.AUTO`, wires the singleton coordinator via `AppContainer` and `MainActivity`, aligns legacy default-mode tests, and guards `LiveStationNameFlowDiagnosticTest` with `@Ignore` for clean CI execution.

## Tech Stack
- **Language:** Kotlin 1.9.23 (JVM Target 17, Android `minSdk` 26 / `targetSdk` 34)
- **Architecture:** Clean Architecture, Offline-First Single Source of Truth, Repository Pattern, Multi-Tier Fallback with Circuit Breaker, MVVM (`StateFlow` with atomic CAS updates)
- **UI:** Jetpack Compose (BOM `2024.04.01`, Material 3)
- **Networking & Serialization:** OkHttp `4.12.0`, Kotlinx Serialization `1.6.3`, Kotlinx Coroutines `1.8.0`
- **Persistence:** `SessionStorage` abstraction (`PlainSharedPrefsStorage` in Android production, `InMemorySessionStorage` in JVM tests)
- **Testing:** JUnit `4.13.2`, Kotlinx Coroutines Test `1.8.0`, OkHttp MockWebServer `4.12.0`, in-memory fakes (local JVM unit tests)

## Phases

| Phase | Name | Status | Progress | Single Comprehensive Test File |
|-------|------|--------|----------|--------------------------------|
| 01 | Persistent Station Name Disk Cache, Fallback Detector & Bounded Concurrency | ✅ Completed | 100% | `StationNameDiskCacheAndResolverTest.kt` |
| 02 | Progressive HTML Name Enrichment for Nearby DC & Atomic CAS Merge | ✅ Completed | 100% | `NearbyProgressiveNameEnrichmentTest.kt` |
| 03 | HERE Matrix Routing v8 & Valhalla Routing Clients | ✅ Completed | 100% | `HereMatrixAndValhallaRoutingClientsTest.kt` |
| 04 | 5-Tier Routing Coordinator Upgrade, DI Wiring & CI Hygiene | ✅ Completed | 100% | `MultiTierHereValhallaRoutingIntegrationTest.kt` |

## Execution Guidelines
- Execute phases sequentially (`01` → `02` → `03` → `04`), implementing all production changes and verifying each phase's single comprehensive JVM test file before proceeding.
- Preserve 100% source and binary backward compatibility across existing constructors, `@Serializable` data classes/enums, and legacy `MultiTierRoutingCoordinator` test doubles.
- Keep all domain helpers, disk cache logic, and routing clients pure JVM compatible (using `SessionStorage` and `MockWebServer`-injectable `baseUrl`s) with zero unmocked Android framework dependencies.
- Never swallow `CancellationException`; enforce bounded concurrency (`Semaphore(4)`) and strict per-tier HTTP timeouts (`3500ms`).

## Quick Commands
- Start Phase 1: `/code phase-01`
- Check progress: `/next`
- Save context: `/save-brain`
