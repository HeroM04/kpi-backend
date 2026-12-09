package com.trilong.kpibackend.modules.attendance.service;

import com.trilong.kpibackend.core.service.FaceRecognitionService;
import com.trilong.kpibackend.core.service.FaceRecognitionService.KetQuaSoMat;
import com.trilong.kpibackend.modules.attendance.dto.CheckinRequestDTO;
import com.trilong.kpibackend.modules.attendance.entity.CheckinLog;
import com.trilong.kpibackend.modules.attendance.repository.CheckinLogRepository;
import com.trilong.kpibackend.modules.kpi.service.KpiCalculationService;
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
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Chấm công VÀO khi bật so khuôn mặt (AWS Rekognition).
 *
 * <p>30/11/2026: tài khoản AWS bị tạm khóa, máy chủ coi lỗi AWS là "không khớp"
 * → không ai chấm công vào được cả buổi sáng. Dịch vụ so mặt hỏng thì phải cho
 * qua; chỉ chặn khi AWS thật sự nói không khớp.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CheckinKhuonMatTest {

    private static final Long NGUOI = 7L;

    @Mock CheckinLogRepository checkinRepo;
    @Mock UserRepository userRepository;
    @Mock KpiCalculationService kpi;
    @Mock SimpMessagingTemplate messagingTemplate;
    @Mock FaceRecognitionService faceRecognitionService;
    @Mock TangCaService tangCaService;
    @org.mockito.Mock com.trilong.kpibackend.modules.attendance.repository.LeaveRequestRepository leaveRequestRepository;
    @InjectMocks CheckinService service;

    private CheckinRequestDTO luotVao() {
        CheckinRequestDTO req = new CheckinRequestDTO();
        req.setActionType("CHECK_IN");
        req.setLatitude(20.999042);
        req.setLongitude(105.806702);
        req.setPhotoUrl("https://anh/cham-cong.jpg");
        return req;
    }

    @BeforeEach
    void chuanBi() {
        ReflectionTestUtils.setField(service, "isRekognitionEnabled", true);
        User u = User.builder().id(NGUOI).fullName("Trần Thị Hương").role("SALE")
                .avatarUrl("https://anh/dai-dien.jpg").build();
        when(userRepository.findById(NGUOI)).thenReturn(Optional.of(u));
        when(userRepository.khoaTheoId(NGUOI)).thenReturn(Optional.of(u));
        when(checkinRepo.save(any())).thenAnswer(i -> {
            CheckinLog c = i.getArgument(0);
            if (c.getId() == null) c.setId(99L);
            return c;
        });
    }

    @Test
    @DisplayName("AWS hỏng (tài khoản bị khóa, mất mạng) → vẫn ghi nhận chấm công, không chặn nhân sự")
    void awsHongVanChamDuoc() {
        when(faceRecognitionService.soKhuonMat(any(), any())).thenReturn(KetQuaSoMat.KHONG_SO_DUOC);

        CheckinLog moi = service.submitCheckin(NGUOI, luotVao());

        assertThat(moi.getId()).isEqualTo(99L);
        assertThat(moi.getActionType()).isEqualTo("CHECK_IN");
        verify(checkinRepo).save(any());
    }

    @Test
    @DisplayName("AWS nói không khớp → vẫn chặn như trước")
    void khongKhopThiChan() {
        when(faceRecognitionService.soKhuonMat(any(), any())).thenReturn(KetQuaSoMat.KHONG_KHOP);

        assertThatThrownBy(() -> service.submitCheckin(NGUOI, luotVao()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("không khớp");
        verify(checkinRepo, never()).save(any());
    }

    @Test
    @DisplayName("Khớp → ghi nhận bình thường")
    void khopThiGhi() {
        when(faceRecognitionService.soKhuonMat(any(), any())).thenReturn(KetQuaSoMat.KHOP);

        assertThat(service.submitCheckin(NGUOI, luotVao()).getId()).isEqualTo(99L);
    }
}
