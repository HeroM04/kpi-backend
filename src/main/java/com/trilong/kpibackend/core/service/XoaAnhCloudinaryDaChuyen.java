package com.trilong.kpibackend.core.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.trilong.kpibackend.core.utils.GioVN;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Xóa trên Cloudinary những ảnh KPI đã có bản trên R2 (19/12/2026: {@link ChuyenAnhCuSangR2}
 * đã chuyển hết, Cloudinary vẫn tính ~4,8 credit lưu trữ cho bản cũ). Người quản lý đồng ý
 * xóa ngày 19/12/2026.
 *
 * <p>Chạy một lần sau mỗi lần máy chủ khởi động, dùng khóa Cloudinary đã cấu hình sẵn:
 * <ol>
 *   <li>Chỉ chạy khi cơ sở dữ liệu KHÔNG còn link Cloudinary nào (chuyển xong hẳn).</li>
 *   <li>Đọc danh sách ảnh trong {@code kpi-system/}. Một ảnh chỉ bị xóa khi cơ sở dữ liệu có
 *       link R2 cùng mã VÀ mở được link R2 đó. Bản thu nhỏ {@code _t} đi theo ảnh gốc.</li>
 *   <li>Ảnh không có bản R2 (mồ côi), video, ảnh ngoài kpi-system/: giữ nguyên.</li>
 *   <li>Số cần xóa vượt {@link #TOI_DA} là bất thường: không xóa gì.</li>
 * </ol>
 * Kết quả và số credit ghi ra {@code <R2>/bao-cao/don-cloudinary.txt}. Đã xóa hết thì lần
 * khởi động sau không còn gì để xóa. Tắt bằng R2_XOA_CLOUDINARY=false.
 */
@Service
@Slf4j
public class XoaAnhCloudinaryDaChuyen {

    static final int TOI_DA = 12000;
    static final String THU_MUC = "kpi-system/";
    static final String BAO_CAO = "bao-cao/don-cloudinary.txt";

    private final Cloudinary cloudinary;
    private final KhoAnhR2 r2;
    private final JdbcTemplate jdbc;
    private final boolean bat;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    /** Nội dung báo cáo lần chạy gần nhất, để ghi kèm số credit theo dõi mỗi giờ. */
    private volatile String ketQua = "";

    public XoaAnhCloudinaryDaChuyen(Cloudinary cloudinary, KhoAnhR2 r2, JdbcTemplate jdbc,
                                    @Value("${r2.xoa-cloudinary:true}") boolean bat) {
        this.cloudinary = cloudinary;
        this.r2 = r2;
        this.jdbc = jdbc;
        this.bat = bat;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void batDau() {
        if (!bat || !r2.batBat()) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(Duration.ofMinutes(3).toMillis());
                chay();
                theoDoiCredit();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.error("[Cloudinary] Dọn ảnh đã chuyển R2 lỗi: {}", e.getMessage(), e);
                ghiBaoCao("LỖI: " + e.getMessage());
            }
        }, "xoa-cloudinary-da-chuyen");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Trả về số ảnh đã xóa (0 khi không làm gì). */
    int chay() throws Exception {
        long conCloudinary = demLinkCloudinary();
        if (conCloudinary > 0) {
            String s = "Chưa xóa: cơ sở dữ liệu còn " + conCloudinary + " link Cloudinary (chưa chuyển xong sang R2).";
            log.info("[Cloudinary] {}", s);
            ghiBaoCao(s);
            return 0;
        }

        Map<String, String> linkR2 = linkR2TheoMa();
        List<Map<String, Object>> ds = docHet();

        // Mỗi mã kiểm tra một lần
        Map<String, Boolean> coBan = new HashMap<>();
        for (Map<String, Object> r : ds) {
            String ma = maCua((String) r.get("public_id"));
            if (ma != null && linkR2.containsKey(ma)) coBan.put(ma, null);
        }
        ExecutorService nhom = Executors.newFixedThreadPool(8);
        try {
            Map<String, Future<Boolean>> viec = new HashMap<>();
            for (String ma : coBan.keySet()) viec.put(ma, nhom.submit(() -> moDuoc(linkR2.get(ma))));
            for (Map.Entry<String, Future<Boolean>> e : viec.entrySet()) coBan.put(e.getKey(), e.getValue().get());
        } finally {
            nhom.shutdownNow();
        }

        List<String> seXoa = new ArrayList<>();
        long byteXoa = 0;
        int moCoi = 0;
        long byteMoCoi = 0;
        int khongMo = 0;
        Map<String, int[]> moCoiTheoThang = new TreeMap<>();
        for (Map<String, Object> r : ds) {
            String pid = (String) r.get("public_id");
            long b = r.get("bytes") instanceof Number n ? n.longValue() : 0;
            String ma = maCua(pid);
            Boolean co = ma == null ? null : coBan.get(ma);
            if (Boolean.TRUE.equals(co)) {
                seXoa.add(pid);
                byteXoa += b;
            } else if (ma != null && linkR2.containsKey(ma)) {
                khongMo++; // có link R2 mà không mở được: giữ cho chắc
            } else {
                moCoi++;
                byteMoCoi += b;
                String thang = String.valueOf(r.get("created_at"));
                moCoiTheoThang.computeIfAbsent(thang.length() >= 7 ? thang.substring(0, 7) : "?", k -> new int[1])[0]++;
            }
        }

        StringBuilder bc = new StringBuilder();
        bc.append("Ảnh trong kpi-system/ trên Cloudinary: ").append(ds.size()).append('\n');
        bc.append("Có bản trên R2 → xóa: ").append(seXoa.size()).append(" ảnh, ").append(mb(byteXoa)).append('\n');
        bc.append("Mồ côi (không có bản R2) → giữ: ").append(moCoi).append(" ảnh, ").append(mb(byteMoCoi))
                .append(" ").append(theoThang(moCoiTheoThang)).append('\n');
        bc.append("Có link R2 nhưng không mở được → giữ: ").append(khongMo).append('\n');

        if (seXoa.isEmpty()) {
            // Máy chủ khởi động lại sau khi đã xóa xong: giữ báo cáo lần xóa, không ghi đè bằng "ĐÃ XÓA: 0"
            String cu = docBaoCaoCu();
            if (cu.contains("ĐÃ XÓA:")) {
                ketQua = cu;
                log.info("[Cloudinary] Không còn ảnh nào cần xóa (giữ {} ảnh mồ côi).", moCoi);
                return 0;
            }
        }

        if (seXoa.size() > TOI_DA) {
            bc.append("KHÔNG XÓA: số cần xóa vượt mức an toàn ").append(TOI_DA).append('\n');
            ghiBaoCao(bc.toString());
            return 0;
        }

        int daXoa = 0;
        for (int i = 0; i < seXoa.size(); i += 100) {
            List<String> lo = seXoa.subList(i, Math.min(i + 100, seXoa.size()));
            Map<?, ?> kq = cloudinary.api().deleteResources(lo, ObjectUtils.emptyMap());
            if (kq.get("deleted") instanceof Map<?, ?> m) {
                for (Object v : m.values()) if ("deleted".equals(v)) daXoa++;
            }
        }
        bc.append("ĐÃ XÓA: ").append(daXoa).append(" ảnh\n");
        log.info("[Cloudinary] Đã xóa {} ảnh đã có bản trên R2 (giữ {} ảnh mồ côi).", daXoa, moCoi);

        bc.append("\nSố Cloudinary đang tính ngay sau khi xóa (Cloudinary cập nhật chậm ~1 ngày):\n  ")
                .append(docCredit()).append('\n');
        ghiBaoCao(bc.toString());
        return daXoa;
    }

    /**
     * Mỗi giờ đọc lại số credit (36 giờ) và ghi vào cuối báo cáo, để thấy số giảm khi Cloudinary cập nhật.
     * Máy chủ khởi động lại thì ghi tiếp vào sau các dòng đã có.
     */
    void theoDoiCredit() throws InterruptedException {
        String noiDung = ketQua;
        for (int i = 0; i < 36; i++) {
            Thread.sleep(Duration.ofHours(1).toMillis());
            noiDung = themDong(noiDung, ZonedDateTime.now(GioVN.VN)
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm")) + "  " + docCredit());
            try {
                r2.taiVanBan(BAO_CAO, noiDung);
            } catch (RuntimeException e) {
                log.warn("[Cloudinary] Không ghi được báo cáo lên R2: {}", e.getMessage());
            }
        }
    }

    static final String THEO_DOI = "Theo dõi credit mỗi giờ:";

    /** Nối một dòng credit vào cuối báo cáo, thêm tiêu đề mục theo dõi nếu chưa có. */
    static String themDong(String baoCao, String dong) {
        String s = baoCao;
        if (!s.contains(THEO_DOI)) s = s.stripTrailing() + "\n\n" + THEO_DOI + "\n";
        else if (!s.endsWith("\n")) s += "\n";
        return s + dong + "\n";
    }

    /** Báo cáo đang nằm trên R2 (rỗng nếu chưa có hoặc không đọc được). */
    String docBaoCaoCu() {
        try {
            HttpResponse<String> tl = http.send(HttpRequest.newBuilder(
                            URI.create(r2.goc() + "/" + BAO_CAO + "?t=" + System.currentTimeMillis()))
                            .timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            return tl.statusCode() == 200 ? tl.body() : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Tóm tắt số credit Cloudinary đang tính: tổng, lưu trữ, băng thông, biến đổi. */
    String docCredit() {
        try {
            Map<?, ?> d = cloudinary.api().usage(ObjectUtils.emptyMap());
            StringBuilder s = new StringBuilder();
            if (d.get("credits") instanceof Map<?, ?> c) {
                s.append("TỔNG ").append(c.get("usage")).append("/").append(c.get("limit")).append(" credit");
            }
            for (String[] k : new String[][]{{"storage", "lưu trữ"}, {"bandwidth", "băng thông"}, {"transformations", "biến đổi"}}) {
                if (d.get(k[0]) instanceof Map<?, ?> m) {
                    Object u = m.get("usage");
                    String dung = u instanceof Number n && !"transformations".equals(k[0])
                            ? String.format(java.util.Locale.ROOT, "%.2f GB", n.doubleValue() / 1e9) : String.valueOf(u);
                    s.append(" | ").append(k[1]).append(" ").append(dung).append(" = ").append(m.get("credits_usage"));
                }
            }
            s.append(" | số liệu tính đến ").append(d.get("last_updated"));
            return s.toString();
        } catch (Exception e) {
            return "Không đọc được số credit: " + e.getMessage();
        }
    }

    long demLinkCloudinary() {
        long n = 0;
        List<String[]> cot = new ArrayList<>(ChuyenAnhCuSangR2.COT_ANH);
        cot.add(new String[]{"feedbacks", "reply_image_urls"});
        for (String[] bc : cot) {
            Long c = jdbc.queryForObject("select count(*) from " + bc[0]
                    + " where strpos(" + bc[1] + ", 'res.cloudinary.com/') > 0", Long.class);
            n += c == null ? 0 : c;
        }
        return n;
    }

    /** Mã ảnh → một link R2 đang nằm trong cơ sở dữ liệu. */
    Map<String, String> linkR2TheoMa() {
        String goc = r2.goc();
        Pattern p = Pattern.compile(Pattern.quote(goc + "/" + THU_MUC) + "([^\\s,\"'/?#]+)");
        Map<String, String> ra = new HashMap<>();
        List<String[]> cot = new ArrayList<>(ChuyenAnhCuSangR2.COT_ANH);
        cot.add(new String[]{"feedbacks", "reply_image_urls"});
        for (String[] bc : cot) {
            List<String> o = jdbc.queryForList("select " + bc[1] + " from " + bc[0]
                    + " where strpos(" + bc[1] + ", ?) > 0", String.class, goc + "/" + THU_MUC);
            for (String s : o) {
                Matcher m = p.matcher(s);
                while (m.find()) {
                    String ten = m.group(1);
                    int cham = ten.lastIndexOf('.');
                    if (cham > 0) ten = ten.substring(0, cham);
                    String ma = boDuoi(ten);
                    ra.putIfAbsent(ma, m.group());
                }
            }
        }
        return ra;
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> docHet() throws Exception {
        List<Map<String, Object>> ds = new ArrayList<>();
        String cursor = null;
        do {
            Map<String, Object> tuyChon = new HashMap<>(Map.of("type", "upload", "prefix", THU_MUC, "max_results", 500));
            if (cursor != null) tuyChon.put("next_cursor", cursor);
            Map<?, ?> kq = cloudinary.api().resources(tuyChon);
            Object r = kq.get("resources");
            if (r instanceof List<?> l) {
                for (Object o : l) if (o instanceof Map<?, ?> m) ds.add((Map<String, Object>) m);
            }
            cursor = kq.get("next_cursor") instanceof String s && !s.isBlank() ? s : null;
        } while (cursor != null);
        return ds;
    }

    /** {@code kpi-system/<mã>[_g|_t]} → mã; ngoài kpi-system/ thì null. */
    static String maCua(String pid) {
        if (pid == null || !pid.startsWith(THU_MUC)) return null;
        String ma = boDuoi(pid.substring(THU_MUC.length()));
        return ma.isEmpty() ? null : ma;
    }

    private static String boDuoi(String ten) {
        if (ten.endsWith(CloudinaryService.DUOI_CO_THU_NHO) || ten.endsWith(CloudinaryService.DUOI_THU_NHO)) {
            return ten.substring(0, ten.length() - 2);
        }
        return ten;
    }

    boolean moDuoc(String url) {
        for (int lan = 0; lan < 3; lan++) {
            try {
                HttpResponse<Void> tl = http.send(HttpRequest.newBuilder(URI.create(url))
                                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                .timeout(Duration.ofSeconds(30)).build(),
                        HttpResponse.BodyHandlers.discarding());
                if (tl.statusCode() == 200) return true;
                if (tl.statusCode() == 404) return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                // thử lại
            }
        }
        return false;
    }

    void ghiBaoCao(String noiDung) {
        ketQua = "Dọn Cloudinary lúc " + ZonedDateTime.now(GioVN.VN) + " (" + Instant.now() + ")\n\n" + noiDung;
        try {
            r2.taiVanBan(BAO_CAO, ketQua);
        } catch (RuntimeException e) {
            log.warn("[Cloudinary] Không ghi được báo cáo lên R2: {}", e.getMessage());
        }
    }

    private static String mb(long b) {
        return String.format("%,.1f MB", b / 1048576.0);
    }

    private static String theoThang(Map<String, int[]> t) {
        StringBuilder s = new StringBuilder("(");
        t.forEach((k, v) -> s.append(s.length() > 1 ? ", " : "").append(k).append(": ").append(v[0]));
        return s.append(')').toString();
    }
}
