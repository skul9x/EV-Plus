# 💡 BRIEF: Khắc Phục Toàn Diện 4 Lỗi P0_CRITICAL & 10 Lỗi P1_HIGH (Security, Stability, Telemetry, Android Auto & CI/CD)

**Ngày tạo:** 2026-12-13  
**Brainstorm cùng:** skul9x  
**Phạm vi lựa chọn:** Toàn bộ **4 `P0_CRITICAL` (`F-01`–`F-04`)** và **10 `P1_HIGH` (`F-05`–`F-14`)** từ [bugs.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/bugs.md)  
**Mục tiêu phát hành:** Chuyển trạng thái dự án từ **NO-GO (`49/100`)** → **GO** cho production release, dựa trên các chuẩn thực hành Android/Kotlin/Security/Firebase/Android Auto mới nhất (2025–2026).

---

## 1. VẤN ĐỀ CẦN GIẢI QUYẾT

Từ kết quả technical audit toàn dự án ([bugs.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/bugs.md)), 14 lỗi nghiêm trọng nhất (`F-01` → `F-14`) tập trung thành **5 trụ cột kỹ thuật** đang chặn phát hành:

### 1.1. Trụ cột 1 — Release Engineering, CI/CD & Test Suite (`F-02`, `F-04`)
- **CI/CD & Signing (`F-02`):**
  - [app/build.gradle.kts](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/build.gradle.kts#L26-L34) đặt `signingConfig = signingConfigs.getByName("debug")` cho `release` và hardcode `versionCode = 1`, `versionName = "1.0.0"` (`L16-L17`).
  - [.github/workflows/android.yml](file:///home/skul9x/Desktop/Code/EV-Plus-main/.github/workflows/android.yml#L94-L143) tự động phát hành GitHub Release công khai khi push lên `main` với **0 bước test/lint**, fallback sang **ký debug** (`CN=Android Debug`, đã kiểm chứng thực tế bằng `apksigner verify` trên `app-release.apk`) khi thiếu keystore secret, không truyền `versionCode`/`versionName` vào Gradle, thiếu `concurrency:` chống race tag, và chưa pin third-party actions theo commit SHA.
- **Test Suite hỏng & treo (`F-04`):**
  - Trái với badge `724/724 Passed (100%)` trong [README.md](file:///home/skul9x/Desktop/Code/EV-Plus-main/README.md#L12), chạy thực tế `./gradlew :app:testDebugUnitTest --console=plain` ghi nhận **66 test `FAILED`** qua 26+ class trước khi **treo vô hạn** trong `FocusModeTelemetryEngine.pollOnce` ([FocusModeTelemetryEngineTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/focus/FocusModeTelemetryEngineTest.kt#L351-L398)) vì `engine.stop()` không nằm trong `try/finally` hay `backgroundScope`.
  - Toàn repo có **0 instrumentation test (`androidTest`)**.

### 1.2. Trụ cột 2 — Bảo Mật Secret, Lưu Trữ Mã Hóa, Mạng & Firebase (`F-01`, `F-05`, `F-06`, `F-08`, `F-09`)
- **Hardcoded Secrets & Unredacted Debug Logs (`F-01`):**
  - Secret ký HMAC EVCS ([EvcsHmacSigner.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/crypto/EvcsHmacSigner.kt#L16-L17)), API key VinFast HERE ([HereEvApiClient.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/network/here/HereEvApiClient.kt#L43)), và credentials HERE OAuth ([HereOAuthManager.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/network/here/HereOAuthManager.kt#L60-L61) chứa placeholder `"vinfast-here-secret"` khiến mọi request HERE tốn thêm 1 vòng HTTP OAuth thất bại trước khi fallback `?apiKey=`) đang hardcode trong APK.
  - [DebugLoggingInterceptor.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/logging/DebugLoggingInterceptor.kt#L36-L112) & [AppDebugLogger.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/logging/AppDebugLogger.kt#L53-L55) ghi nguyên URL (`?apiKey=`, `?t=`), body snippet (`csrf`, `otp`, `email`, tọa độ GPS) ra Logcat/clipboard khi bật debug. [RoutingSettingsModal.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsModal.kt#L300) không guard `DebugLogViewerCard` theo `BuildConfig.DEBUG`.
- **Rò rỉ Favorites giữa các tài khoản (`F-05`):**
  - [MainActivity.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/MainActivity.kt#L374-L380) gọi thẳng `authService?.signOut(act)` ở Profile Header thay vì `viewModel.logout()`, và [FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L783-L802) không xóa `evcs_offline_favorites_snapshot`. Khi User B đăng nhập trên cùng thiết bị/xe, `FirestoreFavoritesRepository.syncOnLogin(..., MERGE)` tự động gộp và đẩy toàn bộ trạm của User A lên Firestore của User B.
- **Lưu trữ Key & Session kém an toàn (`F-06`):**
  - [RoutingPreferencesManager.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/routing/RoutingPreferencesManager.kt#L44-L48) lưu `googleApiKey` (gắn billing) bằng `PlainSharedPrefsStorage` dạng plaintext XML (`evcs_routing_prefs.xml`).
  - [SessionManager.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/auth/SessionManager.kt#L40-L62) (`EncryptedSharedPrefsStorage`) dùng `androidx.security:security-crypto:1.1.0-alpha06` đã deprecated và **tự động hạ cấp im lặng về plaintext** `evcs_session_prefs.xml` nếu Keystore lỗi — vừa lộ cookie `evcs`/`PHPSESSID`/`__Host-tp`/`csrf`, vừa tạo split-brain mất phiên ở lần mở sau.
- **Rò rỉ Redirect, Fake 200 OK & Bypass Allowlist CDN (`F-08`):**
  - [EvcsApiClient.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/api/EvcsApiClient.kt#L56) bật `followRedirects(true)` trong khi gắn tay `Cookie` và `x-t` ([EvcsTelemetryDataSource.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt#L115-L122)) — OkHttp chỉ strip `Authorization` khi redirect cross-origin, làm lộ `Cookie`/`x-t` sang host đích. `saveFavorites()` (`EvcsApiClient.kt:323-336`) cũng không check HTTP 429 hay JSON response, coi trang HTML login HTTP 200 là `Result.success(true)`.
  - [EvPlusApplication.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/EvPlusApplication.kt#L56) gắn `EvcsMediaRefererInterceptor` bằng `.addInterceptor(...)` thay vì `.addNetworkInterceptor(...)`, khiến `Referer` có thể rò rỉ nếu `media.evcs.vn` redirect cross-origin.
  - [VinFastCdnUrlDecoder.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/util/VinFastCdnUrlDecoder.kt#L84-L112) bỏ qua `isAllowedDirectCdnUrl()` với URL giải mã từ Base64 và chạy `URLDecoder.decode()` lên toàn bộ S3 URL (biến dấu `+` thành khoảng trắng, làm hỏng URL/chữ ký S3).
- **Firestore Security Rules lỏng & thiếu App Check (`F-09`):**
  - [firestore.rules](file:///home/skul9x/Desktop/Code/EV-Plus-main/firestore.rules#L1-L8) cho phép cả tài khoản Anonymous (`signInAnonymously()`) ghi dữ liệu không kiểm tra schema, key allowlist, hay giới hạn số lượng/dung lượng (tối đa 1 MiB); chưa tích hợp Firebase App Check.

### 1.3. Trụ cột 3 — Độ Tin Cậy Dữ Liệu Local-First & Telemetry (`F-07`, `F-11`)
- **Lỗi đồng bộ Firestore (`F-07`):**
  - [FirestoreFavoritesRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesRepository.kt#L183-L399) **bỏ qua toàn bộ `Result.failure`** ở cả 7 điểm gọi ghi cloud. Không có deletion tombstone nên xóa trạm khi offline bị phục hồi lại khi `syncOnLogin` chạy `MERGE` ($L \cup C$).
  - `addFavoriteStation`/`removeFavoriteStation` đọc `_favoritesState.value` trước khi `init` đọc xong disk cache, có thể ghi đè mất toàn bộ danh sách đã lưu. `updateEnrichedStations()` thực hiện N lệnh ghi Firestore tuần tự trong `stateMutex.withLock`. `mergeStationFields()` dùng `&&` cho `isPublic`/`isFreeParking` khiến boolean kẹt vĩnh viễn ở `false`.
- **Telemetry & Trạng Thái Trạm Sai Sự Thật (`F-11`):**
  - [StationTelemetryParser.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt#L87-L99) mặc định `busyKw = emptyMap()`, bỏ qua `partial`, `maintPorts`, `depotMaint` và gán `busyCount = 0` → biến phản hồi lỗi/rỗng/`partial:true`/bảo trì thành **100% cổng trống**.
  - [EvcsRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt#L150-L158) (`parseConnectorsToPowers`) gán `availablePlugs = count` khi `/search` fail hoặc offline, bật nhầm `hasLiveTelemetry = true` thành `"trống 4/4"`.
  - [HereEvModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt#L169-L382) map toàn bộ trạm `OUT_OF_SERVICE` thành `"Occupied"`, bỏ qua `connectorStatuses.numberOfAvailable`, và tính nhầm `1000W` thành `1000 kW` DC.
  - [EvcsApiClient.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/api/EvcsApiClient.kt#L411-L418) coi JSON lỗi thiếu `"code"` (mặc định `0`) là thành công rỗng, không kích hoạt HERE fallback. [NearbyStationFilter.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/filter/NearbyStationFilter.kt#L180-L208) bỏ qua `includeFullStations` ở chế độ AC.

### 1.4. Trụ cột 4 — Android 14 Foreground Service, Android Auto & TTS (`F-03`, `F-12`, `F-13`)
- **Android 14 FGS Crash (`F-03`):**
  - [FocusModeForegroundService.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/FocusModeForegroundService.kt#L252-L300) không gọi `startForeground` trên `ACTION_REROUTE` (khi [CarFocusModeBridge.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/car/CarFocusModeBridge.kt#L95) gọi `startForegroundService`) và nhánh lỗi `ACTION_START`; `startForegroundCompat()` (`L507-L530`) khi bắt exception lại gọi 2-arg `startForeground` (dùng `MANIFEST` = `location|dataSync`) gây `SecurityException` lần 2 → crash `ForegroundServiceDidNotStartInTimeException`.
- **Android Auto & Zombie Service / BAL (`F-12`):**
  - [StationDetailCarScreen.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/car/StationDetailCarScreen.kt#L42-L46) gọi `@RequiresCarApi(4)` `Action.FLAG_PRIMARY` dù manifest khai báo `minCarApiLevel = 1`.
  - [EvPlusCarSession.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/car/EvPlusCarSession.kt#L49) & `FocusModeForegroundService.stop()` dùng `startService()` để dừng service (crash ngầm khi app ở background API 26+, làm rò rỉ polling GPS/mạng khi rút Android Auto). `setAudioMuted()` (`FocusModeForegroundService.kt:240-250`) khởi chạy zombie `START_STICKY` service dù Focus Mode đang tắt.
  - Notification "Đổi trạm" ([FocusModeNotificationHelper.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/FocusModeNotificationHelper.kt#L109-L115)) dùng `PendingIntent.getService()` → `startActivity()` nên bị Android 10–14 BAL chặn im lặng; channel `IMPORTANCE_LOW` chặn heads-up alert. [CarStationFormatter.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/car/CarStationFormatter.kt#L74-L83) luôn dùng `Distance.UNIT_KILOMETERS` làm mất `< 1 km`; [MainCarScreen.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/car/MainCarScreen.kt#L206-L210) vẽ cả tọa độ `(0.0, 0.0)` lên `PlaceListMapTemplate`.
- **TTS, Audio Focus & Alert Spam (`F-13`):**
  - [FocusModeTtsManager.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/FocusModeTtsManager.kt#L90-L246) bỏ qua giá trị trả về của `requestDuckAudioFocus()`, để rỗng `OnAudioFocusChangeListener` (nói đè lên cuộc gọi điện thoại & chỉ dẫn Android Auto), không set `AudioAttributes` lên `TextToSpeech`, thiếu `UtteranceProgressListener.onStop()`, watchdog 6s cắt ducking giữa câu tiếng Việt (~8–12s), và race condition giữa Binder/Main/Default threads.
  - [FocusModeVoiceAlertPolicy.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/FocusModeVoiceAlertPolicy.kt#L8-L24) dùng `enum` chứa biến mutable global `customText` và lặp lại câu gợi ý đổi trạm mỗi 20 giây vô hạn.

### 1.5. Trụ cột 5 — Location Fallback 3 Tầng & Concurrency / StateFlow (`F-10`, `F-14`)
- **Location Fallback (`F-10`):**
  - [LocationService.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/location/LocationService.kt#L144-L288) trả thẳng `null` khi `withTimeoutOrNull(8s)` hết giờ (không bao giờ chạy Tier 2 `lastLocation` và Tier 3 `LocationManager`); trên Android 12+ với quyền Coarse, `lm.getLastKnownLocation("gps")` ném `SecurityException` ra ngoài vòng `for`, bỏ qua luôn `"network"`/`"fused"`; không kiểm tra độ cũ (`elapsedRealtimeNanos`) và comparator `||` có thể lấy fix GPS cũ nhiều ngày đè fix Network mới; `startLocationUpdates()` thiếu đồng bộ làm rò rỉ callback GNSS.
- **Concurrency & StateFlow (`F-14`):**
  - 12+ khối `catch (e: Exception)` ([FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L400-L484), [MainCarScreen.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/car/MainCarScreen.kt#L88-L140), các network/auth client) nuốt `CancellationException` và đẩy `"Job was cancelled"` lên UI.
  - [NearbyViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt#L867-L1340) làm kẹt vĩnh viễn `isRoutingLoading = true` khi chuyển DC → AC trong lúc debounce hoặc khi routing lỗi; thực hiện I/O `SharedPreferences` đồng bộ trên Main thread.
  - [StationDetailCoordinator.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt#L252-L408) thiếu generation guard ở `loadStationDetails()` và `finally { isRefreshing = false }`, gây race ghi đè khi user đổi trạm nhanh.

---

## 2. KẾT QUẢ NGHIÊN CỨU BEST PRACTICES (2025–2026)

Tổng hợp các khuyến nghị chính thức mới nhất từ Android Developers, Kotlin Coroutines, OkHttp, Firebase và OWASP Mobile:

1. **Thay thế `EncryptedSharedPreferences` (`security-crypto` deprecated):**
   - `androidx.security:security-crypto` đã được Google đánh dấu deprecated (từ `1.1.0-alpha07+`) do hay gây StrictMode I/O trên Main thread và lỗi `AEADBadTagException` / hỏng keyset trên một số dòng máy OEM.
   - **Chuẩn khuyến nghị:** Tách lưu trữ bất đồng bộ bằng **Jetpack DataStore** kết hợp mã hóa payload/stream qua **Google Tink (`AndroidKeysetManager` + `Aead`/`StreamingAead` gắn Android Keystore)** (hoặc Keystore AES-GCM). Tuyệt đối **không silent fallback về plaintext**; khi Keystore/keyset hỏng, xóa file mã hóa cũ và yêu cầu đăng nhập lại.
2. **Android 14 (`targetSdk = 34`) Foreground Service & BAL (`PendingIntent`):**
   - Với FGS khai báo `location|dataSync`, phải gọi `startForeground()` ngay đầu `onStartCommand()` ở **mọi** nhánh `startForegroundService()` (kể cả nhánh lỗi hoặc `ACTION_REROUTE`). Khi gọi từ background bị từ chối `FOREGROUND_SERVICE_TYPE_LOCATION` (`SecurityException`), bắt `SecurityException` và fallback tường minh sang `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` (tránh gọi 2-arg `startForeground` vì nó dùng `MANIFEST` = `location|dataSync`). Không dùng `startService()` để tắt service từ background — dùng `context.stopService()`.
   - Với notification action cần mở Google Maps/Activity trên Android 14+ (API 34), dùng `PendingIntent.getActivity(...)` kèm `ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()`, hoặc điều hướng qua Car App Template trên Android Auto.
3. **OkHttp Cross-Origin Redirects, `CookieJar` & Network Interceptor:**
   - Không gắn tay `Cookie` hay secret token vào `Request.Builder` khi `followRedirects(true)`. Sử dụng OkHttp `CookieJar` (ví dụ `JavaNetCookieJar(CookieManager().apply { setCookiePolicy(CookiePolicy.ACCEPT_ORIGINAL_SERVER) })` hoặc host-scoped `CookieJar` khóa `__Host-tp` và `evcs` chặt theo `https://evcs.vn`).
   - Lưu ý phân biệt Application vs Network interceptor: với header dùng cho **1 host CDN cụ thể** (`EvcsMediaRefererInterceptor` cho `media.evcs.vn`), dùng `.addNetworkInterceptor(...)` kiểm tra `request.url.isHttps && host == "media.evcs.vn"` để header chỉ gắn ở đúng hop kết nối tới `media.evcs.vn` và không rò rỉ nếu redirect sang host thứ 3.
4. **TextToSpeech & AudioFocus (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`):**
   - Đồng bộ `AudioAttributes(USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, CONTENT_TYPE_SPEECH)` trên **cả** `AudioFocusRequest` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`, `setAcceptsDelayedFocusGain(true)`) **và** `TextToSpeech.setAudioAttributes()`.
   - Kiểm tra kết quả `requestAudioFocus(...) == AUDIOFOCUS_REQUEST_GRANTED` trước khi `tts.speak()`, dừng TTS ngay khi nhận `AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT` (cuộc gọi đến), và bắt buộc override `UtteranceProgressListener.onStop(utteranceId, interrupted)` để giải phóng audio focus khi utterance bị ngắt bởi `QUEUE_FLUSH` hoặc `stop()`.
5. **Firestore Security Rules & Offline-First Tombstones:**
   - Chặn tài khoản ẩn danh ghi dữ liệu cloud bằng `request.auth.token.firebase.sign_in_provider != 'anonymous'`; dùng `.keys().hasOnly([...])` và `.size() <= N` để chặn payload rác/bloat (Firestore Rules không có vòng lặp nên map động lớn cần giới hạn kích thước hoặc chuyển sang subcollection/Cloud Functions).
   - Đồng bộ offline-first xóa trạm phải dùng **Deletion Tombstones (`deletedAt` / `isDeleted`)** thay vì xóa không dấu vết trên client, tránh `MERGE` làm "sống lại" trạm đã xóa khi online lại.
6. **Location Fallback Android 12+ (`ACCESS_COARSE_LOCATION` & `elapsedRealtimeNanos`):**
   - Trên Android 12+, `getCurrentLocation(PRIORITY_HIGH_ACCURACY)` bị hệ thống throttle nếu user chỉ cấp Approximate (`ACCESS_COARSE_LOCATION`). Cần chọn `CurrentLocationRequest` với `PRIORITY_BALANCED_POWER_ACCURACY` khi `isCoarseOnly == true`.
   - Kiểm tra độ tươi vị trí bằng monotonic `SystemClock.elapsedRealtimeNanos()` (so với `location.elapsedRealtimeNanos`), tuyệt đối tránh lệ thuộc hoàn toàn `location.time` (dễ sai khi đồng hồ hệ thống đổi).
7. **Coroutines `runTest` Polling & GitHub Actions Release Hardening:**
   - Luôn `catch (e: CancellationException) { throw e }` trước `catch (e: Exception)` và dùng `ensureActive()`. Khi test coroutine lặp vô hạn bằng `kotlinx-coroutines-test`, luôn chạy trên `backgroundScope` (hoặc đảm bảo `try/finally { engine.stop() }`) để `runTest` không treo ở `advanceUntilIdle`.
   - CI/CD Android bắt buộc chạy `:app:testDebugUnitTest` + `:app:lintRelease` trước khi build APK release, cấp `versionCode` tăng dần tự động (ví dụ `GITHUB_RUN_NUMBER` hoặc từ tag), không fallback ký debug, có `concurrency:` và pin Actions bằng commit SHA.

---

## 3. GIẢI PHÁP ĐỀ XUẤT & CÁC QUYẾT ĐỊNH THIẾT KẾ CẦN CHỐT

### 3.1. Kiến trúc mục tiêu cho 5 Trụ cột
1. **CI/CD & Testing (`F-02`, `F-04`):** Gỡ debug signing khỏi `release`, bắt buộc signing props khi build release, tự động hóa `versionCode`/`versionName`, thêm gate test + lint + timeout vào `android.yml`; sửa `FocusModeTelemetryEngineTest` (`try/finally` / `backgroundScope`) và phục hồi toàn bộ 66 test fail.
2. **Security & Secrets (`F-01`, `F-05`, `F-06`, `F-08`, `F-09`):** Loại bỏ hardcode secret khỏi source, tắt HERE OAuth khi thiếu secret thật, redact mọi secret/PII trong `DebugLoggingInterceptor` + guard `BuildConfig.DEBUG` cho `DebugLogViewerCard`; gắn `cached_owner_uid` & dọn cache khi đổi tài khoản (`F-05`); mã hóa `googleApiKey` & session không có silent plaintext fallback (`F-06`); áp dụng host-scoped `CookieJar`, network-level `EvcsMediaRefererInterceptor`, check JSON/429 ở `saveFavorites`, enforce CDN allowlist trên Base64 URL ở `VinFastCdnUrlDecoder`; siết `firestore.rules` + kích hoạt App Check.
3. **Data Integrity & Telemetry (`F-07`, `F-11`):** Kiểm tra `Result.isFailure` trên mọi ghi Firestore, bổ sung deletion tombstones, hydrate từ disk trong `stateMutex` trước khi add/remove, gom batch write; tách bạch rõ `isLiveTelemetryAvailable` khỏi `0` cổng bận, xử lý `partial`/`maintPorts`/`OUT_OF_SERVICE`, và check `parsed.error` trong `searchStations()`.
4. **Android 14 FGS, Android Auto & TTS (`F-03`, `F-12`, `F-13`):** Chuẩn hóa `startForegroundCompat()` fallback `DATA_SYNC` và phủ `startForeground` cho `ACTION_REROUTE`/error path; guard `@RequiresCarApi(4)`, dùng `stopService()` khi dừng, bỏ zombie `ACTION_SET_MUTED`, sửa BAL notification reroute (`PendingIntent.getActivity` + `ActivityOptions`), lọc `(0.0, 0.0)` ở `MainCarScreen`, dùng `UNIT_METERS` + `UNIT_KILOMETERS_P1`; sửa toàn diện thread-safety, audio focus, `onStop()`, watchdog, và chống spam 20s ở TTS.
5. **Location & Concurrency (`F-10`, `F-14`):** Đưa Tier 2/3 `LocationService` ra sau `withTimeoutOrNull`, bắt `SecurityException` theo từng provider, kiểm tra `elapsedRealtimeNanos`, đồng bộ `startLocationUpdates`; rethrow `CancellationException` toàn repo, thêm `detailLoadGeneration` ở `StationDetailCoordinator`, sửa kẹt `isRoutingLoading` và chuyển SharedPreferences ở `NearbyViewModel` khỏi Main thread.

### 3.2. 3 Quyết định thiết kế cần bạn xác nhận trước khi chạy `/plan`
1. **Về `F-01` (Hardcoded EVCS HMAC & HERE Keys):**
   - **Phương án A (Chuẩn Production):** Đưa logic ký HMAC EVCS & HERE key lên một **Backend Proxy** (Cloudflare Worker / Firebase Functions), app chỉ gọi proxy bằng Firebase App Check / Auth token. *(An toàn tuyệt đối, không lộ secret trong APK, nhưng cần triển khai thêm service backend nhẹ).*
   - **Phương án B (Nhanh / Tạm thời):** Tách các key sang `local.properties` / GitHub Secrets rồi inject vào `BuildConfig` (không commit vào Git), đồng thời tắt HERE OAuth placeholder (`vinfast-here-secret`) và redact log. *(0 tốn hạ tầng mới, hết hardcode trong Git, nhưng key vẫn trích xuất được nếu decompile APK).*
2. **Về `F-06` (Thay thế `EncryptedSharedPreferences` deprecated):**
   - **Phương án A (Khuyến nghị Google 2025–2026):** Dùng **Jetpack DataStore + Google Tink (`com.google.crypto.tink:tink-android`)** gắn Android Keystore để lưu `SessionManager` & `googleApiKey` bất đồng bộ (tận dụng luôn `datastore-preferences` đang khai báo trong `app/build.gradle.kts`), không fallback plaintext.
   - **Phương án B (Không thêm thư viện):** Dùng **Jetpack DataStore + Android Keystore `AES/GCM/NoPadding`** tự quản lý IV/cipher, không thêm dependency `tink-android`.
3. **Về `F-12` (Android Auto `@RequiresCarApi(4)` trên `Action.FLAG_PRIMARY`):**
   - **Phương án A:** Giữ `minCarApiLevel = 1` trong `AndroidManifest.xml` và thêm guard `if (effectiveCarApiLevel >= 4) setFlags(Action.FLAG_PRIMARY)` trong `StationDetailCarScreen.kt`.
   - **Phương án B:** Nâng `minCarApiLevel = 4` trong `AndroidManifest.xml` (hỗ trợ đa số đầu Android Auto hiện tại, loại bỏ nhu cầu tương thích API 1–3).

---

## 4. PHẠM VI TRIỂN KHAI

### 🚀 MVP (Bắt buộc — 4 `P0_CRITICAL` + 10 `P1_HIGH`)
Chia làm 4 Wave thực thi tuần tự để đảm bảo vừa sửa vừa giữ test xanh:
- **Wave 1 — Stabilize Tests & CI/CD Gates (`F-04`, `F-02`):**
  - [ ] Sửa vòng lặp vô hạn trong `FocusModeTelemetryEngineTest` và khắc phục toàn bộ 66 unit test đang fail.
  - [ ] Loại bỏ debug signing khỏi `release`, tự động hóa `versionCode`/`versionName`, bắt buộc `:app:testDebugUnitTest` + `:app:lintRelease` trong `.github/workflows/android.yml`.
- **Wave 2 — Security, Secrets, Storage & Firebase (`F-01`, `F-05`, `F-06`, `F-08`, `F-09`):**
  - [ ] Xử lý hardcoded secrets & redact `DebugLoggingInterceptor` + guard `BuildConfig.DEBUG` (`F-01`).
  - [ ] Cách ly local favorites cache theo `uid` và chuẩn hóa `signOut` → `viewModel.logout()` (`F-05`).
  - [ ] Mã hóa `googleApiKey` & session storage theo chuẩn mới, bỏ silent plaintext downgrade (`F-06`).
  - [ ] Sửa cross-origin `Cookie`/`x-t`/`Referer` redirect leak, `saveFavorites` validation, và `VinFastCdnUrlDecoder` host allowlist + dấu `+` (`F-08`).
  - [ ] Siết `firestore.rules` (chặn anonymous write, validate schema/size) & cấu hình App Check (`F-09`).
- **Wave 3 — Data Sync, Location & Telemetry Truthfulness (`F-07`, `F-10`, `F-11`, `F-14`):**
  - [ ] Xử lý `Result.failure` Firestore, bổ sung deletion tombstones, sửa cold-start cache wipe & batch `updateEnrichedStations` (`F-07`).
  - [ ] Sửa `LocationService` timeout fallback Tier 2/3, Android 12+ coarse-only `SecurityException`, kiểm tra `elapsedRealtimeNanos`, đồng bộ `startLocationUpdates` (`F-10`).
  - [ ] Tách bạch `isLiveTelemetryAvailable` khỏi `0` busy trong `StationTelemetryParser` / `EvcsRepository` / `HereModelMapper` / `EvcsApiClient` (`F-11`).
  - [ ] Rethrow `CancellationException` toàn codebase, sửa `isRoutingLoading` stuck, thêm generation guard ở `StationDetailCoordinator`, chuẩn hóa `FavoritesViewModel` atomic CAS (`F-14`).
- **Wave 4 — Android 14 FGS, Android Auto & TTS (`F-03`, `F-12`, `F-13`):**
  - [ ] Sửa `FocusModeForegroundService` (`startForegroundCompat` fallback `DATA_SYNC`, `ACTION_REROUTE`, error `ACTION_START`, bỏ zombie `ACTION_SET_MUTED`) (`F-03`, `F-12`).
  - [ ] Sửa `EvPlusCarSession.stopFocusModeService()` dùng `stopService()`, guard `Action.FLAG_PRIMARY` / nâng `minCarApiLevel`, sửa BAL notification reroute, sửa `CarStationFormatter` & `MainCarScreen` (`F-12`).
  - [ ] Sửa `FocusModeTtsManager` audio focus + `onStop()` + thread-safety + watchdog và bỏ mutable global `enum` / spam 20s ở `FocusModeVoiceAlertPolicy` (`F-13`).

### 🎁 Phase 2 (Sau khi MVP xanh — `P2_MEDIUM`: `F-15` → `F-19`)
- [ ] Gia cố 5-tier routing cascade, bỏ reflection hỏng bởi R8, bound total cascade timeout (`F-15`).
- [ ] Thêm atomic Half-Open single-probe gating & `Semaphore(4)` cho circuit breaker (`F-16`).
- [ ] Tối ưu batch/async disk cache ở `StationNameDiskCache`, bound 5 cache ở `EvcsStationNameResolver`, sửa `StationUrlBuilder` `evse == null` (`F-17`).
- [ ] Đưa preferences/services vào `AppContainer` singleton, sửa Light Theme card contrast, pinch-to-zoom 1.0x, `FocusModeFloatingViewManager` overlay leak & `MarqueeTextView` (`F-18`).
- [ ] Đồng bộ Kotlin / `firebase-auth` metadata, sửa `SingleFlight` map poisoning, `RetryAfterParser` clamping, `EvcsTelemetryDataSource` JSON serialization (`F-19`).

### 💭 Backlog (`P3_LOW`: `F-20` + Device QA)
- [ ] Dọn repo (`datastore-preferences`, `baseline-prof.txt` trùng lặp, `original_app_data/`, code UI chết, `AndroidAutoContractValidator` về `src/test`, fail-closed `HostValidator`, đồng bộ 20kW DC threshold).
- [ ] Xây dựng bộ `androidTest` / UI test chạy trên emulator Android 14 (API 34) & Android Auto DHU để xác thực thực tế FGS, BAL, TTS ducking và Car templates.

---

## 5. ƯỚC TÍNH ĐỘ PHỨC TẠP & RỦI RO

| Trụ cột | Độ phức tạp | Rủi ro chính cần lưu ý |
|---|---|---|
| **Trụ cột 1 — CI/CD & Test Suite (`F-02`, `F-04`)** | 🟡 **Trung bình** | 66 test fail trải rộng nhiều module; cần phân biệt test kỳ vọng cũ (cần cập nhật) với bug code thật để không làm sai logic nghiệp vụ hiện tại. |
| **Trụ cột 2 — Security & Secrets (`F-01`, `F-05`, `F-06`, `F-08`, `F-09`)** | 🔴 **Khó** | Nếu chọn BFF Proxy cho `F-01` cần cấu hình hạ tầng riêng; migration storage sang Tink/DataStore (`F-06`) phải đọc chuyển tiếp token cũ an toàn để user không bị văng đăng nhập oan (trừ trường hợp keyset đã hỏng). |
| **Trụ cột 3 — Sync & Telemetry (`F-07`, `F-11`)** | 🟡 **Trung bình** | Thay đổi semantic `availablePlugs = 0` / `isLiveTelemetryAvailable = false` tác động tới `StationCard`, `NearbyStationFilter` và các test hiển thị UI đang giả định fallback trả cổng trống. |
| **Trụ cột 4 — Android 14 FGS, Auto & TTS (`F-03`, `F-12`, `F-13`)** | 🔴 **Khó** | Hành vi FGS background start, BAL `ActivityOptions` trên API 34, và audio ducking/Car audio bus cần kiểm chứng thực tế trên máy Android 14 / Android Auto DHU, không thể chỉ dựa vào JVM mock. |
| **Trụ cột 5 — Location & Concurrency (`F-10`, `F-14`)** | 🟡 **Trung bình** | Thêm `detailLoadGeneration` và `CancellationException` rethrow cần cẩn thận để không phá vỡ luồng `withTimeoutOrNull` và trạng thái retry ở UI. |

---

## 6. BƯỚC TIẾP THEO

→ Chạy `/plan` sau khi xác nhận 3 quyết định thiết kế ở mục **3.2** để lập kế hoạch triển khai chi tiết từng Wave (file cần sửa, thứ tự, và bộ test kiểm chứng cho từng lỗi).
