# theMythOfCrawl Crawler — `V_1.3_beta` (Burp Suite Java Extension)

Burp Suite Montoya API extension (**Java `--release 17`**, **zero external runtime dependencies**, không AI, không FlatLaf) hỗ trợ audit & crawl website đa công nghệ (React/Vue/Angular/Next.js/Web Components/PWA) qua **Firefox / Chrome / Chromium / Burp Built-in Browser** đi qua Burp Proxy. Phiên bản **`V_1.0_beta`** tái kiến trúc theo **7 Luật Kiến trúc Cứng (7 Hard Engineering Invariants)**, lấy **Tree-First Workspace (`Cây làm việc`)** làm trung tâm, tích hợp **Action Guardrail 2 tầng (`Luật & Chặn` + `Intercept Queue`)**, **Quản lý đa Role & JWT TTL (`Roles & Auth`)**, và tuân thủ triệt để nguyên tắc **Crawl-First, Explicit Batch Push Later** sang **Logger++ (Extender) -> Elasticsearch**.

---

## Có gì mới trong `V_1.3_beta` — Crawl theo tài khoản, chỉ đúng function được giao

### Bảng tên gọi (tên mới dễ hiểu)
| Tên trên giao diện | Nghĩa là |
|---|---|
| **Tài khoản đang crawl** | Tài khoản (Role + tên) mà mọi request đang được gắn header định danh |
| **Bị giữ lại** | API thêm/sửa/xóa bị chặn ở Burp, server chưa nhận (trước đây là HOLD_AT_PROXY) |
| **API chạy theo sau** | Các API web tự gọi tiếp sau một thao tác (trước đây là cascade) |
| **Trả lời giả** | Câu trả lời Burp đưa cho trình duyệt khi API bị giữ lại, để web chạy tiếp |
| **Mẫu trả lời giả** | Câu trả lời giả bạn lưu sẵn cho 1 API (lấy từ phản hồi thật hoặc tự gõ) |
| **Cho gửi thật 1 lần** | Mở khóa đúng 1 lần cho 1 API bị giữ để đi tiếp luồng nhiều bước |
| **Đường dẫn cấm vào** | Path nằm trong phạm vi nhưng tuyệt đối không vào (vd `/pathA/admin`) |
| **Tham số tách API** | Tham số mà giá trị khác nhau nghĩa là API khác (vd `type`, `action`) |
| **Tự gộp ID ngẫu nhiên** | Đoạn path thay đổi liên tục được gộp thành `{tham số}` |
| **Chưa bấm tới** | API có trong code web (JS) nhưng chưa từng được gọi khi crawl |
| **Thử quyền chéo** | Gửi lại API của tài khoản A bằng tài khoản B để dò lỗi phân quyền |

### Crawl thông minh hơn (bổ sung sau V_1.3_beta)
| Tính năng | Làm gì | Mặc định |
|---|---|---|
| **Tên theo thao tác** | Mỗi API có 1 dòng copy được làm tên: `Mở trang https://.../catalog/product?productId=3 > Ở ô chọn "storeId" chọn "Milan" (ở khu vực "Fruit Overlays") > Bấm nút "Check stock" (ở khu vực "Fruit Overlays")`. Có trong Excel, bảng API, tab Đẩy Logger++ và comment Logger++ | Bật |
| **Các bước tái hiện** | Chỉ ghi những bước người cần làm trên màn hình (mở trang, mở hộp thoại nếu cần, nhập ô, bấm nút ở khu vực nào), không chép lịch sử bấm của crawler | Bật |
| **Số trang mẫu cho mỗi kiểu trang** | Trang cùng kiểu (sản phẩm `?productId=`, bài tin `/tin-tuc/<slug>.html`...) chỉ vào N trang mẫu; tham số chọn chức năng (`action`, `tab`, `mod`, `view`...) vẫn tính là trang khác | 3 (0 = vào hết) |
| **Nút đầu/chân trang dùng chung** | Nút ở header/footer (kể cả `div.footer`, `.site-header`) chỉ bấm 1 lần cho cả site | Bật |
| **Ô gõ có gợi ý** | Ô có `aria-autocomplete`, `list=` hoặc bắt sự kiện gõ phím: crawler gõ từng ký tự để bắt API gợi ý, không submit form | Bật |
| **Gọi thử API GET có trong code** | Gọi bằng GET (ngay trong trình duyệt, cùng phiên) các endpoint có trong JS mà chưa bấm tới. Bỏ qua path chứa từ nguy hiểm tiếng Anh/Việt không dấu (xoa, luu, huy, dangky, diemdanh, delete, save, logout, password...) hoặc còn `{tham số}` chưa có giá trị | **Tắt** (bật trong Cài đặt) |

