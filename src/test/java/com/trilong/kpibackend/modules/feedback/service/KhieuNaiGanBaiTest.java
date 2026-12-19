package com.trilong.kpibackend.modules.feedback.service;

import com.trilong.kpibackend.core.service.CloudinaryService;
import com.trilong.kpibackend.modules.battle.entity.FieldBattle;
import com.trilong.kpibackend.modules.feedback.entity.Feedback;
import com.trilong.kpibackend.modules.feedback.repository.FeedbackRepository;
import com.trilong.kpibackend.modules.post.entity.SocialPost;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Khiếu nại gửi từ hộp chi tiết một bài: lưu kèm loại + mã bài để trang Góp ý
 * hiện luôn bài đó cho Nhân sự duyệt lại.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KhieuNaiGanBaiTest {

    @Mock FeedbackRepository feedbackRepository;
    @Mock UserRepository userRepository;
    @Mock SimpMessagingTemplate messagingTemplate;
    @Mock CloudinaryService cloudinary;
    @Mock MucKhieuNai mucKhieuNai;
    @InjectMocks FeedbackService service;

    /** Bài thực chiến #403 của người 7, gửi 21:10 13/11 giờ VN, đang bị từ chối. */
    private Map<String, Object> bai403() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", 403L);
        m.put("chuId", 7L);
        m.put("trangThai", "REJECTED");
        m.put("lyDoTuChoi", "k thấy ảnh check in");
        m.put("guiLuc", ZonedDateTime.of(2026, 11, 13, 14, 10, 9, 0, ZoneOffset.UTC));
        m.put("loai", "THUC_CHIEN");
        m.put("tenLoai", "Thực chiến");
        return m;
    }

    @BeforeEach
    void chuanBi() throws Exception {
        when(feedbackRepository.saveAndFlush(any())).thenAnswer(i -> {
            Feedback f = i.getArgument(0);
            f.setId(300L);
            return f;
        });
        when(userRepository.findById(any())).thenReturn(Optional.empty());
        when(mucKhieuNai.tomTat("THUC_CHIEN", 403L)).thenReturn(bai403());
        when(cloudinary.uploadImage(any())).thenReturn("https://res.cloudinary.com/x/image/upload/v1/kpi-system/a_g.jpg");
    }

    private Map<String, Object> khieuNai(Object loai, Object ma) {
        Map<String, Object> r = new HashMap<>();
        r.put("content", "Hệ thống không lưu ảnh, em gửi lại ảnh tiếp khách");
        r.put("isAnonymous", "true");
        r.put("mucLoai", loai);
        r.put("mucId", ma);
        return r;
    }

    @Test
    @DisplayName("Khiếu nại bài của mình → lưu loại + mã bài, nhóm và tiêu đề tự điền, không ẩn danh")
    void ganBaiCuaMinh() {
        var kq = service.createAndBroadcastFeedback(7L, khieuNai("thuc_chien", "403"));

        ArgumentCaptor<Feedback> luu = ArgumentCaptor.forClass(Feedback.class);
        verify(feedbackRepository).saveAndFlush(luu.capture());
        Feedback f = luu.getValue();
        assertThat(f.getMucLoai()).isEqualTo("THUC_CHIEN");
        assertThat(f.getMucId()).isEqualTo(403L);
        assertThat(f.getCategory()).isEqualTo("Khiếu nại điểm KPI");
        assertThat(f.getTitle()).isEqualTo("Khiếu nại Thực chiến 13/11 21:10");
        assertThat(f.isAnonymous()).isFalse();
        assertThat(kq.getMuc()).containsEntry("trangThai", "REJECTED");
        assertThat(kq.getSenderId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("Bài của người khác → báo lỗi, không đưa ảnh nào lên, không lưu")
    void baiNguoiKhac() throws Exception {
        var anh = new MockMultipartFile("images", "a.jpg", "image/jpeg", new byte[]{1});
        assertThatThrownBy(() -> service.createWithImages(8L, khieuNai("THUC_CHIEN", "403"), List.of(anh)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lịch sử của bạn");
        verify(cloudinary, never()).uploadImage(any());
        verify(feedbackRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("Bài không còn → báo lỗi")
    void baiKhongCo() {
        assertThatThrownBy(() -> service.createAndBroadcastFeedback(7L, khieuNai("BAI_DANG", "9999")))
                .isInstanceOf(IllegalArgumentException.class);
        verify(feedbackRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("Loại lạ hoặc thiếu mã → báo lỗi rõ ràng")
    void loaiLaThieuMa() {
        assertThatThrownBy(() -> service.createAndBroadcastFeedback(7L, khieuNai("LUONG", "1")))
                .hasMessageContaining("Loại bài");
        assertThatThrownBy(() -> service.createAndBroadcastFeedback(7L, khieuNai("THUC_CHIEN", null)))
                .hasMessageContaining("cả loại bài và mã bài");
        assertThatThrownBy(() -> service.createAndBroadcastFeedback(7L, khieuNai("THUC_CHIEN", "abc")))
                .hasMessageContaining("Mã bài");
    }

    @Test
    @DisplayName("Góp ý chung (không gắn bài) vẫn như cũ: được ẩn danh, không tra bài")
    void gopYChung() {
        service.createAndBroadcastFeedback(7L, khieuNai(null, null));

        ArgumentCaptor<Feedback> luu = ArgumentCaptor.forClass(Feedback.class);
        verify(feedbackRepository).saveAndFlush(luu.capture());
        assertThat(luu.getValue().getMucLoai()).isNull();
        assertThat(luu.getValue().isAnonymous()).isTrue();
        verify(mucKhieuNai, never()).tomTat(any(), any());
    }

    @Test
    @DisplayName("Trang Góp ý: mỗi khiếu nại kèm tóm tắt bài, tra một lượt cho cả danh sách")
    void danhSachKemBai() {
        Feedback a = Feedback.builder().id(1L).senderId(7L).targetType("COMPANY").content("x")
                .mucLoai("THUC_CHIEN").mucId(403L).build();
        Feedback b = Feedback.builder().id(2L).senderId(7L).targetType("COMPANY").content("y").build();
        when(feedbackRepository.findAll()).thenReturn(List.of(a, b));
        when(mucKhieuNai.tomTatCho(any())).thenReturn(Map.of("THUC_CHIEN:403", bai403()));

        var ds = service.getAllFeedbacks();

        assertThat(ds.get(0).getMuc()).containsEntry("lyDoTuChoi", "k thấy ảnh check in");
        assertThat(ds.get(0).getMucLoai()).isEqualTo("THUC_CHIEN");
        assertThat(ds.get(1).getMuc()).isNull();
        verify(mucKhieuNai, never()).tomTat(any(), any());
    }

    @Test
    @DisplayName("Buổi đào tạo nhóm: ai cũng khiếu nại được (thường vì chưa có tên điểm danh), kèm daDu của người gửi")
    void buoiDaoTaoNhom() {
        Map<String, Object> buoi = new LinkedHashMap<>(Map.of("id", 55L, "trangThai", "COMPLETED",
                "loai", "DAO_TAO_NHOM", "tenLoai", "Đào tạo", "noiDung", "Kỹ năng chốt khách"));
        when(mucKhieuNai.tomTat("DAO_TAO_NHOM", 55L)).thenReturn(buoi);
        when(mucKhieuNai.daDu(55L, 9L)).thenReturn(false);

        var kq = service.createAndBroadcastFeedback(9L, khieuNai("DAO_TAO_NHOM", "55"));

        ArgumentCaptor<Feedback> luu = ArgumentCaptor.forClass(Feedback.class);
        verify(feedbackRepository).saveAndFlush(luu.capture());
        assertThat(luu.getValue().getMucLoai()).isEqualTo("DAO_TAO_NHOM");
        assertThat(luu.getValue().getMucId()).isEqualTo(55L);
        assertThat(kq.getMuc()).containsEntry("daDu", false).containsEntry("noiDung", "Kỹ năng chốt khách");
    }

    @Test
    @DisplayName("Tên cũ DAO_TAO được hiểu là đào tạo 1-1")
    void tenCuDaoTao() {
        assertThat(MucKhieuNai.chuanLoai("dao_tao")).isEqualTo("DAO_TAO_1_1");
        assertThat(MucKhieuNai.phaiLaCuaMinh("DAO_TAO_1_1")).isTrue();
        assertThat(MucKhieuNai.phaiLaCuaMinh("DAO_TAO_NHOM")).isFalse();
    }

    @Test
    @DisplayName("Tóm tắt thực chiến: lấy mã người gửi, trạng thái, lý do, ảnh, khách, dự án")
    void tomTatThucChien() {
        User u = new User();
        u.setId(7L);
        FieldBattle fb = FieldBattle.builder().id(403L).user(u).status("REJECTED")
                .rejectReason("k thấy ảnh check in").content("Khách ở Văn Khê")
                .customerName("A Nguyện").project("Le Parc").battleType("SUPPORT")
                .submittedAt(ZonedDateTime.now()).build();

        var m = MucKhieuNai.cuaThucChien(fb);

        assertThat(m).containsEntry("chuId", 7L).containsEntry("trangThai", "REJECTED")
                .containsEntry("noiDung", "Khách ở Văn Khê")
                .containsEntry("thongTin", "Loại: Hỗ trợ · Khách: A Nguyện · Dự án: Le Parc")
                .containsEntry("loaiThucChien", "SUPPORT")
                .doesNotContainKey("anh");
    }

    @Test
    @DisplayName("Tóm tắt bài đăng có dạng bài (POST / VIDEO) để trang Góp ý đổi dạng khi duyệt lại")
    void tomTatBaiDangCoDang() {
        User u = new User();
        u.setId(7L);
        SocialPost p = new SocialPost();
        p.setId(693L);
        p.setUser(u);
        p.setStatus("REJECTED");
        p.setPlatform("OTHER");
        p.setContentType("VIDEO");

        var m = MucKhieuNai.cuaBaiDang(p);

        assertThat(m).containsEntry("dang", "VIDEO").containsEntry("thongTin", "Kênh: OTHER · Dạng: VIDEO");
    }
}
