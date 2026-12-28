# SIn. — Architectural Laser Survey Suite (NF-274S · SketchUp 2025 · Android)

Bộ ứng dụng đo hiện trạng kiến trúc trực tiếp bằng thước laser Bluetooth **NOYAFA NF-274S / NF-273L**, đồng bộ hai chiều giữa **SketchUp 2025 (All-in-One Plugin)** và **Android** theo phong cách giao diện **Swiss Micrographics** (3 chế độ: Trắng · Darkmode · Bảng xanh kỹ thuật).

## Tính năng chính (`v4.2.2`)

### 1. Điều khiển thước laser NF-274S (BLE GATT `FFF0 / FFF6 / FFF7`)
- **Đo 1 phát · tự tắt (`AA 55 83 00 0D 71`)**: 1 lần bấm cho duy nhất 1 số đo và tự tắt tia laser, có khóa chống bấm đúp và nút **Bật tia ngắm / Tắt laser** riêng.
- **Đo liên tiếp (`LIVE`) + `Lấy số đo`**: hiển thị số đo biến thiên trực tiếp ~2 lần/giây mà không tự chốt vào bản vẽ; chỉ nhập khi bấm **Lấy số đo**, tự xả FIFO khi dừng giữa chừng.
- **Đồng bộ mốc đo tự động** (`Đầu thước ⇤` / `Đuôi thước ⇥`) theo thời gian thực từ cờ phần cứng `S0 & 0x40`.
- **Giọng đọc tiếng Việt miền Bắc (Ngọc Huyền 2.0)**: mặc định đọc từng chữ số theo `MM` (tùy chọn bật/tắt đuôi `"mi li mét"`), kèm bộ đệm RAM/đĩa phát tức thì.

