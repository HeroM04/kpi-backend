package com.trilong.kpibackend.core.service;

import com.cloudinary.Cloudinary;
import com.trilong.kpibackend.core.utils.ThuNhoAnhTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Chuyển ảnh cũ Cloudinary → R2: đúng tên R2, thay link mọi cột, ảnh mất thì bỏ qua. */
class ChuyenAnhCuSangR2Test {

    static final String GOC = "https://anh.trilong.test";
    static final String CU = "https://res.cloudinary.com/dckyblfat/image/upload/v1793590836/kpi-system/3585ab2c-d605-4213-803d-5e24147e6a69.png";

    S3Client s3;
    JdbcTemplate jdbc;
    ChuyenAnhCuSangR2 viec;
    int maTraVe = 200;
    byte[] anhTraVe;
    List<String> daTai = java.util.Collections.synchronizedList(new ArrayList<>());
    LocalTime gio = LocalTime.of(12, 0);

    @BeforeEach
    void chuanBi() throws Exception {
        s3 = mock(S3Client.class);
        jdbc = mock(JdbcTemplate.class);
        KhoAnhR2 r2 = new KhoAnhR2(s3, "kpi-anh", GOC);
        CloudinaryService anh = new CloudinaryService(mock(Cloudinary.class), r2);
        anhTraVe = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(800, 600));
        viec = new ChuyenAnhCuSangR2(jdbc, r2, anh, true, "") {
            @Override
            LocalTime gioVN() {
                return gio;
            }

            @Override
            @SuppressWarnings("unchecked")
            HttpResponse<byte[]> taiVe(String url) {
                daTai.add(url);
                HttpResponse<byte[]> tl = mock(HttpResponse.class);
                when(tl.statusCode()).thenReturn(maTraVe);
                when(tl.body()).thenReturn(anhTraVe);
                when(tl.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of("image/png")), (a, b) -> true));
                return tl;
            }

            @Override
            void ngu(Duration d) {
            }
        };
    }

    private List<String> khoaDaGui() {
        ArgumentCaptor<PutObjectRequest> bat = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3, atLeastOnce()).putObject(bat.capture(), any(RequestBody.class));
        return bat.getAllValues().stream().map(PutObjectRequest::key).toList();
    }

    @Test
    @DisplayName("Tên R2 giữ public_id cũ, bỏ _g cũ; link lạ thì không có tên")
    void tenTrenR2() {
        assertThat(ChuyenAnhCuSangR2.tenTrenR2(CU)).isEqualTo("kpi-system/3585ab2c-d605-4213-803d-5e24147e6a69");
        assertThat(ChuyenAnhCuSangR2.tenTrenR2("https://res.cloudinary.com/x/image/upload/v1/kpi-system/abc_g.jpg"))
                .isEqualTo("kpi-system/abc");
        assertThat(ChuyenAnhCuSangR2.tenTrenR2("https://anh.trilongland.vn/kpi-system/abc_g.jpg")).isNull();
    }

    @Test
    @DisplayName("Ô nhiều link cách dấu phẩy → tách đủ, không trùng")
    void timLink() {
        String hai = CU + ",https://res.cloudinary.com/x/image/upload/v2/kpi-system/b.jpg," + CU;
        assertThat(ChuyenAnhCuSangR2.timLink(hai)).containsExactly(CU, "https://res.cloudinary.com/x/image/upload/v2/kpi-system/b.jpg");
        assertThat(ChuyenAnhCuSangR2.timLink("https://anh.trilongland.vn/kpi-system/a_g.jpg")).isEmpty();
        assertThat(ChuyenAnhCuSangR2.timLink(null)).isEmpty();
    }

    @Test
    @DisplayName("Nghỉ giờ chấm công vào 7:45–9:15 và ra 16:50–18:40 (giờ VN)")
    void gioNghi() {
        assertThat(ChuyenAnhCuSangR2.laGioNghi(LocalTime.of(8, 0))).isTrue();
        assertThat(ChuyenAnhCuSangR2.laGioNghi(LocalTime.of(17, 30))).isTrue();
        assertThat(ChuyenAnhCuSangR2.laGioNghi(LocalTime.of(9, 15))).isFalse();
        assertThat(ChuyenAnhCuSangR2.laGioNghi(LocalTime.of(12, 0))).isFalse();
        assertThat(ChuyenAnhCuSangR2.laGioNghi(LocalTime.of(23, 0))).isFalse();
    }

    @Test
    @DisplayName("Cả lô chạy song song, đủ ảnh, mỗi ảnh lưu R2 một lần")
    void loSongSong() throws Exception {
        List<String> lo = new ArrayList<>();
        for (int i = 0; i < 6; i++) lo.add("https://res.cloudinary.com/x/image/upload/v1/kpi-system/anh0000" + i + ".png");

        assertThat(viec.lamLo(lo)).isFalse();

        assertThat(daTai).containsExactlyInAnyOrderElementsOf(lo);
        assertThat(viec.daChuyen.get()).isEqualTo(6);
        assertThat(khoaDaGui()).hasSize(12).contains("kpi-system/anh00003_g.jpg", "kpi-system/anh00003_t.jpg");
        viec.dung();
    }

    @Test
    @DisplayName("Chuyển một ảnh: thu nhỏ _t.jpg + gốc _g.jpg lên R2, thay link ở cả 6 cột")
    void chuyenMot() throws Exception {
        assertThat(viec.chuyenMot(CU)).isEqualTo(ChuyenAnhCuSangR2.KetQua.XONG);

        String ten = "kpi-system/3585ab2c-d605-4213-803d-5e24147e6a69";
        // PNG nặng → JPEG như ảnh mới
        assertThat(khoaDaGui()).containsExactly(ten + "_t.jpg", ten + "_g.jpg");
        String moi = GOC + "/" + ten + "_g.jpg";
        for (String[] bc : ChuyenAnhCuSangR2.COT_ANH) {
            verify(jdbc).update(contains("update " + bc[0] + " set " + bc[1] + " = replace("), eq(CU), eq(moi), eq(CU));
        }
        assertThat(viec.daChuyen.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Cloudinary không còn ảnh (404) → bỏ qua, không lưu R2, không đổi link")
    void anhMat() throws Exception {
        maTraVe = 404;
        assertThat(viec.chuyenMot(CU)).isEqualTo(ChuyenAnhCuSangR2.KetQua.BO_QUA);
        assertThat(viec.boQua).contains(CU);
        verifyNoInteractions(s3);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("Cloudinary lỗi tạm (500) → giữ link cũ, thử lại vòng sau")
    void loiTam() throws Exception {
        maTraVe = 500;
        assertThat(viec.chuyenMot(CU)).isEqualTo(ChuyenAnhCuSangR2.KetQua.LOI_TAM);
        assertThat(viec.boQua).isEmpty();
        verifyNoInteractions(s3);
    }

    @Test
    @DisplayName("Một vòng: đi từng bảng từ id lớn xuống, link đã bỏ qua thì không tải lại")
    void motVong() throws Exception {
        String b = "https://res.cloudinary.com/x/image/upload/v2/kpi-system/bbbbbbbb.jpg";
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForList(contains("from checkin_logs"), eq(Long.MAX_VALUE)))
                .thenReturn(List.of(Map.of("id", 9L, "link", CU), Map.of("id", 5L, "link", b)));
        viec.boQua.add(b);

        assertThat(viec.motVong()).isFalse();

        assertThat(daTai).containsExactly(CU);
        verify(jdbc).queryForList(contains("from checkin_logs"), eq(5L));
        verify(jdbc).queryForList(contains("from users"), eq(Long.MAX_VALUE));
    }
}
