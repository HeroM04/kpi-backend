package com.trilong.kpibackend.modules.feedback.service;

import com.trilong.kpibackend.core.service.CloudinaryService;
import com.trilong.kpibackend.modules.feedback.entity.Feedback;
import com.trilong.kpibackend.modules.feedback.repository.FeedbackRepository;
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
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Admin trả lời góp ý kèm ảnh: ảnh lên kho ảnh, nhân sự thấy ảnh dưới lời trả lời. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FeedbackTraLoiAnhTest {

    private static final String GOC = "https://anh.trilongland.vn/kpi-system/";

    @Mock FeedbackRepository feedbackRepository;
    @Mock UserRepository userRepository;
    @Mock SimpMessagingTemplate messagingTemplate;
    @Mock CloudinaryService cloudinary;
    @InjectMocks FeedbackService service;

    private Feedback gopY;
    private int dem = 0;

    @BeforeEach
    void chuanBi() throws Exception {
        gopY = Feedback.builder().id(90L).senderId(7L).content("Sao em bị trừ điểm?").targetType("COMPANY").build();
        User admin = new User();
        admin.setId(1L);
        admin.setFullName("Admin");
        when(feedbackRepository.existsById(90L)).thenReturn(true);
        when(feedbackRepository.findById(90L)).thenReturn(Optional.of(gopY));
        when(feedbackRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(userRepository.findById(1L)).thenReturn(Optional.of(admin));
        when(userRepository.findById(7L)).thenReturn(Optional.empty());
        when(cloudinary.uploadImage(any())).thenAnswer(i -> GOC + "tl-" + (++dem) + "_g.jpg");
    }

    private MultipartFile anh() {
        return new MockMultipartFile("images", "bang-diem.png", "image/png", new byte[]{1, 2, 3});
    }

    @Test
    @DisplayName("Trả lời kèm 2 ảnh → lưu 2 link, trả về cho app, báo cho người gửi kèm ảnh")
    void traLoiKemAnh() throws Exception {
        var kq = service.replyWithImages(90L, 1L, "Chị xem bảng điểm bên dưới", List.of(anh(), anh()));

        assertThat(gopY.getReplyImageUrls()).isEqualTo(GOC + "tl-1_g.jpg," + GOC + "tl-2_g.jpg");
        assertThat(kq.getReplyImageUrls()).containsExactly(GOC + "tl-1_g.jpg", GOC + "tl-2_g.jpg");
        assertThat(kq.getAdminReply()).isEqualTo("Chị xem bảng điểm bên dưới");
        assertThat(kq.getStatus()).isEqualTo("RESOLVED");
        assertThat(kq.getImageUrls()).isEmpty();   // ảnh của người gửi không lẫn với ảnh trả lời

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Object> bao = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/feedbacks/user/7"), bao.capture());
        assertThat(((Map<String, Object>) bao.getValue()).get("replyImageUrls"))
                .isEqualTo(List.of(GOC + "tl-1_g.jpg", GOC + "tl-2_g.jpg"));
    }

    @Test
    @DisplayName("Chỉ gửi ảnh, không ghi chữ → lời trả lời ghi 'xem ảnh đính kèm'")
    void chiCoAnh() throws Exception {
        var kq = service.replyWithImages(90L, 1L, "  ", List.of(anh()));
        assertThat(kq.getAdminReply()).contains("ảnh đính kèm");
    }

    @Test
    @DisplayName("Không chữ, không ảnh → từ chối, không đưa gì lên")
    void rong() throws Exception {
        assertThatThrownBy(() -> service.replyWithImages(90L, 1L, null, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        verify(cloudinary, never()).uploadImage(any());
        verify(feedbackRepository, never()).save(any());
    }

    @Test
    @DisplayName("Quá 5 ảnh, hoặc góp ý đã bị xóa → từ chối trước khi đưa ảnh lên")
    void tuChoiTruoc() throws Exception {
        List<MultipartFile> sau = new ArrayList<>();
        for (int i = 0; i < 6; i++) sau.add(anh());
        assertThatThrownBy(() -> service.replyWithImages(90L, 1L, "x", sau)).hasMessageContaining("5 ảnh");

        when(feedbackRepository.existsById(91L)).thenReturn(false);
        assertThatThrownBy(() -> service.replyWithImages(91L, 1L, "x", List.of(anh())))
                .hasMessageContaining("Không tìm thấy");
        verify(cloudinary, never()).uploadImage(any());
    }

    @Test
    @DisplayName("Ảnh thứ hai lỗi → xóa ảnh đầu đã đưa lên, không lưu lời trả lời")
    void loiGiuaChung() throws Exception {
        when(cloudinary.uploadImage(any()))
                .thenReturn(GOC + "dau_g.jpg")
                .thenThrow(new IllegalArgumentException("Chỉ chấp nhận file ảnh"));

        assertThatThrownBy(() -> service.replyWithImages(90L, 1L, "x", List.of(anh(), anh())))
                .hasMessageContaining("file ảnh");
        verify(cloudinary).xoaTheoUrl(GOC + "dau_g.jpg");
        verify(feedbackRepository, never()).save(any());
    }

    @Test
    @DisplayName("Trả lời lại chỉ bằng chữ → giữ ảnh cũ; trả lời lại kèm ảnh mới → xóa ảnh cũ")
    void traLoiLai() throws Exception {
        gopY.setReplyImageUrls(GOC + "cu_g.jpg");

        service.replyFeedback(90L, 1L, "Bổ sung thêm");
        assertThat(gopY.getReplyImageUrls()).isEqualTo(GOC + "cu_g.jpg");
        verify(cloudinary, never()).xoaTheoUrl(anyString());

        service.replyWithImages(90L, 1L, "Ảnh mới", List.of(anh()));
        assertThat(gopY.getReplyImageUrls()).isEqualTo(GOC + "tl-1_g.jpg");
        verify(cloudinary).xoaTheoUrl(GOC + "cu_g.jpg");
    }

    @Test
    @DisplayName("Xóa góp ý → xóa cả ảnh của người gửi lẫn ảnh trả lời")
    void xoaGopYXoaCaAnhTraLoi() {
        gopY.setImageUrls(GOC + "nv_g.jpg");
        gopY.setReplyImageUrls(GOC + "ad_g.jpg");

        service.deleteFeedback(90L);

        verify(cloudinary).xoaTheoUrl(GOC + "nv_g.jpg");
        verify(cloudinary).xoaTheoUrl(GOC + "ad_g.jpg");
    }
}
