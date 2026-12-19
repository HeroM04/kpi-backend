package com.trilong.kpibackend.core.service;

import com.trilong.kpibackend.core.utils.GioVN;
import com.trilong.kpibackend.core.utils.ThuNhoAnh;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chuyển ảnh CŨ từ Cloudinary sang R2 (12/2026: Cloudinary gói Free vượt credit, ảnh mới
 * đã lên R2 từ 18/12). Chạy nền trên một luồng riêng sau khi máy chủ khởi động:
 *
 * <ol>
 *   <li>Tìm link Cloudinary trong 6 cột ảnh ({@link #COT_ANH}), ảnh đại diện trước (hiện
 *       ở khắp nơi), rồi chấm công, thực chiến... mỗi bảng từ bản ghi mới nhất.</li>
 *   <li>Tải ảnh gốc (không xin biến đổi → không tốn lượt biến đổi), gọn lại và làm bản thu
 *       nhỏ như ảnh mới, lưu lên R2 tên {@code kpi-system/<tên cũ>_g.<đuôi>} + {@code _t.jpg}.</li>
 *   <li>Thay link cũ bằng link R2 ở MỌI cột có link đó.</li>
 * </ol>
 *
 * <p>KHÔNG xóa ảnh trên Cloudinary: link cũ vẫn mở được (app còn giữ trong bộ nhớ đệm),
 * xóa là việc riêng khi người quản lý đồng ý. Máy chủ khởi động lại thì chạy tiếp từ chỗ
 * còn link Cloudinary. Nghỉ giờ chấm công vào / ra và chạy không quá nửa sức máy để không
 * làm chậm app của nhân viên.
 */
@Service
@Slf4j
public class ChuyenAnhCuSangR2 {

    /** Bảng / cột lưu link ảnh; feedbacks.image_urls có thể nhiều link cách nhau dấu phẩy. */
    static final List<String[]> COT_ANH = List.of(
            new String[]{"users", "avatar_url"},
            new String[]{"checkin_logs", "photo_url"},
            new String[]{"field_battles", "photo_url"},
            new String[]{"social_posts", "screenshot_url"},
            new String[]{"training_one_on_one", "photo_url"},
            new String[]{"feedbacks", "image_urls"}
    );

    static final Pattern LINK_CLOUDINARY = Pattern.compile("https://res\\.cloudinary\\.com/[^\\s,\"'\\[\\]]+");

    private static final int MOI_LUOT = 100;
    /** Giờ VN nghỉ: chấm công vào ≈ 8:00–9:00, ra ≈ 17:00–18:30. */
    private static final LocalTime[][] GIO_NGHI = {
            {LocalTime.of(7, 45), LocalTime.of(9, 15)},
            {LocalTime.of(16, 50), LocalTime.of(18, 40)},
    };

    private final JdbcTemplate jdbc;
    private final KhoAnhR2 r2;
    private final CloudinaryService anh;
    private final boolean bat;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** Link không chuyển được hẳn (Cloudinary báo không còn ảnh, ảnh hỏng): không thử lại trong lần chạy này. */
    final Set<String> boQua = ConcurrentHashMap.newKeySet();
    private volatile boolean dung;
    private volatile Thread luong;
    int daChuyen;
    int loi;

    public ChuyenAnhCuSangR2(JdbcTemplate jdbc, KhoAnhR2 r2, CloudinaryService anh,
                             @Value("${r2.chuyen-anh-cu:true}") boolean bat) {
        this.jdbc = jdbc;
        this.r2 = r2;
        this.anh = anh;
        this.bat = bat;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void batDau() {
        if (!bat || !r2.batBat()) {
            log.info("[R2] Không chuyển ảnh cũ (tắt hoặc chưa cấu hình R2).");
            return;
        }
        Thread t = new Thread(this::chay, "chuyen-anh-r2");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        luong = t;
        t.start();
    }

    @PreDestroy
    public void dung() {
        dung = true;
        Thread t = luong;
        if (t != null) t.interrupt();
    }

    private void chay() {
        try {
            ngu(Duration.ofMinutes(2)); // để máy chủ khởi động xong, phục vụ app trước
            log.info("[R2] Bắt đầu chuyển ảnh cũ từ Cloudinary sang R2.");
            // Mỗi vòng đi hết các bảng; vòng sau chỉ còn link vừa bị ghi đè lại hoặc lỗi tạm
            while (!dung) {
                int truoc = daChuyen;
                boolean conLoiTam = motVong();
                if (daChuyen == truoc && !conLoiTam) break;
                if (daChuyen == truoc) ngu(Duration.ofMinutes(10));
            }
            log.info("[R2] Xong chuyển ảnh cũ: {} ảnh, {} link bỏ qua.", daChuyen, boQua.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("[R2] Dừng chuyển ảnh cũ vì lỗi: {}", e.getMessage(), e);
        }
    }

    /** Một vòng qua cả 6 cột. Trả về true nếu còn link lỗi tạm thời (cần vòng sau). */
    boolean motVong() throws InterruptedException {
        boolean conLoiTam = false;
        for (String[] bc : COT_ANH) {
            long sau = Long.MAX_VALUE;
            while (!dung) {
                List<Map<String, Object>> hang = jdbc.queryForList(
                        "select id, " + bc[1] + " as link from " + bc[0]
                                + " where strpos(" + bc[1] + ", 'res.cloudinary.com/') > 0 and id < ?"
                                + " order by id desc limit " + MOI_LUOT, sau);
                if (hang.isEmpty()) break;
                for (Map<String, Object> h : hang) {
                    sau = ((Number) h.get("id")).longValue();
                    for (String cu : timLink((String) h.get("link"))) {
                        if (dung) return conLoiTam;
                        if (boQua.contains(cu)) continue;
                        choHetGioNghi();
                        long batDau = System.nanoTime();
                        if (chuyenMot(cu) == KetQua.LOI_TAM) conLoiTam = true;
                        // Chạy không quá nửa sức: nghỉ bằng thời gian vừa làm, ít nhất 0,3 giây
                        long lam = (System.nanoTime() - batDau) / 1_000_000;
                        ngu(Duration.ofMillis(Math.max(300, lam)));
                    }
                }
            }
        }
        return conLoiTam;
    }

    enum KetQua { XONG, BO_QUA, LOI_TAM }

    /** Chuyển một ảnh: tải về, lưu R2, thay link ở mọi cột. */
    KetQua chuyenMot(String cu) throws InterruptedException {
        String ten = tenTrenR2(cu);
        if (ten == null) {
            boQua.add(cu);
            return KetQua.BO_QUA;
        }
        byte[] goc;
        String loai;
        try {
            HttpResponse<byte[]> tl = taiVe(cu);
            int ma = tl.statusCode();
            if (ma == 404 || ma == 410) {
                log.warn("[R2] Cloudinary không còn ảnh {} — bỏ qua.", cu);
                boQua.add(cu);
                return KetQua.BO_QUA;
            }
            if (ma != 200) {
                loi++;
                log.warn("[R2] Cloudinary trả {} cho {} — thử lại sau.", ma, cu);
                ngu(Duration.ofMinutes(ma == 420 || ma == 429 || ma == 401 || ma == 403 ? 10 : 1));
                return KetQua.LOI_TAM;
            }
            goc = tl.body();
            loai = tl.headers().firstValue("Content-Type").orElse("image/jpeg");
        } catch (IOException e) {
            loi++;
            log.warn("[R2] Không tải được {}: {} — thử lại sau.", cu, e.getMessage());
            ngu(Duration.ofSeconds(30));
            return KetQua.LOI_TAM;
        }
        if (goc == null || goc.length == 0) {
            boQua.add(cu);
            return KetQua.BO_QUA;
        }

        byte[] duLieu;
        try {
            duLieu = ThuNhoAnh.gonLai(goc);
        } catch (IOException | RuntimeException e) {
            duLieu = goc; // ảnh lạ máy chủ không đọc được: giữ nguyên như Cloudinary đang lưu
        }
        byte[] thuNho = ThuNhoAnh.anhVuong(duLieu, ThuNhoAnh.CANH_THU_NHO);

        String moi;
        try {
            moi = anh.taiLenR2(ten, duLieu, thuNho, loai);
        } catch (RuntimeException e) {
            loi++;
            log.warn("[R2] Không lưu được lên R2 {}: {} — thử lại sau.", cu, e.getMessage());
            ngu(Duration.ofMinutes(1));
            return KetQua.LOI_TAM;
        }

        int soCho = 0;
        for (String[] bc : COT_ANH) {
            soCho += jdbc.update("update " + bc[0] + " set " + bc[1] + " = replace(" + bc[1] + ", ?, ?)"
                    + " where strpos(" + bc[1] + ", ?) > 0", cu, moi, cu);
        }
        daChuyen++;
        if (daChuyen % 100 == 0) {
            log.info("[R2] Đã chuyển {} ảnh cũ sang R2 ({} lỗi tạm).", daChuyen, loi);
        }
        if (soCho == 0) {
            log.info("[R2] {} đã đổi trước khi kịp thay link (ảnh R2 thừa: {}).", cu, moi);
        }
        return KetQua.XONG;
    }

    HttpResponse<byte[]> taiVe(String url) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(60))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    /** Các link Cloudinary trong một ô (một link, hoặc nhiều link cách nhau dấu phẩy). */
    static List<String> timLink(String o) {
        if (o == null) return List.of();
        Set<String> ra = new LinkedHashSet<>();
        Matcher m = LINK_CLOUDINARY.matcher(o);
        while (m.find()) ra.add(m.group());
        return new ArrayList<>(ra);
    }

    /**
     * Tên trên R2 (chưa có đuôi) cho ảnh Cloudinary: giữ public_id cũ, bỏ "_g" nếu ảnh đã có
     * bản thu nhỏ tự làm — R2 thêm lại "_g" khi làm được bản thu nhỏ.
     * {@code …/upload/v17/kpi-system/abc.png} → {@code kpi-system/abc}.
     */
    static String tenTrenR2(String url) {
        String id = CloudinaryService.publicIdTuUrl(url);
        if (id == null || id.contains("..") || id.startsWith("/")) return null;
        if (id.endsWith(CloudinaryService.DUOI_CO_THU_NHO)) {
            id = id.substring(0, id.length() - CloudinaryService.DUOI_CO_THU_NHO.length());
        }
        return id.isEmpty() ? null : id;
    }

    static boolean laGioNghi(LocalTime gio) {
        for (LocalTime[] k : GIO_NGHI) {
            if (!gio.isBefore(k[0]) && gio.isBefore(k[1])) return true;
        }
        return false;
    }

    private void choHetGioNghi() throws InterruptedException {
        while (!dung && laGioNghi(ZonedDateTime.now(GioVN.VN).toLocalTime())) {
            ngu(Duration.ofMinutes(5));
        }
    }

    void ngu(Duration d) throws InterruptedException {
        Thread.sleep(d.toMillis());
    }
}
