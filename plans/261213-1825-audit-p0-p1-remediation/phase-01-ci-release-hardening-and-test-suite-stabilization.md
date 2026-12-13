# Phase 01: CI/CD Release Hardening & Test Suite Stabilization

Status: ✅ Completed  
Dependencies: None

## Objective
Eliminate the two foundational engineering release blockers (`F-02` and `F-04`): remove debug-key signing from release builds, inject dynamic `versionCode`/`versionName`, enforce mandatory unit test and lint gates in GitHub Actions with hardened workflow security, fix the infinite virtual-time polling hang in `FocusModeTelemetryEngineTest`, and restore the entire `:app:testDebugUnitTest` suite (66+ failing tests) to 100% green.

## Scope
1. **Gradle Release Signing & Versioning (`app/build.gradle.kts`)**:
   - Remove `signingConfig = signingConfigs.getByName("debug")` from `buildTypes.release`.
   - Configure `signingConfigs.create("release")` using `local.properties` / environment variables / `-Pandroid.injected.signing.*` and fail release packaging if release signing credentials are missing.
   - Inject dynamic `versionCode` (from `-PappVersionCode` or `GITHUB_RUN_NUMBER`, fallback `1`) and `versionName` (from `-PappVersionName`, fallback `"1.0.0"`).
2. **GitHub Actions CI/CD Gates & Hardening (`.github/workflows/android.yml`)**:
   - Add workflow-level `concurrency` (`android-release-${{ github.ref }}`, `cancel-in-progress: false`).
   - Pin `actions/checkout`, `actions/setup-java`, and `softprops/action-gh-release` to full immutable commit SHAs.
   - Fix base-10 tag arithmetic (`$((10#$MINOR + 1))`) and compute dynamic `APP_VERSION_CODE` / `APP_VERSION_NAME`.
   - Add mandatory `./gradlew :app:testDebugUnitTest :app:lintRelease --console=plain` step with `timeout-minutes: 10` *before* `assembleRelease`.
   - Fail fast if keystore secrets are absent instead of building an unsigned/debug-signed release APK; pass `-PappVersionCode` and `-PappVersionName`.
   - Verify the generated APK via `apksigner verify --print-certs` and reject any artifact signed by `CN=Android Debug`.
3. **Infinite Test Loop Fix & Full Unit Test Triage (`app/src/test/**`)**:
   - Fix `FocusModeTelemetryEngineTest` (and any sibling polling tests) to stop `FocusModeTelemetryEngine` in `try/finally` or run infinite pollers on `backgroundScope` so `runTest` teardown never hangs `TestCoroutineScheduler.advanceUntilIdle()`.
   - Triage and fix all 66 failing unit tests across the 26+ failing test classes (e.g., stale expectations from prior refactors, missing `Dispatchers.setMain` in Car tests, unisolated preferences) without relaxing assertions or breaking real business logic.
   - Update `README.md` test count badge after verifying the full suite passes.
