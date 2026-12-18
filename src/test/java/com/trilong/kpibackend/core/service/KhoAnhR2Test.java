package com.trilong.kpibackend.core.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import com.trilong.kpibackend.core.utils.ThuNhoAnhTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Ảnh mới lưu lên Cloudflare R2; R2 lỗi thì về Cloudinary; xóa theo link đúng kho. */
class KhoAnhR2Test {

    static final String GOC = "https://anh.trilong.test";

    S3Client s3;
    Uploader uploader;
    CloudinaryService service;

    @BeforeEach
    void chuanBi() throws Exception {
        s3 = mock(S3Client.class);
        Cloudinary cloudinary = mock(Cloudinary.class);
        uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(any(), anyMap())).thenReturn(Map.of("secure_url", "https://res.cloudinary.com/x/anh.jpg"));
        service = new CloudinaryService(cloudinary, new KhoAnhR2(s3, "kpi-anh", GOC + "/"));
    }

    private List<PutObjectRequest> daGui() {
        ArgumentCaptor<PutObjectRequest> bat = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3, atLeastOnce()).putObject(bat.capture(), any(RequestBody.class));
        return bat.getAllValues();
    }

    @Test
    @DisplayName("Đủ cấu hình → bản thu nhỏ _t.jpg rồi ảnh gốc _g.jpg lên R2, link R2, không đụng Cloudinary")
    void luuLenR2() throws Exception {
        byte[] anh = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(800, 600));
        String url = service.uploadImage(new MockMultipartFile("file", "a.png", "image/png", anh), 7L, "luot-1734-abcdef");

        String ten = CloudinaryService.tenCoDinh(7L, "luot-1734-abcdef");
        // PNG nặng được máy chủ đổi sang JPEG trước khi lưu
        assertThat(url).isEqualTo(GOC + "/kpi-system/" + ten + "_g.jpg");
        List<PutObjectRequest> ds = daGui();
        assertThat(ds).extracting(PutObjectRequest::key)
                .containsExactly("kpi-system/" + ten + "_t.jpg", url.substring(GOC.length() + 1));
        assertThat(ds).allMatch(r -> "kpi-anh".equals(r.bucket()) && KhoAnhR2.GIU_LAU.equals(r.cacheControl()));
        assertThat(ds.get(0).contentType()).isEqualTo("image/jpeg");
        verify(uploader, never()).upload(any(), anyMap());
    }

    @Test
    @DisplayName("R2 lỗi → vẫn lưu được trên Cloudinary, chấm công không hỏng")
    void r2LoiVeCloudinary() throws Exception {
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenThrow(new RuntimeException("mất mạng"));
        byte[] anh = ThuNhoAnhTest.png(ThuNhoAnhTest.nhieu(400, 300));

        String url = service.uploadImage(new MockMultipartFile("file", "a.png", "image/png", anh));

        assertThat(url).isEqualTo("https://res.cloudinary.com/x/anh.jpg");
        verify(uploader, atLeastOnce()).upload(any(), anyMap());
    }

    @Test
    @DisplayName("Xóa theo link R2 _g → xóa cả bản thu nhỏ; link Cloudinary → xóa trên Cloudinary")
    void xoaTheoUrl() throws Exception {
        service.xoaTheoUrl(GOC + "/kpi-system/abc_g.jpg");
        ArgumentCaptor<DeleteObjectRequest> bat = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3, times(2)).deleteObject(bat.capture());
        assertThat(bat.getAllValues()).extracting(DeleteObjectRequest::key)
                .containsExactly("kpi-system/abc_g.jpg", "kpi-system/abc_t.jpg");

        service.xoaTheoUrl("https://res.cloudinary.com/dckyblfat/image/upload/v17/kpi-system/xyz.png");
        verify(uploader).destroy(eq("kpi-system/xyz"), anyMap());

        service.xoaTheoUrl("https://chỗ-khác.vn/kpi-system/abc_g.jpg");
        verifyNoMoreInteractions(s3);
    }

    @Test
    @DisplayName("Thiếu biến R2_* hoặc tên miền không phải https → tắt, ảnh vẫn lên Cloudinary")
    void thieuCauHinh() {
        assertThat(new KhoAnhR2("acc", "key", "secret", "bucket", "").batBat()).isFalse();
        assertThat(new KhoAnhR2("acc", "key", "", "bucket", GOC).batBat()).isFalse();
        assertThat(new KhoAnhR2("acc", "key", "secret", "bucket", "http://anh.vn").batBat()).isFalse();
        assertThat(new KhoAnhR2("acc", "key", "secret", "bucket", GOC + "/").batBat()).isTrue();
    }

    @Test
    @DisplayName("Đuôi file theo nội dung ảnh, không theo tên app gửi")
    void duoiTheoNoiDung() {
        assertThat(CloudinaryService.duoiAnh(new byte[]{(byte) 0xFF, (byte) 0xD8, 0, 0}, "image/png")).isEqualTo("jpg");
        assertThat(CloudinaryService.duoiAnh(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0}, null)).isEqualTo("png");
        assertThat(CloudinaryService.duoiAnh(new byte[]{0, 0, 0, 0}, "image/heic")).isEqualTo("heic");
        assertThat(new KhoAnhR2(s3, "b", GOC).khoaTuUrl(GOC + "/kpi-system/a_g.jpg?v=1")).isEqualTo("kpi-system/a_g.jpg");
        assertThat(new KhoAnhR2(s3, "b", GOC).khoaTuUrl("https://res.cloudinary.com/x/a.jpg")).isNull();
    }
}
