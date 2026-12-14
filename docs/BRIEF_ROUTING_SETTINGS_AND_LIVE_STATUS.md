# 💡 BRIEF: Cài đặt Tính quãng đường, Thứ tự Fallback & Trạng thái Live Routing

**Ngày tạo:** 2026-12-14  
**Dự án:** EV-Plus (Android Jetpack Compose — Phone Portrait + Carlinkit Automotive Landscape)

---

## 1. VẤN ĐỀ CẦN GIẢI QUYẾT
- `MultiTierRoutingCoordinator` hiện chạy chuỗi fallback cứng (`Google → Custom OSRM → HERE → Valhalla → OSRM → Haversine`), chưa có giao diện trong `SettingsScreen` để người dùng chọn engine hoặc thay đổi thứ tự ưu tiên fallback.
- Người dùng không biết app hiện đang tính khoảng cách/ETA tới trạm bằng nguồn nào (đường bộ thực tế hay đã bị tụt về đường chim bay Haversine), độ trễ thực tế là bao nhiêu, và vì sao nguồn ưu tiên bị bỏ qua.

---

## 2. GIẢI PHÁP ĐỀ XUẤT
- Thêm mục **📍 Quãng đường & Dẫn đường (`SettingsCategory.ROUTING`)** vào `SettingsScreen` (tối ưu cho cả Portrait 1 cột trên điện thoại và Landscape Master-Detail 2 cột trên màn hình xe Carlinkit).
- **Card Trạng thái trực tiếp (Live Status):**
  - Đọc `StateFlow<RoutingLiveStatus>` từ singleton `MultiTierRoutingCoordinator`.
  - Hiển thị màu trực quan theo đèn giao thông: 🟢 Primary (đang dùng nguồn #1), 🟡 Fallback (đã chuyển sang nguồn dự phòng, nêu rõ tầng trước bị bỏ qua), ⚪/🔴 Haversine-Offline / Idle.
  - Hiển thị tên nguồn đang dùng, độ trễ (ms), thời điểm cập nhật gần nhất, và nút **"Kiểm tra ngay" (Test / Probe)** chạy đo thực tế chuỗi routing ngay trong Settings.
- **Chế độ & Thứ tự ưu tiên Fallback:**
  - Chọn chế độ: **Tự động theo thứ tự tùy chỉnh (`AUTO`)** hoặc **Cố định 1 nguồn** (`HERE_ONLY`, `VALHALLA_ONLY`, `OSRM_ONLY`, `GOOGLE_ONLY`, `HAVERSINE_ONLY`).
  - Danh sách thứ tự fallback có nút mũi tên **`↑` / `↓` kích thước ≥ `48dp–56dp`** chuẩn Android Automotive OS & WCAG 2.5.7 (chạm 1 phát ăn ngay, không rung/tuột tay như drag-and-drop khi xe đang chạy).
  - Thứ tự ưu tiên mặc định: **HERE Matrix v8 → Valhalla OSM → OSRM → Google Routes v2 (nếu có API Key) → Haversine (chốt cuối cố định offline)**.
  - Công tắc **Tự động chuyển nguồn dự phòng khi lỗi / timeout** (`autoFallbackEnabled`).
- **Mục thu gọn "Cấu hình nâng cao" (Progressive Disclosure):**
  - Nhập **Google Routes API Key (BYOK)** lưu mã hóa qua `KeystoreAesGcmStorage` + nút **Kiểm tra khóa API** (tận dụng `RoutingPreferencesManager.validateGoogleApiKey`).
  - Nhập **Custom OSRM Server URL** (tùy chọn cho người dùng tự host OSRM).
- **Instant Auto-Save & Cache Invalidation:**
  - Lưu tức thì kèm badge `SettingsAutoSaveBadge`, xóa `MultiTierRoutingCoordinator.clearRoutingCache()`, tích hợp Reset về mặc định trong `SettingsDefaultsHelper`, và kích hoạt tính lại quãng đường cho Nearby/Favorites.

---

## 3. ĐỐI TƯỢNG SỬ DỤNG
- **Primary:** Tài xế xe điện dùng EV-Plus trên màn hình giải trí ô tô (Carlinkit TBox / Android Box ngang) và điện thoại (dọc).
- **Secondary:** Người dùng nâng cao muốn gắn Google Routes API Key riêng, dùng server OSRM tự host, hoặc kiểm tra độ trễ từng nguồn định tuyến.

---

## 4. NGHIÊN CỨU BEST PRACTICES (COMPOSE MATERIAL 3 & AUTOMOTIVE)
| Hạng mục | Best Practice áp dụng | Lý do |
|---|---|---|
| **Sắp xếp thứ tự ưu tiên** | Nút **Up/Down (`↑` / `↓`) kích thước ≥ `48dp–56dp`** thay cho Drag-and-Drop | Đáp ứng an toàn lái xe (Android Automotive OS) & WCAG 2.5.7; chạm chính xác trên màn hình rung lắc, hỗ trợ TalkBack tự nhiên, không cần thư viện DnD ngoài. |
| **Luồng trạng thái Live** | `StateFlow<RoutingLiveStatus>` bất biến (`@Immutable` / `sealed interface`) + `collectAsStateWithLifecycle()` | Cô lập recomposition trong Status Card, tránh vẽ lại toàn bộ màn hình Settings khi trạng thái cập nhật. |
| **Hiển thị trực quan & gọn gàng** | Traffic-Light Status (🟢/🟡/⚪🔴) + **Progressive Disclosure** | Tài xế liếc 1 giây là hiểu đang dùng nguồn nào; các mục BYOK key & Custom OSRM được thu gọn mặc định. |

---

## 5. PHẠM VI TÍNH NĂNG (MVP & BACKLOG)

### 🚀 Scope triển khai đợt này (MVP + tiện ích đã chốt):
- [ ] Mô hình `RoutingLiveStatus` + `StateFlow` trong `MultiTierRoutingCoordinator` & hàm `probeRoutingChain(...)` cho nút "Kiểm tra ngay".
- [ ] Mở rộng `RoutingSettings` & `RoutingPreferencesManager` thêm `fallbackOrder: List<RoutingEngineType>` với mặc định `HERE → VALHALLA → OSRM → GOOGLE` (+ `HAVERSINE` chốt cuối), chuẩn hóa và tương thích ngược dữ liệu cũ.
- [ ] Cập nhật `MultiTierRoutingCoordinator.executeAuto(...)` chạy theo `settings.fallbackOrder` (tự động bỏ qua `GOOGLE` nếu chưa có API key; tôn trọng `customOsrmServerUrl` cho tầng `OSRM`).
- [ ] Thêm `SettingsCategory.ROUTING` và cụm UI components tối ưu Portrait & Landscape: `RoutingLiveStatusCard`, `RoutingModeAndFallbackCard` (nút `↑`/`↓` ≥ 48–56dp), `RoutingAdvancedConfigCard` (thu gọn: Google BYOK Key + Validate + Custom OSRM URL).
- [ ] Kết nối DI `MainActivity` → `SettingsScreen` (`routingPreferencesManager`, `multiTierRoutingCoordinator`), tự động `clearRoutingCache()` + đồng bộ `SettingsDefaultsHelper.resetToDefaults(...)`.
- [ ] Unit test đầy đủ cho fallback order, live status emissions, probe, persistence migration & Compose UI contract.

### 💭 Backlog (Làm sau nếu cần):
- [ ] Badge nhỏ hiển thị nguồn routing (`HERE` / `Valhalla` / `OSRM` / `~Chim bay`) ngay trên màn hình Gần đây.
- [ ] Thống kê tỷ lệ thành công theo từng engine trong phiên chạy.

---

## 6. ĐÁNH GIÁ KỸ THUẬT & LƯU Ý (TECHNICAL REALITY CHECK)
- **Độ phức tạp:** Trung bình (1–2 ngày phát triển + unit test).
- **Rủi ro & lưu ý kỹ thuật cần kiểm soát trong `/plan`:**
  - Đổi thứ tự mặc định sang `HERE → Valhalla → OSRM → Google` cần rà soát các unit test cũ (`MultiTierHereValhallaRoutingIntegrationTest`, `OsrmHaversineDefaultRoutingTest`, v.v.) để cập nhật kỳ vọng rõ ràng hoặc giữ hành vi nhất quán khi có `fallbackOrder` tường minh.
  - Nút **"Kiểm tra ngay"** nên dùng tọa độ GPS hiện tại (nếu có) hoặc 1 cặp điểm mẫu nội địa Việt Nam an toàn, có chống click spam / hủy coroutine cũ khi thoát Settings để không rò rỉ mạng.
  - Không bao giờ hiển thị rõ hay log `googleApiKey`; tiếp tục lưu trong `KeystoreAesGcmStorage`.

---

## 7. BƯỚC TIẾP THEO
→ Chạy `/plan` để lên thiết kế chi tiết kiến trúc từng file, contract & kế hoạch kiểm thử.
