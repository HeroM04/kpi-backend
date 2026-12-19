package com.trilong.kpibackend.core.service;

import com.cloudinary.Api;
import com.cloudinary.Cloudinary;
import com.cloudinary.api.ApiResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Chỉ xóa trên Cloudinary ảnh đã có bản R2 mở được; chưa chuyển xong hoặc số bất thường thì không xóa. */
class XoaAnhCloudinaryDaChuyenTest {

    static final String GOC = "https://anh.trilong.test";

    S3Client s3;
    JdbcTemplate jdbc;
    Api api;
    XoaAnhCloudinaryDaChuyen viec;
    Set<String> khongMo = new java.util.HashSet<>();

    @BeforeEach
    void chuanBi() throws Exception {
        s3 = mock(S3Client.class);
        jdbc = mock(JdbcTemplate.class);
        Cloudinary cloudinary = mock(Cloudinary.class);
        api = mock(Api.class);
        when(cloudinary.api()).thenReturn(api);
        ApiResponse xoa = mock(ApiResponse.class);
        when(api.deleteResources(any(), anyMap())).thenAnswer(a -> {
            Map<String, String> m = new HashMap<>();
            for (Object id : (Iterable<?>) a.getArgument(0)) m.put((String) id, "deleted");
            when(xoa.get("deleted")).thenReturn(m);
            return xoa;
        });
        when(api.usage(anyMap())).thenReturn(mock(ApiResponse.class));
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(0L);
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of());
        viec = new XoaAnhCloudinaryDaChuyen(cloudinary, new KhoAnhR2(s3, "kpi-anh", GOC), jdbc, true) {
            @Override
            boolean moDuoc(String url) {
                return !khongMo.contains(url);
            }

            @Override
            String docBaoCaoCu() {
                return baoCaoCu;
            }
        };
    }

    String baoCaoCu = "";

    private void cloudinaryCo(List<String> ids) throws Exception {
        List<Map<String, Object>> ds = new ArrayList<>();
        for (String id : ids) ds.add(Map.of("public_id", id, "bytes", 1000, "created_at", "2026-11-05T01:00:00Z"));
        ApiResponse tl = mock(ApiResponse.class);
        when(tl.get("resources")).thenReturn(ds);
        when(api.resources(anyMap())).thenReturn(tl);
    }

    private String baoCao() {
        ArgumentCaptor<RequestBody> nd = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3, atLeastOnce()).putObject(any(PutObjectRequest.class), nd.capture());
        try (var in = nd.getValue().contentStreamProvider().newStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    @DisplayName("Mã ảnh: bỏ _g/_t, ngoài kpi-system/ thì null")
    void maCua() {
        assertThat(XoaAnhCloudinaryDaChuyen.maCua("kpi-system/abc_g")).isEqualTo("abc");
        assertThat(XoaAnhCloudinaryDaChuyen.maCua("kpi-system/abc_t")).isEqualTo("abc");
        assertThat(XoaAnhCloudinaryDaChuyen.maCua("kpi-system/abc")).isEqualTo("abc");
        assertThat(XoaAnhCloudinaryDaChuyen.maCua("samples/abc")).isNull();
    }

    @Test
    @DisplayName("Cơ sở dữ liệu còn link Cloudinary → không đọc, không xóa gì")
    void chuaChuyenXong() throws Exception {
        when(jdbc.queryForObject(contains("from checkin_logs"), eq(Long.class))).thenReturn(3L);

        assertThat(viec.chay()).isZero();

        verify(api, never()).resources(anyMap());
        verify(api, never()).deleteResources(any(), anyMap());
        assertThat(baoCao()).contains("còn 3 link Cloudinary");
    }

    @Test
    @DisplayName("Xóa ảnh có link R2 mở được (kèm _t); giữ ảnh mồ côi và ảnh R2 không mở được")
    void xoaDungAnh() throws Exception {
        when(jdbc.queryForList(contains("from checkin_logs"), eq(String.class), any(Object[].class)))
                .thenReturn(List.of(GOC + "/kpi-system/aaa_g.jpg", GOC + "/kpi-system/ddd_g.jpg"));
        when(jdbc.queryForList(contains("from feedbacks"), eq(String.class), any(Object[].class)))
                .thenReturn(List.of(GOC + "/kpi-system/bbb_g.jpg," + GOC + "/kpi-system/eee.png"));
        khongMo.add(GOC + "/kpi-system/ddd_g.jpg");
        cloudinaryCo(List.of("kpi-system/aaa", "kpi-system/bbb_g", "kpi-system/bbb_t",
                "kpi-system/ccc", "kpi-system/ddd", "kpi-system/eee"));

        assertThat(viec.chay()).isEqualTo(4);

        ArgumentCaptor<Iterable<String>> ids = ArgumentCaptor.captor();
        verify(api).deleteResources(ids.capture(), anyMap());
        assertThat(ids.getValue()).containsExactlyInAnyOrder("kpi-system/aaa", "kpi-system/bbb_g", "kpi-system/bbb_t", "kpi-system/eee");
        assertThat(baoCao()).contains("Có bản trên R2 → xóa: 4", "Mồ côi (không có bản R2) → giữ: 1", "không mở được → giữ: 1", "ĐÃ XÓA: 4");
    }

    @Test
    @DisplayName("Khởi động lại sau khi đã xóa xong → không ghi đè báo cáo lần xóa")
    void giuBaoCaoCu() throws Exception {
        baoCaoCu = "Dọn Cloudinary lúc ...\nĐÃ XÓA: 10918 ảnh\n";
        cloudinaryCo(List.of("kpi-system/moCoi1", "kpi-system/moCoi2"));

        assertThat(viec.chay()).isZero();

        verify(api, never()).deleteResources(any(), anyMap());
        verify(s3, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("Chưa từng có báo cáo xóa mà không còn gì để xóa → vẫn ghi báo cáo")
    void khongCoGiDeXoa() throws Exception {
        cloudinaryCo(List.of("kpi-system/moCoi1"));

        assertThat(viec.chay()).isZero();

        assertThat(baoCao()).contains("Mồ côi (không có bản R2) → giữ: 1", "ĐÃ XÓA: 0");
    }

    @Test
    @DisplayName("Dòng credit mỗi giờ: thêm tiêu đề một lần, nối tiếp các dòng đã có")
    void themDong() {
        String a = XoaAnhCloudinaryDaChuyen.themDong("ĐÃ XÓA: 5 ảnh\n", "19/12 20:00  TỔNG 30");
        assertThat(a).isEqualTo("ĐÃ XÓA: 5 ảnh\n\nTheo dõi credit mỗi giờ:\n19/12 20:00  TỔNG 30\n");
        String b = XoaAnhCloudinaryDaChuyen.themDong(a.stripTrailing(), "19/12 21:00  TỔNG 27");
        assertThat(b).isEqualTo(a + "19/12 21:00  TỔNG 27\n");
    }

    @Test
    @DisplayName("Tóm tắt credit: tổng, lưu trữ GB, băng thông GB, số lượt biến đổi")
    void docCredit() throws Exception {
        ApiResponse d = mock(ApiResponse.class);
        when(d.get("credits")).thenReturn(Map.of("usage", 22.5, "limit", 25));
        when(d.get("storage")).thenReturn(Map.of("usage", 350_000_000L, "credits_usage", 0.35));
        when(d.get("bandwidth")).thenReturn(Map.of("usage", 9_100_000_000L, "credits_usage", 9.1));
        when(d.get("transformations")).thenReturn(Map.of("usage", 10_400, "credits_usage", 10.4));
        when(d.get("last_updated")).thenReturn("2026-12-19");
        when(api.usage(anyMap())).thenReturn(d);

        assertThat(viec.docCredit()).isEqualTo("TỔNG 22.5/25 credit | lưu trữ 0.35 GB = 0.35"
                + " | băng thông 9.10 GB = 9.1 | biến đổi 10400 = 10.4 | số liệu tính đến 2026-12-19");
    }

    @Test
    @DisplayName("Số cần xóa vượt mức an toàn → không xóa gì")
    void vuotMuc() throws Exception {
        List<String> links = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i <= XoaAnhCloudinaryDaChuyen.TOI_DA; i++) {
            links.add(GOC + "/kpi-system/m" + i + "_g.jpg");
            ids.add("kpi-system/m" + i);
        }
        when(jdbc.queryForList(contains("from checkin_logs"), eq(String.class), any(Object[].class))).thenReturn(links);
        cloudinaryCo(ids);

        assertThat(viec.chay()).isZero();

        verify(api, never()).deleteResources(any(), anyMap());
        assertThat(baoCao()).contains("KHÔNG XÓA");
    }
}