### 1. Chỉ crawl đúng function được giao
- Ô **Target Host(s)**: `domainABC.com/pathA` (nhiều function: `domainABC.com/pathA, domainABC.com/pathC`). Chỉ trang thuộc `/pathA` được vào; `/pathB`, `/`, `/pathAB` bị chặn; API do trang `/pathA` gọi vẫn được ghi kể cả khi nằm ở `/api/...`.
- Ô **Đường dẫn cấm vào** (Cài đặt → Target Scope): `/pathA/admin, /pathA/logout*` — áp cho cả Burp lẫn agent JS (kể cả route `#/...` của SPA).

### 2. Tài khoản đang crawl + header định danh
- Tab **Roles & Auth**: mỗi tài khoản = **Role** (gõ tự do, vd `A`) + **Tên tài khoản** (vd `account-a`) + các header, mỗi dòng 1 header:
  ```
  x-crawl-roles: A
  x-crawl-account: account-a
  ```
  (có thể thêm `Authorization: Bearer ...` hoặc cookie nếu muốn Burp tự gắn phiên).
- Bấm **Dùng tài khoản này để crawl** (hoặc menu **Thêm → Tài khoản đang crawl**). Từ đó mọi request trong phạm vi được Burp gắn các header này (gắn ở Burp nên không gây lỗi CORS), và mọi API ghi nhận được **gắn nhãn tài khoản** (`A / account-a`). Đổi tài khoản → crawl lại → API của tài khoản B được lưu riêng, không bị gộp mất.
- Phiên đăng nhập (Cookie/Authorization) được nhớ **riêng cho từng tài khoản**; khi đẩy Logger++ mỗi API dùng đúng phiên mới nhất của tài khoản đã bắt được nó, và giữ nguyên header định danh để lọc trên Elastic.

### 3. Chênh lệch API giữa các role
- Excel có **mỗi tài khoản 1 cột** (status `200`, `403`, `GIỮ`, hoặc `-` = không gọi tới), sheet **So sánh tài khoản** (chỉ có ở A, bị chặn ở B, khác status) và **Đếm số lượng** (theo loại × tài khoản, API chung, API riêng).
- **Thêm → Thử quyền chéo giữa tài khoản**: lấy API của A gửi lại bằng header + phiên của B. Kết luận: *Bị chặn (đúng)* / *NGHI LỖI PHÂN QUYỀN* (B nhận 2xx nội dung gần giống A) / *nội dung khác, kiểm tra tay* / *404*. Mặc định **chỉ gửi GET**; muốn gửi cả API thêm/sửa/xóa phải tick và xác nhận. Request mang comment `[THỬ QUYỀN]` để lọc ra khỏi Logger++ nếu cần.

### 4. POST bị chặn ở bước 1 mà phía sau còn 5–6 API
Thứ tự Burp trả lời cho trình duyệt khi API bị giữ lại:
1. **Mẫu trả lời giả** bạn đã lưu cho API đó (chuột phải dòng API → *Dùng phản hồi này làm mẫu* / *Sửa mẫu trả lời giả*).
2. **Phản hồi thật đã gặp** của cùng API (ví dụ bạn đã chạy thật 1 lần trên tài khoản test) — tự động.
3. Trả lời giả chung (gửi lại dữ liệu đã nhập + 1 ID thật).

Nếu bước sau cần dữ liệu thật của server: chuột phải → **Cho gửi thật 1 lần** (hiệu lực 15 phút, đúng 1 request của API đó), rồi bấm lại trên web.

