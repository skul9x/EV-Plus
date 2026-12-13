# 💡 BRIEF: Phục Hồi Ảnh Trạm Sạc (Tier 1) & Sửa Toàn Diện Lỗi Info Tab Yêu Thích

**Ngày tạo:** 2026-12-13  
**Brainstorm cùng:** skul9x  
**Trạng thái:** ✅ Đã chốt kiến trúc & phạm vi (Sẵn sàng sang `/plan`)

**Quyết định đã chốt:**
1. **Kiến trúc xác thực:** Giữ vững **Zero-Login / Local-First** — không bắt buộc đăng nhập ở bất kỳ bước nào trong quá trình sử dụng thông thường; Google Sign-In là tùy chọn (chỉ dùng để đồng bộ Cloud Firestore đa thiết bị); tuyệt đối không dùng tài khoản VinFast.
2. **Phạm vi MVP (Phương án B):** Tập trung 100% vào **Tier 1 Station Photo Pipeline** + **sửa triệt để toàn bộ 7 lỗi Info tab Yêu thích** + định nghĩa sẵn interface mở rộng `StationPhotoProvider`. Đẩy **Google Places Photos (BYOK)** và **Ảnh cộng đồng (Firebase Storage)** sang **Phase 2**.

---

## 1. VẤN ĐỀ CẦN GIẢI QUYẾT

### 1.1. Kết quả phân tích `VinFast_src` (Sự thật kỹ thuật)
- App VinFast lấy danh sách ảnh (`RemoteChargingStationsStatus.images: List<ImageInfo(url, thumbnail)>`) trực tiếp từ 2 API nội bộ trên `https://mobile.connected-car.vinfast.vn/` trong `ChargingApiClient.java`:
  - `POST /ccarcharging/api/v1/stations/search`
  - `POST /ccarcharging/api/v1/stations/location-info`
- Không có bất kỳ URL template S3/CDN cố định nào theo `stationId` (không có `cpo-prod-s3` trong APK). URL ảnh được backend trả về động nên Glide tải ảnh trực tiếp không cần `Authorization` header (`LoadingImageToken(url, accessToken = null)` trong `ChargingStationImagesView.java`).
- HERE SDK (`AsSearchChargingStationManager.java`, `MapLocation.java`) **không** dùng để lấy ảnh trạm sạc, chỉ dùng lấy tọa độ, địa chỉ và `SupplierReference("vinfast")`.
- **Kết luận khả thi:** Không thể gọi trực tiếp 2 API ảnh của VinFast từ EV-Plus vì bị khóa 2 lớp:
  1. `TokenInterceptor`: OAuth JWT tài khoản VinFast (Auth0 → trao đổi sang CCP Bearer token).
  2. `ExchangeTokenInterceptor`: Chữ ký mật mã `X-HASH` (`SHA256withRSA` từ khóa RSA trong AndroidKeyStore gắn thiết bị khi trao đổi token).