### 2. SketchUp 2025 Plugin (All-in-One `.rbz`)
- **Quản lý & sao lưu theo Dự án (`C1 · DỰ ÁN`)**: phân cấp **Dự án → Bản vẽ / File `.skp` + Bảng đo `.csv` + `.sin.json`**, tự động sao lưu song song vào `%APPDATA%\SInLaser\Projects\<TênDựÁn>\` và gương lên `H:\My Drive\SIn Projects\<TênDựÁn>\`. Hỗ trợ **khóa chống xóa (`🔒/🔓`)** cho cả dự án lẫn từng bản vẽ lẻ, lưu nhanh file `.skp` + số đo vào đúng dự án đang làm việc, mở trực tiếp 2D/3D lên SketchUp và **đồng bộ 2 chiều theo thời gian thực với Android**.
- **Phím tắt bàn phím toàn cục (Settings ⚙ → Shortcuts)**: gán phím tùy ý cho mọi thao tác (`Bật tia ngắm`, `Tắt laser`, `Đo 1 phát`, `Đo liên tiếp`, `Lấy số đo`, `Tạo hồ sơ bản vẽ mới`, `Phác Line/HCN`, `Chọn cạnh`, cụm hướng `+X/-X/+Y/-Y/+Z/-Z`...), có **hiệu ứng nhấn phím đồng bộ tức thì (<3ms)** trên giao diện theo đúng theme đang chọn.
- **Cụm điều hướng trực quan 2D + Trục Z**: bố trí 4 mũi tên `+X / -X / +Y / -Y` dạng chữ thập 2D và cột `+Z / -Z` bên phải, gán phím tắt riêng từng hướng.
- **Chọn cạnh 1 click hiện xanh ngay**: tự động trả tiêu điểm về khung nhìn SketchUp giúp click 1 lần trên cạnh là sáng xanh ngay lập tức.
- **Draft 2D → Gán cạnh laser**: vẽ phác nhanh mặt bằng 2D (`✎ PHÁC LINE` / `▭ PHÁC HCN`) → click chọn bất kỳ cạnh nào → bấm đo trên thước laser để tự nhập kích thước vào cạnh đó:
  - Tự scale toàn bản vẽ ở cạnh đo đầu tiên.
  - Giữ vuông góc 90° cho phòng chữ nhật / chữ L, hỗ trợ `Ctrl+Z` 1 bước và đảo đầu cố định.
- **Chuẩn Units & DIM kiến trúc mặc định**: tự cấu hình `Decimal · Millimeters · 0 · m² (0.00) · m³ (0.00) · Snap 1mm · tắt Display units format · Angle 0.0 / 15.0` và tạo đường DIM chuẩn **Slash · Align to dimension line · Centered**.
- **Nhập VCB tự động & Dựng 2D/3D liền mạch**: tự dựng nhóm chuẩn `SIn_Tuong`, `SIn_San`, `SIn_Tran`, `SIn_Dam`, `SIn_Cua`, `SIn_Lines`, `SIn_Dim`.

### 3. Ứng dụng Android (BOLDR Field CAD Workflow)
- **Quản lý bản đo theo Dự án & Khóa chống xóa (`C1 · DỰ ÁN`)**: tổ chức bản vẽ 2 cấp (**Dự án → Các bản vẽ lẻ**), hỗ trợ **khóa (`🔒/🔓`) chống xóa** cho từng dự án hoặc từng bản vẽ lẻ, xóa dự án / xóa bản vẽ lẻ có hộp thoại xác nhận, sao lưu liên tục lên **Google Drive** và **đồng bộ 2 chiều trực tiếp với SketchUp PC (`⇄ ĐỒNG BỘ PC`)**.
- **Ưu tiên tối đa khung hình bản vẽ ở cả màn hình Dọc & Ngang**: **ẩn hoàn toàn thanh trạng thái Android (status bar)**, đưa đồng hồ + % pin siêu gọn (xếp 2 dòng trên/dưới màu xám nhạt) ngay bên phải logo `SIn.`, thanh tiêu đề siêu gọn 1 hàng, hỗ trợ xoay ngang không ngắt kết nối BLE (`configChanges`), chế độ **toàn màn hình (`⛶`)**, **màn hình Dọc** dùng khay điều khiển thu gọn 1 hàng (`▲/▼`) để nhường ~82% chiều cao cho bản vẽ, **màn hình Ngang** chuyển sang bố cục chia đôi với bản vẽ chiếm trọn ~90% khung hình bên trái và thanh công cụ thu gọn `54dp` bên phải.
- **Vẽ phác trực tiếp (`✎ VẼ PHÁC`)**: chạm từng góc tự bắt thẳng `H/V` và khép kín phòng, hoặc tạo nhanh khung `▭ PHÒNG HCN` / `⌐ CHỮ L`.
- **Chạm cạnh → Bắn laser (`⌖ CHỌN & ĐO`)**: cạnh đầu tự scale toàn phòng, các cạnh tiếp theo co giãn giữ vuông góc 90°, chuyển sang **màu xanh lá** khi đã chốt, tự chuyển sang cạnh kế tiếp và hiển thị đường DIM gạch chéo `/` xoay song song cạnh.
- Hỗ trợ đầy đủ: **CT (cao trần)**, **dầm (CD, độ rộng, xoay/kéo vị trí)**, **cửa sổ (CB, CC)**, **cửa đi (CC)**, **đo góc tường chéo (`GÓC Δ`)**, sao lưu tự động lên **Google Drive** và xuất **SketchUp 2D/3D (`.rb`) · DXF · CSV · `.sin.json`**.
- **Tự động cập nhật OTA trực tiếp từ GitHub Releases** trên cả SketchUp và Android.

## Tải bản cài đặt
Tải file mới nhất tại trang **[GitHub Releases](https://github.com/doanlongarx/SIn/releases/latest)**:
- **SketchUp 2025**: `SIn_SketchUp_v4.2.1.rbz` (*Extensions → Extension Manager → Install Extension*)
- **Android**: `SIn-Android-v4.2.2.apk`