### 5. Excel theo tài khoản, lọc & sắp xếp tùy ý
**Thêm → Xuất báo cáo → Excel danh sách API** mở hộp thoại: chọn tài khoản (A, B, A+B...), tài khoản chính, kiểu lọc (*Tất cả* / *Mọi tài khoản đều gọi được* / *Chỉ riêng tài khoản chính* / *Chỉ chỗ khác biệt*), sắp xếp (*mã API*, *endpoint*, *loại*, *số tài khoản*, *tài khoản chính lên trước*), hoặc **chỉ xuất bảng đếm**. Các sheet: Danh sách API, So sánh tài khoản, Theo từng thao tác, API thêm-sửa-xóa, Chưa bấm tới, File HTML-JS, Thử quyền chéo, So với Excel gốc, Đếm số lượng, Tổng quan. File vẫn nạp lại được làm Excel chuẩn.

### 6. Cùng API khác tham số / ID ngẫu nhiên
- Khác giá trị tham số **không** tạo API mới (chỉ ghi NOTE "Khác tham số") — trừ tham số hàm: `?action=`, `?cmd=`, `?op=`..., JSON-RPC `"method"`, và các tham số bạn khai ở **Tham số tách API**.
- **Tự gộp ID ngẫu nhiên**: ngoài số/UUID/hex/ULID/ngày/email/mã nghiệp vụ, nếu cùng vị trí path có ≥ 3 giá trị khác nhau trông như dữ liệu (có số, rất dài, hoặc chữ ngẫu nhiên kiểu `kdjfhsqz`) thì tự gộp thành `{tham số}`; các API đã có được gộp vào **mã nhỏ nhất** (mã đã đẩy không đổi). Từ chức năng (`profile`, `settings`, `export`...) không bao giờ bị gộp. Slug có nghĩa (`ao-thun-nam`) gộp tay: chuột phải dòng API → **Gộp một đoạn path thành {tham số}**.

### 7. File HTML / JS để đẩy Logger++
- Trang HTML được ghi như trước; file **JS / CSS / source map** trong phạm vi giờ được giữ lại trong nhánh **[File tĩnh]** (không lẫn vào danh sách API, trùng URL chỉ tính 1, bỏ file thư viện như vendor/jquery/react-dom nếu bật).
- Tab Đẩy Logger++ → Actions: **Nạp toàn bộ trang HTML**, **Nạp toàn bộ file JS / CSS / source map**, **Nạp toàn bộ API của 1 tài khoản**. Khi đẩy tự bỏ `If-None-Match`/`If-Modified-Since` để server trả 200 đủ nội dung (không phải 304).

---

## Có gì mới trong `V_1.2_beta` — Crawl không cần Excel chuẩn, không sót API Action

### 1. Đặt tên API tự động & Mã API ổn định (`core/naming/ApiNamer`, `ApiCatalog`)
Khi không có file Excel chuẩn, mỗi API duy nhất (`METHOD + host + template`) tự được cấp:
- **Mã API** ổn định `A0001, A0002...` (không tái sử dụng sau Reset) để dò trên UI, Logger++ và Elastic.
- **Template ngữ nghĩa**: `/api/v1/orders/123/items/9f..` → `/api/v1/orders/{orderId}/items/{itemId}` (nhận diện số, UUID, ULID, hex, ngày, email, mã nghiệp vụ `ORD-2024-000123`, token).
- **operationId** kiểu OpenAPI: `listOrders`, `getOrder`, `createOrder`, `updateOrder`, `deleteOrderItem`, `cancelOrder`, `searchProducts`, `getUserInfo` (RPC), `saveUser` (`?action=`), tên GraphQL operation...
- **Tên tiếng Việt** + **Loại**: "Tạo mới orders" (Tạo mới), "Hủy orders" (Thao tác nghiệp vụ), "Đăng nhập" (Xác thực)...
- Tìm nhanh bằng **Ctrl+K** theo mã/tên/endpoint → nhảy thẳng tới nhánh UI đã gọi API đó. Bảng API trong *Cây làm việc* có thêm cột **Mã API / Tên API** và tên API của action gây ra nó.

