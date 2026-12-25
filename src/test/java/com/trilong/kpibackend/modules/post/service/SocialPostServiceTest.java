package com.trilong.kpibackend.modules.post.service;

import com.trilong.kpibackend.modules.kpi.service.KpiCalculationService;
import com.trilong.kpibackend.modules.post.dto.SubmitPostDTO;
import com.trilong.kpibackend.modules.post.entity.SocialPost;
import com.trilong.kpibackend.modules.post.repository.SocialPostRepository;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Duyệt / gỡ duyệt / từ chối / xóa bài đăng lan tỏa và điểm đi kèm. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SocialPostServiceTest {

    @Mock SocialPostRepository repo;
    @Mock UserRepository userRepository;
    @Mock KpiCalculationService kpi;
    @InjectMocks SocialPostService service;

    private final User nhanSu = User.builder().id(7L).fullName("Sale A").build();
    private final ZonedDateTime nop = ZonedDateTime.of(2026, 9, 23, 6, 0, 0, 0, ZoneId.of("Asia/Ho_Chi_Minh"));

    private SocialPost bai(String trangThai) {
        SocialPost p = SocialPost.builder().id(9L).user(nhanSu).platform("Facebook").link("https://fb.com/x")
                .status(trangThai).submittedAt(nop).build();
        when(repo.findById(9L)).thenReturn(Optional.of(p));
        return p;
    }

    @BeforeEach
    void chuanBi() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(User.builder().id(1L).build()));
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("Duyệt bài → +5đ Lan tỏa")
    void duyet() {
        bai("PENDING");
        service.approvePost(9L, 1L);
        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(5), eq(nop), startsWith("Admin duyệt: "));
    }

    @Test
    @DisplayName("Từ chối bài đã duyệt lúc nhóm đã đầy (vào 0đ) → không trừ gì")
    void tuChoiKhiDaDay() {
        bai("APPROVED");
        when(kpi.diemThucDaCong(7L, "post", "Admin duyệt: ", nop, 5)).thenReturn(0);
        service.rejectPost(9L, 1L, "Ảnh không phải bài của bạn");
        verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("Sửa bài từ Đã duyệt về Chờ duyệt → gỡ đúng số đã cộng")
    void goDuyetQuaSua() {
        SocialPost p = bai("APPROVED");
        when(kpi.diemThucDaCong(anyLong(), anyString(), anyString(), any(), anyInt())).thenReturn(5);

        service.updatePost(9L, new SubmitPostDTO(), "PENDING", 1L);

        assertThat(p.getStatus()).isEqualTo("PENDING");
        assertThat(p.getApprovedBy()).isNull();
        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(-5), eq(nop), startsWith("Admin gỡ duyệt: "));
    }

    @Test
    @DisplayName("Sửa bài từ Chờ duyệt sang Đã duyệt → cộng 5đ")
    void duyetQuaSua() {
        bai("PENDING");
        service.updatePost(9L, new SubmitPostDTO(), "APPROVED", 1L);
        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(5), eq(nop), startsWith("Admin duyệt: "));
    }

    @Test
    @DisplayName("Sửa nội dung mà không đổi trạng thái → không đụng điểm")
    void suaNoiDung() {
        bai("APPROVED");
        SubmitPostDTO dto = new SubmitPostDTO();
        dto.setCaption("Chú thích mới");
        service.updatePost(9L, dto, "APPROVED", 1L);
        verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("Story / video chỉ có ảnh chụp, không link không caption → vẫn gửi được, link lưu rỗng")
    void guiChiCoAnh() {
        when(userRepository.findById(7L)).thenReturn(Optional.of(nhanSu));
        SubmitPostDTO dto = new SubmitPostDTO();
        dto.setPlatform("OTHER");
        dto.setContentType("VIDEO");
        dto.setScreenshotUrl("https://res.cloudinary.com/x/anh.jpg");

        SocialPost p = service.submitPost(7L, dto);

        assertThat(p.getLink()).isEmpty();          // cột link NOT NULL trong CSDL
        assertThat(p.getCaption()).isNull();
        assertThat(p.getStatus()).isEqualTo("PENDING");
        assertThat(p.getContentType()).isEqualTo("VIDEO");
    }

    @Test
    @DisplayName("Không có ảnh chụp màn hình → từ chối, báo rõ lý do")
    void thieuAnh() {
        when(userRepository.findById(7L)).thenReturn(Optional.of(nhanSu));
        SubmitPostDTO dto = new SubmitPostDTO();
        dto.setPlatform("FACEBOOK");
        dto.setLink("https://fb.com/x");
        dto.setScreenshotUrl("  ");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.submitPost(7L, dto))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ảnh chụp màn hình");
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("Admin thêm tay cho một nhân sự → không bắt ảnh, link; bài đứng tên nhân sự đó")
    void adminThemChoNhanSu() {
        when(userRepository.findById(7L)).thenReturn(Optional.of(nhanSu));
        SubmitPostDTO dto = new SubmitPostDTO();
        dto.setPlatform("FACEBOOK");

        SocialPost p = service.submitPost(7L, dto, true);

        assertThat(p.getUser()).isSameAs(nhanSu);
        assertThat(p.getStatus()).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Admin nhập tay trên web (không có ô ảnh) → vẫn thêm được")
    void adminNhapTay() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(User.builder().id(1L).role("ADMIN").build()));
        SubmitPostDTO dto = new SubmitPostDTO();
        dto.setPlatform("Facebook");

        SocialPost p = service.submitPost(1L, dto);

        assertThat(p.getStatus()).isEqualTo("PENDING");
        assertThat(p.getLink()).isEmpty();
    }

    @Test
    @DisplayName("Xóa bài đã duyệt → gỡ điểm rồi mới xóa")
    void xoa() {
        SocialPost p = bai("APPROVED");
        when(kpi.diemThucDaCong(anyLong(), anyString(), anyString(), any(), anyInt())).thenReturn(5);
        service.deletePost(9L);
        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(-5), any(), startsWith("Admin xóa bản ghi: "));
        verify(repo).delete(p);
    }

    // ── Lý do từ chối (08/11/2026) ──────────────────────────────────────────

    @Test
    @DisplayName("Từ chối không ghi lý do → báo lỗi, bài giữ nguyên, không đụng điểm")
    void tuChoiThieuLyDo() {
        SocialPost p = bai("APPROVED");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.rejectPost(9L, 1L, "  "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lý do");
        assertThat(p.getStatus()).isEqualTo("APPROVED");
        verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("Từ chối có lý do → lưu lý do; duyệt lại sau đó thì gỡ lý do")
    void luuVaGoLyDo() {
        SocialPost p = bai("PENDING");
        service.rejectPost(9L, 1L, "  Ảnh chụp không thấy hashtag  ");
        assertThat(p.getStatus()).isEqualTo("REJECTED");
        assertThat(p.getRejectReason()).isEqualTo("Ảnh chụp không thấy hashtag");

        service.approvePost(9L, 1L);
        assertThat(p.getRejectReason()).isNull();
    }

    @Test
    @DisplayName("Sửa bài sang Từ chối cũng phải có lý do")
    void suaSangTuChoi() {
        SocialPost p = bai("PENDING");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.updatePost(9L, new SubmitPostDTO(), "REJECTED", 1L, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(p.getStatus()).isEqualTo("PENDING");

        service.updatePost(9L, new SubmitPostDTO(), "REJECTED", 1L, "Trùng bài hôm qua");
        assertThat(p.getStatus()).isEqualTo("REJECTED");
        assertThat(p.getRejectReason()).isEqualTo("Trùng bài hôm qua");
    }

    // ── Nền tảng Zalo / Facebook / TikTok ────────────────────────────────────

    private SubmitPostDTO guiBai(String nenTang, String link) {
        when(userRepository.findById(7L)).thenReturn(Optional.of(
                User.builder().id(7L).fullName("Sale A").role("SALE").build()));
        SubmitPostDTO d = new SubmitPostDTO();
        d.setPlatform(nenTang);
        d.setLink(link);
        d.setScreenshotUrl("https://res.cloudinary.com/x/anh.jpg");
        d.setContentType("VIDEO");
        return d;
    }

    @Test
    @DisplayName("Facebook / TikTok không có link → báo cần dán link")
    void facebookTikTokBatBuocLink() {
        for (String nen : new String[]{"FACEBOOK", "TIKTOK"}) {
            SubmitPostDTO d = guiBai(nen, "  ");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.submitPost(7L, d))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("link");
        }
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("Zalo không có link vẫn gửi được")
    void zaloKhongCanLink() {
        SocialPost p = service.submitPost(7L, guiBai("ZALO", null));
        assertThat(p.getPlatform()).isEqualTo("ZALO");
        assertThat(p.getLink()).isEmpty();
    }

    @Test
    @DisplayName("Tên nền tảng viết kiểu nào cũng quy về một mã; app đời cũ gửi OTHER không bị bắt link")
    void chuanHoaNenTang() {
        assertThat(service.submitPost(7L, guiBai("Tiktok", "https://www.tiktok.com/@a/video/1")).getPlatform())
                .isEqualTo("TIKTOK");
        assertThat(service.submitPost(7L, guiBai("facebook", "https://fb.com/p/1")).getPlatform())
                .isEqualTo("FACEBOOK");
        assertThat(service.submitPost(7L, guiBai("OTHER", "")).getPlatform()).isEqualTo("OTHER");
    }

    // ── Trần riêng từng loại: video 15đ, bài đăng 15đ mỗi tuần (23/12/2026) ──

    @Test
    @DisplayName("Video thứ 4 trong tuần (video đã đủ 15đ) → duyệt nhưng 0đ, ghi rõ lý do")
    void videoDaDuTran() {
        SocialPost p = bai("PENDING");
        p.setContentType("VIDEO");
        when(kpi.diemDaVaoTheoLoai(7L, "post", nop, "Video xây kênh")).thenReturn(15);

        service.approvePost(9L, 1L);

        assertThat(p.getStatus()).isEqualTo("APPROVED");
        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(0), eq(nop),
                argThat((String s) -> s.startsWith("Admin duyệt: Video xây kênh") && s.contains("đã đủ 15đ video")));
    }

    @Test
    @DisplayName("Video đủ trần không ảnh hưởng bài đăng: bài đăng vẫn được 5đ")
    void baiDangKhongBiVideoChiem() {
        SocialPost p = bai("PENDING");
        p.setContentType("POST");
        when(kpi.diemDaVaoTheoLoai(7L, "post", nop, "Video xây kênh")).thenReturn(15);
        when(kpi.diemDaVaoTheoLoai(7L, "post", nop, "Bài đăng")).thenReturn(10);

        service.approvePost(9L, 1L);

        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(5), eq(nop), eq("Admin duyệt: Bài đăng trên Facebook"));
    }

    @Test
    @DisplayName("Loại còn 3đ → chỉ cộng 3đ")
    void conMotPhan() {
        bai("PENDING");
        when(kpi.diemDaVaoTheoLoai(7L, "post", nop, "Bài đăng")).thenReturn(12);
        service.approvePost(9L, 1L);
        verify(kpi).updateKpiPoints(eq(7L), eq("post"), eq(3), eq(nop), contains("chỉ còn 3đ"));
    }

    // ── Nhân sự tự sửa bài: chỉ khi còn chờ duyệt (23/12/2026) ──────────────

    private SubmitPostDTO sua(String caption) {
        SubmitPostDTO d = new SubmitPostDTO();
        d.setCaption(caption);
        d.setContentType("VIDEO");
        return d;
    }

    @Test
    @DisplayName("Bài của mình đang chờ duyệt → sửa được, giữ trạng thái chờ")
    void suaKhiChoDuyet() {
        SocialPost p = bai("PENDING");
        p.setScreenshotUrl("https://anh/x.jpg");

        service.suaBaiCuaToi(9L, 7L, sua("Mới"));

        assertThat(p.getCaption()).isEqualTo("Mới");
        assertThat(p.getContentType()).isEqualTo("VIDEO");
        assertThat(p.getStatus()).isEqualTo("PENDING");
        verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("Đã duyệt hoặc đã từ chối → không sửa được")
    void khoaSauKhiXuLy() {
        for (String tt : new String[]{"APPROVED", "REJECTED"}) {
            SocialPost p = bai(tt);
            p.setScreenshotUrl("https://anh/x.jpg");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.suaBaiCuaToi(9L, 7L, sua("X")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("không sửa được");
            assertThat(p.getCaption()).isNull();
        }
    }

    @Test
    @DisplayName("Sửa bài của người khác → báo lỗi")
    void suaBaiNguoiKhac() {
        SocialPost p = bai("PENDING");
        p.setScreenshotUrl("https://anh/x.jpg");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.suaBaiCuaToi(9L, 99L, sua("X")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Sửa xóa mất link bài Facebook → báo lỗi như lúc nộp")
    void suaBoLinkFacebook() {
        SocialPost p = bai("PENDING");
        p.setScreenshotUrl("https://anh/x.jpg");
        p.setPlatform("FACEBOOK");
        SubmitPostDTO d = new SubmitPostDTO();
        d.setLink("  ");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.suaBaiCuaToi(9L, 7L, d))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("link");
    }
}