4. **Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/CiReleaseAndTestSuiteHygieneTest.kt`.

## Requirements
### Functional
- [x] `app/build.gradle.kts` `release` build type never references `signingConfigs.getByName("debug")`.
- [x] `versionCode` and `versionName` accept `-PappVersionCode` / `-PappVersionName` (with `GITHUB_RUN_NUMBER` env fallback for `versionCode`).
- [x] `.github/workflows/android.yml` executes `:app:testDebugUnitTest` and `:app:lintRelease` with a timeout before `assembleRelease`, fails if keystore secrets are missing, sets `concurrency:`, pins third-party actions by 40-char commit SHA, and verifies the release APK is not debug-signed.
- [x] `:app:testDebugUnitTest` executes to completion with **0 failures** and **0 hangs** (`BUILD SUCCESSFUL`).

### Non-Functional
- [x] **Local Developer Ergonomics:** `:app:assembleDebug` and `:app:testDebugUnitTest` continue to work out-of-the-box without requiring release keystore files locally.
- [x] **No Relaxed Test Assertions:** Triaging the 66 failing tests fixes genuine fixture/test drift or restores broken contracts without deleting or `@Ignore`-ing failing tests to fake a pass.

## How to Implement
1. **Update `app/build.gradle.kts`**:
   - Add helper to read `local.properties` / `System.getenv` / Gradle project properties (`findProperty("appVersionCode")`).
   - In `defaultConfig`:
     ```kotlin
     val resolvedVersionCode = (project.findProperty("appVersionCode") as? String)?.toIntOrNull()
         ?: System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
         ?: 1
     val resolvedVersionName = (project.findProperty("appVersionName") as? String)?.takeIf { it.isNotBlank() }
         ?: "1.0.0"
     versionCode = resolvedVersionCode
     versionName = resolvedVersionName
     ```
   - Create `signingConfigs.create("release")` reading `SIGNING_STORE_FILE` / `SIGNING_STORE_PASSWORD` / `SIGNING_KEY_ALIAS` / `SIGNING_KEY_PASSWORD` (while still supporting AGP's `-Pandroid.injected.signing.*` flags) and set `signingConfig = signingConfigs.getByName("release")` inside `buildTypes.release`. Add a task configuration check on `assembleRelease` / `bundleRelease` that fails with `GradleException` if neither `android.injected.signing.store.file` nor `release` `storeFile?.exists() == true` is configured.
2. **Update `.github/workflows/android.yml`**:
   - Add top-level:
     ```yaml
     concurrency:
       group: android-release-${{ github.ref }}
       cancel-in-progress: false
     ```
   - Pin `actions/checkout`, `actions/setup-java`, and `softprops/action-gh-release` to full 40-char commit SHAs (with version tag comments).
   - In `Calculate Next Version Tag`: compute `NEW_MINOR=$((10#$MINOR + 1))` and `APP_VERSION_CODE=$(( ${GITHUB_RUN_NUMBER:-1} + 100 ))` (or monotonically derived `MAJOR * 10000 + NEW_MINOR * 100 + ${GITHUB_RUN_NUMBER:-0}`) and export `NEW_TAG` and `APP_VERSION_CODE` to `$GITHUB_ENV`.
   - Add a `Run Unit Tests & Lint` step with `timeout-minutes: 10` running `./gradlew :app:testDebugUnitTest :app:lintRelease --console=plain --stacktrace`.
   - In `Build & Sign Release APK`: fail (`exit 1`) if `app/release-keystore.jks`, `STORE_PASSWORD`, `KEY_ALIAS`, or `KEY_PASSWORD` is missing; pass `-PappVersionCode="$APP_VERSION_CODE"` and `-PappVersionName="${NEW_TAG#v}"`.
   - Add `Verify Release APK Signature` running `"$ANDROID_HOME"/build-tools/*/apksigner verify --print-certs "$FINAL_APK_PATH"` and failing if output contains `CN=Android Debug`.
3. **Fix Infinite Loop in `FocusModeTelemetryEngineTest.kt`**:
   - In `engineLifecycle_startAndStopHandleCoroutinesCleanlyWithoutLeaks` (`FocusModeTelemetryEngineTest.kt:351-398`), wrap the body after `engine.start()` in `try { ... } finally { engine.stop() }` and ensure `StandardTestDispatcher(testScheduler)` / `backgroundScope` never leaves an active `while (isActive)` polling coroutine running when `runTest` exits.
   - Audit all other `FocusMode*Test.kt` files that call `engine.start()` inside `runTest` and apply the same `try/finally { engine.stop() }` guard.
4. **Triage & Repair All 66 Failing Unit Tests**:
   - Run targeted test groups locally by package (`car`, `focus`, `routing`, `repository`, `ui`, `viewmodel`) to inspect exact failure reasons:
     - For `HandlerDispatcher` errors in `AndroidAutoContractVerificationTest` / `CarScreensTemplateTest`: install `Dispatchers.setMain(UnconfinedTestDispatcher())` in `@Before` / reset in `@After` (or inject `CoroutineDispatcher`).
     - For stale expectations from completed `261213-1433` / `261213-1558` plans (e.g., `RoutingEngineMode.AUTO` default, `StationNameSanitizer` changes, `ApiKeyGuideProvider` URL/copy, `BottomNavigationTabReorderTest`, `EvcsRepositoryTest`, `HereFallbackStationModelAndNameResolutionTest`): inspect each assertion against the current brief/domain spec and update outdated test fixtures/assertions or fix genuine defects uncovered.
   - Update `README.md` line 12 badge with the exact verified passing count once `:app:testDebugUnitTest` passes 100%.

## Files to Create/Modify
- `app/build.gradle.kts` — Remove debug signing on `release`, configure fail-fast release signing & dynamic `versionCode`/`versionName`.
- `.github/workflows/android.yml` — Add `concurrency`, SHA-pinned actions, mandatory test/lint gate, fail-fast signing, dynamic version injection, and `apksigner` verification.
- `app/src/test/java/com/evcs/favorites/focus/FocusModeTelemetryEngineTest.kt` — Wrap `engine.start()` / `engine.stop()` in `try/finally` to eliminate `runTest` hang.
- `app/src/test/java/com/evcs/favorites/...` — Triage and repair the 66 failing tests across affected test classes.
- `README.md` — Update Unit Tests badge to reflect verified passing test count.
- `app/src/test/java/com/evcs/favorites/CiReleaseAndTestSuiteHygieneTest.kt` — Create single comprehensive verification test.

## Dependencies
- None (foundational Phase 01; must complete before Phases 02–06 so CI and full test verification are trustworthy).

## Constraints
- Do NOT introduce hardcoded secrets into `app/build.gradle.kts` or `.github/workflows/android.yml`.
- Do NOT `@Ignore` broken tests to artificially turn the suite green.
- Keep `:app:assembleDebug` runnable locally with zero signing secrets.

## Acceptance Criteria
- [x] `./gradlew :app:testDebugUnitTest --console=plain` finishes cleanly (no hang) with 100% passing tests (excluding only the pre-existing `@Ignore` live network diagnostic test `LiveStationNameFlowDiagnosticTest`).
- [x] `app/build.gradle.kts` contains zero references to `signingConfigs.getByName("debug")` in `release`.
- [x] `.github/workflows/android.yml` runs `:app:testDebugUnitTest` and `:app:lintRelease` before `assembleRelease`, pins actions by commit SHA, and rejects debug-signed APKs.
- [x] `CiReleaseAndTestSuiteHygieneTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/CiReleaseAndTestSuiteHygieneTest.kt`  
**Verification Scenarios:**
1. Parses `app/build.gradle.kts` and asserts `buildTypes.release` does not configure `signingConfigs.getByName("debug")`, configures dynamic `versionCode`/`versionName`, and enforces signing validation for release builds.
2. Parses `.github/workflows/android.yml` and asserts presence of `concurrency:`, SHA-pinned `uses:` actions (40-hex SHA), mandatory `:app:testDebugUnitTest` and `:app:lintRelease` steps prior to release upload, `timeout-minutes`, absence of debug-signed fallback, and `apksigner verify` check rejecting `CN=Android Debug`.
3. Verifies `FocusModeTelemetryEngine` inside `runTest` with a failing intermediate assertion + `try/finally { engine.stop() }` terminates immediately without hanging `TestCoroutineScheduler`.
4. **Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.CiReleaseAndTestSuiteHygieneTest"` followed by full `./gradlew :app:testDebugUnitTest --console=plain`.