### 2. API Action bị giữ (`HOLD_AT_PROXY` / `LOCK_2XX` / `DROP` / `SAVE_DRAFT`) không còn bị mất
- Trước đây request bị giữ chỉ nằm trong nhật ký Guardrail, **không thành API** nên không đẩy được sang Logger++. Nay mỗi request bị giữ được ghi thành API trong đúng nhóm thao tác UI, kèm **toàn bộ request gốc** (bản sao temp-file không mất byte, kể cả body > 256 KB), trạng thái `GIỮ (HOLD_AT_PROXY)` và NOTE hướng dẫn.
- **Phản hồi ảo thông minh**: response 200 ảo trả lại chính các field của body JSON và một **ID thật** lấy từ `LiveIdPool` (với POST tạo mới). Nhờ vậy SPA vẫn chạy tiếp success handler, và các API hệ quả (refetch danh sách, mở chi tiết...) vẫn được gọi và ghi nhận. Không bao giờ trả lại field kiểu password/secret.
- Sửa lỗi rò bộ đếm in-flight: request bị giữ/DROP trước đây giữ slot in-flight tới 60 giây, khiến agent tưởng mạng còn bận.

### 3. Chuỗi Action → API hệ quả (Cascade) chính xác
- Agent JS: sau một thao tác có request ghi (POST/PUT/PATCH/DELETE hoặc bị giữ), agent **giữ nguyên ngữ cảnh thao tác** đến khi mạng yên hẳn (mặc định tối đa 8 giây, chỉnh trong *Cài đặt*). Các API đến muộn (ví dụ `setTimeout` → refetch) được gán đúng cho action gây ra nó, không bị lẫn sang thao tác kế tiếp. Đã kiểm chứng trên Chromium thật.
- Mỗi API ghi nhận **"Gọi sau action A000x"** (cùng nhóm, trong vòng 20 giây) và thứ tự thời gian trong nhóm.

### 4. Đẩy Logger++ đúng trạng thái (`Đẩy Logger++` → *Actions*)
- **"Nạp Action + chuỗi API hệ quả (đúng thứ tự)"**: nạp mọi API ghi/xóa cùng các API hệ quả của nó, sắp theo thời gian thực tế (tạo → danh sách → chi tiết...), để từng dòng trên Logger++ mang trạng thái server sau action.
- **"Nạp chỉ Action bị giữ lúc crawl"**: tự duyệt rồi bấm Đẩy để **gửi thật** và lấy HTTP status thật.
- **Làm mới phiên khi đẩy** (bật mặc định, tắt được trong *Cài đặt*): `Cookie`, `Authorization`, `X-CSRF-Token`/`X-XSRF-TOKEN`... được thay bằng giá trị **mới nhất** thấy trên Proxy cho cùng host. **Chỉ thay header đã có sẵn, không thêm header mới.** Crawl dài vài giờ sẽ không còn đẩy ra hàng loạt 401.
- Cột mới: **Mã API**, **Tên API**, **Kết quả** (`OK 200`, `Mất phiên/quyền 401`, `Lỗi server 500 (gốc 200)`...), **Làm mới phiên**. Comment Burp/Logger++ có dạng: `[theMythOfCrawl] <Đường dẫn UI> | A0007 createOrder | Tạo mới orders | ACTION giữ lúc crawl (HOLD_AT_PROXY) | sau A0003 ...`

### 5. Xuất Excel `.xlsx` API Inventory (*Thêm → Xuất báo cáo → Excel API Inventory*)
Bộ ghi XLSX tự viết, không thêm thư viện; nội dung ô luôn là chuỗi nên không có rủi ro formula injection. Các sheet:
1. **API Inventory**: mỗi API một dòng gồm Mã API, operationId, Tên VN, Loại, Host, URL mẫu, Tham số, Content-Type, HTTP status đã thấy, Số lần gọi, Thật/Giữ, **Đường dẫn UI (dò lại trên giao diện)**, **Các bước tái hiện**, Trang chứa, Gọi sau action, NOTE. Ba cột đầu `STT | Method | Endpoint` giúp **nạp lại chính file này làm Excel chuẩn** cho lần crawl sau (template `{orderId}` khớp ID mới).
2. **Theo thao tác UI**: từng nhóm thao tác với các API theo thứ tự (action → hệ quả).
3. **Action (ghi-xóa)**: trạng thái lúc crawl, danh sách API hệ quả cần đẩy kèm, hướng dẫn đẩy Logger++.
4. **API JS chưa gọi**: endpoint có trong bundle JS nhưng chưa từng được gọi, tức phần coverage còn thiếu cần đi bấm thêm.
5. **Đối chiếu Excel gốc** (nếu có nạp Excel).
6. **Tổng quan**.

