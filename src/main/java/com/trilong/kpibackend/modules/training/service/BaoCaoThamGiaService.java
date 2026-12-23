package com.trilong.kpibackend.modules.training.service;

import com.trilong.kpibackend.core.utils.GioVN;
import com.trilong.kpibackend.core.utils.LyDoTuChoi;
import com.trilong.kpibackend.modules.notification.service.PushNotificationService;
import com.trilong.kpibackend.modules.training.dto.BaoCaoThamGiaDTO;
import com.trilong.kpibackend.modules.training.entity.BaoCaoThamGiaDaoTao;
import com.trilong.kpibackend.modules.training.entity.TrainingSession;
import com.trilong.kpibackend.modules.training.repository.BaoCaoThamGiaDaoTaoRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingAttendeeRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingSessionRepository;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.temporal.WeekFields;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Báo cáo "đã tham gia buổi đào tạo nhưng không quét được mã" (yêu cầu 23/12/2026):
 * nhân sự gửi ảnh, Admin duyệt thì được tính có mặt ở buổi đó.
 *
 * <p>Hạn gửi là hết Chủ nhật của tuần có buổi học — điểm đào tạo chấm theo tuần,
 * để sang tuần sau mới báo là quá muộn. Admin thì duyệt lúc nào cũng được; duyệt
 * sau khi tuần đã chốt thì hệ thống chấm lại tuần đó và trả điểm nếu đủ buổi.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BaoCaoThamGiaService {

    private final BaoCaoThamGiaDaoTaoRepository baoCaoRepository;
    private final TrainingSessionRepository trainingSessionRepository;
    private final TrainingAttendeeRepository trainingAttendeeRepository;
    private final UserRepository userRepository;
    private final TrainingService trainingService;
    private final PushNotificationService pushNotificationService;

    private static final Set<String> TRANG_THAI = Set.of("PENDING", "APPROVED", "REJECTED");

    /** Hết hạn gửi: 00:00 thứ Hai của tuần SAU tuần có buổi học (giờ VN). */
    static ZonedDateTime hanGui(TrainingSession buoi) {
        if (buoi == null || buoi.getStartTime() == null) return null;
        LocalDate thuHai = GioVN.ngayCua(buoi.getStartTime()).with(WeekFields.ISO.dayOfWeek(), 1);
        return thuHai.plusWeeks(1).atStartOfDay(GioVN.VN);
    }

    /**
     * Nhân sự gửi (hoặc gửi lại) báo cáo đã tham gia một buổi.
     *
     * @param bayGio thời điểm gửi — tách ra để kiểm thử hạn gửi
     */
    @Transactional
    public BaoCaoThamGiaDaoTao gui(Long sessionId, Long userId, String photoUrl, String note, ZonedDateTime bayGio) {
        TrainingSession buoi = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo."));
        if ("CANCELLED".equals(buoi.getStatus())) {
            throw new IllegalStateException("Buổi đào tạo này đã bị hủy.");
        }
        if (photoUrl == null || photoUrl.isBlank()) {
            throw new IllegalArgumentException("Cần ảnh chụp tại buổi học để Admin xác nhận.");
        }
        if (buoi.getStartTime() != null && bayGio.isBefore(buoi.getStartTime())) {
            throw new IllegalStateException("Buổi học chưa bắt đầu. Tham gia xong mới gửi báo cáo được.");
        }
        ZonedDateTime han = hanGui(buoi);
        if (han != null && !bayGio.isBefore(han)) {
            throw new IllegalStateException("Đã quá hạn báo cáo. Chỉ gửi được trong tuần có buổi học (hết Chủ nhật).");
        }
        if (trainingAttendeeRepository.existsBySessionIdAndUserId(sessionId, userId)) {
            throw new IllegalStateException("Bạn đã được điểm danh buổi này rồi.");
        }

        BaoCaoThamGiaDaoTao bc = baoCaoRepository.findBySessionIdAndUserId(sessionId, userId)
                .orElseGet(BaoCaoThamGiaDaoTao::new);
        if ("APPROVED".equals(bc.getStatus()) && bc.getId() != null) {
            throw new IllegalStateException("Báo cáo của bạn đã được duyệt.");
        }
        boolean guiMoi = bc.getId() == null || "REJECTED".equals(bc.getStatus());

        bc.setSessionId(sessionId);
        bc.setUserId(userId);
        bc.setPhotoUrl(photoUrl.trim());
        bc.setNote(note == null || note.isBlank() ? null : note.trim());
        bc.setStatus("PENDING");
        bc.setReviewedBy(null);
        bc.setReviewedAt(null);
        bc.setReviewNote(null);
        bc.setUpdatedAt(bayGio);
        BaoCaoThamGiaDaoTao daLuu = baoCaoRepository.save(bc);

        // Báo người duyệt khi có báo cáo mới (sửa ảnh của báo cáo đang chờ thì thôi)
        if (guiMoi) {
            try {
                List<Long> nguoiDuyet = userRepository.findAll().stream()
                        .filter(u -> "ACTIVE".equals(u.getStatus()))
                        .filter(u -> "ADMIN".equals(u.getRole()) || "TRUONG_PHONG".equals(u.getRole()))
                        .map(User::getId).toList();
                String ten = userRepository.findById(userId).map(User::getFullName).orElse("Nhân sự");
                pushNotificationService.guiToiNhieuNguoi(nguoiDuyet,
                        "Báo cáo tham gia đào tạo",
                        ten + " báo đã dự buổi “" + buoi.getTitle() + "” nhưng không quét được mã. Chờ bạn duyệt.",
                        Map.of("type", "bao_cao_dao_tao", "sessionId", String.valueOf(sessionId)));
            } catch (Exception e) {
                log.warn("[Push] Không gửi được thông báo báo cáo tham gia: {}", e.getMessage());
            }
        }
        return daLuu;
    }

    /** Admin duyệt (tính có mặt) hoặc từ chối (bắt buộc lý do). */
    @Transactional
    public BaoCaoThamGiaDaoTao duyet(Long id, Long adminId, boolean chapNhan, String ghiChu) {
        BaoCaoThamGiaDaoTao bc = baoCaoRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy báo cáo."));
        if (!"PENDING".equals(bc.getStatus())) {
            throw new IllegalStateException("Báo cáo này đã được xử lý rồi.");
        }
        if (!chapNhan) ghiChu = LyDoTuChoi.batBuoc(ghiChu);

        bc.setStatus(chapNhan ? "APPROVED" : "REJECTED");
        bc.setReviewedBy(adminId);
        bc.setReviewedAt(ZonedDateTime.now());
        bc.setReviewNote(ghiChu == null || ghiChu.isBlank() ? null : ghiChu.trim());
        BaoCaoThamGiaDaoTao daLuu = baoCaoRepository.save(bc);

        if (chapNhan) trainingService.diemDanhTheoBaoCao(bc.getSessionId(), bc.getUserId());

        try {
            String ten = trainingSessionRepository.findById(bc.getSessionId())
                    .map(TrainingSession::getTitle).orElse("buổi đào tạo");
            pushNotificationService.guiToiNhanSu(bc.getUserId(),
                    chapNhan ? "Báo cáo tham gia được duyệt" : "Báo cáo tham gia bị từ chối",
                    chapNhan
                            ? "Bạn được tính có mặt ở buổi “" + ten + "”."
                            : "Buổi “" + ten + "”: " + daLuu.getReviewNote(),
                    Map.of("type", "bao_cao_dao_tao_ket_qua", "sessionId", String.valueOf(bc.getSessionId())));
        } catch (Exception e) {
            log.warn("[Push] Không gửi được kết quả duyệt báo cáo tham gia: {}", e.getMessage());
        }
        return daLuu;
    }

    public List<BaoCaoThamGiaDTO> cuaToi(Long userId) {
        return kemThongTin(baoCaoRepository.findByUserIdOrderByCreatedAtDesc(userId));
    }

    /** @param trangThai PENDING · APPROVED · REJECTED; trống hoặc ALL = tất cả */
    public List<BaoCaoThamGiaDTO> danhSach(String trangThai) {
        if (trangThai == null || trangThai.isBlank() || "ALL".equalsIgnoreCase(trangThai.trim())) {
            return kemThongTin(baoCaoRepository.findAllByOrderByCreatedAtDesc());
        }
        String tt = trangThai.trim().toUpperCase();
        if (!TRANG_THAI.contains(tt)) throw new IllegalArgumentException("Trạng thái không hợp lệ: " + trangThai);
        return kemThongTin(baoCaoRepository.findByStatusOrderByCreatedAtDesc(tt));
    }

    public BaoCaoThamGiaDTO dto(BaoCaoThamGiaDaoTao b) {
        return kemThongTin(List.of(b)).get(0);
    }

    /** Ghép tên nhân sự, tên buổi, người duyệt — nạp gộp một lượt, không hỏi trong vòng lặp. */
    private List<BaoCaoThamGiaDTO> kemThongTin(List<BaoCaoThamGiaDaoTao> ds) {
        if (ds.isEmpty()) return List.of();
        Set<Long> idNguoi = ds.stream().flatMap(b -> java.util.stream.Stream.of(b.getUserId(), b.getReviewedBy()))
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, User> nguoi = userRepository.findAllById(idNguoi).stream()
                .collect(Collectors.toMap(User::getId, u -> u));
        Map<Long, TrainingSession> buoi = trainingSessionRepository
                .findAllById(ds.stream().map(BaoCaoThamGiaDaoTao::getSessionId).distinct().toList())
                .stream().collect(Collectors.toMap(TrainingSession::getId, s -> s));
        return ds.stream().map(b -> {
            TrainingSession s = buoi.get(b.getSessionId());
            User duyet = b.getReviewedBy() == null ? null : nguoi.get(b.getReviewedBy());
            return BaoCaoThamGiaDTO.from(b, nguoi.get(b.getUserId()), s,
                    duyet == null ? null : duyet.getFullName(), hanGui(s));
        }).toList();
    }
}
