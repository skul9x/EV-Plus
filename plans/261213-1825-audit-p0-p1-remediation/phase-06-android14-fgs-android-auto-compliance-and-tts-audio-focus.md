# Phase 06: Android 14 FGS, Android Auto Compliance & TTS Audio Focus

Status: ✅ Completed  
Dependencies: Phase 01, Phase 05

## Objective
Resolve `F-03`, `F-12`, and `F-13`: eliminate all Android 14 (`targetSdk = 34`) Foreground Service crashes (`SecurityException` fallback and `ForegroundServiceDidNotStartInTimeException`), fix Android Auto API-level violations, background disconnect stop failures, zombie services, and Android 10–14 Background Activity Launch (BAL) notification blocks, and repair `FocusModeTtsManager` / `FocusModeVoiceAlertPolicy` thread-safety, audio focus compliance, ducking release, and 20s alert spam.

## Scope
1. **Android 14 Foreground Service Crash Fixes (`F-03`, `F-12`)**:
   - In `FocusModeForegroundService.startForegroundCompat()`: on API 29+, catch `SecurityException` when calling `startForeground(..., FOREGROUND_SERVICE_TYPE_LOCATION)` and explicitly fall back to `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` (only call 2-arg `startForeground(id, notification)` on API < 29).
   - Ensure `ACTION_REROUTE` (`CarFocusModeBridge.rerouteFocusMode()` uses `startForegroundService()`) and invalid/malformed `ACTION_START` paths call `startForegroundCompat()` *before* handling reroute or calling `stopFocusMode()`.
   - Replace `context.startService(stopIntent)` with `context.stopService(Intent(context, FocusModeForegroundService::class.java))` in both `FocusModeForegroundService.stop(context)` and `EvPlusCarSession.stopFocusModeService()` so disconnecting Android Auto from background works cleanly on API 26–34 without `IllegalStateException`.
   - Fix `FocusModeForegroundService.setAudioMuted(context, isMuted)`: only dispatch `ACTION_SET_MUTED` if `_currentEngine.value != null` (preferences already persist the toggle via `FocusModePreferences`), and if `ACTION_SET_MUTED` arrives in `onStartCommand` when `engine == null`, stop self and return `START_NOT_STICKY` instead of spawning a permanent zombie `START_STICKY` service.
2. **Android Auto Compliance & Notification BAL Fixes (`F-12`)**:
   - Guard `@RequiresCarApi(4)` `setFlags(Action.FLAG_PRIMARY)` in `StationDetailCarScreen.kt:45` with `if (effectiveCarApiLevel >= 4)` while keeping `minCarApiLevel = 1` in `AndroidManifest.xml`.
   - Create a lightweight translucent `FocusModeRerouteTrampolineActivity` (declared `exported="false"` in `AndroidManifest.xml`) and update `FocusModeNotificationHelper.kt` "Đổi trạm" action to use `PendingIntent.getActivity(...)` with Android 14+ `ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()`, resolving Android 10–14 BAL blocks when `SYSTEM_ALERT_WINDOW` is denied.
   - Update `FocusModeNotificationHelper.kt`: use monochrome `R.drawable.ic_car_notification` instead of `R.mipmap.ic_launcher`, and create a dedicated `IMPORTANCE_HIGH` channel (`evcs_focus_alert_channel`) for fallback reroute/full alerts (while keeping ongoing tracker channel low importance).
   - Update `CarStationFormatter.kt`: use `Distance.UNIT_METERS` (`(km * 1000).roundToInt().toDouble()`) when `km < 1.0` and `Distance.UNIT_KILOMETERS_P1` when `km >= 1.0` so head units never truncate `< 1 km` distances to `0 km`.
   - Update `MainCarScreen.kt`: filter out `(0.0, 0.0)` stations before creating `Place` markers in `buildItemList()`, and add `.addOnCanceledListener` to `client.lastLocation` in `resolveUserLocation()`.
