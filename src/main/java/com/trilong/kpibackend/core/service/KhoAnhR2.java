package com.trilong.kpibackend.core.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.net.URI;

/**
 * Kho ảnh Cloudflare R2 — nơi lưu ảnh MỚI từ 12/2026.
 *
 * <p>18/12/2026: Cloudinary gói Free vượt 25 credit (27,15). Credit tính cả dung
 * lượng lưu (cứ thêm ~1,8 GB ảnh mỗi tháng) lẫn băng thông tải ảnh về. R2 miễn phí
 * 10 GB lưu và KHÔNG tính tiền tải về, nên ảnh mới lưu ở đây; ảnh cũ vẫn nằm trên
 * Cloudinary, link cũ trong cơ sở dữ liệu giữ nguyên.
 *
 * <p>Bật bằng 5 biến môi trường trên Render (thiếu một cái là tắt, ảnh vẫn lên
 * Cloudinary như cũ): {@code R2_ACCOUNT_ID}, {@code R2_ACCESS_KEY_ID},
 * {@code R2_SECRET_ACCESS_KEY}, {@code R2_BUCKET}, {@code R2_PUBLIC_URL} (tên miền
 * công khai gắn với bucket, ví dụ {@code https://anh.trilongland.vn}).
 *
 * <p>Tên file giữ đúng kiểu Cloudinary: {@code kpi-system/<mã>_g.jpg} (ảnh gốc đã nén)
 * và {@code kpi-system/<mã>_t.jpg} (bản thu nhỏ 200×200). Web và app thấy đuôi
 * {@code _g} trên tên miền khác Cloudinary thì lấy bản {@code _t.jpg} cho ô nhỏ.
 */
@Service
@Slf4j
public class KhoAnhR2 {

    /** Ảnh không bao giờ đổi nội dung dưới cùng một tên — trình duyệt / CDN giữ lâu. */
    static final String GIU_LAU = "public, max-age=31536000, immutable";

    private final S3Client s3;
    private final String bucket;
    private final String congKhai;

    @Autowired
    public KhoAnhR2(@Value("${r2.account-id:}") String accountId,
                    @Value("${r2.access-key-id:}") String accessKeyId,
                    @Value("${r2.secret-access-key:}") String secretAccessKey,
                    @Value("${r2.bucket:}") String bucket,
                    @Value("${r2.public-url:}") String publicUrl) {
        boolean du = !trong(accountId) && !trong(accessKeyId) && !trong(secretAccessKey)
                && !trong(bucket) && !trong(publicUrl);
        this.bucket = trong(bucket) ? null : bucket.trim();
        this.congKhai = chuanGoc(publicUrl);
        if (!du || this.congKhai == null) {
            this.s3 = null;
            log.info("[R2] Chưa cấu hình đủ R2_* (hoặc R2_PUBLIC_URL sai) — ảnh mới vẫn lưu trên Cloudinary.");
            return;
        }
        this.s3 = S3Client.builder()
                .endpointOverride(URI.create("https://" + accountId.trim() + ".r2.cloudflarestorage.com"))
                .region(Region.of("auto"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKeyId.trim(), secretAccessKey.trim())))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .chunkedEncodingEnabled(false)
                        .build())
                // SDK từ 2.30 mặc định gửi kèm checksum kiểu mới; chỉ gửi khi bắt buộc cho chắc với R2
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build();
        log.info("[R2] Ảnh mới lưu lên R2, bucket {}, link {}", this.bucket, this.congKhai);
    }

    /** Dùng trong kiểm thử: S3Client giả. */
    KhoAnhR2(S3Client s3, String bucket, String publicUrl) {
        this.s3 = s3;
        this.bucket = bucket;
        this.congKhai = chuanGoc(publicUrl);
    }

    /** Đã cấu hình đủ để lưu ảnh lên R2 chưa. */
    public boolean batBat() {
        return s3 != null && bucket != null && congKhai != null;
    }

    /**
     * Tải một file lên R2, trả link công khai. Cùng tên thì ghi đè — tên ảnh cố định
     * (app gửi lại cùng một tấm) ra đúng nội dung cũ nên ghi đè không sao.
     *
     * @throws RuntimeException lỗi mạng / quyền / bucket — chỗ gọi tự chuyển sang Cloudinary
     */
    public String tai(String khoa, byte[] duLieu, String loaiNoiDung) {
        s3.putObject(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(khoa)
                        .contentType(loaiNoiDung)
                        .cacheControl(GIU_LAU)
                        .build(),
                RequestBody.fromBytes(duLieu));
        return congKhai + "/" + khoa;
    }

    /** Lưu một file chữ (báo cáo) KHÔNG giữ đệm, để mở link là thấy bản mới nhất. */
    public String taiVanBan(String khoa, String noiDung) {
        s3.putObject(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(khoa)
                        .contentType("text/plain; charset=utf-8")
                        .cacheControl("no-store")
                        .build(),
                RequestBody.fromBytes(noiDung.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return congKhai + "/" + khoa;
    }

    /** Link công khai của R2 (không có "/" cuối), null nếu chưa cấu hình. */
    public String goc() {
        return congKhai;
    }

    /** Khóa (tên file) của một link R2 của mình; link khác (Cloudinary, S3…) thì null. */
    public String khoaTuUrl(String url) {
        if (congKhai == null || url == null || !url.startsWith(congKhai + "/")) return null;
        String khoa = url.substring(congKhai.length() + 1);
        int cat = khoa.indexOf('?');
        if (cat >= 0) khoa = khoa.substring(0, cat);
        cat = khoa.indexOf('#');
        if (cat >= 0) khoa = khoa.substring(0, cat);
        return khoa.isEmpty() ? null : khoa;
    }

    /** Xóa một file; lỗi thì chỉ ghi log (xóa ảnh không bao giờ làm hỏng việc chính). */
    public void xoa(String khoa) {
        if (!batBat() || khoa == null) return;
        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(khoa).build());
            log.info("[R2] Đã xóa {}", khoa);
        } catch (RuntimeException e) {
            log.warn("[R2] Không xóa được {}: {}", khoa, e.getMessage());
        }
    }

    private static boolean trong(String s) {
        return s == null || s.isBlank();
    }

    /** "https://anh.trilongland.vn/" → "https://anh.trilongland.vn"; không phải https thì null. */
    static String chuanGoc(String url) {
        if (trong(url)) return null;
        String s = url.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.startsWith("https://") && s.length() > "https://".length() ? s : null;
    }
}