### 1.2. 4 lỗi gốc rễ làm mất / không hiện ảnh ở EV-Plus
1. **Lỗi DI bị bỏ sót (`photoResolver = null`):** Cả [FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L68-L73) và [NearbyViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt#L92-L97) khởi tạo `StationDetailCoordinator` mà không truyền `photoResolver`. [StationDetailCoordinator.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt#L33-L41) tự tạo `EvcsStationNameResolver()` rỗng (`apiClient = null`), không dùng chung singleton từ [AppContainer.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/di/AppContainer.kt#L67-L69), khiến cache ảnh từ search và bước gọi search API luôn bị bỏ qua.
2. **HTML fallback thiếu slug chuẩn & cookie phiên:** `extractPhotosFromHtml()` trong [EvcsStationNameResolver.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt#L572-L610) dựng cứng URL `/tram-sac-vinfast-{id}.html` thay vì dùng `StationUrlBuilder.buildStationDetailUrl(station)` và chưa đính kèm cookie phiên (`SessionManager`). Khi fallback sang HERE ([HereEvModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt#L436-L437)), `HereModelMapper` luôn trả `images = emptyList(), image = null`.
3. **Mất ảnh do ghi đè state:** [StationDetailCoordinator.updateStation](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt#L148-L164) thay thế nguyên `station = updatedStation`. Nếu `photoJob` đã resolve xong ảnh trước khi routing/telemetry sync gọi `updateStation()` với object chưa có ảnh, danh sách `images` bị xóa sạch.
4. **Thiếu trạng thái loading & error/retry riêng cho ảnh:** [NativeStationDetailSheet.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt#L1408-L1413) gắn `StationPhotoPlaceholder` vào `uiState.isLoadingTelemetry || uiState.isRefreshing` khiến placeholder biến mất sớm ở trạm AC/HERE (`isNonVinFastOrAc == true`), đồng thời `StationPhotoCarousel` chưa có `error`/`fallback`/nút Retry cho Coil.

### 1.3. 7 lỗi gốc rễ Info trong Tab "Yêu thích" (`Favorites`)
1. **Bug #1 — Stale-Snapshot Race Condition giữa Routing & Telemetry ([FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L498-L529)):** `executeRoutingPipeline()` map trên tham số `stations` cũ (trước khi `enrichFavoritesWithTelemetry()` xong) rồi ghi đè `_uiState`, xóa sạch toàn bộ dữ liệu cổng trống live vừa cập nhật.
2. **Bug #2 — Thiếu HERE EV API Fallback cho Favorites ([EvcsRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt#L440-L450), [FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L797)):** `enrichFavoritesFromClusterSearch()` gọi thẳng `apiClient.searchStations()` không qua Circuit Breaker / HERE fallback như `searchNearbyVinFast()`. `enrichFavoritesWithTelemetry()` cũng chỉ gọi `evcs.vn` và im lặng thất bại khi gặp WAF 403, trạm HERE (`here_...`), hoặc trạm AC.
3. **Bug #3 — Sai lệch số tổng vs chip công suất & `depotStatus` cũ ([FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L827-L866)):** `updateStationWithTelemetry()` bỏ rơi các mức công suất kW mới phát sinh trong `portStatuses` nếu `station.powers` cũ chưa có mức đó, trong khi `totalAvailablePlugs`/`totalPlugs` lại cộng toàn bộ `portStatuses` → badge tổng lệch với chip công suất. Đồng thời không cập nhật lại `depotStatus` (`Normal` / `Occupied`).
4. **Bug #4 — Ghi đè mất info & bỏ rơi sự kiện trong collector `repository.favoritesState` ([FavoritesViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt#L174-L250)):** Thoát sớm khi `_uiState` còn `Loading`, chỉ giữ `drivingMetrics`/`distanceKm` nên ghi đè mất dữ liệu đã enrich (`powers`, `totalAvailablePlugs`, `images`), và quên gọi `enrichFavoritesWithTelemetry()` khi có `hasNewStations`.
5. **Bug #5 — Mất dữ liệu Firestore & lệch đơn vị thời gian ([FirestoreFavoritesDataSource.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesDataSource.kt#L214-L339), [FirestoreFavoritesRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesRepository.kt#L211), [HereEvModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt#L438)):** `toFirestoreMap()` thiếu `is_public`; `syncOnLogin()` merge all-or-nothing (`l` hoặc `c`) thay vì field-level merge; `HereModelMapper` gán `addedAt = System.currentTimeMillis()` (ms) lệch 1000x với giây (`/ 1000L`) của Firestore và ghi `summary = "Trống x/y cổng..."` (tĩnh) thay vì `"24/7"`; `needsEnrichment` trong `EvcsRepository.getFavorites()` thiếu kiểm tra `name == id`, `address.isBlank()`, `depotStatus == "Unknown"`, `images.isEmpty()`, và TTL.
6. **Bug #6 — Thiếu trigger làm mới ở Portrait & check stale sai ở Landscape ([FavoritesScreen.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/screens/FavoritesScreen.kt#L110), [FavoritesLandscapeScreen.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/screens/landscape/FavoritesLandscapeScreen.kt#L100-L104)):** Portrait không hề gọi `onEnrichFavorites`; Landscape chỉ check `!hasLiveTelemetry` (`totalPlugs <= 0`) nên trạm lưu từ hôm qua không bao giờ tự làm mới số cổng trống.
7. **Bug #7 — Thiếu truyền `isSyncing` & Pull-to-Refresh kết thúc sớm ([MainActivity.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/MainActivity.kt#L343-L379), [EvcsRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt#L343-L361)):** `MainActivity` không truyền `isSyncing` từ `firestoreFavoritesRepository.isSyncing` xuống `FavoritesScreen`; `refreshFavorites()` trả cache ngay và bắn background enrichment không chờ, làm spinner tắt ngay với info cũ.

---

## 2. LUỒNG HOẠT ĐỘNG ĐÃ CHỐT (ZERO-LOGIN / LOCAL-FIRST FLOW)

```mermaid
flowchart TD
    A["Mở app EV-Plus (0ms, Zero-Login)"] --> B["Lấy GPS (Multi-tier fallback)"]
    B --> C["Tab Quanh đây (Nearby)"]
    B --> F["Tab Yêu thích (Favorites)"]

    C --> C1["Tìm trạm: EVCS API ──(403/429/5xx)──▶ HERE EV API"]
    C1 --> C2["Lọc DC/AC + Tính ETA (Google BYOK / OSRM / Haversine)"]
    C2 --> D["Mở Chi tiết trạm (Sheet / Landscape Right Pane)"]

    D --> D1["Hiện khung info 0ms (tên, địa chỉ, cổng tĩnh)"]
    D --> D2["Telemetry nền: EVCS ──(403/AC/HERE)──▶ HERE EV API"]
    D --> D3["Ảnh nền Tier 1 (cờ isLoadingPhotos riêng):<br/>Cache → EVCS Search / HTML CDN (canonical URL + cookie)"]
    D2 --> D4["Merge atomic vào state (luôn bảo toàn images)"]
    D3 --> D4

    D4 --> E["Bấm Yêu thích ❤️"]
    E --> E1["Lưu ngay vào Local Storage (0ms) đủ info & ảnh"]
    E1 -->|"Nếu đã Google Sign-In (tùy chọn)"| E2["Sync ngầm lên Cloud Firestore (field-level merge)"]

    F --> F1["Hiện ngay danh sách từ Local Cache (0ms)"]
    F1 -->|"Nếu đã Google Sign-In"| F2["Sync Cloud ↔ Local (hiển thị isSyncing thật)"]
    F1 --> F3["Tự động enrich khi mở tab theo TTL (60–90s)<br/>hoặc Pull-to-Refresh (chờ enrich hoàn tất)"]
    F3 --> F4["Cluster search & Telemetry: EVCS ──(403/HERE/AC)──▶ HERE EV API"]
    F4 --> F5["Merge atomic theo stationId:<br/>Routing ETA + Cổng trống đủ kW + depotStatus + Ảnh"]
```

---

## 3. KẾT QUẢ RESEARCH ONLINE & BEST PRACTICES KỸ THUẬT (2025–2026)

### 3.1. Kotlin Coroutines & `StateFlow` Concurrency (Chống Stale-Snapshot Race Condition)
1. **Atomic CAS Updates với `MutableStateFlow.update { current -> ... }`:**
   - Tuyệt đối tránh `_state.value = _state.value.copy(...)` khi nhiều coroutine cùng làm giàu dữ liệu (Routing, Telemetry, Photo). Dùng `.update { current -> ... }` để đọc và commit trên `current` mới nhất qua Compare-And-Swap, merge theo từng `stationId` trực tiếp vào `current.stations` thay vì ghi đè bằng bản chụp danh sách cũ.
2. **Giữ lambda `.update { }` thuần khiết:**
   - Do CAS có thể chạy lại lambda nếu có tranh chấp giữa các thread, bên trong `.update { }` chỉ thực hiện biến đổi dữ liệu thuần túy, không gọi I/O, logging nặng, hay side-effects.
3. **Structured Concurrency & `Mutex` cho giao dịch nhiều bước:**
   - Dùng `supervisorScope` + `withTimeout` cho pipeline đa tầng để 1 nhánh lỗi không làm sập nhánh khác; dùng coroutine `Mutex` cho critical section nhiều bước như đồng bộ Local ↔ Firestore.

### 3.2. Multi-Tier API Fallback & Adaptive Circuit Breaker
1. **Phân tầng ưu tiên thống nhất:**
   - Áp dụng đồng nhất thứ tự: **RAM Cache → Local Persistence → Primary API (EVCS với timeout chặt) → Secondary Fallback (HERE EV API) → Stale Cache**.
2. **Circuit Breaker (`CLOSED` / `OPEN` / `HALF_OPEN`) dùng chung:**
   - Cả Nearby và Favorites chia sẻ trạng thái Circuit Breaker trên `EvcsRepository` để không lặp lại request thừa vào `evcs.vn` khi Cloudflare WAF 403/429 đang mở cooldown.

### 3.3. Firestore Offline-First Field-Level Merge & Lazy Schema Migration
1. **Field-Level Reconciliation + `SetOptions.merge()`:**
   - Tránh ghi đè toàn bộ object một phía (destructive overwrite); hợp nhất từng trường (`name`, `address`, `latitude`/`longitude`, `powers`, `images`, `isPublic`, `workingTimeDescription`, `depotStatus`) để bảo toàn dữ liệu giàu nhất từ cả Local và Cloud.
2. **Lazy Client-Side Schema Migration:**
   - Chuẩn hóa dữ liệu cũ ngay lúc đọc (ví dụ nếu `added_at > 10_000_000_000L` do lưu bằng milliseconds từ HERE mapper cũ → tự chia `1000L` về Unix seconds; tự phục hồi `is_public` mặc định `true`; bỏ qua `summary` tĩnh lỗi thời dạng `"Trống x/y cổng"`), sau đó ghi ngược bất đồng bộ một cách an toàn.

### 3.4. Coil Image Loading trong Jetpack Compose
1. **Single App-Wide `ImageLoader`:**
   - Giữ 1 `ImageLoaderFactory` duy nhất tại [EvPlusApplication.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/EvPlusApplication.kt), chia sẻ OkHttp connection pool với `.cache(null)` trên OkHttp builder để Coil quản lý disk cache (50MB) độc lập, không double-caching.
2. **Đủ 3 trạng thái `placeholder` / `error` / `fallback` + Retry:**
   - Dùng `SubcomposeAsyncImage` (hoặc `AsyncImage` + state handling) để hiển thị khung chờ khi `Loading`, fallback gọn khi URL rỗng, và nút **Thử lại** (`painter.restart()`) khi tải ảnh lỗi (rất cần thiết trên mạng 4G xe hơi).
3. **Cache Key đồng nhất & Tối ưu RAM:**
   - Gán `memoryCacheKey` (`"station_${station.id}_$index"`) và `placeholderMemoryCacheKey` đồng nhất giữa `StationPhotoCarousel` và `StationPhotoViewerModal` để chuyển cảnh phóng to mượt 0ms từ RAM; giữ `allowRgb565(true)` cho thumbnail carousel và tách riêng `isLoadingPhotos` khỏi `isLoadingTelemetry`.

---

## 4. PHẠM VI TRIỂN KHAI ĐÃ CHỐT (PHƯƠNG ÁN B)

### 🚀 MVP (Triển khai ngay trong `/plan` tiếp theo):
- [ ] **Module A — Data & Firestore Reconciliation:**
  - Chuẩn hóa `HereModelMapper` (`addedAt` Unix seconds, `summary = "24/7"`).
  - Bổ sung `is_public` vào `toFirestoreMap()` & `parseFirestoreFavoritesDocument()`, kèm lazy migration timestamp cũ (`ms → s`).
  - Nâng cấp `FirestoreFavoritesRepository.syncOnLogin()` sang field-level merge.
- [ ] **Module B — Repository Resilience & HERE Fallback:**
  - Tích hợp Circuit Breaker + HERE EV API fallback vào `EvcsRepository.enrichFavoritesFromClusterSearch()`.
  - Mở rộng `needsEnrichment` và hỗ trợ `awaitEnrichment` để pull-to-refresh chờ dữ liệu thật.
- [ ] **Module C — ViewModel Concurrency & Live Telemetry Sync:**
  - Chuyển `FavoritesViewModel.executeRoutingPipeline()` sang atomic patch merge trực tiếp trên `currentState.stations`.
  - Sửa `updateStationWithTelemetry()` gộp đủ mọi mức công suất kW mới từ `portStatuses` và cập nhật lại `depotStatus`.
  - Thêm fallback HERE `fetchStationById()` + TTL freshness (60–90s) trong `enrichFavoritesWithTelemetry()`.
  - Sửa collector `repository.favoritesState` (không drop update khi đang `Loading`, bảo toàn info đã enrich, kích hoạt enrich cho trạm mới).
- [ ] **Module D — Tier 1 Photo Pipeline & Extensible Contract:**
  - Inject singleton `appContainer.evcsStationNameResolver` vào `FavoritesViewModel` & `NearbyViewModel` → `StationDetailCoordinator`.
  - Định nghĩa interface `StationPhotoProvider` (Tier 1 triển khai qua EVCS Search/HTML CDN, sẵn sàng cắm Tier 2 ở Phase 2).
  - Nâng cấp `EvcsStationNameResolver.extractPhotosFromHtml()` dùng `StationUrlBuilder.buildStationDetailUrl(station)` + cookie phiên; bảo vệ `images` trong `StationDetailCoordinator.updateStation()`.
  - Sync ngược ảnh đã resolve vào local cache / Firestore khi trạm nằm trong Favorites.
- [ ] **Module E — UI & UX Polish (Portrait & Landscape):**
  - Thêm `isLoadingPhotos: Boolean` vào `StationDetailUiState`, cập nhật logic hiển thị `StationPhotoPlaceholder`.
  - Nâng cấp `StationPhotoCarousel` & `StationPhotoViewerModal` (`SubcomposeAsyncImage`, placeholder/error/retry, `memoryCacheKey`).
  - Truyền `isSyncing` từ `MainActivity` xuống `FavoritesScreen` / `FavoritesLandscapeScreen`.
  - Kích hoạt TTL auto-enrich nhất quán khi mở tab Yêu thích ở cả Portrait và Landscape.
- [ ] **Module F — Automated Regression Tests:**
  - Unit & integration tests cho: Routing vs Telemetry race condition, HERE fallback trong Favorites, Firestore field-level merge + lazy migration, `StationDetailCoordinator` photo preservation + `isLoadingPhotos` + Tier 1 HTML slug/cookie resolution.

### 🎁 Phase 2 (Làm sau — đã chốt tách khỏi MVP):
- [ ] **Tier 2A — Google Places Photos API (New):** Dùng BYOK Google API Key sẵn có làm nguồn ảnh fallback khi EVCS không có ảnh / bị 403, kèm cache URL lâu dài.
- [ ] **Tier 2B — Ảnh cộng đồng EV-Plus (Firebase Storage + Firestore):** Xem ảnh công khai không cần login; chỉ yêu cầu Google Sign-In khi upload ảnh mới để chống spam.
- [ ] Hiển thị thêm `workingTimeDescription`, `isFreeParking`, và `StationRating` ngay trên `NativeStationDetailContent`.

### 💭 Backlog (Cân nhắc):
- [ ] Tích hợp OpenChargeMap / Wikimedia Commons làm nguồn ảnh công khai bổ trợ.
- [ ] Nâng cấp Coil 2.x lên Coil 3.x khi nâng Kotlin/Compose BOM toàn dự án.

---

## 5. ĐÁNH GIÁ ĐỘ PHỨC TẠP, RỦI RO & TIÊU CHÍ NGHIỆM THU

| Hạng mục | Độ phức tạp | Ghi chú |
|---|---|---|
| Module A + B (Data, Firestore merge, HERE fallback) | 🟡 Trung bình | Cần giữ tương thích ngược với dữ liệu JSON/Firestore cũ đang có trên máy user. |
| Module C (ViewModel Atomic Merge & Telemetry Sync) | 🟡 Trung bình | Trọng tâm diệt tận gốc race condition và đồng nhất TTL giữa Portrait/Landscape. |
| Module D + E (Tier 1 Photo + `StationPhotoProvider` + Coil UI) | 🟢 Dễ | Tái sử dụng trực tiếp `VinFastCdnUrlDecoder`, `StationPhotoCarousel`, `Lightbox`. |

### Tiêu chí nghiệm thu (Acceptance Criteria cho MVP):
1. **Zero-Login:** Mở app lần đầu chưa đăng nhập vẫn sử dụng đầy đủ Nearby, Chi tiết trạm, Ảnh Tier 1, và lưu/xem/cập nhật info Yêu thích cục bộ 0ms.
2. **Không mất info Yêu thích:** Chạy song song Routing và Telemetry enrichment không làm mất số cổng trống; tổng cổng khớp 100% với tổng các chip công suất; `depotStatus` phản ánh đúng trạng thái thực tế.
3. **Chống chịu Cloudflare 403:** Khi `evcs.vn` trả 403 hoặc trạm là `here_`/AC, tab Yêu thích tự fallback sang HERE EV API để lấy cổng trống & thông tin mới.
4. **Ảnh Tier 1 ổn định:** Ảnh trạm sạc tải được từ cache search hoặc canonical HTML URL + cookie; không bị xóa mất khi `updateStation()` chạy; có placeholder đúng lúc và nút Retry khi lỗi mạng.
5. **Kiểm thử:** Toàn bộ unit & integration tests mới và cũ chạy pass 100% trên JVM.

---

## 6. BƯỚC TIẾP THEO

→ Chạy `/plan` để lập kế hoạch triển khai chi tiết từng Phase kỹ thuật dựa trên `docs/BRIEF.md`.
