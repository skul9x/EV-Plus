# Plan: EVCS Latest Protocol Sync — Compact 24h History, Multi-CDN WebP & Enriched Telemetry

Created: 2026-12-13 14:33
Status: 📋 Planned

## Overview
Synchronize the EV-Plus Android codebase with the latest EVCS backend protocol observed across 26 HTTP captures in `Lastest-EVCS/` (documented in `docs/BRIEF_EVCS_LATEST_PROTOCOL_SYNC.md` and `docs/BRIEF.md`), resolving all identified breaking protocol changes, CDN media extraction gaps, telemetry field omissions, and search schema extensions while maintaining 100% backward compatibility with existing tests and persisted offline caches.

Summary of protocol updates and preserved behaviors:
1. **Compact 24h History (`GET https://www2.evcs.vn/history?f=c`):** EVCS migrated from raw 2D `[[timestamp, count], ...]` arrays to a compact hourly-bucketed JSON object (`{"z": epochMs, "h": startUtcEpochHour, "b": [[sum, cnt, max, meta], ...]}`). Both formats will be supported via structural `JsonElement` dispatch into a sealed domain model (`Station24hHistoryData`) and sample-weighted aggregation (`Station24hStatsCalculator`).
2. **Multi-CDN WebP Media (`https://media.evcs.vn/*.webp`):** Extend `VinFastCdnUrlDecoder` and `EvcsStationNameResolver.HTML_MEDIA_URL_REGEX` with an explicit host allowlist for `media.evcs.vn` alongside `cpo-prod-s3.vinfastauto.com` and `media?file=...`, and add a host-scoped OkHttp `Interceptor` (`EvcsMediaRefererInterceptor`) to Coil's singleton `ImageLoader` so `Referer: https://evcs.vn/` is injected exclusively for `media.evcs.vn`.
3. **Enriched `/charging` Telemetry & Canonical `Referer`:** Propagate `totalPorts` (DC port count), `charging`, `free`, `maintPorts`, `depotMaint`, and `ports` HTML from `POST /charging` into `StationTelemetry`, send the canonical station detail URL as `Referer` on `POST /charging`, use DC-accurate `totalPorts` for `fillRate` calculation, and surface maintenance status in `NativeStationDetailSheet`.
4. **Search Schema Extension (`u`, `serviceInfo`, `order`):** Add `u`, `serviceInfo`, and `order` to `SearchStationRaw` and propagate normalized `serviceInfo` to `Station` with trailing defaults for seamless offline JSON compatibility.
5. **Preserved Behaviors & Out-of-Scope Backlog:**
   - Keep `POST /{slug}.html` (`X-Partial: user`) and `POST https://www2.evcs.vn/update` (`Content-Type: text/plain`, single & batch payloads) unchanged—already 100% aligned.
   - Keep Mobile HMAC signing (`EvcsHmacSigner`), the WAF circuit breaker (`evcsWafBlockedUntil`), and HERE EV API fallback intact; do not alter or bypass PC Web `x-t` / Cloudflare `cf_clearance` / `cdn-cgi/challenge-platform` flows.
   - Defer Phase 2 Backlog endpoints (`GET https://www1.evcs.vn/l.json`, `POST https://evcs.vn/location/cafe`, and post-search batch `/update` dispatch) to future iterations.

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
| 01 | Dual-Format 24h History Parsing & Weighted Bucket Stats Engine | ✅ Completed | 100% | `Compact24hHistoryAndWeightedStatsTest.kt` |
| 02 | Multi-CDN Photo Support (`media.evcs.vn` WebP) & Scoped Coil Referer | ✅ Completed | 100% | `EvcsMultiCdnPhotoAndRefererTest.kt` |
| 03 | Enriched `/charging` Telemetry, Compact History Endpoint & Canonical Referer | ✅ Completed | 100% | `EvcsLatestTelemetryProtocolMigrationTest.kt` |
| 04 | Coordinator Integration, Search Schema Extension & Maintenance UI | ✅ Completed | 100% | `EvcsLatestProtocolEndToEndIntegrationTest.kt` |

## Execution Guidelines
- Execute phases sequentially (`01` → `02` → `03` → `04`), implementing all production changes and verifying each phase's single comprehensive JVM test file before proceeding.
- Preserve 100% source and binary backward compatibility across existing constructors, `@Serializable` data classes, `EvcsTelemetryDataSource`/`EvcsTelemetryRepository` overloads, and existing test fakes.
- Keep all domain parsers, URL validators, and UI formatting helpers pure JVM compatible (zero `android.net.Uri` or unmocked Android framework dependencies).
- Do not implement deferred Phase 2 Backlog items (`www1.evcs.vn/l.json`, `/location/cafe`, post-search batch `/update`) during this plan.

## Quick Commands
- Start Phase 1: `/code phase-01`
- Check progress: `/next`
- Save context: `/save-brain`