### 6. Giảm bỏ sót API: quét JS tĩnh biết cả Method
`StaticJsScanner` nhận diện thêm: `axios.get/post(...)`, `this.http.put<T>(...)`, `$http.delete(...)`, `fetch(url, {method})` (kể cả `headers:{...}` lồng nhau), object `{url, method}` / `{method, url}`, `xhr.open("DELETE", url)`, `$.getJSON`, path ghép chuỗi `'/api/orders/' + id` → `{id}`, path tương đối ghép với `baseURL`. Bỏ qua các getter kiểu `map.get('key')` và `headers.get('Content-Type')`. Endpoint chưa từng được gọi hiện trong thư mục **"API trong JS chưa được gọi"** trên Cây và trong sheet Excel tương ứng.

### Quy trình đề xuất khi không có Excel chuẩn
1. Chọn Playbook (A) *Crawl chỉ đọc GET* hoặc (B) *Chặn duyệt POST/PUT/PATCH/DELETE*, rồi bấm **Bắt đầu Auto**. Có thể bấm thêm các form quan trọng bằng tay ở chế độ *Capture*.
2. Mở thư mục **"API trong JS chưa được gọi"** trên Cây để tìm màn hình còn sót và bấm bổ sung.
3. **Thêm → Xuất báo cáo → Excel API Inventory** (lưu file, có thể nạp lại làm checklist cho vòng sau).
4. Tab **Đẩy Logger++** → *Actions* → **Nạp Action + chuỗi API hệ quả**, duyệt từng dòng rồi bấm **Đẩy**. Kiểm tra cột **Kết quả = OK 2xx**; dòng nào `Mất phiên 401` thì đăng nhập lại trên trình duyệt (phiên mới sẽ tự được dùng) rồi *Đặt lại 'Chờ đẩy'* và đẩy lại.

---

## Điểm nổi bật kiến trúc `V_1.0_beta`

### 1. Tree-First Workspace & Single-Row Top Bar (`<= 1100px`, Zero Hidden State)
- **Single-Row Top Bar (`CrawlerTabPanel`):** Thiết kế 1 dòng duy nhất (`preferredWidth <= 1100px`) tương thích màn hình laptop 14":
  - **Cụm trái:** Công tắc `ModernToggleSwitch` (Agent/Proxy ON/OFF), `SegmentedToggle` (`Dừng | Capture | Auto`), chế độ an toàn 1-click (`Chỉ đọc GET` / `Chặn duyệt POST/PUT/PATCH/DELETE` / `Giữ ở Proxy` / `Nguyên bản NONE`) và `Breadcrumb` nhánh hiện tại.
  - **Cụm phải:** Nút huy hiệu **`Chờ duyệt (N)`** (mở `InterceptQueueDialog`), nút 1-click **`Nhả NONE`**, tìm kiếm toàn cục **`Ctrl+K` (`SpotlightDialog`)**, và menu **`Thêm`** (Import Excel, Xuất báo cáo, Tách Cây `DetachedTreeDialog`, `UiDisplayMode`, chuyển nhanh **Light / Dark Mode**).
