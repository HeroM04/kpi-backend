package com.trilong.kpibackend.core.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Chặn app điện thoại bản quá cũ, bắt cập nhật trước khi dùng tiếp.
 *
 * <p>Nhắc nhân viên cập nhật app thì phần lớn không làm, tới khi bị chặn mới
 * làm. Bộ lọc này là cái chặn đó: app gửi kèm số bản của nó (đầu
 * {@value #DAU_SO_BUILD} và {@value #DAU_NEN_TANG}), bản nhỏ hơn mức tối thiểu
 * thì bị <b>đăng xuất và không đăng nhập lại được</b> cho tới khi cập nhật:
 * <ul>
 *   <li>Đăng nhập, quên mật khẩu, làm mới phiên: mã {@value #MA_CAN_CAP_NHAT}
 *       kèm lời nhắn cách cập nhật. App mới hiện hộp chắn có nút Cập nhật, app
 *       cũ hiện nguyên văn lời nhắn ở màn đăng nhập. Làm mới phiên bị từ chối
 *       (mã 4xx) thì app nào cũng tự đăng xuất.</li>
 *   <li>Mọi yêu cầu khác (kể cả tải ảnh): mã 401. App coi là hết hạn phiên, đi
 *       làm mới phiên, bị từ chối như trên rồi đăng xuất ngay — không phải đợi
 *       phiên hết hạn (tới 1 giờ). Tải ảnh cũng chặn để app cũ không đẩy ảnh lên
 *       rồi bỏ đó (ảnh mồ côi tốn dung lượng Cloudinary).</li>
 * </ul>
 *
 * <p>App phát hành trước tháng 12/2026 không gửi số bản. Nhận ra chúng nhờ
 * User-Agent mặc định của Dart ({@code Dart/3.x (dart:io)}). Trình duyệt (web
 * quản trị) và web WordPress gửi User-Agent khác nên không bao giờ bị chặn. Các
 * bản cũ này hiện nguyên văn lời nhắn máy chủ gửi về khi gặp lỗi 4xx, nên dù
 * chưa có màn hình cập nhật, nhân viên vẫn đọc được "app đã cũ, cập nhật thế nào".
 *
 * <p><b>Mặc định tắt</b> (mức tối thiểu = 0). Bật bằng biến môi trường trên
 * Render: {@code APP_BUILD_TOI_THIEU_ANDROID}, {@code APP_BUILD_TOI_THIEU_IOS}.
 * Đặt một trong hai số lớn hơn 0 thì app chưa gửi số bản bị chặn ở cả hai nền
 * tảng (không phân biệt được chúng là Android hay iPhone).
 *
 * <p>Không chặn:
 * <ul>
 *   <li>{@code /auth/ping}: app dùng để thử có mạng không;</li>
 *   <li>{@code /auth/logout}: để app đăng xuất cho sạch (thu hồi phiên);</li>
 *   <li>WebSocket ({@code /ws}), không nằm dưới {@code /api/}.</li>
 * </ul>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class PhienBanAppFilter extends OncePerRequestFilter {

    public static final String DAU_SO_BUILD = "X-App-Build";
    public static final String DAU_NEN_TANG = "X-App-Platform";
    public static final int MA_CAN_CAP_NHAT = 426;

    static final List<String> DUONG_BO_QUA = List.of(
            "/api/v1/auth/ping",
            "/api/v1/auth/logout");

    /** Đường trả {@value #MA_CAN_CAP_NHAT} (hiện lời nhắn); đường khác trả 401 để app đăng xuất. */
    static final List<String> DUONG_BAO_CAP_NHAT = List.of(
            "/api/v1/auth/login",
            "/api/v1/auth/quen-mat-khau",
            "/api/v1/auth/refresh");

    private final int toiThieuAndroid;
    private final int toiThieuIos;
    private final String linkAndroid;
    private final ObjectMapper json = new ObjectMapper();

    public PhienBanAppFilter(
            @Value("${app.cap-nhat-app.build-toi-thieu-android:0}") int toiThieuAndroid,
            @Value("${app.cap-nhat-app.build-toi-thieu-ios:0}") int toiThieuIos,
            @Value("${app.cap-nhat-app.link-android:https://github.com/HeroM04/kpi-trilong-app/releases/latest}")
            String linkAndroid) {
        this.toiThieuAndroid = Math.max(0, toiThieuAndroid);
        this.toiThieuIos = Math.max(0, toiThieuIos);
        this.linkAndroid = linkAndroid;
        if (dangBat()) {
            log.info("[Cập nhật app] Đang chặn app cũ: Android dưới bản {}, iPhone dưới bản {}",
                    this.toiThieuAndroid, this.toiThieuIos);
        }
    }

    boolean dangBat() {
        return toiThieuAndroid > 0 || toiThieuIos > 0;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!dangBat() || "OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        String duong = request.getRequestURI();
        if (duong == null || !duong.startsWith("/api/")) return true;
        return DUONG_BO_QUA.stream().anyMatch(duong::startsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Chan chan = xet(request.getHeader(DAU_SO_BUILD), request.getHeader(DAU_NEN_TANG),
                request.getHeader("User-Agent"));
        if (chan == null) {
            chain.doFilter(request, response);
            return;
        }
        log.info("[Cập nhật app] Chặn {} bản {} ({} {})", chan.nenTang(), chan.soBuild(),
                request.getMethod(), request.getRequestURI());

        Map<String, Object> than = new LinkedHashMap<>();
        than.put("status", "CAN_CAP_NHAT_APP");
        than.put("message", chan.loiNhan());
        than.put("nenTang", chan.nenTang());
        than.put("soBuildToiThieu", chan.toiThieu());
        than.put("linkCapNhat", chan.link());
        String duong = request.getRequestURI();
        response.setStatus(DUONG_BAO_CAP_NHAT.stream().anyMatch(duong::startsWith)
                ? MA_CAN_CAP_NHAT : HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(json.writeValueAsString(than));
    }

    /** Kết quả: phải chặn, kèm lời nhắn. */
    record Chan(String nenTang, int soBuild, int toiThieu, String link, String loiNhan) {}

    /**
     * Xét một yêu cầu: trả về {@code null} nếu cho qua.
     *
     * @param soBuild   giá trị đầu {@value #DAU_SO_BUILD} (null nếu app cũ, web)
     * @param nenTang   giá trị đầu {@value #DAU_NEN_TANG}: android, ios
     * @param userAgent User-Agent của yêu cầu
     */
    Chan xet(String soBuild, String nenTang, String userAgent) {
        if (!dangBat()) return null;

        if (soBuild == null || soBuild.isBlank()) {
            // Không có số bản: hoặc là app cũ (Dart), hoặc không phải app (web...).
            boolean laAppCu = userAgent != null && userAgent.startsWith("Dart/");
            if (!laAppCu) return null;
            return new Chan("khong-ro", 0, Math.max(toiThieuAndroid, toiThieuIos), linkAndroid,
                    "Ứng dụng Trí Long Land trên máy bạn đã cũ nên tạm dừng. Vui lòng cập nhật bản mới:\n"
                            + "- iPhone: mở app TestFlight, chọn Trí Long Land, bấm Cập nhật.\n"
                            + "- Android: tắt hẳn app rồi mở lại, bấm Cập nhật ở hộp hiện ra "
                            + "(hoặc tải tại " + linkAndroid + ").\n"
                            + "Cập nhật xong mở app và đăng nhập lại.");
        }

        int so;
        try {
            so = Integer.parseInt(soBuild.trim());
        } catch (NumberFormatException e) {
            so = 0;
        }
        String nt = nenTang == null ? "" : nenTang.trim().toLowerCase(Locale.ROOT);
        return switch (nt) {
            case "android" -> toiThieuAndroid > 0 && so < toiThieuAndroid
                    ? new Chan("android", so, toiThieuAndroid, linkAndroid,
                    "Ứng dụng trên máy bạn đã cũ nên tạm dừng. Bấm Cập nhật để tải bản mới, "
                            + "cài xong mở app và đăng nhập lại.")
                    : null;
            case "ios" -> toiThieuIos > 0 && so < toiThieuIos
                    ? new Chan("ios", so, toiThieuIos, "itms-beta://",
                    "Ứng dụng trên máy bạn đã cũ nên tạm dừng. Mở app TestFlight, chọn Trí Long Land, "
                            + "bấm Cập nhật, xong mở app và đăng nhập lại.")
                    : null;
            // Nền tảng khác (bản web của app...) không có gì để cập nhật.
            default -> null;
        };
    }
}