3. **TTS Thread-Safety, Audio Focus & Anti-Spam (`F-13`)**:
   - Refactor `FocusModeVoiceAlertPolicy.kt`: replace global mutable `enum FocusVoiceAlert` (`customText` field) with an immutable `data class FocusVoiceAlertEvent(val type: FocusVoiceAlertType, val text: String)` (preserving type enums `SLOT_FULL`, `SLOT_AVAILABLE`, `PROXIMITY_2KM`, `ALTERNATIVE_FOUND`); gate `ALTERNATIVE_FOUND` with a one-shot `(targetStationId, recommendedStationId)` tracker so the driver is alerted once per full-station/recommendation pair rather than every 20s infinitely; call `voiceAlertPolicy?.reset(...)` inside `FocusModeTelemetryEngine.updateTargetStation()`.
   - Harden `FocusModeTtsManager.kt`:
     - Guard all mutable state (`textToSpeech`, `isTtsInitialized`, `isShutdown`, `isMuted`, `isDuckFocusHeld`, `activeUtteranceCount`, `watchdogJob`, `pendingSpeechQueue`) under a dedicated `ttsLock` (`@Volatile` + `synchronized(ttsLock)`).
     - Cancel internal `CoroutineScope` in `shutdown()` (when owned by the manager) and ignore `onInit` / `onStart` binder callbacks if `isShutdown == true`.
     - Set `textToSpeech.setAudioAttributes(navGuidanceAttributes)` (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`, `CONTENT_TYPE_SPEECH`) to match `AudioFocusRequest`.
     - Check `requestDuckAudioFocus()` return value inside `speakInternal()`: if `false` (e.g., active phone call or denied focus), abort `tts.speak()` and do not set `isDuckFocusHeld = true`.
     - Implement `OnAudioFocusChangeListener` to call `stop()` and abandon focus on `AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT`.
     - Override `UtteranceProgressListener.onStop(utteranceId: String?, interrupted: Boolean)` to decrement `activeUtteranceCount` and abandon duck focus immediately when `QUEUE_FLUSH` or `stop()` interrupts speech.
     - Compute watchdog timeout dynamically (`maxOf(12_000L, text.length * 100L)`) so 150-char Vietnamese recommendations never unduck mid-sentence at 6s.
4. **Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/focus/Android14FgsCarAndTtsComplianceTest.kt`.

## Requirements
### Functional
- [ ] `FocusModeForegroundService.startForegroundCompat()` falls back explicitly to `FOREGROUND_SERVICE_TYPE_DATA_SYNC` on `SecurityException`, and every `ACTION_REROUTE` / invalid `ACTION_START` invocation satisfies the `startForegroundService()` contract.
- [ ] `FocusModeForegroundService.stop()` and `EvPlusCarSession.stopFocusModeService()` use `stopService()`, and `setAudioMuted()` never leaves a zombie `START_STICKY` service running when Focus Mode is inactive.
- [ ] Notification "Đổi trạm" uses `PendingIntent.getActivity(...)` with Android 14 BAL opt-in (`ActivityOptions`) and `ic_car_notification`.
- [ ] `StationDetailCarScreen` omits `Action.FLAG_PRIMARY` when `carAppApiLevel < 4`, `CarStationFormatter` uses `UNIT_METERS` (< 1 km) and `UNIT_KILOMETERS_P1` (>= 1 km), and `MainCarScreen` excludes `(0.0, 0.0)` markers from `PlaceListMapTemplate`.
- [ ] `FocusModeTtsManager` checks `requestDuckAudioFocus()` before speaking, halts on `AUDIOFOCUS_LOSS`, releases duck focus in `onStop()`, prevents post-shutdown resurrection, and uses >= 12s scaled watchdog.
- [ ] `FocusModeVoiceAlertPolicy` emits immutable alert payloads and suppresses repeated `ALTERNATIVE_FOUND` announcements for the same `(targetStationId, recommendedStationId)` pair.

### Non-Functional
- [ ] **Driver Safety:** Audio focus respects ongoing phone calls and Android Auto navigation prompts; driver is never spammed every 20s with identical reroute alerts.
- [ ] **Backward Compatibility:** Existing `FocusModeVoiceAlert*` and `CarScreens*` test APIs remain clean or are updated cleanly alongside Phase 01 conventions.

## How to Implement
1. **Harden `FocusModeForegroundService.kt` & `FocusModeNotificationHelper.kt` + Add `FocusModeRerouteTrampolineActivity.kt`**:
   - In `startForegroundCompat()`:
     ```kotlin
     if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
         val hasLocationPerm = LocationService(applicationContext).hasLocationPermission()
         val primaryType = if (hasLocationPerm) {
             ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
         } else {
             ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
         }
         try {
             startForeground(notificationId, notification, primaryType)
         } catch (se: SecurityException) {
             if (primaryType != ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) {
                 try {
                     startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                 } catch (_: Exception) {}
             }
         }
     } else {
         startForeground(notificationId, notification)
     }
     ```
   - Call `startForegroundCompat(NOTIFICATION_ID, FocusModeNotificationHelper.buildNotification(applicationContext, ...))` before handling `ACTION_REROUTE` or stopping on invalid `ACTION_START`.
   - In `stop(context)`: call `context.stopService(Intent(context, FocusModeForegroundService::class.java))`. In `EvPlusCarSession.stopFocusModeService()`: invoke `context.stopService(Intent(context, FocusModeForegroundService::class.java))` (preserving `testServiceStopper` test hook).
   - In `setAudioMuted(context, isMuted)`: return early if `_currentEngine.value == null`; in `onStartCommand` `ACTION_SET_MUTED`, if `engine == null`, call `stopSelf()` and return `START_NOT_STICKY`.
   - Create `FocusModeRerouteTrampolineActivity` (`exported="false"`, `excludeFromRecents="true"`, `NoDisplay` / translucent) that forwards `EXTRA_NEW_STATION_JSON` to `FocusModeForegroundService` (with `ACTION_REROUTE`) + launches `MapNavigator.navigate(...)` from valid foreground Activity context and calls `finish()`. Update `FocusModeNotificationHelper.kt` to build `PendingIntent.getActivity(...)` with Android 14+ `ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED`, `R.drawable.ic_car_notification`, and a high-importance fallback alert channel.
2. **Fix Android Auto (`StationDetailCarScreen.kt`, `CarStationFormatter.kt`, `MainCarScreen.kt`)**:
   - `StationDetailCarScreen.kt:42-46`: apply `.setFlags(Action.FLAG_PRIMARY)` only when `effectiveCarApiLevel >= 4`.
   - `CarStationFormatter.kt:74-83`:
     ```kotlin
     val distance = if (km < 1.0) {
         Distance.create((km * 1000.0).coerceAtLeast(1.0), Distance.UNIT_METERS)
     } else {
         Distance.create(km, Distance.UNIT_KILOMETERS_P1)
     }
     ```
   - `MainCarScreen.kt`: skip stations where `station.latitude == 0.0 && station.longitude == 0.0` (or `isNaN()`) before creating `Place` markers in `buildItemList()`; add `.addOnCanceledListener { resumeOnce(null) }` in `resolveUserLocation()`.
3. **Fix `FocusModeVoiceAlertPolicy.kt`, `FocusModeTelemetryEngine.kt` & `FocusModeTtsManager.kt`**:
   - Replace mutable `customText` on `FocusVoiceAlert` enum with immutable `FocusVoiceAlertEvent(val type: FocusVoiceAlertType, val text: String)` (or immutable `FocusVoiceAlert` data wrapper returned by `withText()`, preserving `enum FocusVoiceAlertType` constants).
   - In `FocusModeVoiceAlertPolicy`: track `lastAnnouncedAlternativePair: Pair<String, String>?` so `evaluateAlternativeStation(targetStationId, rec)` returns `null` if already announced for the same `(targetStationId, rec.station.id)`, resetting on `reset()` or target station change.
   - In `FocusModeTelemetryEngine.updateTargetStation()`: call `voiceAlertPolicy?.reset(...)`.
   - In `FocusModeTtsManager`:
     - Synchronize `onInit`, `speak`, `speakInternal`, `stop`, `shutdown`, and `UtteranceProgressListener` callbacks (`onStart`, `onDone`, `onError`, `onStop`) under `ttsLock` with `@Volatile private var isShutdown = false`.
     - Cancel internal `CoroutineScope` in `shutdown()`.
     - Call `tts.setAudioAttributes(navAudioAttributes)` on initialization.
     - Only set `isDuckFocusHeld = true` when `audioManager.requestAudioFocus(...) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED`; if `requestDuckAudioFocus()` returns `false`, skip `tts.speak()`.
     - Handle `AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT` in `OnAudioFocusChangeListener` by calling `stop()`.
     - Override `onStop(utteranceId: String?, interrupted: Boolean)` in `UtteranceProgressListener` to run `handleUtteranceCompleted(utteranceId)`.
     - Use `val timeoutMs = maxOf(12_000L, text.length * 100L)` for the duck-release watchdog.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/focus/FocusModeForegroundService.kt` — Android 14 `DATA_SYNC` fallback, `ACTION_REROUTE`/error `startForeground`, `stopService()`, zombie `ACTION_SET_MUTED` fix.
- `app/src/main/java/com/evcs/favorites/focus/FocusModeRerouteTrampolineActivity.kt` — Translucent trampoline Activity for Android 10–14 BAL-safe notification reroute.
- `app/src/main/AndroidManifest.xml` — Register `FocusModeRerouteTrampolineActivity` (`exported="false"`).
- `app/src/main/java/com/evcs/favorites/focus/FocusModeNotificationHelper.kt` — `PendingIntent.getActivity` with `ActivityOptions` BAL opt-in, `ic_car_notification`, high-importance fallback alert channel.
- `app/src/main/java/com/evcs/favorites/car/EvPlusCarSession.kt` — Use `context.stopService(...)` in `stopFocusModeService()`.
- `app/src/main/java/com/evcs/favorites/car/StationDetailCarScreen.kt` — Guard `Action.FLAG_PRIMARY` with `effectiveCarApiLevel >= 4`.
- `app/src/main/java/com/evcs/favorites/car/CarStationFormatter.kt` — `UNIT_METERS` (< 1 km) & `UNIT_KILOMETERS_P1` (>= 1 km).
- `app/src/main/java/com/evcs/favorites/car/MainCarScreen.kt` — Skip `(0.0, 0.0)` `Place` markers and add `addOnCanceledListener`.
- `app/src/main/java/com/evcs/favorites/focus/FocusModeVoiceAlertPolicy.kt` & `FocusModeTelemetryEngine.kt` — Immutable alert object, `(target, alt)` deduplication, reset on reroute.
- `app/src/main/java/com/evcs/favorites/focus/FocusModeTtsManager.kt` — Thread-safe `ttsLock`, `Navigation` `AudioAttributes`, checked `requestDuckAudioFocus()`, `AUDIOFOCUS_LOSS` handling, `onStop()` override, scaled watchdog, scope cancellation.
- `app/src/test/java/com/evcs/favorites/focus/Android14FgsCarAndTtsComplianceTest.kt` — Single comprehensive test file.

## Dependencies
- Phase 01, Phase 05.

## Constraints
- Preserve `EvPlusCarSession.testServiceStopper` / `testServiceSpecStopper` test hooks so existing automotive session tests remain compatible.
- `FocusModeRerouteTrampolineActivity` must be `android:exported="false"` so external apps cannot abuse it.

## Acceptance Criteria
- [x] `FocusModeForegroundService` source/contract satisfies `startForegroundCompat` `DATA_SYNC` fallback, `ACTION_REROUTE` promotion, `stopService()`, and non-zombie `ACTION_SET_MUTED`.
- [x] `StationDetailCarScreen` builds valid `PaneTemplate` at both `carAppApiLevel = 1` (no `FLAG_PRIMARY`) and `carAppApiLevel = 7` (`FLAG_PRIMARY` + `Header`).
- [x] `CarStationFormatter` uses `Distance.UNIT_METERS` for `0.85 km` (`850.0`) and `Distance.UNIT_KILOMETERS_P1` for `2.4 km`.
- [x] `MainCarScreen` omits `(0.0, 0.0)` stations from `PlaceListMapTemplate` places.
- [x] `FocusModeTtsManager` aborts speech when audio focus is denied, stops on `AUDIOFOCUS_LOSS`, releases duck focus on `onStop()`, and ignores callbacks after `shutdown()`.
- [x] `FocusModeVoiceAlertPolicy` speaks `ALTERNATIVE_FOUND` once per `(targetStationId, recommendedStationId)` and resets on `updateTargetStation()`.
- [x] `Android14FgsCarAndTtsComplianceTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/focus/Android14FgsCarAndTtsComplianceTest.kt`  
**Verification Scenarios:**
1. Car App Testing (`androidx.car.app.testing.TestCarContext`) at `carAppApiLevel = 1` and `carAppApiLevel = 7` verifying `StationDetailCarScreen` omits `FLAG_PRIMARY` on level 1 and includes it on level 4+/7, `CarStationFormatter` emits `UNIT_METERS` for `0.85 km` and `UNIT_KILOMETERS_P1` for `2.4 km`, and `MainCarScreen` excludes `(0.0, 0.0)` stations from map `Place` items.
2. `FocusModeTtsManager`: simulated audio-focus denial (`AUDIOFOCUS_REQUEST_FAILED`) prevents `speak()` and leaves `isDuckFocusHeld == false`; `AUDIOFOCUS_LOSS` stops active speech; `onStop()` decrements `activeUtteranceCount` and abandons duck focus; `onInit` firing after `shutdown()` does not resurrect TTS or flush queue; scaled watchdog duration >= 12s for 150-char text.
3. `FocusModeVoiceAlertPolicy` + `FocusModeTelemetryEngine`: repeated polls with full station and same alternative station emit `ALTERNATIVE_FOUND` exactly once; switching target station resets policy; alert text objects remain immutable across concurrent events.
4. Contract assertions verifying `FocusModeForegroundService.stop()`/`EvPlusCarSession` use `stopService()`, `startForegroundCompat()` contains `FOREGROUND_SERVICE_TYPE_DATA_SYNC` fallback inside `SecurityException` catch, `ACTION_REROUTE` calls `startForegroundCompat`, `FocusModeNotificationHelper` uses `PendingIntent.getActivity`, and `FocusModeRerouteTrampolineActivity` is declared `exported="false"`.
5. **Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.focus.Android14FgsCarAndTtsComplianceTest"` followed by full `./gradlew :app:testDebugUnitTest :app:lintRelease`.
