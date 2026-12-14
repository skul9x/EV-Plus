# Phase 03: Routing Settings UI Components & Automotive UX

Status: ✅ Completed  
Dependencies: Phase 01, Phase 02

## Objective
Build the Jetpack Compose Material 3 and Android Automotive OS / WCAG 2.5.7 compliant UI components and pure display-formatting helpers for the Routing Settings experience (`RoutingLiveStatusCard`, `RoutingModeAndFallbackCard`, `RoutingAdvancedConfigCard`, `RoutingStatusDisplayHelper`), using explicit `48dp–56dp` Up/Down priority controls, traffic-light glanceability, collapsible progressive disclosure for advanced credentials, lightweight `AppIcons` vectors, and single-scroll-safe layouts.

## Scope
1. **Lightweight Vector Icons (`app/src/main/java/com/evcs/favorites/ui/theme/AppIcons.kt`)**:
   - Add custom vector definitions using `buildIcon(...)` (zero `material-icons-extended` dependency):
     - `Route` (for `SettingsCategory.ROUTING` tile & card header)
     - `KeyboardArrowUp` and `KeyboardArrowDown` (for priority row Up/Down buttons)
     - `Visibility` and `VisibilityOff` (for Google API key masking toggle)
     - `Speed` (for latency / live status probe indicator)
2. **Pure Status & Display Formatting Helper (`RoutingStatusDisplayHelper` in `app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsComponents.kt`)**:
   - Define `enum class RoutingStatusTone { PRIMARY_OK, FALLBACK_ACTIVE, OFFLINE_OR_HAVERSINE, CALCULATING, IDLE, ERROR }`.
   - Define `@Immutable data class RoutingStatusBadgeModel(...)` holding `tone`, `headline`, `subtitle`, `latencyLabel`, `freshnessLabel`, and `diagnosticLines: List<String>`.
   - Implement `formatRelativeFreshness(updatedAtMs: Long, nowMs: Long): String` (`"Vừa xong"`, `"${sec} giây trước"`, `"${min} phút trước"`).
   - Implement `buildStatusModel(liveStatus: RoutingLiveStatus, nowMs: Long = System.currentTimeMillis()): RoutingStatusBadgeModel`.
   - Implement `modeDisplayLabel(mode: RoutingEngineMode): String` and `modeDescription(mode: RoutingEngineMode): String`.
