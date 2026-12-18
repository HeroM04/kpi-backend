package com.trilong.kpibackend.core.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import com.trilong.kpibackend.core.utils.ThuNhoAnh;
import com.trilong.kpibackend.core.utils.ThuNhoAnhTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Ảnh gửi lên Cloudinary: ảnh trên 10 MB được nén trước, ảnh thường gửi nguyên,
 * kèm bản thu nhỏ tự làm (tải lên trước ảnh gốc).
 */
class CloudinaryServiceTest {

    Uploader uploader;
    CloudinaryService service;

    @BeforeEach
    void chuanBi() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(any(), anyMap())).thenReturn(Map.of("secure_url", "https://res.cloudinary.com/x/anh.jpg"));
        service = new CloudinaryService(cloudinary, new KhoAnhR2(null, null, null));
    }

    /** Các lần gọi upload theo thứ tự: [dữ liệu, tùy chọn]. */
    private List<Object> duLieuDaGui() throws Exception {
        ArgumentCaptor<Object> bat = ArgumentCaptor.forClass(Object.class);
        verify(uploader, atLeastOnce()).upload(bat.capture(), anyMap());
        return bat.getAllValues();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> tuyChonDaGui() throws Exception {
        ArgumentCaptor<Map<String, Object>> bat = ArgumentCaptor.forClass(Map.class);
        verify(uploader, atLeastOnce()).upload(any(), bat.capture());
        return bat.getAllValues();
    }

    /** Ảnh gốc = lần tải lên cuối cùng. */
    private byte[] anhGocDaGui() throws Exception {
        List<Object> ds = duLieuDaGui();
        return (byte[]) ds.get(ds.size() - 1);
    }

    private Map<String, Object> tuyChonAnhGoc() throws Exception {
        List<Map<String, Object>> ds = tuyChonDaGui();
        return ds.get(ds.size() - 1);
    }

    static BufferedImage doc(byte[] b) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(b));
    }

    @Test
    @DisplayName("ảnh chụp màn hình 11 MB → nén dưới 10 MB rồi mới gửi (trước đây Cloudinary báo 'File size too large')")
    void anhQuaTran() throws Exception {
        byte[] goc = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(1290, 2796));
        assertThat(goc.length).isGreaterThan(ThuNhoAnh.TRAN_CLOUDINARY);

        String url = service.uploadImage(new MockMultipartFile("file", "chup.png", "image/png", goc));

        assertThat(url).isEqualTo("https://res.cloudinary.com/x/anh.jpg");
        byte[] gui = anhGocDaGui();
        assertThat(gui.length).isLessThan(ThuNhoAnh.TRAN_CLOUDINARY);
        assertThat(ThuNhoAnhTest.laJpeg(gui)).isTrue();
    }

    @Test
    @DisplayName("có mã ảnh → tên cố định, không ghi đè (gửi lại nhận đúng ảnh cũ, không sinh ảnh mồ côi)")
    void maAnhCoDinh() throws Exception {
        byte[] goc = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(300, 200));

        service.uploadImage(new MockMultipartFile("file", "a.png", "image/png", goc), 7L, "luot-1734-abcdef");

        String ten = "kpi-system/" + CloudinaryService.tenCoDinh(7L, "luot-1734-abcdef");
        List<Map<String, Object>> tc = tuyChonDaGui();
        assertThat(tc).hasSize(2);
        assertThat(tc.get(0).get("public_id")).isEqualTo(ten + "_t");
        assertThat(tc.get(1).get("public_id")).isEqualTo(ten + "_g");
        assertThat(tc).allSatisfy(m -> assertThat(m.get("overwrite")).isEqualTo(false));
    }

    @Test
    @DisplayName("tên cố định: cùng người cùng mã → như nhau; khác người → khác; mã sai dạng → không dùng")
    void tenCoDinh() {
        String a = CloudinaryService.tenCoDinh(7L, "luot-1734-abcdef");
        assertThat(a).isEqualTo(CloudinaryService.tenCoDinh(7L, "luot-1734-abcdef")).hasSize(36);
        assertThat(CloudinaryService.tenCoDinh(8L, "luot-1734-abcdef")).isNotEqualTo(a);
        assertThat(CloudinaryService.tenCoDinh(7L, "ngan")).isNull();
        assertThat(CloudinaryService.tenCoDinh(7L, "../../ghi-de-anh")).isNull();
        assertThat(CloudinaryService.tenCoDinh(null, "luot-1734-abcdef")).isNull();
    }

    @Test
    @DisplayName("không có mã ảnh (app cũ) → tên ngẫu nhiên như trước, ghi đè được")
    void khongMa() throws Exception {
        byte[] goc = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(300, 200));

        service.uploadImage(new MockMultipartFile("file", "a.png", "image/png", goc));

        List<Map<String, Object>> tc = tuyChonDaGui();
        String goc0 = (String) tc.get(1).get("public_id");
        assertThat(goc0).startsWith("kpi-system/").endsWith("_g").hasSize("kpi-system/".length() + 36 + 2);
        assertThat(tc.get(0).get("public_id")).isEqualTo(goc0.substring(0, goc0.length() - 2) + "_t");
        assertThat(tc).allSatisfy(m -> assertThat(m.get("overwrite")).isEqualTo(true));
    }

    @Test
    @DisplayName("ảnh nhỏ → ảnh gốc gửi nguyên, không nén lại")
    void anhNho() throws Exception {
        byte[] goc = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(300, 200));

        service.uploadImage(new MockMultipartFile("file", "nho.png", "image/png", goc));

        assertThat(anhGocDaGui()).isEqualTo(goc);
    }

    @Test
    @DisplayName("bản thu nhỏ: JPEG 200×200, tải lên TRƯỚC ảnh gốc")
    void banThuNho() throws Exception {
        byte[] goc = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(960, 1280));

        service.uploadImage(new MockMultipartFile("file", "a.png", "image/png", goc), 7L, "luot-1734-abcdef");

        List<Object> ds = duLieuDaGui();
        assertThat(ds).hasSize(2);
        byte[] thuNho = (byte[]) ds.get(0);
        assertThat(ThuNhoAnhTest.laJpeg(thuNho)).isTrue();
        BufferedImage a = doc(thuNho);
        assertThat(a.getWidth()).isEqualTo(200);
        assertThat(a.getHeight()).isEqualTo(200);
    }

    @Test
    @DisplayName("máy chủ không đọc được ảnh (WebP, HEIC...) → chỉ tải ảnh gốc, tên cũ không đuôi")
    void khongLamDuocThuNho() throws Exception {
        byte[] la = new byte[20_000];
        new Random(5).nextBytes(la);

        service.uploadImage(new MockMultipartFile("file", "a.webp", "image/webp", la));

        List<Map<String, Object>> tc = tuyChonDaGui();
        assertThat(tc).hasSize(1);
        assertThat((String) tc.get(0).get("public_id")).hasSize("kpi-system/".length() + 36);
    }

    @Test
    @DisplayName("tải bản thu nhỏ lỗi → ảnh gốc vẫn lên, giữ tên cũ (chấm công không hỏng vì bản thu nhỏ)")
    void loiBanThuNho() throws Exception {
        when(uploader.upload(any(), argThat(m -> String.valueOf(m.get("public_id")).endsWith("_t"))))
                .thenThrow(new IOException("mạng chập chờn"));
        byte[] goc = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(300, 200));

        String url = service.uploadImage(new MockMultipartFile("file", "a.png", "image/png", goc), 7L, "luot-1734-abcdef");

        assertThat(url).isEqualTo("https://res.cloudinary.com/x/anh.jpg");
        assertThat(tuyChonAnhGoc().get("public_id"))
                .isEqualTo("kpi-system/" + CloudinaryService.tenCoDinh(7L, "luot-1734-abcdef"));
    }

    @Test
    @DisplayName("xóa ảnh gốc có bản thu nhỏ → xóa cả hai; ảnh cũ → chỉ xóa nó")
    void xoaCaCap() throws Exception {
        service.deleteImage("kpi-system/abc_g");
        service.deleteImage("kpi-system/cu");

        verify(uploader).destroy(eq("kpi-system/abc_g"), anyMap());
        verify(uploader).destroy(eq("kpi-system/abc_t"), anyMap());
        verify(uploader).destroy(eq("kpi-system/cu"), anyMap());
        verify(uploader, times(3)).destroy(any(), anyMap());
    }
}
