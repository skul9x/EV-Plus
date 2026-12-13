# 💡 BRIEF: Đồng Bộ Toàn Diện Giao Thức EVCS Mới Nhất (`Lastest-EVCS`) — Compact 24h History, Multi-CDN WebP & Telemetry Đầy Đủ

**Ngày tạo:** 2026-12-13  
**Brainstorm cùng:** skul9x  
**Phạm vi lựa chọn:** 🌟 **Fix All (Toàn diện — 4 Modules MVP + Test Suite)**  
**Nguồn phân tích:** `Lastest-EVCS/` (26 request/response captures ngày 2026-12-13) & Research Best Practices Kotlin/Android (2025–2026)

---

## 1. VẤN ĐỀ CẦN GIẢI QUYẾT

Đối chiếu toàn bộ 26 HTTP captures trong [Lastest-EVCS/_session_info.txt](file:///home/skul9x/Desktop/Code/EV-Plus-main/Lastest-EVCS/_session_info.txt) với codebase EV-Plus hiện tại cho thấy có **2 lỗi nghiêm trọng (breaking / bỏ sót dữ liệu)** và **2 điểm thiếu sót cần chuẩn hóa**:

### 1.1. Vấn đề #1 (Critical / Breaking) — API `GET /history` chuyển sang định dạng Compact Bucketed JSON (`?f=c`)
- **Thực tế từ capture** ([20261213_141324_GET_history.txt](file:///home/skul9x/Desktop/Code/EV-Plus-main/Lastest-EVCS/20261213_141324_GET_history.txt)):
  - Endpoint được gọi với tham số `f=c`:
    `GET https://www2.evcs.vn/history?f=c&sid=C.BNI13294&t={apiToken}`
  - Payload trả về là **JSON Object** chứa 25 bucket theo giờ (rolling 24h + giờ hiện tại), thay cho mảng 2D `[[timestamp, count], ...]` trước đây:
    ```json
    {
      "z": 1797146003909,
      "h": 499183,
      "b": [
        [504, 94, 7, 29],
        [1252, 185, 8, 59],
        ...
      ]
    }
    ```
    - `z`: Server timestamp hiện tại (epoch milliseconds).
    - `h`: UTC epoch hour của bucket đầu tiên `b[0]` (bucket thứ `i` tương ứng `(h + i) * 3_600_000L` ms).
    - `b[i]`: Mảng số nguyên `[sum, cnt, max, activeOrPeakMeta]` trong khung giờ đó (tổng lượt xe qua các mẫu, số mẫu đo `cnt`, đỉnh xe đồng thời `max`, và chỉ số phụ).
- **Code hiện tại:**
  - [EvcsTelemetryDataSource.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt#L206-L232) đang gọi `/history?sid=$stationId&t=$apiToken` (thiếu `f=c`).
  - [StationTelemetryParser.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt#L148-L158) (`parse24hHistory`) chỉ decode `List<List<Long>>`. Khi server trả JSON Object `{z, h, b}`, parser ném `SerializationException`, dẫn đến 4 thẻ thống kê 24h (`peakUsage`, `avgUsage`, `peakHour`, `fillRate`) trong [NativeStationDetailSheet.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt#L603-L630) luôn hiển thị `-`.

### 1.2. Vấn đề #2 (Critical) — Host CDN ảnh mới `https://media.evcs.vn/*.webp` bị bỏ sót ở HTML fallback
- **Thực tế từ capture** ([20261213_141305_POST_search.txt](file:///home/skul9x/Desktop/Code/EV-Plus-main/Lastest-EVCS/20261213_141305_POST_search.txt#L66-L73)):
  - Trong 20 trạm mẫu, có 10/27 ảnh trả về URL trực tiếp dạng `https://media.evcs.vn/{locationId}/{timestamp}-{idx}.webp` (bên cạnh 17/27 ảnh dạng `media?file=...` trỏ về VinFast S3 `cpo-prod-s3.vinfastauto.com`).
- **Code hiện tại:**
  - [EvcsStationNameResolver.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt#L155-L158) có `HTML_MEDIA_URL_REGEX` chỉ khớp `media?file=...` và `https://cpo-prod-s3.vinfastauto.com/...`, **hoàn toàn bỏ sót** các URL `https://media.evcs.vn/...` khi fallback trích xuất ảnh từ HTML chi tiết trạm.
  - [VinFastCdnUrlDecoder.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/util/VinFastCdnUrlDecoder.kt#L58-L73) mới có fast-path nhận diện tường minh cho `cpo-prod-s3.vinfastauto.com` (các URL `media.evcs.vn` mới chỉ lọt qua nhánh fallback `startsWith("https://")` khi không có query `?file=`).

### 1.3. Vấn đề #3 (Medium) — `POST /charging` trả về dữ liệu live phong phú đang bị bỏ qua + lệch `fillRate` & `Referer`
- **Thực tế từ capture** ([20261213_141323_POST_charging.txt](file:///home/skul9x/Desktop/Code/EV-Plus-main/Lastest-EVCS/20261213_141323_POST_charging.txt#L62-L76)):
  - Server trả về đầy đủ các trường:
    - `totalPorts` (10 — chỉ tính cổng DC), `charging` (7), `free` (3)
    - `depotMaint` (false), `maintPorts` (0)
    - `ports` (HTML pills từng mức công suất, bao gồm cả trụ AC 7kW)
    - `chargingKw` (`{"60": 3, "120": 4}`), `u`, `notify`, `ticker`
- **Code hiện tại:**
  - `ChargingResponseRaw` trong [StationTelemetryParser.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt#L80-L90) đã khai báo `totalPorts`, `charging`, `free` nhưng **không truyền** sang domain model `StationTelemetry`, đồng thời chưa khai báo `depotMaint`, `maintPorts`, `ports`.
  - [StationDetailCoordinator.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt#L342) đang truyền `station.totalPlugs` (thường gồm cả cổng AC 7kW — ví dụ 14 thay vì 10 cổng DC — hoặc bằng `0` nếu là cache cũ) vào `calculate24hStats()`, làm sai lệch `fillRate %`.
  - [EvcsTelemetryDataSource.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt#L97) gửi `Referer: https://evcs.vn/` khi gọi `POST /charging`, trong khi web chuẩn gửi URL trang chi tiết trạm (`https://evcs.vn/{slug}.html`).

### 1.4. Vấn đề #4 (Enhancement) — Schema mới trong `POST /search` (`u`, `serviceInfo`, `order`)
- **Thực tế từ capture** ([20261213_141305_POST_search.txt](file:///home/skul9x/Desktop/Code/EV-Plus-main/Lastest-EVCS/20261213_141305_POST_search.txt#L103-L118)):
  - Mỗi object trạm trong `POST /search` bổ sung:
    - `u`: Integrity token từng trạm phục vụ batch `/update`.
    - `serviceInfo`: Danh sách tiện ích (`["wc", "wifi", "food", "coffee", "parking", "mart", "rest", "motel", "car_wash", "waiting_room"]`).
    - `order`: Trọng số sắp xếp từ server.
- **Code hiện tại:** `SearchStationRaw` trong [StationModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/model/StationModels.kt#L104-L122) chưa khai báo các trường này (chưa crash nhờ `ignoreUnknownKeys = true`, nhưng cần khai báo để sẵn sàng hiển thị tiện ích trạm và hỗ trợ batch telemetry).

### 1.5. Các thành phần giữ nguyên (đã khớp hoặc thuộc ngữ cảnh Web)
- `POST /{slug}.html` (`X-Partial: user`) và `POST https://www2.evcs.vn/update` (`Content-Type: text/plain`, single & batch payload `{"t","a","b","p","u"}`) **đã khớp 100%** với capture.
- Luồng PC Web `POST /search?t=wue1rqqzvbjt103x` (`x-t` + `cf_clearance`) và các request `cdn-cgi/challenge-platform`: **giữ nguyên** kiến trúc Mobile HMAC (`EvcsHmacSigner`) + Circuit Breaker (`evcsWafBlockedUntil`) + HERE EV API fallback; tuyệt đối không can thiệp hay bypass Cloudflare challenge.

---

## 2. KẾT QUẢ RESEARCH ONLINE & BEST PRACTICES KỸ THUẬT (2025–2026)

### 2.1. Dual-Format Polymorphic JSON Deserialization với `kotlinx.serialization`
- **Không dùng Exception-Driven Control Flow:** Tránh bắt `SerializationException` rồi thử decode định dạng thứ 2 vì vừa tốn chi phí khởi tạo stacktrace vừa che giấu lỗi schema thực sự.
- **Sealed Interface + Inspect `JsonElement`:** Dùng `Json.parseToJsonElement(jsonString)` (hoặc `JsonContentPolymorphicSerializer`) để kiểm tra cấu trúc gốc:
  - Nếu là `JsonObject` (chứa khóa `"b"`, `"h"`, `"z"`) → decode sang `Station24hHistoryData.CompactBuckets`.
  - Nếu là `JsonArray` → decode sang `Station24hHistoryData.RawPoints` (giữ tương thích ngược với dữ liệu/mock legacy `[[ts, count], ...]`).
- Mô hình `sealed interface Station24hHistoryData` buộc mọi nhánh `when` phải xử lý đầy đủ (exhaustive), đảm bảo type-safety ở compile-time.

### 2.2. Weighted Bucket Aggregation cho Time-Series Statistics (Chống Simpson's Paradox)
- Với dữ liệu đã gom bucket `[sum, cnt, max, ...]`:
  - **Trung bình toàn kỳ 24h (`rawAvg`):** Phải tính **sample-weighted average**:
    $$\text{rawAvg} = \frac{\sum_{i} \text{sum}_i}{\sum_{i} \text{cnt}_i}$$
    Tuyệt đối không lấy trung bình cộng của các giá trị trung bình từng giờ (`sum_i / cnt_i`), vì các giờ đêm có ít mẫu (`cnt = 8`) sẽ kéo lệch giá trị của các giờ cao điểm (`cnt = 185`).
  - **Xử lý Rolling 25 Buckets theo múi giờ Việt Nam (UTC+7):** Vì `b` gồm 25 giờ (`h` đến `h + 24`), `b[0]` và `b[24]` rơi vào cùng khung giờ địa phương của hôm qua và hôm nay. Thuật toán phải cộng dồn `sum += b.sum`, `cnt += b.cnt`, `max = maxOf(max, b.max)` theo từng giờ `0..23` (`(((epochHour + 7) % 24) + 24) % 24`), sau đó chọn giờ có `max` lớn nhất (hòa thì chọn `sum / cnt` cao nhất).

### 2.3. Host-Scoped CDN URL Validation & Coil WebP Pipeline
- **Allowlist Host tường minh:** Khai báo tường minh cả `cpo-prod-s3.vinfastauto.com` và `media.evcs.vn` trong `VinFastCdnUrlDecoder` và `EvcsStationNameResolver.HTML_MEDIA_URL_REGEX`, chỉ chấp nhận `https://` / `http://`.
- **Singleton `ImageLoader` & Scoped Header Interceptor:** Android API 26+ (minSdk của app) hỗ trợ giải mã WebP gốc qua Coil 2.6.0 mà không cần thêm dependency ngoài. Tại [EvPlusApplication.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/EvPlusApplication.kt#L51-L56), nếu CDN `media.evcs.vn` yêu cầu `Referer`, chỉ inject header `Referer: https://evcs.vn/` thông qua OkHttp `Interceptor` có điều kiện kiểm tra `url.host.equals("media.evcs.vn", ignoreCase = true)` — tránh rò rỉ header sang domain bên thứ 3 (chống SSRF / header leak).

### 2.4. Backward-Compatible API Evolution trong Kotlin
- Mọi field mới thêm vào `@Serializable data class` (`StationTelemetry`, `SearchStationRaw`, `Station`) đều đặt ở cuối constructor với giá trị mặc định.
- Mọi tham số mới trên `open suspend fun` ở `EvcsTelemetryDataSource` và `EvcsTelemetryRepository` (ví dụ `refererUrl: String? = null`, `fetch24hHistoryData(...)`) đều giữ nguyên overload cũ hoặc cung cấp default delegation để không làm vỡ bất kỳ test fake/subclass nào hiện có.

---

## 3. KIẾN TRÚC LUỒNG XỬ LÝ SAU KHI SỬA

```mermaid
flowchart TD
    A["Mở Chi Tiết Trạm (StationDetailCoordinator)"] --> B["Stage 1a: POST /{slug}.html (X-Partial: user) -> apiToken, chargeToken, rating"]
    A --> C["Photo Pipeline (EvcsStationNameResolver)"]

    C -->|"1. RAM / Search"| C1["Nhận media?file=... & https://media.evcs.vn/*.webp"]
    C -->|"2. HTML Fallback"| C2["HTML_MEDIA_URL_REGEX (S3 + media.evcs.vn + media?file=)"]
    C1 --> D["VinFastCdnUrlDecoder (Allowlist S3 & media.evcs.vn) -> Coil ImageLoader (WebP + Scoped Referer)"]
    C2 --> D

    B --> E["Stage 1b: POST /charging (Header x-t + Referer: canonical station URL)"]
    E --> F["StationTelemetryParser: busyByKw, uToken, totalPorts, charging, free, maintPorts, depotMaint, portsHtml"]

    F --> G["Stage 3: POST www2.evcs.vn/update (text/plain, b = charging ?: livePorts.sum)"]
    F --> H["Stage 2: GET www2.evcs.vn/history?f=c&sid=...&t=..."]

    H --> I{"parse24hHistoryData (JsonElement)"}
    I -->|"JsonObject {z,h,b}"| J["CompactBuckets (25 buckets)"]
    I -->|"JsonArray [[ts,cnt]]"| K["RawPoints (Legacy fallback)"]
    J --> L["Station24hStatsCalculator (Weighted Avg + UTC+7 Merge + totalPorts DC)"]
    K --> L
    L --> M["Cập nhật StationDetailUiState (stats24h, depotMaint, maintPorts) -> UI Sheet"]
```

---

## 4. PHẠM VI TRIỂN KHAI (FIX ALL — MVP & BACKLOG)

### 🚀 MVP (Triển khai trong `/plan` tiếp theo):

- [ ] **Module 1 — Dual-Format 24h History Parser, Sealed Domain Model & Weighted Stats Calculator:**
  - [StationTelemetryModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt): Thêm `HourlyHistoryBucket(sum, count, max, activeMeta)` và `sealed interface Station24hHistoryData` (`CompactBuckets`, `RawPoints`).
  - [StationTelemetryParser.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt): Thêm `parse24hHistoryData(jsonString: String): Result<Station24hHistoryData>` hỗ trợ cả `{z, h, b}` và `[[ts, count]]`; giữ nguyên `parse24hHistory(jsonString)` cho tương thích ngược.
  - [Station24hStatsCalculator.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/Station24hStatsCalculator.kt): Thêm `calculate(history: Station24hHistoryData, totalPorts: Int): Station24hStats` tính weighted average (`totalSum / totalCount`) và gộp bucket theo giờ UTC+7 (xử lý chuẩn 25 buckets).
  - [EvcsTelemetryDataSource.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt) & [EvcsTelemetryRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/EvcsTelemetryRepository.kt): Đổi URL sang `/history?f=c&sid=$stationId&t=$apiToken`, thêm `fetch24hHistoryData(stationId, apiToken)` với fallback qua `fetch24hHistory` để tương thích các test fake cũ.

- [ ] **Module 2 — Multi-CDN Photo Support (`media.evcs.vn` WebP + VinFast S3):**
  - [EvcsStationNameResolver.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt): Mở rộng `HTML_MEDIA_URL_REGEX` khớp thêm `https://media\.evcs\.vn/[^\s"'<>]+`.
  - [VinFastCdnUrlDecoder.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/util/VinFastCdnUrlDecoder.kt): Thêm fast-path tường minh cho `EVCS_MEDIA_CDN_HOST = "media.evcs.vn"` kèm kiểm tra scheme `http/https`.
  - [EvPlusApplication.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/EvPlusApplication.kt): Bổ sung OkHttp `Interceptor` cho Coil `ImageLoader` để gắn `Referer: https://evcs.vn/` riêng cho host `media.evcs.vn` (không ảnh hưởng các host khác).

- [ ] **Module 3 — Full `/charging` Telemetry Mapping, Canonical `Referer`, & Accurate `fillRate` / Maintenance Metadata:**
  - [StationTelemetryModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt) & [StationTelemetryParser.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt): Mở rộng `ChargingResponseRaw` và `StationTelemetry` với `totalPorts: Int = 0`, `charging: Int = 0`, `free: Int = 0`, `maintPorts: Int = 0`, `depotMaint: Boolean = false`, `portsHtml: String? = null`; bổ sung `parsePortsHtml(portsHtml)` làm fallback khi thiếu `station.powers`.
  - [EvcsTelemetryDataSource.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/telemetry/EvcsTelemetryDataSource.kt): Hỗ trợ `refererUrl: String? = null` trong `fetchLiveCharging` để gửi canonical station URL.
  - [StationDetailCoordinator.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/viewmodel/StationDetailCoordinator.kt) & [NativeStationDetailSheet.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt):
    - Truyền canonical `StationUrlBuilder.buildStationDetailUrl(station)` vào `refererUrl` khi gọi `fetchLiveCharging`.
    - Gọi `fetch24hHistoryData()` và dùng `effectiveTotalPorts = if (telemetry.totalPorts > 0) telemetry.totalPorts else station.totalPlugs` khi tính `fillRate`.
    - Đồng bộ `depotMaint` / `maintPorts` lên UI state (hiển thị badge cảnh báo bảo trì khi có cổng/trạm bảo trì).

- [ ] **Module 4 — Mở rộng Schema `SearchStationRaw` & `Station` (`u`, `serviceInfo`, `order`):**
  - [StationModels.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/model/StationModels.kt) & [EvcsRepository.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt): Khai báo `u: String? = null`, `serviceInfo: List<String>? = null`, `order: Double? = null` trong `SearchStationRaw`; thêm `serviceInfo: List<String> = emptyList()` vào `Station` và map trong `toDomainStation()`.

- [ ] **Module 5 — Kiểm thử hồi quy & Unit Tests:**
  - [StationTelemetryParserAndCookieSessionTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/domain/StationTelemetryParserAndCookieSessionTest.kt): Test `parse24hHistoryData` (compact `{z, h, b}`, 25-bucket rollover, legacy `[[ts, count]]`, malformed JSON), `/charging` full fields & `parsePortsHtml`.
  - [EvcsTelemetryRepositoryAndStatsEngineTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/data/repository/EvcsTelemetryRepositoryAndStatsEngineTest.kt): Test `Station24hStatsCalculator` với `CompactBuckets` (weighted average vs unweighted, cộng dồn 25 buckets cùng giờ UTC+7, `fillRate` dùng `totalPorts` DC).
  - [EvcsTelemetryProtocolDataSourceAndRepositoryTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/data/telemetry/EvcsTelemetryProtocolDataSourceAndRepositoryTest.kt): MockWebServer verify URL `?f=c&sid=...&t=...` và canonical `Referer` trên `POST /charging`.
  - [Tier1StationPhotoPipelineAndCoordinatorTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/focus/Tier1StationPhotoPipelineAndCoordinatorTest.kt) & [StationPhotoGalleryAndDecoderTest.kt](file:///home/skul9x/Desktop/Code/EV-Plus-main/app/src/test/java/com/evcs/favorites/ui/components/StationPhotoGalleryAndDecoderTest.kt): Test HTML extraction & decoding cho `https://media.evcs.vn/*.webp` và bảo toàn tương thích `StationDetailCoordinator`.
  - Chạy toàn bộ `./gradlew testDebugUnitTest` đảm bảo 100% PASS.

### 🎁 Phase 2 / Backlog (Không thuộc đợt fix này):
- [ ] Tích hợp `GET https://www1.evcs.vn/l.json` (tìm/lọc trạm theo tỉnh/huyện).
- [ ] Tích hợp `POST https://evcs.vn/location/cafe` (gợi ý quán cafe gần trạm sạc).
- [ ] Tận dụng trường `u` từ `POST /search` để đẩy batch telemetry sync (`sendBatchTelemetryUpdate`) ngay sau khi search.

---

## 5. ĐÁNH GIÁ KỸ THUẬT, RỦI RO & BƯỚC TIẾP THEO

- **Độ phức tạp:** Trung bình-thấp. Kiến trúc pipeline telemetry, photo provider và stats calculator đã tách lớp rõ ràng; các thay đổi mang tính nâng cấp schema & thuật toán cục bộ.
- **Rủi ro chính & Cách giảm thiểu:**
  - *Rủi ro gãy test fake hiện có:* Các test như `StationDetailTelemetryAnd24hHistoryIntegrationTest` hoặc `Tier1StationPhotoPipelineAndCoordinatorTest` có subclass/fake override `fetch24hHistory` hoặc khởi tạo `StationTelemetry(...)` bằng positional args. **Biện pháp:** Đặt mọi field mới ở cuối data class với giá trị mặc định, và giữ overload/delegation ở `EvcsTelemetryRepository`.
  - *Rủi ro trường `ports` HTML thay đổi:* Chỉ dùng `parsePortsHtml` làm fallback khi `station.powers` trống, ưu tiên dữ liệu có cấu trúc (`chargingKw` + `evsePowers`).
- **Bước tiếp theo:**
  → Chạy `/plan` để lập kế hoạch triển khai chi tiết theo từng Phase kỹ thuật và viết code + unit tests.
