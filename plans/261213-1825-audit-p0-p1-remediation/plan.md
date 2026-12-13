# Plan: Audit P0_CRITICAL & P1_HIGH Remediation (Security, Stability, Telemetry, Android Auto & CI/CD)

Created: 2026-12-13 18:25  
Status: 🟡 In Progress

## Overview
Comprehensive 6-phase engineering remediation plan resolving all **4 `P0_CRITICAL` (`F-01`–`F-04`)** and **10 `P1_HIGH` (`F-05`–`F-14`)** defects identified in [bugs.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/bugs.md) and [BRIEF_AUDIT_P0_P1_REMEDIATION.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/docs/BRIEF_AUDIT_P0_P1_REMEDIATION.md). The goal is to transition EV-Plus (`com.evplus.app`) from **NO-GO (`49/100`)** to production-ready **GO** without modifying existing business logic or introducing speculative rewrites.

### Concrete Architectural Decisions Resolved Upfront
1. **`F-01` (Third-Party Secrets):** Externalize `EVCS_HMAC_SECRET`, `HERE_EXTRACTED_API_KEY`, `EVCS_SEARCH_TOKEN`, `HERE_OAUTH_KEY_ID`, and `HERE_OAUTH_KEY_SECRET` out of Kotlin source into `BuildConfig` populated via `local.properties` / CI environment variables (empty `""` defaults in Git, documented in `local.properties.example`), short-circuit `HereOAuthManager.getAccessToken()` when OAuth credentials are blank (0 wasted 401 HTTP calls), redact secrets/PII in `DebugLoggingInterceptor`, and guard `DebugLogViewerCard` behind `BuildConfig.DEBUG`.
2. **`F-06` (Replacing Deprecated `EncryptedSharedPreferences`):** Remove `androidx.security:security-crypto:1.1.0-alpha06` and replace it with an Android Keystore `AES/GCM/NoPadding` cipher (`AndroidKeystoreAesGcmCipher`) backed by `androidx.datastore:datastore-preferences:1.0.0` (`KeystoreAesGcmStorage`) with strict **fail-closed** corruption recovery (wipe corrupted DataStore + Keystore alias; never downgrade to plaintext `evcs_session_prefs.xml`), and store user BYOK `googleApiKey` in dedicated encrypted storage.
3. **`F-12` (Android Auto API Compatibility):** Preserve `minCarApiLevel = 1` in `AndroidManifest.xml` and guard `@RequiresCarApi(4)` calls (`Action.FLAG_PRIMARY`) with `if (effectiveCarApiLevel >= 4)` in `StationDetailCarScreen.kt`.

## Tech Stack
- **Language & Build:** Kotlin `1.9.23` (JVM `17`), AGP `8.3.2`, Gradle `8.7`, R8 + Resource Shrinking, `minSdk = 26`, `targetSdk = 34`
- **Architecture:** Clean Architecture, MVVM (`StateFlow` atomic CAS updates), Manual DI (`AppContainer` / `DefaultAppContainer`), Local-First Single Source of Truth
- **UI & Automotive:** Jetpack Compose (`BOM 2024.04.01`, Material 3), Coil Compose `2.6.0`, Android Auto Car App Library `1.7.0`
- **Networking, Storage & Cloud:** OkHttp `4.12.0`, Kotlinx Serialization `1.6.3`, Kotlinx Coroutines `1.8.0`, Jetpack DataStore Preferences `1.0.0`, Android Keystore `AES/GCM/NoPadding`, Firebase Auth + Firestore (`BOM 33.10.0`) + App Check
- **Testing & CI:** JUnit `4.13.2`, Coroutines Test `1.8.0`, OkHttp MockWebServer `4.12.0`, Car App Testing `1.7.0`, GitHub Actions (`ubuntu-latest`, JDK 17 Temurin)

## Phases

| Phase | Name | Bugs Covered | Status | Progress | Single Comprehensive Test File |
|-------|------|--------------|--------|----------|--------------------------------|
| 01 | CI/CD Release Hardening & Test Suite Stabilization | `F-02`, `F-04` | ✅ Completed | 100% | `CiReleaseAndTestSuiteHygieneTest.kt` |
| 02 | Secrets Externalization, Log Redaction & Keystore Storage | `F-01`, `F-06` | ✅ Completed | 100% | `SecretsRedactionAndEncryptedStorageTest.kt` |
| 03 | Multi-User Favorites Isolation, Firestore Sync & Security Rules | `F-05`, `F-07`, `F-09` | ✅ Completed | 100% | `FavoritesMultiUserIsolationAndSyncTest.kt` |
| 04 | Network Redirect Security, CDN Allowlist & Telemetry Truthfulness | `F-08`, `F-11` | ✅ Completed | 100% | `NetworkRedirectCdnAndTelemetryTruthfulnessTest.kt` |
| 05 | Three-Tier Location Fallback & Coroutine/StateFlow Safety | `F-10`, `F-14` | ✅ Completed | 100% | `LocationFallbackAndCoroutineSafetyTest.kt` |
| 06 | Android 14 FGS, Android Auto Compliance & TTS Audio Focus | `F-03`, `F-12`, `F-13` | ⬜ Pending | 0% | `Android14FgsCarAndTtsComplianceTest.kt` |

## Execution Guidelines
- Execute phases strictly sequentially (`01` → `02` → `03` → `04` → `05` → `06`).
- After implementing each phase, run its designated single comprehensive JVM test file AND verify no regressions in `:app:testDebugUnitTest` before moving to the next phase.
- Preserve existing public APIs, domain semantics, and constructor compatibility (using defaulted parameters or test overloads where needed).
- Never swallow `CancellationException`; always rethrow immediately before generic `catch (e: Exception)` handling.
- Do not modify `P2_MEDIUM` (`F-15`–`F-19`) or `P3_LOW` (`F-20`) code unless explicitly required to satisfy a `P0`/`P1` acceptance criterion.

## Quick Commands
- Start Phase 1: `/code phase-01`
- Check progress: `/next`
- Save context: `/save-brain`