- **7 Tab làm việc chuyên biệt (Tree-First Default):**
  1. **`Cây làm việc` (`TreeWorkspacePanel` + `InlineRequestDock`):** Giao diện chính hợp nhất cây phân cấp đa hình (`ThemedTree` với `NodeWrapper`: `ROOT`, `BRANCH`, `ACTION`, `HELD_PENDING`, `API_GROUP`, `VISUAL_CLUSTER`, `GHOST`), chế độ **Focus Mode**, gom cụm trực quan (**Visual Clusters**), phả hệ API trùng lặp (**Duplicate Lineage**), bảng API kèm `MethodChipBar` (`Chỉ Action` / `Tất cả`), và **Inline Raw HTTP Dock (`InlineRequestDock`)** ở đáy để sửa/gửi lại Raw HTTP trực tiếp.
  2. **`Luật & Chặn` (`GuardrailLedgerTab`):** Sổ cái CRUD quản lý chính sách chặn/cho phép theo 5 phạm vi (`GLOBAL`, `METHOD_OR_ACTION`, `BRANCH`, `PATH_PATTERN`, `EXACT_API`) với **Progressive Disclosure**, luật ưu tiên tối thượng **`#1 ALLOW`**, thùng rác **Trash / Undo**, sắp xếp độ ưu tiên (`Up / Down / Top`), **4 cấp độ `Nhả NONE`**, bảng **Decision Trace** (`ActionGateAuditLog`), và **Policy Simulator** không làm tăng bộ đếm hit.
  3. **`Roles & Auth` (`RolesTab`):** Quản lý đa tài khoản/vai trò (`ADMIN`, `STAFF`, `USER`, `GUEST`), cấu hình Header/Cookie theo phạm vi nhánh/API, bộ giải mã **JWT Base64URL & đếm ngược TTL (`RoleProfile.JwtInfo`)**, và chạy kiểm thử phân quyền đa Role (`RequestComposerDialog`).
  4. **`Mục tiêu Excel` (`TargetExcelTab`):** Theo dõi độ phủ checklist `.xlsx`/`.csv`, trình sửa **`{placeholder}` tùy biến** (`ExcelSpecMatcher.replaceSegmentWithPlaceholder` & `addCustomPlaceholderSpec`, ví dụ `/api/a/{session}/c`, `/v1/{tenant}/orders/{orderId}`), và danh sách Extra APIs ngoài Excel.
  5. **`Đẩy Logger++` (`PushLedgerPanel` + `ExtenderPushManager`):** Tuân thủ nguyên tắc **Crawl-First, Explicit Batch Push Later** — không đẩy tự động ngầm trong lúc đang crawl; kiểm thử viên lọc, chọn từng nhóm/nhánh/API sạch và bấm đẩy chủ động sang **Logger++ (Extender) -> Elasticsearch** với byte gói tin nguyên bản 100%.
  6. **`Hướng dẫn & Playbooks` (`PlaybooksGuideTab`):** Tài liệu trực quan thuần Java2D (`WrappedText` + `StructuredAdviceCard`, không `<html>`) kèm **5 Playbook 1-Click**: (A) Crawl chỉ đọc GET 100% (`HOLD_AT_PROXY`), (B) Crawl full + Chặn duyệt `POST/PUT/PATCH/DELETE` (`INTERCEPT_WAIT`), (C) Crawl theo mục tiêu Excel `{placeholder}` + `LIVE_ID_POOL`, (D) Kiểm thử phân quyền đa Role + `LOCK_2XX`, (E) Nhả hết về Nguyên bản (`NONE`).
  7. **`Cài đặt` (`BurpSettingsPanel`):** Cấu hình Target Scope & Host, Browser Agent & SPA, Form Auto-Fill, HTTP Header Filter, Protocol & CDP Sidecar.

### 2. Kiến trúc 2 Tầng Action Guardrail & Đồng bộ 0ms (`core/guardrail/*`, `core/sync/*`)
- **Tầng 1 (Pre-Flight & Proxy Gate):**
  - `HOLD_AT_PROXY`: Giữ an toàn tại Burp Proxy và trả về phản hồi ảo `HTTP/1.1 200 OK` (`X-Myth-Proxy-Hold: 1`, `HttpEncodingGuard.buildFullVirtual200OkHttpMessage`) giúp SPA không văng lỗi mạng hay hỏng state; `crawler-agent.js` nhận diện phản hồi ảo và hiển thị trạng thái trung tính.
  - `INTERCEPT_WAIT` (`ProxyInterceptQueue` + `InterceptQueueDialog`): Tạm giữ request trên hàng đợi `CompletableFuture` với **cơ chế Fail-Safe Timeout tự động `DROP`** (không bao giờ treo Burp Proxy), đẩy sự kiện **0ms (`InstantEventBus`)** tự động bung nhánh cây liên quan và gắn nhãn **`[CHỜ DUYỆT]`** mà không cướp focus hay bắt chuyển tab. Cho phép sửa Raw HTTP bảo toàn byte `ISO-8859-1` rồi chọn **`Gửi Server (FORWARD)`**, **`Lưu nháp (SAVE_DRAFT)`** hoặc **`Hủy Drop (DROP)`**.
