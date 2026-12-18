package com.trilong.kpibackend.core.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.trilong.kpibackend.core.utils.ThuNhoAnh;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CloudinaryService — Service xử lý upload ảnh lên Cloudinary.
 *
 * <p>Hàm {@link #uploadImage(MultipartFile)} chịu trách nhiệm:
 * <ul>
 *   <li>Validate file đầu vào (không rỗng, đúng định dạng ảnh).</li>
 *   <li>Nén ảnh ngay trên máy chủ ({@link ThuNhoAnh#gonLai}) rồi đẩy lên Cloudinary,
 *       không kèm phép biến đổi nào (đỡ tốn credit).</li>
 *   <li>Tự làm bản thu nhỏ 200×200 tải lên cùng ({@link #DUOI_CO_THU_NHO}), để
 *       web và app không phải nhờ Cloudinary thu nhỏ (mỗi lần tốn 1 lượt biến đổi).</li>
 *   <li>Trả về {@code secure_url} (HTTPS) của ảnh sau khi upload.</li>
 * </ul>
 *
 * <p>Ảnh có mã cố định ({@link #uploadImage(MultipartFile, Long, String)}): app gửi
 * kèm một mã riêng cho từng tấm ảnh. Gửi lại bao nhiêu lần (mạng chập chờn,
 * điện thoại hết chờ trong khi máy chủ đã nhận xong) cũng ra đúng một ảnh, cùng
 * một đường dẫn — không còn sinh "ảnh mồ côi" (15/12/2026: ~700 ảnh mồ côi chỉ
 * trong hơn một tháng, nhiều báo cáo thực chiến thành "không có ảnh").
 *
 * <p>Hàm {@link #deleteImage(String)} để xoá ảnh cũ theo public_id khi cần thay thế.
 *
 * <p>18/12/2026: đã cấu hình Cloudflare R2 ({@link KhoAnhR2}) thì ảnh mới lưu lên R2
 * (nén và làm bản thu nhỏ y như trên), Cloudinary chỉ còn ảnh cũ. R2 lỗi thì tự
 * chuyển sang Cloudinary — chấm công không hỏng vì kho ảnh.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CloudinaryService {

    private final Cloudinary cloudinary;
    private final KhoAnhR2 r2;

    /**
     * Upload một file ảnh lên Cloudinary.
     *
     * @param file File ảnh nhận từ request (MultipartFile)
     * @return secure_url (HTTPS) của ảnh sau khi upload thành công
     * @throws IOException          nếu không đọc được bytes của file
     * @throws IllegalArgumentException nếu file rỗng hoặc không phải ảnh
     */
    public String uploadImage(MultipartFile file) throws IOException {
        return uploadImage(file, null, null);
    }

    /**
     * Đuôi tên ảnh gốc ĐÃ có bản thu nhỏ tự làm ({@code kpi-system/<mã>_g}). Web và
     * app thấy đuôi này thì lấy bản thu nhỏ ở {@code kpi-system/<mã>_t.jpg} và xem
     * lớn bằng chính ảnh gốc (đã nén ở máy chủ) — không nhờ Cloudinary biến đổi.
     * Ảnh cũ (tên UUID trơn) vẫn xin Cloudinary thu nhỏ như trước.
     * Hai tên chung 8 ký tự đầu nên don_anh.py giữ / dọn cả cặp.
     */
    public static final String DUOI_CO_THU_NHO = "_g";
    /** Đuôi tên bản thu nhỏ vuông 200×200 JPEG đi kèm ảnh gốc {@link #DUOI_CO_THU_NHO}. */
    public static final String DUOI_THU_NHO = "_t";

    /** Mã ảnh app gửi lên: chữ, số, gạch ngang, gạch dưới; 8–64 ký tự. */
    private static final Pattern MA_ANH_HOP_LE = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    /**
     * Tên ảnh cố định trên Cloudinary cho mã ảnh {@code maAnh} của người dùng
     * {@code userId}; null khi không có mã hoặc mã không hợp lệ (→ tên ngẫu nhiên).
     *
     * <p>Ghép cả mã người dùng để người này không thể đoán mã mà ghi đè ảnh của
     * người khác. Dạng UUID như ảnh cũ nên mọi chỗ đang đọc ảnh vẫn chạy.
     */
    public static String tenCoDinh(Long userId, String maAnh) {
        if (userId == null || maAnh == null || !MA_ANH_HOP_LE.matcher(maAnh).matches()) return null;
        return UUID.nameUUIDFromBytes(("anh:" + userId + ":" + maAnh).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Như {@link #uploadImage(MultipartFile)}, kèm mã ảnh do app tạo cho từng tấm.
     * Có mã hợp lệ thì tên ảnh cố định và KHÔNG ghi đè: ảnh đã có (lần gửi trước
     * điện thoại tưởng hỏng nhưng máy chủ đã nhận) thì Cloudinary trả lại đúng ảnh cũ.
     */
    @SuppressWarnings("unchecked")
    public String uploadImage(MultipartFile file, Long userId, String maAnh) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File ảnh không được để trống.");
        }

        String contentType = file.getContentType();
        if (contentType == null || !contentType.startsWith("image/")) {
            throw new IllegalArgumentException("Chỉ chấp nhận file ảnh (jpg, png, webp, ...).");
        }

        // Nén ngay trên máy chủ (PNG → JPEG, ngang ≤ 1920 px, xoay đứng theo EXIF),
        // KHÔNG nhờ Cloudinary biến đổi lúc tải lên: mỗi lần như vậy tốn 1 lượt
        // biến đổi, ~5.000 lượt/tháng ≈ 5 credit gói Free. Ảnh trên 10 MB Cloudinary
        // từ chối ("File size too large") nên luôn được nén.
        byte[] goc = file.getBytes();
        byte[] duLieu = ThuNhoAnh.gonLai(goc);
        if (duLieu != goc) {
            log.info("[Cloudinary] Đã nén ảnh {} byte còn {} byte", goc.length, duLieu.length);
        }

        String coDinh = tenCoDinh(userId, maAnh);
        String publicId = "kpi-system/" + (coDinh != null ? coDinh : UUID.randomUUID().toString());
        // Tên cố định: đã có thì giữ ảnh cũ, trả lại đường dẫn cũ
        boolean ghiDe = coDinh == null;

        // Bản thu nhỏ tự làm, tải lên TRƯỚC ảnh gốc: có ảnh "…_g" là chắc chắn có "…_t".
        // Không làm / không tải được thì ảnh gốc giữ tên cũ, web và app xin Cloudinary
        // thu nhỏ như trước — chấm công không bao giờ hỏng vì bản thu nhỏ.
        byte[] thuNho = ThuNhoAnh.anhVuong(duLieu, ThuNhoAnh.CANH_THU_NHO);

        if (r2.batBat()) {
            try {
                return taiLenR2(publicId, duLieu, thuNho, contentType);
            } catch (RuntimeException e) {
                log.error("[R2] Không tải được ảnh lên R2, chuyển sang Cloudinary: {}", e.getMessage());
            }
        }

        if (thuNho != null) {
            try {
                cloudinary.uploader().upload(thuNho, ObjectUtils.asMap(
                        "public_id", publicId + DUOI_THU_NHO,
                        "overwrite", ghiDe
                ));
                publicId += DUOI_CO_THU_NHO;
            } catch (IOException | RuntimeException e) {
                log.warn("[Cloudinary] Không tải được bản thu nhỏ, ảnh giữ tên cũ: {}", e.getMessage());
            }
        }

        Map<String, Object> uploadResult = cloudinary.uploader().upload(
                duLieu,
                ObjectUtils.asMap(
                        "public_id", publicId,
                        "overwrite", ghiDe
                )
        );

        String secureUrl = (String) uploadResult.get("secure_url");
        if (Boolean.TRUE.equals(uploadResult.get("existing"))) {
            log.info("[Cloudinary] Ảnh đã có từ lần gửi trước, dùng lại: {}", secureUrl);
        } else {
            log.info("[Cloudinary] Upload thành công: {}", secureUrl);
        }
        return secureUrl;
    }

    /**
     * Xoá ảnh khỏi Cloudinary theo public_id.
     * Dùng khi người dùng thay avatar mới (để dọn ảnh cũ).
     *
     * @param publicId public_id của ảnh cần xoá (lấy từ uploadResult khi upload)
     */
    /**
     * public_id của ảnh từ link Cloudinary, để xóa ảnh khi chỉ lưu link.
     * {@code https://res.cloudinary.com/<cloud>/image/upload/v1727/kpi-system/abc.jpg} → {@code kpi-system/abc}.
     * Link không phải của Cloudinary thì null.
     */
    public static String publicIdTuUrl(String url) {
        if (url == null) return null;
        int i = url.indexOf("/upload/");
        if (i < 0 || !url.contains("res.cloudinary.com/")) return null;
        String sau = url.substring(i + "/upload/".length());
        int hoi = sau.indexOf('?');
        if (hoi >= 0) sau = sau.substring(0, hoi);
        sau = sau.replaceFirst("^v\\d+/", "");
        int cham = sau.lastIndexOf('.');
        if (cham > sau.lastIndexOf('/')) sau = sau.substring(0, cham);
        return sau.isEmpty() ? null : sau;
    }

    /**
     * Lưu lên R2: bản thu nhỏ trước, rồi ảnh gốc {@code <tên>_g.<đuôi>} — có "_g" là có "_t".
     * Không làm được bản thu nhỏ (ảnh HEIC, WebP… máy chủ không đọc được) thì ảnh gốc
     * giữ tên trơn, web và app hiện thẳng ảnh gốc.
     */
    private String taiLenR2(String ten, byte[] duLieu, byte[] thuNho, String contentType) {
        String duoi = duoiAnh(duLieu, contentType);
        String goc = ten;
        if (thuNho != null) {
            r2.tai(ten + DUOI_THU_NHO + ".jpg", thuNho, "image/jpeg");
            goc += DUOI_CO_THU_NHO;
        }
        String url = r2.tai(goc + "." + duoi, duLieu, loaiNoiDung(duoi, contentType));
        log.info("[R2] Upload thành công: {}", url);
        return url;
    }

    /** Đuôi file theo mấy byte đầu (máy chủ thường đã đổi sang JPEG); không nhận ra thì theo loại app gửi. */
    static String duoiAnh(byte[] b, String contentType) {
        if (b != null && b.length > 3) {
            if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "jpg";
            if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
            if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return "gif";
            if (b.length > 11 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                    && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "webp";
        }
        if (contentType != null) {
            String loai = contentType.toLowerCase(java.util.Locale.ROOT);
            if (loai.contains("heic")) return "heic";
            if (loai.contains("heif")) return "heif";
            if (loai.contains("webp")) return "webp";
            if (loai.contains("png")) return "png";
            if (loai.contains("gif")) return "gif";
        }
        return "jpg";
    }

    private static String loaiNoiDung(String duoi, String contentType) {
        return switch (duoi) {
            case "jpg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> contentType != null && contentType.startsWith("image/") ? contentType : "image/" + duoi;
        };
    }

    /**
     * Xóa ảnh theo link, ảnh trên R2 hay Cloudinary đều được; ảnh gốc "_g" thì xóa luôn
     * bản thu nhỏ. Link lạ thì bỏ qua.
     */
    public void xoaTheoUrl(String url) {
        String khoa = r2.khoaTuUrl(url);
        if (khoa != null) {
            r2.xoa(khoa);
            int cham = khoa.lastIndexOf('.');
            String ten = cham > 0 ? khoa.substring(0, cham) : khoa;
            if (ten.endsWith(DUOI_CO_THU_NHO)) {
                r2.xoa(ten.substring(0, ten.length() - DUOI_CO_THU_NHO.length()) + DUOI_THU_NHO + ".jpg");
            }
            return;
        }
        String publicId = publicIdTuUrl(url);
        if (publicId != null) deleteImage(publicId);
    }

    /** Xóa ảnh; ảnh gốc có bản thu nhỏ tự làm thì xóa luôn bản thu nhỏ. */
    public void deleteImage(String publicId) {
        xoaMotAnh(publicId);
        if (publicId != null && publicId.endsWith(DUOI_CO_THU_NHO)) {
            xoaMotAnh(publicId.substring(0, publicId.length() - DUOI_CO_THU_NHO.length()) + DUOI_THU_NHO);
        }
    }

    private void xoaMotAnh(String publicId) {
        try {
            cloudinary.uploader().destroy(publicId, ObjectUtils.emptyMap());
            log.info("[Cloudinary] Xoá ảnh thành công: {}", publicId);
        } catch (IOException e) {
            log.warn("[Cloudinary] Không thể xoá ảnh {}: {}", publicId, e.getMessage());
        }
    }
}