3. **Stateless Compose Routing UI Cards (`app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsComponents.kt`)**:
   - **`RoutingLiveStatusCard(...)`**:
     - Traffic-light dot + badge (`EmeraldPrimary` for `PRIMARY_OK`, warm amber `#F59E0B` for `FALLBACK_ACTIVE`, slate/error for `OFFLINE_OR_HAVERSINE`/`ERROR`).
     - Includes a lightweight `LaunchedEffect(liveStatus)` 15-second freshness ticker (active only while `liveStatus is RoutingLiveStatus.Active` and no explicit `nowMs` override is supplied) so `"Vừa xong"` advances live to `"15 giây trước"`, `"1 phút trước"` while viewing Settings and stops cleanly on dispose.
     - Shows active engine name, mode label, latency (`320ms`), relative timestamp, fallback/skipped attempt explanations (`diagnosticLines`), and a full-width or prominent **`48dp+` "Kiểm tra kết nối ngay"** `OutlinedButton` with `CircularProgressIndicator` when `isProbing == true`.
   - **`RoutingModeAndFallbackCard(...)`**:
     - Material 3 `SingleChoiceSegmentedButtonRow` (under `@OptIn(ExperimentalMaterial3Api::class)`) switching between **"Tự động (Fallback)"** (`AUTO`) and **"Cố định 1 nguồn"** (`*_ONLY`), remembering `lastFixedMode` via `rememberSaveable` (default `HERE_ONLY`) so toggling `Fixed → Auto → Fixed` restores the previously chosen fixed engine.
     - When in fixed mode: shows a clean `Column` of 5 selectable radio/surface rows (`HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `GOOGLE_ONLY`, `HAVERSINE_ONLY`), each `heightIn(min = 56.dp)` with status hint (e.g., disabling/warning on `GOOGLE_ONLY` if `googleApiKey.isBlank()`).
     - When in `AUTO` mode: renders the 4 reorderable engine rows (`settings.fallbackOrder`) inside a regular `Column` (NO nested `LazyColumn` or `verticalScroll`) with rank badge `1..4`, title/subtitle, contextual chip (`"Chưa nhập API Key"` on `GOOGLE` when blank; `"Server riêng"` on `OSRM` when custom URL set), and two `IconButton`s (`KeyboardArrowUp`, `KeyboardArrowDown`) with `Modifier.size(48.dp)`, `enabled` bounds guards, and Vietnamese `contentDescription` (`"Đưa ${title} lên"`, `"Đưa ${title} xuống"`).
     - Pinned terminal row: **"5. Haversine — Đường chim bay offline (chốt cuối)"**.
     - `Switch` row (`heightIn(min = 56.dp)`) for `autoFallbackEnabled` ("Tự động chuyển nguồn dự phòng khi lỗi / timeout").
   - **`RoutingAdvancedConfigCard(...)`**:
     - Collapsed by default (`rememberSaveable { mutableStateOf(false) }`), expanding smoothly via `AnimatedVisibility(visible = expanded, enter = expandVertically(), exit = shrinkVertically())`.
     - Syncs local text field buffers (`googleKeyInput`, `customOsrmInput`) via `LaunchedEffect(settings.googleApiKey)` and `LaunchedEffect(settings.customOsrmServerUrl)` so external updates (especially **"Đặt lại mặc định"**) immediately clear or refresh on-screen inputs.
     - **Google Routes API Key (BYOK):** `OutlinedTextField` masked with `PasswordVisualTransformation()` + `Visibility`/`VisibilityOff` toggle, **"Lưu"** & **"Kiểm tra khóa"** buttons (`heightIn(min = 48.dp)`), inline validation status banner, and **"Xóa"** button when non-empty.
     - **Custom OSRM Server URL:** `OutlinedTextField` with inline `RoutingSettings.validateCustomOsrmUrl` error display, **"Áp dụng URL"** & **"Dùng mặc định"** buttons (`heightIn(min = 48.dp)`).
4. **Single Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/ui/components/RoutingSettingsComponentsContractTest.kt`.

## Requirements
### Functional
- [x] `RoutingStatusDisplayHelper.buildStatusModel` produces distinct `RoutingStatusTone` values for primary active (`PRIMARY_OK`), fallback active (`FALLBACK_ACTIVE`), Haversine (`OFFLINE_OR_HAVERSINE`), calculating (`CALCULATING`), idle (`IDLE`), and failed (`ERROR`).
- [x] Reorder rows emit `onMoveEngine(engine, -1)` / `onMoveEngine(engine, +1)` with `index == 0` Up disabled and `index == lastIndex` Down disabled.
- [x] Fixed mode switcher remembers/selects a concrete `*_ONLY` mode (`HERE_ONLY` default when switching from `AUTO` to fixed) and switching back sets `RoutingEngineMode.AUTO`.
- [x] Google API key input masks text by default (`PasswordVisualTransformation`), never logs key text, and surfaces validation success/failure from `onValidateGoogleApiKey`.
- [x] Custom OSRM URL input rejects malformed URLs inline without saving invalid values.

### Non-Functional
- [x] **Automotive Ergonomics & WCAG 2.5.7:** Up/Down buttons are `>= 48.dp`, selectable rows/switches are `>= 56.dp`, and all icon buttons declare explicit Vietnamese `contentDescription`.
- [x] **No Nested Scroll Crash:** `RoutingSettingsComponents.kt` contains zero `LazyColumn` and zero `verticalScroll` modifiers so it embeds safely inside `SettingsScreenPortrait` and `SettingsScreenLandscape`.
- [x] **Theme Consistency:** Uses `DarkCardBackground`, `EmeraldPrimary`, `EmeraldContainerDark`, `RoundedCornerShape(16.dp)`, matching `StartupOrientationCard` and `FocusModeVoiceAlertCard`.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/ui/theme/AppIcons.kt`**:
   - Add `Route`, `KeyboardArrowUp`, `KeyboardArrowDown`, `Visibility`, `VisibilityOff`, and `Speed` using `buildIcon(...) { ... }`.
2. **Create `app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsComponents.kt`**:
   - Place `RoutingStatusTone`, `RoutingStatusBadgeModel`, and `RoutingStatusDisplayHelper` at the top as pure Kotlin (zero Android Context dependency) so unit tests exercise all state formatting directly on the JVM.
   - Implement `RoutingLiveStatusCard`:
     - Accepts `nowMs: Long? = null`; when `nowMs == null`, runs `LaunchedEffect(liveStatus)` with a 15-second `delay(15_000L)` loop while `liveStatus is RoutingLiveStatus.Active` to refresh `currentTimeMs` cleanly.
     - Uses `remember(liveStatus, effectiveNowMs) { RoutingStatusDisplayHelper.buildStatusModel(liveStatus, effectiveNowMs) }` so recompositions stay isolated.
     - Displays a colored `Box(size = 10.dp, CircleShape)` traffic-light dot, headline, subtitle, latency pill, diagnostic attempt bullets (`attempt.engine` + `attempt.outcome` summary), and `OutlinedButton(onClick = onProbeClick, enabled = !isProbing, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp))`.
   - Implement `RoutingModeAndFallbackCard`:
     - Header icon (`AppIcons.Route`) + title `"Chế độ & Thứ tự tính quãng đường"`.
     - Track `var lastFixedMode by rememberSaveable { mutableStateOf(if (settings.preferredEngine != RoutingEngineMode.AUTO) settings.preferredEngine else RoutingEngineMode.HERE_ONLY) }`, updated whenever `settings.preferredEngine != RoutingEngineMode.AUTO`.
     - `SingleChoiceSegmentedButtonRow` with 2 `SegmentedButton`s (`Tự động`, `Cố định 1 nguồn`).
     - `AUTO` branch: `Column` over `RoutingSettings.normalizeFallbackOrder(settings.fallbackOrder).forEachIndexed { index, engine -> RoutingPriorityRow(...) }` + pinned Haversine row.
     - Fixed branch: `Column` of 5 `Surface(onClick = ...)` rows for `HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `GOOGLE_ONLY`, `HAVERSINE_ONLY`.
     - Bottom `Row` with `Switch` for `autoFallbackEnabled` (`heightIn(min = 56.dp)`).
   - Implement `RoutingAdvancedConfigCard`:
     - Header clickable `Surface` (`heightIn(min = 56.dp)`) with `AppIcons.Key`, title `"Cấu hình nâng cao"`, subtitle `"Google API Key (BYOK) & Server OSRM riêng"`, and `AppIcons.ExpandLess` / `AppIcons.ExpandMore`.
     - `LaunchedEffect(settings.googleApiKey) { googleKeyInput = settings.googleApiKey }` and `LaunchedEffect(settings.customOsrmServerUrl) { customOsrmInput = settings.customOsrmServerUrl.orEmpty() }`.
     - `AnimatedVisibility(visible = expanded, enter = expandVertically(), exit = shrinkVertically())` containing:
       - Google key `OutlinedTextField` + `PasswordVisualTransformation` / `VisualTransformation.None` + Save/Validate/Clear buttons (`rememberCoroutineScope()` for `onValidateGoogleApiKey`, `isValidating` guard against spam).
       - Custom OSRM URL `OutlinedTextField` + `validateCustomOsrmUrl` error `Text` + Apply/Reset buttons.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/ui/theme/AppIcons.kt` — Add `Route`, `KeyboardArrowUp`, `KeyboardArrowDown`, `Visibility`, `VisibilityOff`, `Speed` vector icons.
- `app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsComponents.kt` — Create `RoutingStatusDisplayHelper`, `RoutingLiveStatusCard`, `RoutingModeAndFallbackCard`, and `RoutingAdvancedConfigCard`.
- `app/src/test/java/com/evcs/favorites/ui/components/RoutingSettingsComponentsContractTest.kt` — Create single comprehensive verification test.

## Dependencies
- Phase 01 (`RoutingSettings`, `RoutingEngineMetadata`, `validateCustomOsrmUrl`, `moveEngine`).
- Phase 02 (`RoutingLiveStatus`, `RoutingEngineAttempt`, `RoutingAttemptOutcome`).

## Constraints
- Do NOT add third-party drag-and-drop or `material-icons-extended` dependencies to `app/build.gradle.kts`.
- Do NOT put `LazyColumn` or `.verticalScroll(...)` inside `RoutingSettingsComponents.kt`.
- Do NOT render `DebugLogViewerCard` inside `RoutingSettingsComponents.kt`.

## Acceptance Criteria
- [x] All 6 new icons in `AppIcons` instantiate cleanly with `24.dp` bounds.
- [x] `RoutingStatusDisplayHelper` handles all `RoutingLiveStatus` states and formats relative freshness + skipped-engine summaries cleanly.
- [x] Up/Down buttons enforce `>= 48.dp` size, `contentDescription` labels, and boundary `enabled` flags.
- [x] `RoutingSettingsComponentsContractTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/ui/components/RoutingSettingsComponentsContractTest.kt`  
**Verification Scenarios:**
1. `RoutingStatusDisplayHelper.buildStatusModel` across all 6 states: `Idle`, `Calculating`, `Active` primary (`HERE`, `isFallback = false` -> `PRIMARY_OK`), `Active` fallback (`HERE FAILED → VALHALLA SUCCESS`, `isFallback = true` -> `FALLBACK_ACTIVE`), `Active` Haversine (`OFFLINE_OR_HAVERSINE`), and `Failed` (`ERROR`).
2. `RoutingStatusDisplayHelper.formatRelativeFreshness` boundary checks (`0s`, `4s` -> `"Vừa xong"`, `35s` -> `"35 giây trước"`, `125s` -> `"2 phút trước"`).
3. `RoutingModeAndFallbackCard` logic simulation verifying `moveEngine` up/down boundaries, `modeDisplayLabel`, and missing Google key / custom OSRM badge conditions.
4. Source-level UI & A11y contract checks on `RoutingSettingsComponents.kt` asserting `48.dp` Up/Down touch targets, `56.dp` row touch targets, `contentDescription`, `SingleChoiceSegmentedButtonRow`, `AnimatedVisibility`, `PasswordVisualTransformation`, and zero `LazyColumn`/`verticalScroll` inside cards.
5. `AppIcons` vector instantiation test for `Route`, `KeyboardArrowUp`, `KeyboardArrowDown`, `Visibility`, `VisibilityOff`, and `Speed`.  
**Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.ui.components.RoutingSettingsComponentsContractTest"`