- **Tầng 2 (Smart Replay & State Protection):**
  - `LOCK_2XX`: Khóa endpoint sau khi đã ghi nhận phản hồi `2xx` thành công đầu tiên.
  - `LIVE_ID_POOL` (`LiveIdPool`): Thu hoạch ID sống từ phản hồi JSON (`GET`/`POST`) và tự thế chỗ ID cũ trên đường dẫn khi replay.
  - `PRODUCER_RECREATE` (`ProducerRecreateEngine`): Ghép cặp API tạo (`POST`) với API tiêu thụ/xóa (`DELETE`/`PUT`).
- **Tương tác UI tường minh (`uiAction`):** `crawler-agent.js` (`resolveUiAction`) phân loại mọi thao tác thành `click | submit | delete | change | navigate` trên `/__myth_crawl/context` để `PolicyEvaluator` khớp chính xác cả Method lẫn hành vi giao diện.

### 3. 7 Luật Kiến trúc Cứng (7 Hard Engineering Invariants — Kiểm chứng tự động bằng `BlueprintGuardTests`)
1. **Law 1 — Color Sovereignty & WCAG AA (`>= 4.5:1`):** Chỉ duy nhất `ui/theme/Theme.java` được phép khởi tạo `new Color(...)`. Mọi `Theme.Token` (22 token x 7 biến thể Light & Dark) đều đạt độ tương phản chuẩn **WCAG AA `>= 4.5:1`** trên mọi bề mặt (`canvas`, `surface`, `surfaceAlt`, `fill`, `fillStrong`, `solidFill`).
2. **Law 2 — Zero FlatLaf:** Không sử dụng `com.formdev.flatlaf` ở bất kỳ đâu trong dự án.
3. **Law 3 — Zero Swing HTML:** Không dùng chuỗi `<html>` trong bất kỳ component Swing nào (`ui/**`); thay bằng `WrappedText` và `StructuredAdviceCard`.
4. **Law 4 — Vector Icons & Bundled OFL Fonts:** Không dùng ký tự trang trí Unicode/Emoji (`>= 0x2600` hoặc `0x2190..0x25FF`) trong `ui/**`; toàn bộ icon vẽ bằng Java2D vector (`VectorIcons.java`) kết hợp bộ font OFL đóng gói sẵn (`BeVietnamPro-*` & `JetBrainsMono-*` qua `FontManager.java`) hiển thị trọn vẹn dấu tiếng Việt.
5. **Law 5 — Single-Row Top Bar (`<= 1100px`):** Thanh điều khiển trên cùng luôn giữ 1 hàng với `preferredSize.width <= 1100px` ở cả Light & Dark Mode.
6. **Law 6 — Pure-Java HTTP Encoding Guard (`HttpEncodingGuard`):** Khử dấu ASCII an toàn (`asciiSafe`) và bảo toàn tuyệt đối byte `ISO-8859-1` khi đọc/sửa Raw HTTP (chống lỗi mojibake UTF-8).
7. **Law 7 — Pure-Java Core (`core/**`):** Toàn bộ gói `com.mythofcrawl.crawler.core.**` thuần Java 17 (`0` import `burp.api.montoya`, `javax.swing`, `java.awt`), giao tiếp với tầng UI qua `UiHost` (`BurpUiHost` / `HeadlessUiHost`).

### 4. Browser Agent thế hệ mới & Đa giao thức (`crawler-agent.js`, `proxy/*`, `excel/*`)
- **Visual Action Trail Replay & UI Spotlight Locator:** Ghi nhận `stepLocator` xuyên `open` & `closed` Shadow DOM và `iframe`, mở lại trình duyệt với hộp điều khiển nổi Shadow DOM (`#__myth_replay_host`) để chạy tự động hoặc khoanh vùng từng bước tới nút kích hoạt API.
- **SPA Routing, SimHash & Service Worker Bypass:** Không gọi `history.back()` phá state SPA; dùng **64-bit DOM SimHash**, `TreeWalker` 1 lượt, xử lý Modal/Portal, tự gỡ Service Worker và tự tạm dừng khi gặp CAPTCHA/WAF.
- **Giải mã `BROTLI` / `GZIP` / `DEFLATE`, WebSocket, GraphQL, Multipart & gRPC-Web:** Hỗ trợ đầy đủ qua `HtmlAgentInjector`, `WebSocketCaptureHandler`, `ParamExtractor`, `SimpleXlsxReader` (chống XXE/Zip-Bomb 40 MB) và `ReportExporter`.

