package com.trilong.kpibackend.core.filter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Predicate;

/**
 * Số build của bản Android MỚI NHẤT đã phát hành, để {@link PhienBanAppFilter}
 * tự nâng mức tối thiểu Android theo (user chốt 17/12/2026).
 *
 * <p>Bản Android tới tay nhân viên ngay khi Codemagic đăng lên GitHub Releases
 * (APK + {@code phien-ban.json}), nên không cần chờ ai nâng tay: build Android
 * xong, tối đa {@link #GIUA_HAI_LAN_MS 10 phút} sau, ai còn bản cũ hơn mở app là
 * thấy hộp "Cần cập nhật ứng dụng", bấm Cập nhật là app tự tải và cài bản này.
 * iPhone KHÔNG theo cách này vì phải chờ TestFlight duyệt; mức iPhone vẫn đặt tay.
 *
 * <p>An toàn:
 * <ul>
 *   <li>Chỉ nhận số mới khi file APK của bản đó tải được (mã 200) — không bao giờ
 *       chặn người dùng khi họ chưa thể cập nhật.</li>
 *   <li>Đọc lỗi (mất mạng, GitHub chậm…) thì giữ số đã biết.</li>
 *   <li>Xóa bản phát hành lỗi trên GitHub thì số đi xuống theo, mở lại cho bản
 *       trước đó. Không bao giờ thấp hơn mức đặt trong {@code application.yml}.</li>
 * </ul>
 * Từ 24/12/2026 mặc định TẮT trong {@code application.yml} (bản mới không bắt buộc);
 * bật lại bằng {@code APP_ANDROID_THEO_BAN_MOI_NHAT=true}.
 */
@Slf4j
@Component
public class BanAndroidMoiNhat {

    static final long GIUA_HAI_LAN_MS = 600_000;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final boolean bat;
    private final String linkThongTin;
    private final ObjectMapper json = new ObjectMapper();

    /** 0 = chưa biết (chưa đọc được lần nào). */
    private volatile int soBuild;

    public BanAndroidMoiNhat(
            @Value("${app.cap-nhat-app.android-theo-ban-moi-nhat:true}") boolean bat,
            @Value("${app.cap-nhat-app.link-thong-tin-android:"
                    + "https://github.com/HeroM04/kpi-trilong-app/releases/latest/download/phien-ban.json}")
            String linkThongTin) {
        this.bat = bat;
        this.linkThongTin = linkThongTin;
    }

    /** Số build bản Android mới nhất đã phát hành; 0 nếu tắt hoặc chưa biết. */
    public int soBuild() {
        return bat ? soBuild : 0;
    }

    @Scheduled(initialDelay = 5_000, fixedDelay = GIUA_HAI_LAN_MS)
    public void docLai() {
        if (!bat) return;
        try {
            HttpResponse<String> res = HTTP.send(
                    HttpRequest.newBuilder(URI.create(linkThongTin + "?t=" + System.currentTimeMillis()))
                            .timeout(Duration.ofSeconds(15)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                log.warn("[Cập nhật app] Đọc bản Android mới nhất: mã {}, giữ số cũ {}", res.statusCode(), soBuild);
                return;
            }
            apDung(res.body(), BanAndroidMoiNhat::taiDuoc);
        } catch (Exception e) {
            log.warn("[Cập nhật app] Đọc bản Android mới nhất lỗi ({}), giữ số cũ {}", e.getMessage(), soBuild);
        }
    }

    /**
     * Nhận nội dung {@code phien-ban.json}; số build hợp lệ và APK tải được thì
     * ghi nhận. Trả về số đang dùng sau khi xét.
     */
    int apDung(String noiDung, Predicate<String> apkTaiDuoc) {
        int so;
        String linkApk;
        try {
            JsonNode n = json.readTree(noiDung);
            so = n.path("soBuild").asInt(0);
            linkApk = n.path("linkApk").asText("").trim();
        } catch (Exception e) {
            log.warn("[Cập nhật app] phien-ban.json hỏng, giữ số cũ {}", soBuild);
            return soBuild;
        }
        if (so <= 0 || linkApk.isEmpty()) {
            log.warn("[Cập nhật app] phien-ban.json thiếu soBuild/linkApk, giữ số cũ {}", soBuild);
            return soBuild;
        }
        if (so == soBuild) return soBuild;
        if (!apkTaiDuoc.test(linkApk)) {
            log.warn("[Cập nhật app] Bản Android {} chưa tải được APK, chưa nâng mức (giữ {})", so, soBuild);
            return soBuild;
        }
        log.info("[Cập nhật app] Bản Android mới nhất: {} → {}. App Android cũ hơn sẽ bị yêu cầu cập nhật.",
                soBuild, so);
        soBuild = so;
        return so;
    }

    private static boolean taiDuoc(String linkApk) {
        try {
            HttpResponse<Void> res = HTTP.send(
                    HttpRequest.newBuilder(URI.create(linkApk)).timeout(Duration.ofSeconds(15))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding());
            return res.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }
}
