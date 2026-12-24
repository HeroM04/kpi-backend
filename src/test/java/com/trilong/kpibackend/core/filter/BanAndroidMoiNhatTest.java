package com.trilong.kpibackend.core.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class BanAndroidMoiNhatTest {

    private static final String LINK = "https://github.com/x/releases/latest/download/phien-ban.json";

    private static String json(int so) {
        return "{\"soBuild\": " + so + ", \"ten\": \"1.3.0\", \"linkApk\": "
                + "\"https://github.com/x/releases/download/build-" + so + "/kpi-trilong.apk\", \"batBuoc\": false}";
    }

    @Test
    @DisplayName("Nhận số build khi APK tải được; APK chưa tải được thì chưa nâng")
    void nhanKhiApkTaiDuoc() {
        BanAndroidMoiNhat b = new BanAndroidMoiNhat(true, LINK);
        assertThat(b.soBuild()).isZero();
        assertThat(b.apDung(json(96), link -> true)).isEqualTo(96);
        assertThat(b.apDung(json(97), link -> false)).isEqualTo(96);
        assertThat(b.apDung(json(97), link -> link.endsWith("build-97/kpi-trilong.apk"))).isEqualTo(97);
        assertThat(b.soBuild()).isEqualTo(97);
    }

    @Test
    @DisplayName("File hỏng / thiếu trường thì giữ số cũ; xóa bản lỗi trên GitHub thì đi xuống theo")
    void giuSoCuKhiHong() {
        BanAndroidMoiNhat b = new BanAndroidMoiNhat(true, LINK);
        b.apDung(json(97), link -> true);
        assertThat(b.apDung("<html>rate limit</html>", link -> true)).isEqualTo(97);
        assertThat(b.apDung("{\"soBuild\": 98}", link -> true)).isEqualTo(97);
        assertThat(b.apDung("{\"soBuild\": 0, \"linkApk\": \"x\"}", link -> true)).isEqualTo(97);
        assertThat(b.apDung(json(96), link -> true)).isEqualTo(96);
    }

    @Test
    @DisplayName("Tắt (APP_ANDROID_THEO_BAN_MOI_NHAT=false) thì luôn trả 0")
    void tat() {
        BanAndroidMoiNhat b = new BanAndroidMoiNhat(false, LINK);
        b.apDung(json(97), link -> true);
        assertThat(b.soBuild()).isZero();
    }

    /** Đọc application.yml thật, kèm biến môi trường như đặt trên Render. */
    private static String cauHinh(String khoa, java.util.Map<String, Object> bienMoiTruong) throws Exception {
        var nguon = new org.springframework.core.env.MutablePropertySources();
        nguon.addLast(new org.springframework.core.env.MapPropertySource("bien", bienMoiTruong));
        new org.springframework.boot.env.YamlPropertySourceLoader()
                .load("yml", new org.springframework.core.io.ClassPathResource("application.yml"))
                .forEach(nguon::addLast);
        return new org.springframework.core.env.PropertySourcesPropertyResolver(nguon).getProperty(khoa);
    }

    @Test
    @DisplayName("Cấu hình thật: bản Android mới không bắt buộc; biến môi trường bật lại được")
    void cauHinhThat() throws Exception {
        String khoa = "app.cap-nhat-app.android-theo-ban-moi-nhat";
        assertThat(cauHinh(khoa, java.util.Map.of())).isEqualTo("false");
        assertThat(cauHinh(khoa, java.util.Map.of("APP_ANDROID_THEO_BAN_MOI_NHAT", "true"))).isEqualTo("true");

        // Đã phát bản 98: máy đang dùng 97 vẫn vào bình thường, 96 vẫn bị chặn như trước
        BanAndroidMoiNhat b = new BanAndroidMoiNhat(Boolean.parseBoolean(cauHinh(khoa, java.util.Map.of())), LINK);
        b.apDung(json(98), link -> true);
        int san = Integer.parseInt(cauHinh("app.cap-nhat-app.build-toi-thieu-android", java.util.Map.of()));
        PhienBanAppFilter f = new PhienBanAppFilter(san, 185, LINK, b);
        assertThat(ma(f, "97")).isEqualTo(200);
        assertThat(ma(f, "96")).isEqualTo(426);
    }

    private static int ma(PhienBanAppFilter f, String soBuild) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/auth/ping");
        req.addHeader(PhienBanAppFilter.DAU_SO_BUILD, soBuild);
        req.addHeader(PhienBanAppFilter.DAU_NEN_TANG, "android");
        req.addHeader("User-Agent", "Dart/3.5 (dart:io)");
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res.getStatus();
    }

    @Test
    @DisplayName("Bộ lọc: Android tự theo bản mới nhất, không thấp hơn mức cấu hình; iPhone không đổi")
    void boLocTheoBanMoiNhat() throws Exception {
        BanAndroidMoiNhat b = new BanAndroidMoiNhat(true, LINK);
        PhienBanAppFilter f = new PhienBanAppFilter(96, 185, "https://x/app", b);

        // Chưa đọc được GitHub: dùng mức cấu hình
        assertThat(ma(f, "95")).isEqualTo(426);
        assertThat(ma(f, "96")).isEqualTo(200);

        // Codemagic vừa đăng bản 97: bản 96 bị yêu cầu cập nhật
        b.apDung(json(97), link -> true);
        assertThat(f.toiThieuAndroid()).isEqualTo(97);
        assertThat(ma(f, "96")).isEqualTo(426);
        assertThat(ma(f, "97")).isEqualTo(200);

        // Bản mới nhất thấp hơn mức cấu hình: mức cấu hình là sàn
        b.apDung(json(90), link -> true);
        assertThat(f.toiThieuAndroid()).isEqualTo(96);

        // iPhone vẫn theo mức đặt tay
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/auth/ping");
        req.addHeader(PhienBanAppFilter.DAU_SO_BUILD, "185");
        req.addHeader(PhienBanAppFilter.DAU_NEN_TANG, "ios");
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Chỉ có bản Android mới nhất (mức cấu hình 0) cũng đủ bật bộ lọc")
    void chiTheoBanMoiNhat() throws Exception {
        BanAndroidMoiNhat b = new BanAndroidMoiNhat(true, LINK);
        PhienBanAppFilter f = new PhienBanAppFilter(0, 0, "https://x/app", b);
        assertThat(ma(f, "50")).isEqualTo(200);
        b.apDung(json(97), link -> true);
        assertThat(ma(f, "96")).isEqualTo(426);
    }
}