---

## Cấu trúc thư mục

- `dist/theMythOfCrawl-crawler.jar` — File Extension `.jar` đã build sẵn để nạp vào Burp Suite.
- `lib/montoya-api.jar` — PortSwigger Burp Montoya API (`2025.12`) phục vụ biên dịch.
- `src/main/resources/` — `crawler-agent.js`, `version.properties` (`version=V_1.3_beta`), và `fonts/` (`BeVietnamPro-*.ttf`, `JetBrainsMono-*.ttf`).
- `src/main/java/com/mythofcrawl/crawler/`:
  - `core/` — Lõi thuần Java (`core/sync/`, `core/guardrail/`, `core/auth/`, `core/tree/`, `core/naming/`).
  - `bridge/` — Cầu nối `UiHost`, `BurpUiHost`, `HeadlessUiHost`.
  - `ui/` — Hệ thống giao diện (`ui/theme/`, `ui/kit/`, `ui/workspace/`, `ui/dialogs/`, `CrawlerTabPanel`, `PushLedgerPanel`, `BurpSettingsPanel`).
  - `excel/`, `model/`, `proxy/` — Bộ khớp Excel `{placeholder}`, mô hình dữ liệu, Proxy/Control Plane & Logger++ Extender Push.
- `src/test/java/com/mythofcrawl/crawler/`:
  - `BlueprintGuardTests.java` — Kiểm thử tự động 7 Luật Kiến trúc Cứng, WCAG AA Contrast Matrix, Guardrail Engine, 0ms Push Auto-Expand, và xuất ảnh chụp giao diện Headless Light/Dark PNG (`build/visual-snapshots/`).
  - `CrawlerUnitTests.java` (16 nhóm unit test lõi) & `DeepCrawlerTests.java` (18 nhóm test tích hợp Montoya API).
  - `AccountAndCoverageTests.java` (V_1.3): phạm vi function + đường dẫn cấm, tài khoản đang crawl (header, nhãn, phiên riêng), tách API theo tham số hàm, tự gộp/gộp tay ID, cho gửi thật 1 lần, mẫu trả lời giả, Excel theo tài khoản, thử quyền chéo, file HTML/JS.
  - `InventoryUpgradeTests.java` (V_1.2): đặt tên API, mã Inventory, ghi nhận Action bị giữ và trả slot in-flight, chuỗi cascade, đẩy Logger++ (thứ tự, làm mới phiên, kết quả), xuất `.xlsx` rồi nạp lại làm Excel chuẩn, quét JS theo method.
- `build.ps1` (Windows) / `build.sh` (Linux/macOS) — Biên dịch `--release 17 -Xlint:unchecked,deprecation`, chạy đủ 5 bộ test (`CrawlerUnitTests`, `DeepCrawlerTests`, `BlueprintGuardTests`, `InventoryUpgradeTests`, `AccountAndCoverageTests`) trước khi đóng gói `dist/theMythOfCrawl-crawler.jar`.
- `scripts/release-guard.ps1` — Chốt chặn phát hành bất biến (**Immutable Release Guard**) đọc `version.properties`, từ chối ghi đè hoặc xóa git tag/release đã tồn tại.

---

## Build & Kiểm chứng từ mã nguồn (Windows PowerShell)

Yêu cầu **JDK 17 trở lên**:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\release-guard.ps1 -Action check -RequireJar
```

Trên Linux/macOS: `./build.sh` (hoặc `./build.sh --no-jar` để chỉ biên dịch + chạy test).

Script `build.ps1` sẽ biên dịch toàn bộ mã nguồn và chạy `CrawlerUnitTests`, `DeepCrawlerTests`, `BlueprintGuardTests` (bao gồm kiểm tra 7 Luật và kết xuất ảnh chụp PNG Light/Dark tại `build\visual-snapshots\`); chỉ khi tất cả đều pass mới đóng gói `dist\theMythOfCrawl-crawler.jar`.
