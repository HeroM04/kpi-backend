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
        MockHttpServletResponse res = chay(bat, "POST", "/api/v1/attendance/checkin", null, null, DART);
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
        assertThat(chay(bat, "GET", "/api/v1/kpi-scores", "39", "android", DART).getStatus()).isEqualTo(426);
        assertThat(chay(bat, "GET", "/api/v1/kpi-scores", "40", "android", DART).getStatus()).isEqualTo(200);
        assertThat(chay(bat, "GET", "/api/v1/kpi-scores", "159", "ios", DART).getStatus()).isEqualTo(426);
        assertThat(chay(bat, "GET", "/api/v1/kpi-scores", "160", "IOS", DART).getStatus()).isEqualTo(200);
        // Số bản hỏng coi như 0 (bản dev) → chặn
        assertThat(chay(bat, "GET", "/api/v1/kpi-scores", "abc", "android", DART).getStatus()).isEqualTo(426);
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
    @DisplayName("Bật: ping, làm mới phiên, đăng xuất, tải ảnh, WebSocket, OPTIONS luôn cho qua")
    void duongBoQua() throws Exception {
        for (String duong : new String[]{"/api/v1/auth/ping", "/api/v1/auth/refresh", "/api/v1/auth/logout",
                "/api/v1/upload/image", "/ws/info", "/ws-feedbacks/abc"}) {
            assertThat(chay(bat, "POST", duong, null, null, DART).getStatus()).as(duong).isEqualTo(200);
        }
        assertThat(chay(bat, "OPTIONS", "/api/v1/attendance/checkin", null, null, DART).getStatus()).isEqualTo(200);
    }
}
