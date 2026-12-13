# 💡 BRIEF: Hiển Thị Tên Trạm Chuẩn EVCS (Progressive HTML + Disk Cache) & Nâng Cấp Routing Độ Chính Xác Cao (HERE Matrix v8 + Valhalla/OSRM)

**Ngày tạo:** 2026-12-13  
**Brainstorm cùng:** skul9x  
**Phạm vi lựa chọn:** Chốt cả 2 phần (**Progressive HTML Name + Persistent Disk Cache** & **HERE Matrix v8 + Valhalla/OSRM fallback**)  
**Nguồn kiểm chứng:** Trace runtime thực tế quanh `21.154042, 106.151743` ([LiveStationNameFlowDiagnosticTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/LiveStationNameFlowDiagnosticTest.kt)), HTTP request kiểm chứng `evcs.vn/*.html`, benchmark `OSRM vs Valhalla vs HERE Matrix v8`, và nghiên cứu best practices routing tại Việt Nam (2025–2026).

---

## 1. VẤN ĐỀ CẦN GIẢI QUYẾT

### 1.1. Thiếu tên trạm chuẩn `evcs.vn` trên luồng Nearby DC & Favorites khi rơi xuống HERE fallback
- **Quan sát thực tế từ trace runtime quanh `21.154042, 106.151743` (Quế Võ, Bắc Ninh):**
  1. `EvcsApiClient.searchStations(21.154042, 106.151743)` thất bại với `IOException: Search API request failed with HTTP 403` (Cloudflare WAF).
  2. [EvcsRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt#L1176-L1265) tự động fallback sang `executeHereFallback()` → gọi `HereEvApiClient.fetchNearbyStations()`.
  3. [HereEvModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt#L387-L399) nhận tên chung chung từ HERE (`"Trạm sạc VinFast"` / `"VinFast"`), ghép địa chỉ thành `"VinFast - <Địa chỉ>"` — ví dụ:
     - `C.BNI13294` → `"VinFast - Phố Đỉnh, Huyện Quế Võ, VNM"` *(thay vì **"Trạm sạc Phú Quý"**)*
     - `C.BNI0311` → `"VinFast - Huyện Quế Võ, VNM"` *(thay vì **"CTY TNHH CUNG CẤP THỰC PHẨM SẠCH MINH NGỌC - KĐT Tùng Bách"**)*
     - `C.BNI10877` → `"VinFast - Đường Trần Hưng Đạo, Huyện Quế Võ, VNM"` *(thay vì **"TƯ NHÂN TĂNG VIẾT TUYÊN"**)*
- **3 nguyên nhân gốc rễ trong code:**
  1. [NearbyViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt#L1069) mới chỉ gọi `EvcsStationNameResolver.resolveStationNamesBatch()` ở luồng lọc **AC**, chưa kích hoạt cho luồng **Nearby DC/mặc định** khi dùng HERE fallback.
  2. `EvcsStationNameResolver.isGenericStationName()` chưa nhận diện mẫu tên fallback ghép địa chỉ `"VinFast - <Địa chỉ>"` do `HereModelMapper` tạo ra, nên bỏ qua không enrich.
  3. `htmlTitleCache` trong [EvcsStationNameResolver.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt#L67) chỉ lưu trên RAM (TTL 60 phút), chưa có **Persistent Disk Cache** nên mở lại app phải tải lại.
- **Kiểm chứng thực tế:** Endpoint HTML chi tiết `GET https://evcs.vn/tram-sac-vinfast-{locationId.lowercase()}.html` vẫn trả về **HTTP 200 OK** (không bị 403), chứa tên chuẩn trong `<title>`, và [EvcsStationNameResolver.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt#L432-L552) đã có sẵn `resolveStationNameFromHtml()` đọc streaming ngắt ngay sau `</title>`.

### 1.2. Sai số quãng đường và ETA của public OSRM (`router.project-osrm.org`) tại Việt Nam
- **Benchmark thực tế tại `21.154042, 106.151743` trên 6 trạm Quế Võ:**

| Trạm | Chim bay | **OSRM (đang dùng)** | **Valhalla (FOSSGIS)** | **HERE Matrix v8 (key sẵn có)** |
|---|---:|---:|---:|---:|
| `C.BNI13294` (Phú Quý) | 0.708 km | 0.882 km (104s / 1.7m) | 0.884 km (139s / 2.3m) | **1.021 km (150s / 2.5m)** |
| `C.BNI0311` (Minh Ngọc) | 1.053 km | **2.326 km** (155s / 2.6m) ⚠️ | 1.648 km (230s / 3.8m) | **1.488 km (264s / 4.4m)** |
| `C.BNI12830` (Vũ Minh Duy) | 1.213 km | 1.573 km (119s / 2.0m) | 1.544 km (194s / 3.2m) | **1.547 km (228s / 3.8m)** |
| `C.BNI0324` (Sơn Quang Huy) | 2.017 km | 2.105 km (165s / 2.8m) | 2.117 km (265s / 4.4m) | **2.109 km (266s / 4.4m)** |
| `C.BNI0182` (Vạn Đạt) | 2.925 km | 3.084 km (198s / 3.3m) | 3.099 km (371s / 6.2m) | **3.125 km (390s / 6.5m)** |
| `C.BNI13760` (Đầm Sen QV3) | 3.776 km | 3.967 km (274s / 4.6m) | 3.976 km (472s / 7.9m) | **3.971 km (433s / 7.2m)** |

- **Kết luận từ benchmark:**
  - **Sai số quãng đường cục bộ:** Với `C.BNI0311` (KĐT Tùng Bách), OSRM đi vòng tới **2.326 km** trong khi đường ô tô thực tế của HERE Matrix v8 là **1.488 km** (lệch **+56%**, làm sai thứ hạng trạm gần nhất).
  - **ETA OSRM lạc quan hơn thực tế 40–60%:** Không có dữ liệu giao thông và tốc độ mặc định cao (ví dụ 3.97 km báo 4.6 phút thay vì ~7.2–7.9 phút thực tế).
  - **Default config hiện tại:** [RoutingModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/routing/RoutingModels.kt#L20-L25) đang đặt `preferredEngine: RoutingEngineMode = RoutingEngineMode.OSRM_ONLY`.

---

## 2. KẾT QUẢ NGHIÊN CỨU & BEST PRACTICES (2025–2026)

### 2.1. So sánh các Routing Engines tại Việt Nam
- **Google Routes API v2:** Độ chính xác & live traffic số 1 tại VN (dữ liệu telemetry dày đặc), nhưng tính phí theo request nên phù hợp làm **Tier 1 (BYOK)**.
- **HERE Matrix Routing v8 (`POST https://matrix.router.hereapi.com/v8/matrix?async=false`):** Độ chính xác đường ô tô rất cao, hỗ trợ live + historical traffic, 1 request tính luôn ma trận `1 origin × 10 destinations` (`travelTimes`, `distances`). Đã kiểm chứng trả **200 OK** với key HERE đang có sẵn trong app (`zero-config` cho user).
- **Valhalla (`POST https://valhalla1.openstreetmap.de/sources_to_targets`, `costing: "auto"`):** Xử lý mạng đường phân cấp và đường nội khu/nút giao tốt hơn OSRM (1.648 km vs 2.326 km ở `C.BNI0311`), ETA sát thực tế hơn, miễn phí không cần API key.
- **OSRM (`router.project-osrm.org`):** Rất nhanh nhưng phụ thuộc cứng vào dữ liệu OSM demo server và hay lệch đường nhỏ/ETA; phù hợp làm lớp fallback miễn phí sau Valhalla (hoặc khi user cấu hình `customOsrmServerUrl`).
- **Vietmap / Goong / TrackAsia:** Độ chính xác đường/biển báo/hẻm VN rất tốt nhưng yêu cầu key thương mại riêng — phù hợp cân nhắc ở Backlog.

### 2.2. Best Practices Kiến Trúc Android / Kotlin
- **Progressive Background Enrichment với CAS Atomic Merge:** Trả danh sách trạm từ HERE lên UI ngay (~300ms), chạy `resolveStationNamesBatch` bất đồng bộ với concurrency giới hạn (`Semaphore(4)`), cập nhật tên vào `StateFlow` qua `.update { ... }` theo dạng patch thuần (không ghi đè `drivingMetrics`, `portStatuses`, hay thao tác favorite đang diễn ra).
- **Persistent Disk Cache với TTL + Bounded Eviction:** Lưu ánh xạ `stationId -> (name, updatedAtMs)` xuống `PlainSharedPrefsStorage`/JSON có TTL (14 ngày) và giới hạn số entry (ví dụ 500–1000 trạm, LRU/oldest eviction), tách biệt interface key-value để test JVM không phụ thuộc Android `Context`.
- **Multi-Tier Cascading Coordinator với Timeout chặt chẽ & Backward Compatibility:** Mỗi tier có `callTimeout` riêng (3.5s), bọc trong tổng timeout điều phối (`AUTO_ARBITRATION_TIMEOUT_MS`), luôn rethrow `CancellationException`, giữ nguyên tương thích deserialization cho `RoutingSettings`, `DrivingMetrics`, và `RoutingEngineType` cũ.

---

## 3. GIẢI PHÁP ĐỀ XUẤT & KIẾN TRÚC MỤC TIÊU

### 3.1. Trụ cột 1 — Progressive EVCS HTML Name Enrichment + Persistent Disk Cache
1. **Nhận diện chính xác trạm cần làm giàu tên (`needsEvcsNameEnrichment`):**
   - Bổ sung helper xác định một `Station` đang mang tên generic hoặc tên ghép địa chỉ từ `HereModelMapper` (ví dụ `EvcsStationNameResolver.isGenericStationName(name)` hoặc tên khớp mẫu `formatFallbackAddress(address)` / bắt đầu bằng `"VinFast - "` và trùng địa chỉ).
2. **Persistent Disk Cache (`StationNameDiskCache`):**
   - Lưu cache bền vững `locationId (lowercase) -> { name, cachedAtMs }` qua `PlainSharedPrefsStorage` (hoặc abstraction tương tự `KeyValueStorage` cho JVM test).
   - TTL mặc định **14 ngày**, giới hạn dung lượng (ví dụ tối đa **1.000 trạm**).
   - Nạp cache ngay khi khởi tạo `EvcsStationNameResolver` / gọi `resolveStationSync` để trạm đã từng đi qua hiện tên chuẩn `evcs.vn` trong **0ms**.
3. **Progressive HTML Name Enrichment cho Nearby DC/mặc định:**
   - Trong [NearbyViewModel.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/NearbyViewModel.kt), sau khi `searchNearbyVinFast` (HERE fallback) + lọc + chọn Top 10 trạm hiển thị:
     - Bước 1 (0ms): Áp dụng `StationNameDiskCache` đồng bộ trước khi vẽ UI.
     - Bước 2 (Background job có `Job` tracking & hủy khi search mới/đổi filter): Chỉ gọi `resolveStationNamesBatch` (giới hạn `Semaphore(4)`, timeout 1.8s/trạm, tổng batch 5s) cho những trạm trong Top 10 vẫn còn tên fallback.
     - Cập nhật từng/nhóm trạm đã enrich vào `uiState.stations` bằng `StateFlow.update` (CAS patch chỉ cập nhật `name`, giữ nguyên `drivingMetrics` và các field khác).

### 3.2. Trụ cột 2 — Nâng Cấp Pipeline Routing 4+1 Tier (`MultiTierRoutingCoordinator`)
- **Các client mới trong `com.evcs.favorites.data.routing`:**
  1. **`HereMatrixRoutingClient`:** Gọi `POST https://matrix.router.hereapi.com/v8/matrix?async=false` với xác thực từ `HereOAuthManager` (Bearer token) hoặc fallback `apiKey` (`HereEvApiClient.VINFAST_EXTRACTED_API_KEY`), gửi `origins`, `destinations`, `regionDefinition: { "type": "autoCircle" }`, `matrixAttributes: ["travelTimes", "distances"]`. Nhận về `distanceMeters` & `durationSeconds` chính xác cho toàn bộ Top 10 trạm trong **1 HTTP call**.
  2. **`ValhallaRoutingClient`:** Gọi `POST https://valhalla1.openstreetmap.de/sources_to_targets` với `costing = "auto"`, quy đổi `distance` (km → meters) và `time` (seconds) sang `DrivingMetrics`.
- **Cập nhật Model & Điều phối (`RoutingModels.kt`, `DrivingMetrics.kt`, `MultiTierRoutingCoordinator.kt`):**
  - Mở rộng `RoutingEngineType`: `GOOGLE`, `HERE`, `VALHALLA`, `OSRM`, `HAVERSINE`.
  - Mở rộng `RoutingEngineMode`: `AUTO`, `GOOGLE_ONLY`, `HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `HAVERSINE_ONLY`.
  - Đổi mặc định `RoutingSettings.preferredEngine` thành `RoutingEngineMode.AUTO` (giữ `ignoreUnknownKeys = true` & fallback an toàn khi đọc preferences cũ).
  - **Chuỗi điều phối chế độ `AUTO`:**
    1. **Tier 1:** `GoogleRoutesClient` *(chỉ chạy khi `googleApiKey.isNotBlank()`)*
    2. **Tier 2 (Mới — Mặc định):** `HereMatrixRoutingClient` *(live traffic + đường ô tô chính xác)*
    3. **Tier 3 (Fallback miễn phí):** `ValhallaRoutingClient`
    4. **Tier 4 (Fallback miễn phí dự phòng):** `OsrmRoutingClient` *(ưu tiên dùng nếu user cấu hình `customOsrmServerUrl`)*
    5. **Tier 5 (Offline 0ms):** `Haversine`
  - Giữ nguyên cơ chế **Cache 60s / dịch chuyển 50m** trong `MultiTierRoutingCoordinator`.

---

## 4. ĐỐI TƯỢNG SỬ DỤNG & GIÁ TRỊ CỐT LÕI

- **Primary:** Chủ xe điện VinFast dùng app EV-Plus trên màn hình ô tô (Carlinkit TBox / Android Head Unit) và điện thoại khi `evcs.vn` bị Cloudflare 403.
- **Giá trị mang lại:**
  - Nhìn phát nhận ra ngay đúng tên trạm quen thuộc (`Trạm sạc Phú Quý`, `KĐT Tùng Bách`, `Đầm Sen Quế Võ 3`...) thay vì dòng địa chỉ dài khó phân biệt khi đang lái xe.
  - Quãng đường và thời gian đến (ETA) chuẩn xác theo đường ô tô thực tế & mật độ giao thông, tránh chọn nhầm trạm bị OSRM tính vòng xa hơn 50%.

---

## 5. PHẠM VI TÍNH NĂNG

### 🚀 MVP (Bắt buộc có)
- [ ] **Persistent Disk Cache tên trạm EVCS:** Lưu/đọc cache tên trạm trên thiết bị (TTL 14 ngày, giới hạn kích thước, test được trên JVM) để hit **0ms** cho trạm đã biết.
- [ ] **Progressive HTML Name Enrichment cho Nearby DC/mặc định:** Tự phát hiện tên fallback từ HERE (`"VinFast - <Địa chỉ>"`), chạy nền `resolveStationNamesBatch` với `Semaphore(4)` cho Top 10 trạm và patch an toàn lên `NearbyUiState`.
- [ ] **HERE Matrix Routing v8 Client (`HereMatrixRoutingClient`):** Tính ma trận khoảng cách & ETA live-traffic 10 trạm trong 1 request bằng HERE credentials/API key có sẵn.
- [ ] **Valhalla Matrix Client (`ValhallaRoutingClient`):** Cung cấp fallback miễn phí chính xác hơn OSRM.
- [ ] **Nâng cấp `MultiTierRoutingCoordinator` & `RoutingModels`:** Hỗ trợ chuỗi `Google (BYOK) → HERE Matrix v8 → Valhalla → OSRM → Haversine`, mặc định `RoutingEngineMode.AUTO`, vẫn tôn trọng `customOsrmServerUrl` và tương thích dữ liệu cũ.
- [ ] **Bộ JVM Unit/Integration Tests:** Dùng `MockWebServer` + fake storage/timeProvider để kiểm chứng đầy đủ cả 2 trụ cột mà không phụ thuộc mạng thật trong CI.

### 🎁 Phase 2 (Làm sau)
- [ ] Tùy chọn chọn engine routing (`Auto / Google / HERE / Valhalla / OSRM`) & hiển thị badge nguồn routing ngay trên UI Settings.
- [ ] Dùng chung Disk Cache & HTML enrichment cho màn hình **Favorites** và **Focus Mode** khi rơi vào HERE fallback.
- [ ] Ghi ngược tên đã enrich về Firestore Favorites để đồng bộ giữa các thiết bị.

### 💭 Backlog (Cân nhắc)
- [ ] Tích hợp thêm tùy chọn BYOK **Vietmap / Goong / TrackAsia** cho người dùng có API key Việt Nam.
- [ ] Dọn hoặc gắn `@Ignore` cho [LiveStationNameFlowDiagnosticTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/LiveStationNameFlowDiagnosticTest.kt) (hiện gọi mạng thật) để tránh flaky trên CI offline/rate-limit.

---

## 6. ƯỚC TÍNH SƠ BỘ, RỦI RO & BIỆN PHÁP GIẢM THIỂU

- **Độ phức tạp:** **Trung bình** (~3–4 phase gọn nhẹ), vì phần lớn nền tảng (`EvcsStationNameResolver.resolveStationNameFromHtml`, `HereOAuthManager`, `MultiTierRoutingCoordinator`, `PlainSharedPrefsStorage`) đã có sẵn trong codebase.
- **Rủi ro & Cách phòng ngừa:**
  1. **Quota / Rate-limit của HERE Matrix v8:** Giảm thiểu bằng cache dịch chuyển `50m / 60s` có sẵn + fallback tức thì sang `Valhalla → OSRM → Haversine` nếu nhận HTTP 401/403/429/5xx.
  2. **Rate-limit khi fetch nhiều trang HTML `evcs.vn`:** Chỉ enrich **Top 10 trạm hiển thị** chưa có trong RAM/Disk cache, giới hạn `Semaphore(4)`, streaming ngắt ngay sau `</title>` (~2–4 KB/trạm), timeout 1.8s/trạm.
  3. **Tương thích ngược Preferences & Test cũ:** Giữ default parameters trên constructor `MultiTierRoutingCoordinator`, giữ enum value cũ trong `RoutingEngineMode` / `RoutingEngineType` với `@Serializable` an toàn khi decode JSON cũ.
  4. **Vệ sinh CI test:** Hiện tại [LiveStationNameFlowDiagnosticTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/LiveStationNameFlowDiagnosticTest.kt) đang gọi mạng thật trực tiếp (có thể bị fail nếu runner CI bị rate-limit hoặc mất mạng); cần xử lý (`@Ignore` hoặc xóa sau khi xong) trước khi chạy CI release.

---

## 7. BƯỚC TIẾP THEO
→ Chạy `/plan` để chia phase chi tiết (Module Models/Cache, Progressive HTML Name Enrichment, HERE Matrix v8 & Valhalla Clients, Coordinator Wiring & Regression Tests) và bắt đầu triển khai.
