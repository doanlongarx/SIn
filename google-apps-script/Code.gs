/**
 * SIn — Personal Google Drive Auto-Backup Web App (Google Apps Script)
 *
 * HƯỚNG DẪN CÀI ĐẶT (1 LẦN DUY NHẤT - ~2 PHÚT):
 * 1. Mở https://script.google.com (đăng nhập bằng tài khoản Google muốn lưu bản vẽ).
 * 2. Bấm "Dự án mới" (New project), xóa toàn bộ code cũ và dán toàn bộ file này vào.
 * 3. Đổi SIN_PASSWORD bên dưới thành mật khẩu bạn tự chọn (và tùy chọn điền SIN_EMAIL).
 * 4. Bấm "Triển khai" (Deploy) -> "Tùy chọn triển khai mới" (New deployment):
 *      - Chọn loại: "Ứng dụng web" (Web app)
 *      - Thực thi dưới dạng (Execute as): "Tôi" (Me)
 *      - Người có quyền truy cập (Who has access): "Bất kỳ ai" (Anyone)
 * 5. Bấm "Triển khai", cấp quyền Google Drive khi được hỏi, rồi copy đường link Web App
 *    (dạng https://script.google.com/macros/s/...../exec) dán vào app SIn trên điện thoại/MiPad.
 *
 * Mọi bản vẽ sẽ tự động lưu vào thư mục "SIn Projects" trên Google Drive của bạn!
 */

// === CẤU HÌNH TÀI KHOẢN & MẬT KHẨU SAO LƯU ===
const SIN_EMAIL = ""; // Để trống = tự khớp đúng Gmail chủ tài khoản tạo Script này (hoặc điền vd: "tenban@gmail.com")
const SIN_PASSWORD = "123456"; // <-- ĐỔI THÀNH MẬT KHẨU RIÊNG CỦA BẠN TRƯỚC KHI DEPLOY!
const SIN_FOLDER_NAME = "SIn Projects";

function doGet(e) {
  return jsonOut({
    ok: true,
    app: "SIn Google Drive Sync",
    folder: SIN_FOLDER_NAME,
    message: "SIn Drive Web App is running. Use SIn-Android to sign in."
  });
}

// Chạy hàm này 1 lần trong trình chỉnh sửa script.google.com để Google hiện đúng hộp thoại cấp quyền ĐỌC + GHI Drive
function capQuyenGhiDrive() {
  const folder = getOrCreateSInFolder();
  const tmp = folder.createFile("_sin_auth_test.tmp", "ok", MimeType.PLAIN_TEXT);
  tmp.setContent("ok_write");
  tmp.setTrashed(true);
  Logger.log("Đã cấp đủ quyền Đọc + Ghi cho thư mục: " + folder.getName());
}

function doPost(e) {
  try {
    const raw = (e && e.postData && e.postData.contents) ? e.postData.contents : "{}";
    const req = JSON.parse(raw);

    const authErr = verifyAuth(req.email || "", req.password || "");
    if (authErr) {
      return jsonOut({ ok: false, error: authErr });
    }

    const action = String(req.action || "").toLowerCase();
    const folder = getOrCreateSInFolder();

    if (action === "login") {
      const ownerEmail = getOwnerEmail();
      const files = listProjectFiles(folder);
      return jsonOut({
        ok: true,
        email: ownerEmail || String(req.email || "").trim(),
        displayName: "Google Drive · " + SIN_FOLDER_NAME,
        folderName: SIN_FOLDER_NAME,
        fileCount: files.length
      });
    }

    if (action === "save") {
      const fileName = sanitizeFileName(req.fileName || "SIn_Project.sin.json");
      const content = String(req.content || "{}");
      const fileId = String(req.fileId || "").trim();

      let targetFile = null;
      if (fileId) {
        try {
          const existing = DriveApp.getFileById(fileId);
          if (existing && !existing.isTrashed()) {
            targetFile = existing;
          }
        } catch (err) {
          targetFile = null;
        }
      }

      // Avoid duplicates across multiple devices (Huawei + MiPad) by matching same filename in SIn Projects
      if (!targetFile) {
        const it = folder.getFilesByName(fileName);
        if (it.hasNext()) {
          targetFile = it.next();
        }
      }

      if (targetFile) {
        targetFile.setContent(content);
        if (targetFile.getName() !== fileName) {
          targetFile.setName(fileName);
        }
      } else {
        targetFile = folder.createFile(fileName, content, MimeType.PLAIN_TEXT);
      }

      return jsonOut({
        ok: true,
        fileId: targetFile.getId(),
        name: targetFile.getName(),
        modifiedTime: targetFile.getLastUpdated().toISOString()
      });
    }

    if (action === "list") {
      return jsonOut({
        ok: true,
        files: listProjectFiles(folder)
      });
    }

    if (action === "download") {
      const fileId = String(req.fileId || "").trim();
      if (!fileId) {
        return jsonOut({ ok: false, error: "Thiếu fileId" });
      }
      const file = DriveApp.getFileById(fileId);
      if (!file || file.isTrashed()) {
        return jsonOut({ ok: false, error: "Không tìm thấy file trên Drive" });
      }
      return jsonOut({
        ok: true,
        fileId: file.getId(),
        name: file.getName(),
        content: file.getBlob().getDataAsString("UTF-8")
      });
    }

    return jsonOut({ ok: false, error: "Hành động không hợp lệ: " + action });
  } catch (err) {
    return jsonOut({ ok: false, error: "Lỗi Script: " + (err && err.message ? err.message : String(err)) });
  }
}

function getOwnerEmail() {
  try {
    return (Session.getEffectiveUser().getEmail() || Session.getActiveUser().getEmail() || "").trim();
  } catch (e) {
    return "";
  }
}

function verifyAuth(inputEmail, inputPassword) {
  const pwd = String(inputPassword || "");
  if (!pwd || pwd !== String(SIN_PASSWORD)) {
    return "Sai mật khẩu sao lưu SIn";
  }
  const expectedEmail = (SIN_EMAIL || getOwnerEmail() || "").trim().toLowerCase();
  const givenEmail = String(inputEmail || "").trim().toLowerCase();
  if (expectedEmail && givenEmail && expectedEmail !== givenEmail) {
    return "Sai email tài khoản Google (Script thuộc về " + expectedEmail + ")";
  }
  return null;
}

function getOrCreateSInFolder() {
  const it = DriveApp.getFoldersByName(SIN_FOLDER_NAME);
  while (it.hasNext()) {
    const f = it.next();
    if (!f.isTrashed()) return f;
  }
  return DriveApp.createFolder(SIN_FOLDER_NAME);
}

function listProjectFiles(folder) {
  const out = [];
  const it = folder.getFiles();
  while (it.hasNext()) {
    const f = it.next();
    if (f.isTrashed()) continue;
    const nm = f.getName();
    if (nm.toLowerCase().endsWith(".json")) {
      out.push({
        id: f.getId(),
        name: nm,
        modifiedTime: f.getLastUpdated().toISOString()
      });
    }
  }
  out.sort(function (a, b) {
    return a.modifiedTime < b.modifiedTime ? 1 : (a.modifiedTime > b.modifiedTime ? -1 : 0);
  });
  return out;
}

function sanitizeFileName(name) {
  const cleaned = String(name || "").replace(/[\\/:*?"<>|]+/g, "_").trim();
  if (!cleaned) return "SIn_Project.sin.json";
  return cleaned.toLowerCase().endsWith(".json") ? cleaned : (cleaned + ".sin.json");
}

function jsonOut(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
