package com.trilong.kpibackend.modules.training.service;

import com.trilong.kpibackend.modules.notification.service.PushNotificationService;
import com.trilong.kpibackend.modules.training.entity.BaoCaoThamGiaDaoTao;
import com.trilong.kpibackend.modules.training.entity.TrainingSession;
import com.trilong.kpibackend.modules.training.repository.BaoCaoThamGiaDaoTaoRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingAttendeeRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingSessionRepository;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Báo cáo đã tham gia đào tạo khi không quét được mã: hạn gửi trong tuần, Admin duyệt mới tính có mặt. */
class BaoCaoThamGiaServiceTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    /** Thứ Tư 23/12/2026 14:00 — tuần 21/12–27/12. */
    static final ZonedDateTime BAT_DAU = ZonedDateTime.of(2026, 12, 23, 14, 0, 0, 0, VN);

    BaoCaoThamGiaDaoTaoRepository repo;
    TrainingAttendeeRepository duRepo;
    TrainingService trainingService;
    BaoCaoThamGiaService service;
    TrainingSession buoi;

    @BeforeEach
    void chuanBi() {
        repo = mock(BaoCaoThamGiaDaoTaoRepository.class);
        TrainingSessionRepository buoiRepo = mock(TrainingSessionRepository.class);
        duRepo = mock(TrainingAttendeeRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        trainingService = mock(TrainingService.class);
        service = new BaoCaoThamGiaService(repo, buoiRepo, duRepo, userRepo, trainingService,
                mock(PushNotificationService.class));

        buoi = new TrainingSession();
        buoi.setId(30L);
        buoi.setTitle("Kỹ năng chốt");
        buoi.setStatus("UPCOMING");
        buoi.setStartTime(BAT_DAU);
        when(buoiRepo.findById(30L)).thenReturn(Optional.of(buoi));
        when(repo.findBySessionIdAndUserId(30L, 7L)).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(i -> {
            BaoCaoThamGiaDaoTao b = i.getArgument(0);
            if (b.getId() == null) b.setId(5L);
            return b;
        });
        when(userRepo.findAll()).thenReturn(List.of());
    }

    @Test
    @DisplayName("Hạn gửi là 00:00 thứ Hai tuần sau")
    void hanGui() {
        assertThat(BaoCaoThamGiaService.hanGui(buoi))
                .isEqualTo(ZonedDateTime.of(2026, 12, 28, 0, 0, 0, 0, VN));
    }

    @Test
    @DisplayName("Gửi trong tuần, sau giờ học, có ảnh → chờ duyệt")
    void guiHopLe() {
        BaoCaoThamGiaDaoTao b = service.gui(30L, 7L, " https://anh/a.jpg ", "Hết pin", BAT_DAU.plusDays(4).plusHours(9));
        assertThat(b.getStatus()).isEqualTo("PENDING");
        assertThat(b.getPhotoUrl()).isEqualTo("https://anh/a.jpg");
        verify(trainingService, never()).diemDanhTheoBaoCao(any(), any());
    }

    @Test
    @DisplayName("Sang thứ Hai tuần sau → quá hạn")
    void quaHan() {
        assertThatThrownBy(() -> service.gui(30L, 7L, "https://anh/a.jpg", null,
                ZonedDateTime.of(2026, 12, 28, 0, 0, 1, 0, VN)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("quá hạn");
    }

    @Test
    @DisplayName("Chưa tới giờ học → chưa gửi được; thiếu ảnh → báo lỗi")
    void chuaToiGioHoacThieuAnh() {
        assertThatThrownBy(() -> service.gui(30L, 7L, "https://anh/a.jpg", null, BAT_DAU.minusMinutes(5)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("chưa bắt đầu");
        assertThatThrownBy(() -> service.gui(30L, 7L, " ", null, BAT_DAU.plusHours(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ảnh");
    }

    @Test
    @DisplayName("Đã điểm danh rồi → không cần báo cáo")
    void daDiemDanh() {
        when(duRepo.existsBySessionIdAndUserId(30L, 7L)).thenReturn(true);
        assertThatThrownBy(() -> service.gui(30L, 7L, "https://anh/a.jpg", null, BAT_DAU.plusHours(1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("điểm danh");
    }

    @Test
    @DisplayName("Bị từ chối → gửi lại được (về chờ duyệt); đã duyệt → khóa")
    void guiLai() {
        BaoCaoThamGiaDaoTao cu = new BaoCaoThamGiaDaoTao();
        cu.setId(5L);
        cu.setStatus("REJECTED");
        cu.setReviewNote("Ảnh mờ");
        when(repo.findBySessionIdAndUserId(30L, 7L)).thenReturn(Optional.of(cu));

        service.gui(30L, 7L, "https://anh/b.jpg", null, BAT_DAU.plusHours(2));
        assertThat(cu.getStatus()).isEqualTo("PENDING");
        assertThat(cu.getReviewNote()).isNull();

        cu.setStatus("APPROVED");
        assertThatThrownBy(() -> service.gui(30L, 7L, "https://anh/c.jpg", null, BAT_DAU.plusHours(3)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("đã được duyệt");
    }

    @Test
    @DisplayName("Admin duyệt → tính có mặt; từ chối phải có lý do và không tính")
    void duyet() {
        BaoCaoThamGiaDaoTao b = new BaoCaoThamGiaDaoTao();
        b.setId(5L);
        b.setSessionId(30L);
        b.setUserId(7L);
        b.setStatus("PENDING");
        when(repo.findById(5L)).thenReturn(Optional.of(b));

        assertThatThrownBy(() -> service.duyet(5L, 1L, false, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(b.getStatus()).isEqualTo("PENDING");

        service.duyet(5L, 1L, true, null);
        assertThat(b.getStatus()).isEqualTo("APPROVED");
        verify(trainingService).diemDanhTheoBaoCao(30L, 7L);

        assertThatThrownBy(() -> service.duyet(5L, 1L, true, null))
                .isInstanceOf(IllegalStateException.class);
    }
}
