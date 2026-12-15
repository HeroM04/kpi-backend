package com.trilong.kpibackend.core.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.trilong.kpibackend.core.utils.ThuNhoAnh;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/**
 * CloudinaryService — Service xử lý upload ảnh lên Cloudinary.
 *
 * <p>Hàm {@link #uploadImage(MultipartFile)} chịu trách nhiệm:
 * <ul>
 *   <li>Validate file đầu vào (không rỗng, đúng định dạng ảnh).</li>
 *   <li>Nén ảnh ngay trên máy chủ ({@link ThuNhoAnh#gonLai}) rồi đẩy lên Cloudinary,
 *       không kèm phép biến đổi nào (đỡ tốn credit).</li>
 *   <li>Trả về {@code secure_url} (HTTPS) của ảnh sau khi upload.</li>
 * </ul>
 *
 * <p>Hàm {@link #deleteImage(String)} để xoá ảnh cũ theo public_id khi cần thay thế.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CloudinaryService {

    private final Cloudinary cloudinary;

    /**
     * Upload một file ảnh lên Cloudinary.
     *
     * @param file File ảnh nhận từ request (MultipartFile)
     * @return secure_url (HTTPS) của ảnh sau khi upload thành công
     * @throws IOException          nếu không đọc được bytes của file
     * @throws IllegalArgumentException nếu file rỗng hoặc không phải ảnh
     */
    @SuppressWarnings("unchecked")
    public String uploadImage(MultipartFile file) throws IOException {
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

        // Tạo public_id ngẫu nhiên để tránh trùng tên
        String publicId = "kpi-system/" + UUID.randomUUID();

        Map<String, Object> uploadResult = cloudinary.uploader().upload(
                duLieu,
                ObjectUtils.asMap(
                        "public_id", publicId,
                        "overwrite", true
                )
        );

        String secureUrl = (String) uploadResult.get("secure_url");
        log.info("[Cloudinary] Upload thành công: {}", secureUrl);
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

    @SuppressWarnings("unchecked")
    public void deleteImage(String publicId) {
        try {
            cloudinary.uploader().destroy(publicId, ObjectUtils.emptyMap());
            log.info("[Cloudinary] Xoá ảnh thành công: {}", publicId);
        } catch (IOException e) {
            log.warn("[Cloudinary] Không thể xoá ảnh {}: {}", publicId, e.getMessage());
        }
    }
}
