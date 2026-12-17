package com.trilong.kpibackend.core.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class PhienBanAppFilterTest {

    private static final String DART = "Dart/3.5 (dart:io)";
    private static final String CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0";

    private final PhienBanAppFilter tat = new PhienBanAppFilter(0, 0, "https://x/app");
    private final PhienBanAppFilter bat = new PhienBanAppFilter(40, 160, "https://x/app");

    private MockHttpServletResponse chay(PhienBanAppFilter f, String method, String duong,
                                         String soBuild, String nenTang, String ua) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, duong);
        if (soBuild != null) req.addHeader(PhienBanAppFilter.DAU_SO_BUILD, soBuild);
        if (nenTang != null) req.addHeader(PhienBanAppFilter.DAU_NEN_TANG, nenTang);
        if (ua != null) req.addHeader("User-Agent", ua);
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    @DisplayName("Mặc định tắt: app cũ vẫn dùng bình thường")
    void macDinhTat() throws Exception {
        assertThat(chay(tat, "POST", "/api/v1/attendance/checkin", null, null, DART).getStatus()).isEqualTo(200);
        assertThat(chay(tat, "GET", "/api/v1/users/me", "1", "android", DART).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Bật: app cũ không gửi số bản bị chặn, kèm lời nhắn cách cập nhật")
    void chanAppCu() throws Exception {
        MockHttpServletResponse res = chay(bat, "POST", "/api/v1/auth/login", null, null, DART);
        assertThat(res.getStatus()).isEqualTo(426);
        String than = res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(than).contains("\"status\":\"CAN_CAP_NHAT_APP\"")
                .contains("TestFlight")
                .contains("https://x/app");
    }

    @Test
    @DisplayName("Bật: web quản trị và WordPress (không phải Dart, không gửi số bản) không bị chặn")
    void khongChanWeb() throws Exception {
        assertThat(chay(bat, "GET", "/api/v1/social-posts", null, null, CHROME).getStatus()).isEqualTo(200);
        assertThat(chay(bat, "POST", "/api/v1/auth/login", null, null, "WordPress/6.7; https://trilongland.vn").getStatus())
                .isEqualTo(200);
        assertThat(chay(bat, "GET", "/api/v1/social-posts", null, null, null).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Bật: so số bản theo đúng nền tảng")
    void soTheoNenTang() throws Exception {
        assertThat(chay(bat, "POST", "/api/v1/auth/login", "39", "android", DART).getStatus()).isEqualTo(426);
        assertThat(chay(bat, "POST", "/api/v1/auth/login", "40", "android", DART).getStatus()).isEqualTo(200);
        assertThat(chay(bat, "POST", "/api/v1/auth/login", "159", "ios", DART).getStatus()).isEqualTo(426);
        assertThat(chay(bat, "POST", "/api/v1/auth/login", "160", "IOS", DART).getStatus()).isEqualTo(200);
        // Số bản hỏng coi như 0 (bản dev) → chặn
        assertThat(chay(bat, "POST", "/api/v1/auth/login", "abc", "android", DART).getStatus()).isEqualTo(426);
        // Nền tảng khác (bản web của app) không có gì để cập nhật
        assertThat(chay(bat, "GET", "/api/v1/kpi-scores", "0", "web", CHROME).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Chỉ bật một nền tảng: nền tảng kia không bị chặn")
    void motNenTang() throws Exception {
        PhienBanAppFilter chiIos = new PhienBanAppFilter(0, 160, "https://x/app");
        assertThat(chay(chiIos, "GET", "/api/v1/kpi-scores", "5", "android", DART).getStatus()).isEqualTo(200);
        assertThat(chay(chiIos, "GET", "/api/v1/kpi-scores", "5", "ios", DART).getStatus()).isEqualTo(426);
    }

    @Test
    @DisplayName("Bật: app trước 1.3.0 (không gửi số bản) bị đăng xuất ngay — yêu cầu thường nhận 401, làm mới phiên nhận 426")
    void dangXuatAppCu() throws Exception {
        // Yêu cầu thường (kể cả tải ảnh, xem hồ sơ): 401 → app đi làm mới phiên
        for (String duong : new String[]{"/api/v1/attendance/checkin", "/api/v1/upload/image",
                "/api/v1/auth/me", "/api/v1/auth/check-status"}) {
            MockHttpServletResponse res = chay(bat, "POST", duong, null, null, DART);
            assertThat(res.getStatus()).as(duong).isEqualTo(401);
            assertThat(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                    .as(duong).contains("CAN_CAP_NHAT_APP");
        }
        // Làm mới phiên bị từ chối (4xx) → app tự đăng xuất; đăng nhập lại cũng bị chặn
        assertThat(chay(bat, "POST", "/api/v1/auth/refresh", null, null, DART).getStatus()).isEqualTo(426);
        assertThat(chay(bat, "POST", "/api/v1/auth/refresh", "39", "android", DART).getStatus()).isEqualTo(426);
        assertThat(chay(bat, "POST", "/api/v1/auth/quen-mat-khau", null, null, DART).getStatus()).isEqualTo(426);
        // Đăng nhập: câu đầu nói rõ phải cập nhật mới đăng nhập được
        for (String[] app : new String[][]{{null, null}, {"39", "android"}, {"159", "ios"}}) {
            assertThat(chay(bat, "POST", "/api/v1/auth/login", app[0], app[1], DART)
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                    .contains("\"message\":\"Bạn cần cập nhật bản mới để đăng nhập.");
        }
    }

    @Test
    @DisplayName("Bật: app từ 1.3.0 (có số bản) nhận 426 ở MỌI yêu cầu, kể cả ping lúc mở app → hiện ngay hộp Cập nhật, không bị đăng xuất")
    void appCoSoBanHienHopNgay() throws Exception {
        for (String[] app : new String[][]{{"39", "android"}, {"159", "ios"}}) {
            for (String duong : new String[]{"/api/v1/auth/ping", "/api/v1/auth/me", "/api/v1/attendance/checkin",
                    "/api/v1/upload/image", "/api/v1/kpi-scores", "/api/v1/auth/refresh", "/api/v1/auth/login"}) {
                assertThat(chay(bat, "POST", duong, app[0], app[1], DART).getStatus())
                        .as(app[1] + " " + duong).isEqualTo(426);
            }
            // Đang dùng app (không phải đăng nhập): nói "tiếp tục dùng app", không bảo đăng nhập lại
            String than = chay(bat, "GET", "/api/v1/auth/ping", app[0], app[1], DART)
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(than).contains("\"message\":\"Bạn cần cập nhật bản mới để tiếp tục dùng app.")
                    .doesNotContain("đăng nhập lại");
            // Đăng xuất vẫn cho qua
            assertThat(chay(bat, "POST", "/api/v1/auth/logout", app[0], app[1], DART).getStatus()).isEqualTo(200);
        }
        assertThat(chay(bat, "GET", "/api/v1/auth/ping", "159", "ios", DART)
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("TestFlight");
        // Bản đủ mới: ping và mọi thứ khác cho qua
        assertThat(chay(bat, "GET", "/api/v1/auth/ping", "40", "android", DART).getStatus()).isEqualTo(200);
        assertThat(chay(bat, "GET", "/api/v1/auth/ping", "160", "ios", DART).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Bật: ping không kèm số bản, đăng xuất, WebSocket, OPTIONS luôn cho qua")
    void duongBoQua() throws Exception {
        for (String duong : new String[]{"/api/v1/auth/ping", "/api/v1/auth/logout", "/api/v1/auth/logout-all",
                "/ws/info", "/ws-feedbacks/abc"}) {
            assertThat(chay(bat, "POST", duong, null, null, DART).getStatus()).as(duong).isEqualTo(200);
        }
        assertThat(chay(bat, "OPTIONS", "/api/v1/attendance/checkin", null, null, DART).getStatus()).isEqualTo(200);
    }
}
