package com.trilong.kpibackend.modules.training.service;

import com.trilong.kpibackend.modules.kpi.entity.KpiAutoGrant;
import com.trilong.kpibackend.modules.kpi.entity.KpiLedgerEntry;
import com.trilong.kpibackend.modules.kpi.repository.KpiAutoGrantRepository;
import com.trilong.kpibackend.modules.kpi.service.KpiCalculationService;
import com.trilong.kpibackend.modules.training.dto.CreateTrainingSessionDTO;
import com.trilong.kpibackend.core.utils.GioVN;
import com.trilong.kpibackend.modules.training.dto.TrainingAttendeeResponseDTO;
import com.trilong.kpibackend.modules.training.dto.TrainingRsvpResponseDTO;
import com.trilong.kpibackend.modules.training.entity.TrainingAttendee;
import com.trilong.kpibackend.modules.training.entity.TrainingRsvp;
import com.trilong.kpibackend.modules.training.entity.TrainingSession;
import com.trilong.kpibackend.modules.training.repository.TrainingAttendeeRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingRsvpRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingSessionRepository;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class TrainingService {

    private final TrainingSessionRepository trainingSessionRepository;
    private final TrainingAttendeeRepository trainingAttendeeRepository;
    private final TrainingRsvpRepository trainingRsvpRepository;
    private final KpiAutoGrantRepository kpiAutoGrantRepository;
    private final com.trilong.kpibackend.modules.kpi.repository.KpiLedgerEntryRepository kpiLedgerEntryRepository;
    private final com.trilong.kpibackend.modules.kpi.repository.KpiWeeklyScoreRepository kpiWeeklyScoreRepository;
    private final UserRepository userRepository;
    private final KpiCalculationService kpiCalculationService;
    private final com.trilong.kpibackend.modules.notification.service.PushNotificationService pushNotificationService;

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /**
     * Điểm học tập mỗi tuần — cũng chính là mức thưởng khi dự đủ.
     *
     * <p>Theo bảng tiêu chí, mục "Học tập, Đào tạo" tối đa 15đ/tuần, nằm trong
     * nhóm Phát triển cá nhân (trần 30đ). Từ nay là "được cả hoặc không được
     * gì" chứ không cộng dồn từng buổi: dự đủ mọi buổi bắt buộc thì trọn 15đ,
     * thiếu một buổi là 0.
     */
    public static final int CAP_TRAINING_PER_WEEK = 15;

    // ══════════════════════════════════════════════════════════════════════
    //  CHẤM ĐIỂM ĐÀO TẠO THEO TUẦN
    // ══════════════════════════════════════════════════════════════════════

    /** Mã ghi nhận khoản điểm đào tạo tuần, để chạy lại không cộng trùng. */
    private static final String GRANT_TUAN = "TRAINING_WEEK";

    private static final String DG_KHONG_TO_CHUC =
            "Cả tuần công ty không tổ chức buổi đào tạo nào — cộng mặc định theo quy định";
    private static final String DG_THU_HOI_SOM =
            "Thu hồi điểm đào tạo tuần đã cộng sớm — điểm đào tạo chỉ chốt vào tối Chủ nhật";
    private static final String DG_TRA_LAI =
            "Trả lại điểm bị trừ nhầm khi chấm đào tạo tuần sớm — điểm đào tạo chỉ chốt vào tối Chủ nhật";

    /**
     * Dòng nhật ký này có phải khoản cộng/trừ của cơ chế điểm đào tạo TUẦN không
     * — gồm cả câu chữ của các bản cũ, vì nhật ký tuần này còn nguyên những dòng đó.
     */
    static boolean laDongDiemDaoTaoTuan(String dienGiai) {
        if (dienGiai == null) return false;
        return dienGiai.startsWith("Tuần này công ty không tổ chức đào tạo")      // bản cũ, cộng sớm
            || dienGiai.startsWith("Thiếu buổi đào tạo bắt buộc trong tuần")
            || (dienGiai.startsWith("Đã dự đủ ") && dienGiai.contains("buổi đào tạo bắt buộc của tuần"))
            || dienGiai.startsWith("Cả tuần công ty không tổ chức buổi đào tạo nào")
            || dienGiai.startsWith("Tuần chưa khép nên chưa chốt điểm đào tạo")
            || dienGiai.startsWith("Thu hồi điểm đào tạo tuần đã cộng sớm")
            || dienGiai.startsWith("Trả lại điểm bị trừ nhầm khi chấm đào tạo tuần sớm");
    }

    /** Kết quả gỡ điểm đào tạo tuần đã cộng sớm. */
    public record KetQuaThuHoi(String tuan, int soNguoi, int tongDiemThuHoi, int tongDiemTraLai) {}

    /**
     * Gỡ SẠCH mọi khoản điểm đào tạo tuần của TUẦN ĐANG CHẠY, cho mọi người.
     *
     * <p>Không trừ đại 15đ mỗi người: tuần này có người được cộng +15, bị gỡ −15
     * nhưng khoản gỡ bị mức sàn 0đ nuốt (lúc đó nhóm đang 0 vì vắng không phép),
     * rồi lại được +15 — thực giữ 30đ. Có người thì ngược lại, khoản gỡ ăn vào
     * điểm chấm công. Cách đúng duy nhất: <b>chấm lại cả tuần của từng người từ
     * nhật ký, bỏ qua mọi dòng của cơ chế đào tạo tuần</b>, theo đúng thứ tự và
     * đúng trần 0–30 như lúc cộng thật, rồi đưa điểm tuần về đúng con số đó.
     *
     * <p>Chỉ đụng tuần ĐANG CHẠY: tuần đã khép thì điểm đào tạo lúc này là điểm
     * chốt thật, không được gỡ. Chạy lại không làm gì — dòng điều chỉnh cũng là
     * dòng của cơ chế đào tạo nên lần sau bị bỏ qua, và điểm đã khớp.
     */
    @Transactional
    public KetQuaThuHoi goDiemDaoTaoTuanDangChay() {
        ZonedDateTime bayGio = ZonedDateTime.now(VN_ZONE);
        LocalDate thuHai = bayGio.toLocalDate().with(java.time.temporal.WeekFields.ISO.dayOfWeek(), 1);
        String tuan = kpiCalculationService.getWeekString(bayGio);
        if (tuanDaKhep(thuHai)) return new KetQuaThuHoi(tuan, 0, 0, 0);

        Map<Long, List<KpiLedgerEntry>> theoNguoi = new java.util.LinkedHashMap<>();
        for (KpiLedgerEntry e : kpiLedgerEntryRepository.findByCategoryAndWeekOrderByIdAsc("attendance", tuan)) {
            theoNguoi.computeIfAbsent(e.getUserId(), k -> new java.util.ArrayList<>()).add(e);
        }

        int soNguoi = 0, thuHoi = 0, traLai = 0;
        for (var muc : theoNguoi.entrySet()) {
            List<KpiLedgerEntry> dong = muc.getValue();
            if (dong.stream().noneMatch(e -> laDongDiemDaoTaoTuan(e.getReason()))) continue;

            int dung = diemTuanKhongTinhDaoTao(dong);
            Long uid = muc.getKey();
            int hienTai = kpiWeeklyScoreRepository.findByUserIdAndWeek(uid, tuan)
                    .map(w -> w.getAttendance()).orElse(0);
            int chenh = dung - hienTai;
            if (chenh == 0) continue;

            kpiCalculationService.updateKpiPoints(uid, "attendance", chenh, mocGhiSo(thuHai),
                    chenh < 0 ? DG_THU_HOI_SOM : DG_TRA_LAI);
            soNguoi++;
            if (chenh < 0) thuHoi += -chenh; else traLai += chenh;
        }

        // Ghi nhận tuần về 0 để lượt chấm hằng đêm không tính lại theo số cũ
        for (KpiAutoGrant g : kpiAutoGrantRepository.findByPeriodAndGrantType(tuan, GRANT_TUAN)) {
            if (g.getPoints() != null && g.getPoints() != 0) {
                g.setPoints(0);
                g.setReason("Chưa chốt — điểm đào tạo tuần " + tuan + " chỉ chốt vào tối Chủ nhật");
                kpiAutoGrantRepository.save(g);
            }
        }

        log.info("[Đào tạo] Gỡ điểm đào tạo tuần {} cộng sớm: {} người, thu hồi {}đ, trả lại {}đ",
                tuan, soNguoi, thuHoi, traLai);
        return new KetQuaThuHoi(tuan, soNguoi, thuHoi, traLai);
    }

    /**
     * Điểm nhóm Phát triển cá nhân của tuần nếu KHÔNG có cơ chế đào tạo tuần:
     * cộng lần lượt từng dòng theo thứ tự ghi, kẹp trong 0–30 đúng như
     * {@code KpiCalculationService.updateKpiPoints} đã làm lúc cộng thật.
     */
    static int diemTuanKhongTinhDaoTao(List<KpiLedgerEntry> dongTheoThuTu) {
        int diem = 0;
        for (KpiLedgerEntry e : dongTheoThuTu) {
            if (laDongDiemDaoTaoTuan(e.getReason())) continue;
            int p = e.getPoints() == null ? 0 : e.getPoints();
            diem = Math.max(0, Math.min(KpiCalculationService.CAP_PERSONAL, diem + p));
        }
        return diem;
    }

    /**
     * Chấm lại điểm đào tạo của một nhân sự trong tuần chứa {@code mocTrongTuan}.
     *
     * <p>Quy định: <b>dự đủ mọi buổi đào tạo nhóm bắt buộc trong tuần mới được
     * trọn 15đ</b>, thiếu một buổi là không được gì. Khác hẳn cách cũ cộng dồn
     * 5đ mỗi buổi — cách cũ cho phép dự loe hoe vài buổi vẫn có điểm.
     *
     * <p>Một buổi được coi là ĐÃ PHỦ nếu nhân sự có bất kỳ dòng điểm danh nào,
     * bất kể nguồn: có mặt thật, được đánh dấu vì đã học nhóm kỹ năng đó, hay
     * được Admin duyệt miễn. Ba trường hợp đều nghĩa là "không nợ buổi này".
     *
     * <p>Chỉ xét buổi ĐÃ KẾT THÚC. Buổi còn ở phía trước chưa thể coi là bỏ lỡ.
     *
     * <p><b>Điểm đào tạo tuần CHỈ CHỐT KHI TUẦN ĐÃ KHÉP (sau 23:00 Chủ nhật).</b>
     * Giữa tuần không cộng, không trừ gì. Trước đây cộng ngay từ đầu tuần, nên
     * thứ Hai mọi người đã được 15đ kèm dòng "tuần này công ty không tổ chức đào
     * tạo" — trong khi buổi học nằm ở thứ Tư, chỉ là chưa diễn ra. Buổi ấy kết
     * thúc mà ai vắng thì gỡ, Admin dời lịch một cái lại cộng: nhật ký đầy dòng
     * cộng rồi trừ cùng một tuần, có khoản trừ còn bị mức sàn 0đ nuốt mất nên
     * người ta giữ luôn 30đ. Cuối tuần chốt một lần thì không còn những thứ đó.
     *
     * <p>Hàm này chạy lại bao nhiêu lần cũng ra cùng một kết quả: nó tính mức
     * điểm ĐÚNG của tuần rồi chỉ cộng/trừ phần chênh so với mức đã ghi nhận.
     */
    @Transactional
    public void chamDiemDaoTaoTuan(Long userId, ZonedDateTime mocTrongTuan) {
        String tuan = kpiCalculationService.getWeekString(mocTrongTuan);
        LocalDate thuHai = mocTrongTuan.withZoneSameInstant(VN_ZONE).toLocalDate()
                .with(java.time.temporal.WeekFields.ISO.dayOfWeek(), 1);

        List<TrainingSession> daKetThuc = buoiBatBuocTrongTuan(userId, thuHai);
        boolean khep = tuanDaKhep(thuHai);

        int mucDung;
        String dienGiaiCong = null;
        if (!khep) {
            mucDung = 0;   // tuần đang chạy: chưa chốt, không cộng gì
        } else if (!daKetThuc.isEmpty()) {
            boolean duHet = daKetThuc.stream()
                    .allMatch(s -> trainingAttendeeRepository.existsBySessionIdAndUserId(s.getId(), userId));
            mucDung = duHet ? CAP_TRAINING_PER_WEEK : 0;
            dienGiaiCong = "Đã dự đủ " + daKetThuc.size() + " buổi đào tạo bắt buộc của tuần";
        } else {
            mucDung = CAP_TRAINING_PER_WEEK;
            dienGiaiCong = DG_KHONG_TO_CHUC;
        }

        var ghiNhan = kpiAutoGrantRepository
                .findByUserIdAndPeriodAndGrantType(userId, tuan, GRANT_TUAN);
        int daCong = ghiNhan.map(g -> g.getPoints() == null ? 0 : g.getPoints()).orElse(0);
        int chenh = mucDung - daCong;
        if (chenh == 0) return;

        String dienGiai;
        if (chenh > 0) {
            dienGiai = dienGiaiCong;
        } else if (!khep) {
            dienGiai = DG_THU_HOI_SOM;   // khoản cộng sớm theo cách tính cũ
        } else {
            dienGiai = "Thiếu buổi đào tạo bắt buộc trong tuần — thu hồi điểm đã cộng";
        }

        // Thu hồi thì trừ đúng phần đã thực vào, không trừ theo mức quy định 15đ
        int diemGhi = chenh < 0 ? mucThuHoiThucTe(userId, tuan, chenh) : chenh;
        if (diemGhi != 0) {
            kpiCalculationService.updateKpiPoints(userId, "attendance", diemGhi,
                    mocGhiSo(thuHai), dienGiai);
        }

        var g = ghiNhan.orElseGet(KpiAutoGrant::new);
        g.setUserId(userId);
        g.setPeriod(tuan);
        g.setGrantType(GRANT_TUAN);
        g.setCategory("attendance");
        g.setPoints(mucDung);
        g.setReason(mucDung > 0
                ? "Dự đủ các buổi đào tạo bắt buộc của tuần " + tuan
                : "Thiếu buổi đào tạo bắt buộc trong tuần " + tuan);
        kpiAutoGrantRepository.save(g);
    }

    /**
     * Số điểm phải trừ khi thu hồi điểm đào tạo tuần (số âm, hoặc 0).
     *
     * <p>KHÔNG trừ theo mức quy định 15đ. Nhóm Phát triển cá nhân có trần 30đ:
     * ai đã gần đầy thì lúc cộng chỉ vào được 5đ ("Quy định 15đ, nhóm sắp đầy
     * nên chỉ vào được 5đ"). Thu hồi 15đ là trừ lẹm sang điểm khác của họ.
     */
    private int mucThuHoiThucTe(Long userId, String tuan, int chenhTheoQuyDinh) {
        List<KpiLedgerEntry> dong = kpiLedgerEntryRepository
                .findByUserIdAndCategoryAndWeekOrderByIdAsc(userId, "attendance", tuan);
        int hienTai = kpiWeeklyScoreRepository.findByUserIdAndWeek(userId, tuan)
                .map(w -> w.getAttendance()).orElse(0);
        return tinhMucThuHoi(dong, hienTai, chenhTheoQuyDinh);
    }

    /**
     * Tính lại điểm nhóm của tuần từ nhật ký, bỏ mọi dòng của cơ chế đào tạo tuần
     * (đúng thứ tự, đúng trần 0–30 như lúc cộng thật), rồi trừ phần chênh. Nhờ
     * vậy điểm khác từng bị trần "nuốt" vì khoản đào tạo cũng được tính lại đúng.
     *
     * <p>Nhật ký không khớp với điểm hiện tại (tuần cũ, trước khi có nhật ký) thì
     * trừ bằng tổng điểm THỰC VÀO của các dòng đào tạo tuần. Không bao giờ trừ quá
     * mức quy định.
     */
    static int tinhMucThuHoi(List<KpiLedgerEntry> dongTheoThuTu, int hienTai, int chenhTheoQuyDinh) {
        int phatLai = 0;
        for (KpiLedgerEntry e : dongTheoThuTu) {
            int p = e.getPoints() == null ? 0 : e.getPoints();
            phatLai = Math.max(0, Math.min(KpiCalculationService.CAP_PERSONAL, phatLai + p));
        }
        int chenh;
        if (phatLai == hienTai) {
            chenh = diemTuanKhongTinhDaoTao(dongTheoThuTu) - hienTai;
        } else {
            int thucVao = dongTheoThuTu.stream()
                    .filter(e -> laDongDiemDaoTaoTuan(e.getReason()))
                    .mapToInt(e -> e.getEffectivePoints() == null ? 0 : e.getEffectivePoints())
                    .sum();
            chenh = -Math.max(0, thucVao);
        }
        return Math.max(chenhTheoQuyDinh, Math.min(0, chenh));
    }

    /**
     * Tuần đã khép chưa — mốc để chốt khoản "cả tuần không có buổi đào tạo nào".
     *
     * <p>Lấy 23:00 Chủ nhật chứ không phải 00:00 thứ Hai: hai tác vụ hẹn giờ chốt
     * tuần chạy lúc 23:45 và 23:55 Chủ nhật, để mốc ở nửa đêm thì chính chúng
     * cũng coi là tuần chưa khép và không chốt được gì. Sau 23:00 Chủ nhật thì
     * thực tế không còn buổi đào tạo nào diễn ra nữa.
     */
    private boolean tuanDaKhep(LocalDate thuHai) {
        return tuanDaKhep(thuHai, ZonedDateTime.now(VN_ZONE));
    }

    static boolean tuanDaKhep(LocalDate thuHai, ZonedDateTime bayGio) {
        return bayGio.isAfter(thuHai.plusDays(6).atTime(23, 0).atZone(VN_ZONE));
    }

    /**
     * Mốc thời gian ghi vào nhật ký điểm.
     *
     * <p>Đang trong tuần thì ghi đúng lúc chấm, để nhân sự đọc nhật ký thấy khoản
     * điểm phát sinh hôm nào. Chấm bù một tuần đã qua thì neo vào trưa thứ Tư của
     * tuần ấy — phải nằm trong tuần thì khoản điểm mới rơi đúng kỳ.
     */
    private ZonedDateTime mocGhiSo(LocalDate thuHai) {
        return mocGhiSo(thuHai, ZonedDateTime.now(VN_ZONE));
    }

    static ZonedDateTime mocGhiSo(LocalDate thuHai, ZonedDateTime bayGio) {
        ZonedDateTime dauTuan = thuHai.atStartOfDay(VN_ZONE);
        ZonedDateTime sauTuan = thuHai.plusDays(7).atStartOfDay(VN_ZONE);
        return (!bayGio.isBefore(dauTuan) && bayGio.isBefore(sauTuan))
                ? bayGio
                : thuHai.plusDays(2).atTime(12, 0).atZone(VN_ZONE);
    }

    /**
     * Những buổi đào tạo nhóm trong tuần mà nhân sự này phải chịu trách nhiệm.
     *
     * <p>Bỏ qua buổi chưa kết thúc — còn ở phía trước thì chưa thể coi là bỏ lỡ.
     * Cũng bỏ qua buổi diễn ra trước ngày người này vào công ty.
     */
    private List<TrainingSession> buoiBatBuocTrongTuan(Long userId, LocalDate thuHai) {
        ZonedDateTime tu = thuHai.atStartOfDay(VN_ZONE);
        ZonedDateTime den = thuHai.plusDays(7).atStartOfDay(VN_ZONE);
        ZonedDateTime bayGio = ZonedDateTime.now(VN_ZONE);

        LocalDate ngayVao = userRepository.findById(userId)
                .map(com.trilong.kpibackend.modules.user.service.UserService::joinedDateOf)
                .orElse(null);

        return trainingSessionRepository.findTrongKhoang(tu, den).stream()
                .filter(s -> s.getEndTime() != null && !s.getEndTime().isAfter(bayGio))
                .filter(s -> ngayVao == null || s.getStartTime() == null
                        || !s.getStartTime().withZoneSameInstant(VN_ZONE).toLocalDate().isBefore(ngayVao))
                .toList();
    }

    /** Chấm lại điểm đào tạo tuần này cho nhân sự thuộc diện chấm KPI. */
    @Transactional
    public int chamDiemDaoTaoTuanChoTatCa(ZonedDateTime mocTrongTuan) {
        int n = 0;
        for (User u : userRepository.findAll()) {
            if (!"ACTIVE".equals(u.getStatus())) continue;
            // Văn phòng và Admin không chấm KPI. Bỏ qua ngay ở đây thay vì để hàm
            // chấm chạy rồi bị chặn ở khâu cộng điểm: mỗi đêm khỏi ghi thừa một
            // dòng ghi nhận cho từng người của Back-Office.
            if (!KpiCalculationService.duocChamKpi(u)) continue;
            try {
                chamDiemDaoTaoTuan(u.getId(), mocTrongTuan);
                n++;
            } catch (Exception e) {
                log.warn("[Đào tạo] Không chấm được điểm tuần cho userId={}: {}", u.getId(), e.getMessage());
            }
        }
        return n;
    }

    @Transactional
    public TrainingSession createSession(CreateTrainingSessionDTO dto) {
        if (trainingSessionRepository.findByRoomCode(dto.getRoomCode()).isPresent()) {
            throw new IllegalArgumentException("Mã phòng đào tạo '" + dto.getRoomCode() + "' đã tồn tại!");
        }

        TrainingSession session = TrainingSession.builder()
                .title(dto.getTitle())
                .description(dto.getDescription())
                .presenter(dto.getPresenter())
                .roomCode(dto.getRoomCode())
                .startTime(dto.getStartTime() != null ? dto.getStartTime() : ZonedDateTime.now())
                .location(dto.getLocation())
                .maxSlots(dto.getMaxSlots() != null ? dto.getMaxSlots() : 20)
                .durationMinutes(dto.getDurationMinutes() != null ? dto.getDurationMinutes() : 120)
                .trainingType("PROJECT".equalsIgnoreCase(dto.getTrainingType()) ? "PROJECT" : "SKILL")
                .skillGroup(dto.getSkillGroup() != null && !dto.getSkillGroup().isBlank()
                        ? dto.getSkillGroup().trim() : null)
                .status("UPCOMING")
                .photoUrl(dto.getPhotoUrl())
                .videoUrl(dto.getVideoUrl())
                .build();

        TrainingSession daLuu = trainingSessionRepository.save(session);
        // Ai đã học nhóm kỹ năng này ở buổi trước thì đánh dấu sẵn, khỏi phải học lại
        tuDiemDanhNguoiDaHocNhom(daLuu);

        // Buổi mới làm phát sinh nghĩa vụ cho cả công ty. Chưa tới giờ học thì
        // chưa ai nợ, nhưng vẫn chấm lại để trường hợp Admin tạo bù một buổi đã
        // diễn ra được phản ánh ngay.
        chamDiemDaoTaoTuanChoTatCa(daLuu.getStartTime() != null
                ? daLuu.getStartTime() : ZonedDateTime.now(VN_ZONE));

        // Buổi đã học xong (Admin lên lịch bù) thì không báo "Có buổi đào tạo mới"
        // cho cả công ty — không ai còn đi học được nữa.
        if (!daKetThuc(daLuu, ZonedDateTime.now(VN_ZONE))) baoCoBuoiDaoTaoMoi(daLuu);
        return daLuu;
    }

    static boolean daKetThuc(TrainingSession s, ZonedDateTime bayGio) {
        return s.getEndTime() != null && !s.getEndTime().isAfter(bayGio);
    }

    public record KetQuaNhapBu(TrainingSession buoi, int soNguoiDu) {}

    /**
     * Nhập bù một buổi đào tạo đã diễn ra ngoài app, cùng danh sách người đã dự.
     *
     * <p>Chỉ lưu buổi học và điểm danh (giờ điểm danh = giờ bắt đầu buổi). KHÔNG
     * chấm điểm ở đây: nơi gọi chấm lại cả tuần SAU khi lưu xong, chạy nền —
     * chấm ~150 người có thu hồi mất vài phút, không bắt Admin chờ. Người đã dự
     * thì điểm tuần không đổi; người vắng bị thu hồi đúng số đã cộng
     * ({@link #mucThuHoiThucTe}). Không gửi thông báo "Có buổi đào tạo mới".
     */
    @Transactional
    public KetQuaNhapBu nhapBuBuoiDaDienRa(com.trilong.kpibackend.modules.training.dto.NhapBuBuoiDaoTaoDTO dto) {
        ZonedDateTime batDau = dto.getStartTime();
        if (batDau == null) {
            throw new IllegalArgumentException("Buổi nhập bù phải có ngày giờ bắt đầu.");
        }
        int phut = (dto.getDurationMinutes() == null || dto.getDurationMinutes() <= 0) ? 120 : dto.getDurationMinutes();
        if (batDau.plusMinutes(phut).isAfter(ZonedDateTime.now(VN_ZONE))) {
            throw new IllegalArgumentException("Buổi này chưa kết thúc — dùng \"Thêm buổi đào tạo\" bình thường để nhân sự quét mã QR.");
        }
        if (trainingSessionRepository.findByRoomCode(dto.getRoomCode()).isPresent()) {
            throw new IllegalArgumentException("Mã phòng đào tạo '" + dto.getRoomCode() + "' đã tồn tại!");
        }

        List<Long> ids = nguoiDuKhongTrung(dto.getNguoiDaDu());
        Map<Long, User> nguoi = new HashMap<>();
        for (User u : userRepository.findAllById(ids)) nguoi.put(u.getId(), u);
        List<Long> thieu = ids.stream().filter(id -> !nguoi.containsKey(id)).toList();
        if (!thieu.isEmpty()) {
            throw new IllegalArgumentException("Không tìm thấy nhân sự mã " + thieu + ".");
        }

        int soCho = Math.max(dto.getMaxSlots() != null && dto.getMaxSlots() > 0 ? dto.getMaxSlots() : 20, ids.size());
        TrainingSession daLuu = trainingSessionRepository.save(TrainingSession.builder()
                .title(dto.getTitle())
                .description(dto.getDescription())
                .presenter(dto.getPresenter())
                .roomCode(dto.getRoomCode())
                .startTime(batDau)
                .location(dto.getLocation())
                .maxSlots(soCho)
                .durationMinutes(phut)
                .trainingType("PROJECT".equalsIgnoreCase(dto.getTrainingType()) ? "PROJECT" : "SKILL")
                .skillGroup(dto.getSkillGroup() != null && !dto.getSkillGroup().isBlank()
                        ? dto.getSkillGroup().trim() : null)
                .status("COMPLETED")
                .photoUrl(dto.getPhotoUrl())
                .videoUrl(dto.getVideoUrl())
                .build());

        for (Long id : ids) {
            trainingAttendeeRepository.save(TrainingAttendee.builder()
                    .sessionId(daLuu.getId())
                    .userId(id)
                    .session(daLuu)
                    .user(nguoi.get(id))
                    .attendedAt(batDau)
                    .build());
        }
        tuDiemDanhNguoiDaHocNhom(daLuu);
        return new KetQuaNhapBu(daLuu, ids.size());
    }

    /** Bỏ mã trống và mã trùng, giữ thứ tự Admin chọn. */
    static List<Long> nguoiDuKhongTrung(List<Long> ds) {
        if (ds == null) return List.of();
        return ds.stream().filter(java.util.Objects::nonNull).distinct().toList();
    }

    /** Đẩy thông báo cho toàn bộ nhân sự khi có buổi đào tạo mới. */
    private void baoCoBuoiDaoTaoMoi(TrainingSession s) {
        try {
            List<Long> nhanSu = userRepository.findAll().stream()
                    .filter(u -> "ACTIVE".equals(u.getStatus()))
                    .filter(u -> "SALE".equals(u.getRole()) || "TRUONG_PHONG".equals(u.getRole()))
                    .map(User::getId)
                    .toList();
            boolean duAn = "PROJECT".equals(s.getTrainingType());
            String khi = s.getStartTime() == null ? "" :
                    " lúc " + s.getStartTime().withZoneSameInstant(VN_ZONE)
                            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM"));
            pushNotificationService.guiToiNhieuNguoi(nhanSu,
                    duAn ? "Đào tạo dự án — bắt buộc tham gia" : "Có buổi đào tạo mới",
                    "“" + s.getTitle() + "”" + khi
                            + (duAn ? ". Mở app để xác nhận tham gia hoặc xin vắng." : "."),
                    Map.of("type", "training", "sessionId", String.valueOf(s.getId())));
        } catch (Exception e) {
            log.warn("[Push] Không gửi được thông báo buổi đào tạo mới: {}", e.getMessage());
        }
    }

    public List<TrainingSession> getAllSessions() {
        return trainingSessionRepository.findAllByOrderByStartTimeDesc();
    }

    /**
     * Lịch đào tạo của TUẦN NÀY, dùng cho màn hình Đào tạo trên ứng dụng.
     *
     * <p>Cửa sổ là trọn tuần ISO — thứ Hai đến hết Chủ nhật — khớp với cách hệ
     * thống chấm điểm đào tạo theo tuần. Nhờ vậy nhân sự nhìn một màn hình là
     * biết tuần này còn buổi nào chưa dự.
     *
     * <p>Thứ tự: <b>đang diễn ra</b> lên trước, rồi <b>sắp diễn ra</b> theo giờ
     * gần nhất, cuối cùng là <b>đã kết thúc</b> theo giờ mới nhất. Buổi đã hủy
     * không hiện.
     */
    public List<TrainingSession> getActiveSessions() {
        return getSessionsTrongTuan(java.time.LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")));
    }

    /**
     * Lịch đào tạo của tuần chứa {@code ngayTrongTuan} — để nhân sự chọn xem từng
     * tuần có bao nhiêu buổi (yêu cầu 23/12/2026). Cùng thứ tự với tuần này.
     */
    public List<TrainingSession> getSessionsTrongTuan(java.time.LocalDate ngayTrongTuan) {
        ZoneId vnZone = ZoneId.of("Asia/Ho_Chi_Minh");
        java.time.LocalDate thuHai = ngayTrongTuan
                .with(java.time.temporal.WeekFields.ISO.dayOfWeek(), 1);
        ZonedDateTime tu = thuHai.atStartOfDay(vnZone);
        ZonedDateTime den = thuHai.plusDays(7).atStartOfDay(vnZone);

        List<TrainingSession> tuan = new java.util.ArrayList<>(
                trainingSessionRepository.findTrongKhoang(tu, den));
        tuan.sort(java.util.Comparator
                .comparingInt((TrainingSession s) -> thuTuHienThi(s.getDisplayStatus()))
                .thenComparing(s -> {
                    // Sắp diễn ra: gần nhất trước. Đã kết thúc: mới nhất trước.
                    boolean daXong = "COMPLETED".equals(s.getDisplayStatus());
                    long moc = s.getStartTime() == null ? 0 : s.getStartTime().toEpochSecond();
                    return daXong ? -moc : moc;
                }));
        return tuan;
    }

    /** Đang diễn ra (0) → sắp diễn ra (1) → đã kết thúc (2). */
    private int thuTuHienThi(String displayStatus) {
        if ("ONGOING".equals(displayStatus)) return 0;
        if ("UPCOMING".equals(displayStatus)) return 1;
        return 2;
    }

    public List<TrainingSession> getSessionsByStatus(String status) {
        return trainingSessionRepository.findByStatusOrderByStartTimeDesc(status);
    }

    /**
     * Lấy danh sách buổi đào tạo ĐÃ KẾT THÚC (status = COMPLETED),
     * sắp xếp theo thời gian mới nhất (gần đây trước). Dùng cho màn hình Kho Tài Liệu Đào Tạo Mobile.
     */
    public List<TrainingSession> getCompletedSessions() {
        return trainingSessionRepository.findByStatusOrderByStartTimeDesc("COMPLETED");
    }

    public TrainingSession getSessionById(Long id) {
        return trainingSessionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo có ID: " + id));
    }

    public long getAttendeeCount(Long sessionId) {
        return trainingAttendeeRepository.countBySessionId(sessionId);
    }

    public List<TrainingAttendee> getSessionAttendees(Long sessionId) {
        return trainingAttendeeRepository.findBySessionId(sessionId);
    }

    public List<TrainingAttendee> getMyTrainings(Long userId) {
        return trainingAttendeeRepository.findByUserId(userId);
    }

    /**
     * Lịch sử đào tạo của một người, mỗi dòng kèm tên buổi học (trước đây app
     * chỉ hiện chung chung "Buổi đào tạo" vì không có tên buổi).
     *
     * @param loc       lọc theo ngày giờ VN (một ngày hoặc cả tháng)
     * @param kemGhiChu thêm cả các ghi chú vắng chưa được tính điểm danh (chờ
     *                  duyệt / bị từ chối). App cũ không hỏi kèm nên không thấy
     *                  các dòng này — tránh hiện nhầm thành "đã tham gia".
     */
    public List<TrainingAttendeeResponseDTO> lichSuDaoTaoCuaToi(
            Long userId, Predicate<LocalDate> loc, boolean kemGhiChu) {
        List<TrainingAttendee> diemDanh = trainingAttendeeRepository.findByUserId(userId);
        List<TrainingRsvp> ghiChu = trainingRsvpRepository.findByUserId(userId);
        Set<Long> idBuoi = new HashSet<>();
        diemDanh.forEach(a -> idBuoi.add(a.getSessionId()));
        ghiChu.forEach(r -> idBuoi.add(r.getSessionId()));
        idBuoi.remove(null);
        Map<Long, TrainingSession> buoi = idBuoi.isEmpty() ? Map.of()
                : trainingSessionRepository.findAllById(idBuoi).stream()
                        .collect(Collectors.toMap(TrainingSession::getId, s -> s));
        return ghepLichSu(diemDanh, ghiChu, buoi, loc, kemGhiChu);
    }

    /**
     * Ghép điểm danh + ghi chú vắng + thông tin buổi thành danh sách lịch sử,
     * mới nhất đứng trên. Tách riêng (không đụng cơ sở dữ liệu) để kiểm thử.
     *
     * <p>Dòng điểm danh lọc theo ngày điểm danh như trước. Dòng chỉ có ghi chú
     * (chưa được tính) thì lọc theo ngày của buổi học — đó là ngày nhân sự nhớ.
     */
    static List<TrainingAttendeeResponseDTO> ghepLichSu(
            List<TrainingAttendee> diemDanh, List<TrainingRsvp> ghiChu, Map<Long, TrainingSession> buoi,
            Predicate<LocalDate> loc, boolean kemGhiChu) {
        Map<Long, TrainingRsvp> ghiChuTheoBuoi = new HashMap<>();
        for (TrainingRsvp r : ghiChu) {
            if ("DECLINE".equals(r.getChoice()) && r.getSessionId() != null) ghiChuTheoBuoi.put(r.getSessionId(), r);
        }

        List<TrainingAttendeeResponseDTO> ketQua = new ArrayList<>();
        Set<Long> daTinh = new HashSet<>();
        for (TrainingAttendee a : diemDanh) {
            daTinh.add(a.getSessionId());
            if (a.getAttendedAt() == null || !loc.test(GioVN.ngayCua(a.getAttendedAt()))) continue;
            ketQua.add(TrainingAttendeeResponseDTO.from(a)
                    .kemBuoi(buoi.get(a.getSessionId()))
                    .kemGhiChu(ghiChuTheoBuoi.get(a.getSessionId())));
        }

        if (kemGhiChu) {
            for (TrainingRsvp r : ghiChuTheoBuoi.values()) {
                if (daTinh.contains(r.getSessionId())) continue;
                TrainingSession s = buoi.get(r.getSessionId());
                ZonedDateTime moc = s != null && s.getStartTime() != null ? s.getStartTime() : r.getCreatedAt();
                if (moc == null || !loc.test(GioVN.ngayCua(moc))) continue;
                var dong = TrainingAttendeeResponseDTO.builder()
                        .userId(r.getUserId())
                        .source("NOTE")
                        .autoMarked(false)
                        .sessionId(r.getSessionId())
                        .build();
                ketQua.add(dong.kemBuoi(s).kemGhiChu(r));
            }
        }

        java.util.function.Function<TrainingAttendeeResponseDTO, ZonedDateTime> thoiDiem =
                d -> d.getAttendedAt() != null ? d.getAttendedAt() : d.getSessionStartTime();
        ketQua.sort(Comparator.comparing(thoiDiem,
                Comparator.nullsLast(Comparator.<ZonedDateTime>reverseOrder())));
        return ketQua;
    }

    /**
     * Độ dài một vòng đổi mã QR điểm danh, tính bằng mili-giây.
     *
     * <p>Chính thức là <b>30 giây</b> — phải khớp {@code GIAY_DOI_MA} trong
     * {@code ManageTraining.jsx} (Web Admin) và {@code qr_token_display.dart}
     * (app). Vẫn nhận <b>10 giây</b> của bản cũ vì máy nhân viên chưa cài bản
     * mới thì màn hình giảng viên trên app cũ vẫn sinh token theo vòng 10 giây;
     * bỏ đi là cả buổi học không ai điểm danh được. Gỡ mốc 10 giây sau khi toàn
     * bộ máy đã cập nhật.
     */
    private static final long[] VONG_DOI_MA_MS = { 30_000L, 10_000L };

    /**
     * Token có đúng là mã đang chiếu không.
     *
     * <p>Nhận thêm vòng liền trước và liền sau: đồng hồ hai máy lệch nhau vài
     * giây, và người quét đúng lúc mã sắp đổi thì yêu cầu tới máy chủ khi mã đã
     * sang vòng mới — không nới ra thì họ bị báo hết hạn dù vừa quét đúng mã
     * trên màn hình.
     *
     * <p>Với vòng 30 giây, mã còn được nhận 30–60 giây kể từ lúc hiện lên,
     * tính tới {@code lucNhan} — lúc máy chủ nhận yêu cầu, không phải lúc xử lý.
     */
    static boolean tokenHopLe(String tokenStr, long lucNhan) {
        for (long vong : VONG_DOI_MA_MS) {
            long window = lucNhan / vong;
            for (long w = window - 1; w <= window + 1; w++) {
                if (String.format("%06d", (w * 31337L) % 999999L).equals(tokenStr)) return true;
            }
        }
        return false;
    }

    @Transactional
    public TrainingAttendee attendTraining(Long userId, String qrData) {
        return attendTraining(userId, qrData, System.currentTimeMillis());
    }

    /**
     * @param lucNhan lúc máy chủ nhận yêu cầu quét ({@code ThoiDiemNhanFilter}),
     *                mã QR được đối chiếu theo mốc này chứ không theo lúc xử lý
     *                xong phần xếp hàng chờ DB
     */
    @Transactional
    public TrainingAttendee attendTraining(Long userId, String qrData, long lucNhan) {
        // Hỗ trợ cả 2 format:
        // 1. Format mới: "roomCode:token" (token xoay theo thời gian, đồng bộ Web Admin)
        // 2. Format cũ: "roomCode" (backward compatible)
        String roomCode;
        String tokenStr = null;

        if (qrData != null && qrData.contains(":")) {
            int lastColon = qrData.lastIndexOf(":");
            roomCode = qrData.substring(0, lastColon);
            tokenStr = qrData.substring(lastColon + 1);
        } else {
            roomCode = qrData;
        }

        if (tokenStr != null && !tokenStr.isEmpty() && !tokenHopLe(tokenStr, lucNhan)) {
            throw new IllegalArgumentException("Mã QR đã hết hạn! Vui lòng quét lại mã QR mới nhất.");
        }

        TrainingSession session = trainingSessionRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Mã phòng học không hợp lệ hoặc không tồn tại!"));

        if ("CANCELLED".equals(session.getStatus())) {
            throw new IllegalStateException("Buổi đào tạo này đã bị hủy bỏ!");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng"));

        // Kiểm tra xem đã điểm danh chưa
        if (trainingAttendeeRepository.existsBySessionIdAndUserId(session.getId(), userId)) {
            throw new IllegalStateException("Bạn đã điểm danh cho buổi học này rồi!");
        }

        // Kiểm tra giới hạn số lượng tham gia
        long currentAttendees = trainingAttendeeRepository.countBySessionId(session.getId());
        if (currentAttendees >= session.getMaxSlots()) {
            throw new IllegalStateException("Phòng học đã đạt giới hạn số lượng học viên tối đa (" + session.getMaxSlots() + ")!");
        }

        TrainingAttendee attendee = TrainingAttendee.builder()
                .sessionId(session.getId())
                .userId(userId)
                .session(session)
                .user(user)
                .attendedAt(ZonedDateTime.now())
                .build();

        TrainingAttendee savedAttendee = trainingAttendeeRepository.save(attendee);

        tuDiemDanhCungNhomKyNang(session, userId);
        // Điểm đào tạo chấm theo TUẦN, không cộng lẻ từng buổi
        chamDiemDaoTaoTuan(userId, attendee.getAttendedAt());
        return savedAttendee;
    }

    @Transactional
    public TrainingAttendee addManualAttendee(Long sessionId, Long userId) {
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Mã phòng học không hợp lệ hoặc không tồn tại!"));

        if ("CANCELLED".equals(session.getStatus())) {
            throw new IllegalStateException("Buổi đào tạo này đã bị hủy bỏ!");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng"));

        // Kiểm tra xem đã điểm danh chưa
        if (trainingAttendeeRepository.existsBySessionIdAndUserId(sessionId, userId)) {
            throw new IllegalStateException("Học viên này đã được điểm danh rồi!");
        }

        // Kiểm tra giới hạn số lượng tham gia
        long currentAttendees = trainingAttendeeRepository.countBySessionId(sessionId);
        if (currentAttendees >= session.getMaxSlots()) {
            throw new IllegalStateException("Phòng học đã đạt giới hạn số lượng học viên tối đa (" + session.getMaxSlots() + ")!");
        }

        // Điểm danh bù cho buổi đã kết thúc (buổi học diễn ra ngoài app, Admin
        // nhập lại sau) thì ghi giờ của buổi học, không ghi hôm nay.
        ZonedDateTime bayGio = ZonedDateTime.now();
        boolean buoiDaQua = session.getEndTime() != null && session.getEndTime().isBefore(bayGio)
                && session.getStartTime() != null;
        TrainingAttendee attendee = TrainingAttendee.builder()
                .sessionId(sessionId)
                .userId(userId)
                .session(session)
                .user(user)
                .attendedAt(buoiDaQua ? session.getStartTime() : bayGio)
                .build();

        TrainingAttendee savedAttendee = trainingAttendeeRepository.save(attendee);
        tuDiemDanhCungNhomKyNang(session, userId);
        // Chấm lại đúng TUẦN CỦA BUỔI HỌC — trước đây chấm tuần hiện tại, nên
        // điểm danh bù buổi tuần trước không trả lại điểm đào tạo của tuần đó.
        chamDiemDaoTaoTuan(userId, session.getStartTime() != null ? session.getStartTime() : bayGio);
        return savedAttendee;
    }

    /**
     * Admin duyệt báo cáo "đã tham gia nhưng không quét được mã": tính có mặt ở
     * buổi đó như quét mã thật, rồi chấm lại điểm đào tạo đúng TUẦN của buổi học.
     * Đã có dòng điểm danh rồi thì chỉ chấm lại.
     */
    @Transactional
    public void diemDanhTheoBaoCao(Long sessionId, Long userId) {
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo."));
        ZonedDateTime moc = session.getStartTime() != null ? session.getStartTime() : ZonedDateTime.now();
        if (!trainingAttendeeRepository.existsBySessionIdAndUserId(sessionId, userId)) {
            trainingAttendeeRepository.save(TrainingAttendee.builder()
                    .sessionId(sessionId)
                    .userId(userId)
                    .attendedAt(moc)
                    .source("REAL")
                    .build());
            trainingAttendeeRepository.flush(); // chấm lại phải thấy dòng vừa ghi
            tuDiemDanhCungNhomKyNang(session, userId);
        }
        chamDiemDaoTaoTuan(userId, moc);
    }

    // ══════════════════════════════════════════════════════════════════════
    //  NHÓM KỸ NĂNG — học một buổi là xong cả nhóm
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Sau khi một người học thật một buổi kỹ năng, đánh dấu điểm danh giúp họ ở
     * mọi buổi còn lại cùng nhóm kỹ năng.
     *
     * <p>Một kỹ năng thường được dạy lặp lại nhiều buổi cho nhiều ca khác nhau.
     * Ai đã học rồi thì không phải ngồi lại lần nữa, và cũng không được cộng
     * điểm lần nữa — điểm đã tính ở buổi học thật.
     */
    private void tuDiemDanhCungNhomKyNang(TrainingSession session, Long userId) {
        if (session == null || !session.coNhomKyNang()) return;

        for (TrainingSession khac : trainingSessionRepository.findCungNhomKyNang(session.getSkillGroup())) {
            if (khac.getId().equals(session.getId())) continue;
            if (trainingAttendeeRepository.existsBySessionIdAndUserId(khac.getId(), userId)) continue;
            ghiDiemDanhTuDong(khac.getId(), userId, "SKILL_GROUP");
        }
    }

    /**
     * Buổi mới thuộc một nhóm kỹ năng đã có người học → đánh dấu sẵn cho họ.
     *
     * <p>Cần cả chiều này vì buổi học có thể được tạo SAU khi người ta đã học
     * nhóm đó ở một buổi trước.
     */
    private void tuDiemDanhNguoiDaHocNhom(TrainingSession session) {
        if (session == null || !session.coNhomKyNang()) return;

        for (Long userId : trainingAttendeeRepository.aiDaHocNhom(session.getSkillGroup())) {
            if (trainingAttendeeRepository.existsBySessionIdAndUserId(session.getId(), userId)) continue;
            ghiDiemDanhTuDong(session.getId(), userId, "SKILL_GROUP");
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  ĐÀO TẠO DỰ ÁN — nhân sự tự khai tham gia hay không, Admin duyệt
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Nhân sự trả lời sẽ tham gia hay xin vắng một buổi đào tạo.
     *
     * @param choice JOIN hoặc DECLINE
     * @param reason bắt buộc khi DECLINE
     */
    @Transactional
    public TrainingRsvp traLoiThamGia(Long sessionId, Long userId, String choice, String reason) {
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo."));
        if ("CANCELLED".equals(session.getStatus())) {
            throw new IllegalStateException("Buổi đào tạo này đã bị hủy.");
        }

        boolean xinVang = "DECLINE".equalsIgnoreCase(choice);
        if (xinVang && (reason == null || reason.trim().isEmpty())) {
            throw new IllegalArgumentException("Vui lòng nhập lý do không tham gia buổi đào tạo này.");
        }
        if (trainingAttendeeRepository.existsBySessionIdAndUserId(sessionId, userId)) {
            throw new IllegalStateException("Bạn đã được điểm danh buổi này rồi.");
        }

        TrainingRsvp rsvp = trainingRsvpRepository.findBySessionIdAndUserId(sessionId, userId)
                .orElseGet(TrainingRsvp::new);
        if ("APPROVED".equals(rsvp.getStatus()) && "DECLINE".equals(rsvp.getChoice())) {
            throw new IllegalStateException("Đơn xin vắng của bạn đã được duyệt, không đổi lại được.");
        }

        rsvp.setSessionId(sessionId);
        rsvp.setUserId(userId);
        rsvp.setChoice(xinVang ? "DECLINE" : "JOIN");
        rsvp.setReason(xinVang ? reason.trim() : null);
        // Đổi câu trả lời thì xét lại từ đầu
        rsvp.setStatus("PENDING");
        rsvp.setReviewedBy(null);
        rsvp.setReviewedAt(null);
        rsvp.setReviewNote(null);
        TrainingRsvp daLuu = trainingRsvpRepository.save(rsvp);

        // Có đơn xin vắng thì báo cho người duyệt biết mà xử lý.
        if (xinVang) {
            try {
                List<Long> nguoiDuyet = userRepository.findAll().stream()
                        .filter(u -> "ACTIVE".equals(u.getStatus()))
                        .filter(u -> "ADMIN".equals(u.getRole()) || "TRUONG_PHONG".equals(u.getRole()))
                        .map(User::getId).toList();
                String tenNguoiGui = userRepository.findById(userId).map(User::getFullName).orElse("Nhân sự");
                pushNotificationService.guiToiNhieuNguoi(nguoiDuyet,
                        "Đơn xin vắng đào tạo",
                        tenNguoiGui + " xin vắng buổi “" + session.getTitle() + "”. Chờ bạn duyệt.",
                        Map.of("type", "rsvp", "sessionId", String.valueOf(sessionId)));
            } catch (Exception e) {
                log.warn("[Push] Không gửi được thông báo đơn xin vắng: {}", e.getMessage());
            }
        }
        return daLuu;
    }

    public Optional<TrainingRsvp> traLoiCuaToi(Long sessionId, Long userId) {
        return trainingRsvpRepository.findBySessionIdAndUserId(sessionId, userId);
    }

    /** Mốc thời gian của một buổi học, để biết nó thuộc tuần nào. */
    private ZonedDateTime mocCuaBuoi(Long sessionId) {
        return trainingSessionRepository.findById(sessionId)
                .map(TrainingSession::getStartTime)
                .orElseGet(() -> ZonedDateTime.now(VN_ZONE));
    }

    /** Đơn xin vắng đang chờ duyệt, kèm sẵn tên nhân sự và tên buổi học. */
    public List<TrainingRsvpResponseDTO> donXinVangChoDuyetDayDu() {
        return kemThongTin(trainingRsvpRepository.donChoDuyet());
    }

    private static final java.util.Set<String> TRANG_THAI_DON = java.util.Set.of("PENDING", "APPROVED", "REJECTED");

    /**
     * Đơn xin vắng theo trạng thái, để Admin xem lại đơn đã duyệt / đã từ chối.
     *
     * @param trangThai PENDING · APPROVED · REJECTED; bỏ trống hoặc ALL = tất cả
     */
    public List<TrainingRsvpResponseDTO> donXinVangDayDu(String trangThai) {
        if (trangThai == null || trangThai.isBlank() || "ALL".equalsIgnoreCase(trangThai.trim())) {
            return kemThongTin(trainingRsvpRepository.tatCaDonXinVang());
        }
        String tt = trangThai.trim().toUpperCase();
        if (!TRANG_THAI_DON.contains(tt)) {
            throw new IllegalArgumentException("Trạng thái đơn không hợp lệ: " + trangThai);
        }
        return kemThongTin(trainingRsvpRepository.donXinVangTheoTrangThai(tt));
    }

    public List<TrainingRsvpResponseDTO> traLoiCuaBuoiDayDu(Long sessionId) {
        return kemThongTin(trainingRsvpRepository.findBySessionId(sessionId));
    }

    /**
     * Ghép tên nhân sự và tên buổi học vào từng câu trả lời.
     *
     * <p>Nạp gộp một lượt theo tập id thay vì hỏi cơ sở dữ liệu trong vòng lặp —
     * danh sách chờ duyệt có thể lên tới cả trăm dòng.
     */
    private List<TrainingRsvpResponseDTO> kemThongTin(List<TrainingRsvp> danhSach) {
        if (danhSach.isEmpty()) return List.of();

        var nguoiTheoId = userRepository
                .findAllById(danhSach.stream().map(TrainingRsvp::getUserId).distinct().toList())
                .stream().collect(java.util.stream.Collectors.toMap(User::getId, u -> u));
        var buoiTheoId = trainingSessionRepository
                .findAllById(danhSach.stream().map(TrainingRsvp::getSessionId).distinct().toList())
                .stream().collect(java.util.stream.Collectors.toMap(TrainingSession::getId, s -> s));
        var tenNguoiDuyet = userRepository
                .findAllById(danhSach.stream().map(TrainingRsvp::getReviewedBy)
                        .filter(java.util.Objects::nonNull).distinct().toList())
                .stream().collect(java.util.stream.Collectors.toMap(User::getId, User::getFullName));

        return danhSach.stream().map(r -> {
            var dto = TrainingRsvpResponseDTO.from(r,
                    nguoiTheoId.get(r.getUserId()), buoiTheoId.get(r.getSessionId()));
            if (r.getReviewedBy() != null) {
                dto.setReviewedByFullName(tenNguoiDuyet.get(r.getReviewedBy()));
            }
            return dto;
        }).toList();
    }

    /**
     * Admin duyệt hoặc từ chối đơn xin không tham gia.
     *
     * <p>Duyệt thì ghi một dòng điểm danh nguồn {@code EXEMPT}: người này không
     * thuộc diện phải học nên vẫn được tính có mặt và vẫn được điểm, chứ không
     * phải trốn học. Từ chối thì không ghi gì — coi như vắng buổi đó.
     */
    @Transactional
    public TrainingRsvp duyetDonXinVang(Long rsvpId, Long adminId, boolean chapNhan, String ghiChu) {
        TrainingRsvp rsvp = trainingRsvpRepository.findById(rsvpId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn xin vắng."));
        if (!"DECLINE".equals(rsvp.getChoice())) {
            throw new IllegalStateException("Chỉ duyệt được đơn xin không tham gia.");
        }

        if (!chapNhan) ghiChu = com.trilong.kpibackend.core.utils.LyDoTuChoi.batBuoc(ghiChu);
        rsvp.setStatus(chapNhan ? "APPROVED" : "REJECTED");
        rsvp.setReviewedBy(adminId);
        rsvp.setReviewedAt(ZonedDateTime.now());
        rsvp.setReviewNote(ghiChu);
        TrainingRsvp daLuu = trainingRsvpRepository.save(rsvp);

        if (chapNhan && !trainingAttendeeRepository
                .existsBySessionIdAndUserId(rsvp.getSessionId(), rsvp.getUserId())) {
            ghiDiemDanhTuDong(rsvp.getSessionId(), rsvp.getUserId(), "EXEMPT");
        }
        // Duyệt hay từ chối đều làm đổi tình trạng "nợ buổi" của tuần đó
        chamDiemDaoTaoTuan(rsvp.getUserId(), mocCuaBuoi(rsvp.getSessionId()));

        // Báo lại cho nhân sự biết đơn được duyệt hay bị từ chối.
        try {
            String ten = tenBuoi(rsvp.getSessionId());
            pushNotificationService.guiToiNhanSu(rsvp.getUserId(),
                    chapNhan ? "Đơn xin vắng được duyệt" : "Đơn xin vắng bị từ chối",
                    chapNhan
                            ? "Bạn được miễn buổi “" + ten + "”, vẫn được tính điểm danh."
                            : "Buổi “" + ten + "”: bạn vẫn cần tham gia và quét mã điểm danh.",
                    Map.of("type", "rsvp_result", "sessionId", String.valueOf(rsvp.getSessionId())));
        } catch (Exception e) {
            log.warn("[Push] Không gửi được kết quả duyệt đơn: {}", e.getMessage());
        }
        return daLuu;
    }

    /** Ghi một dòng điểm danh do hệ thống tự tạo, ghi rõ nguồn gốc để tính điểm đúng. */
    private TrainingAttendee ghiDiemDanhTuDong(Long sessionId, Long userId, String nguon) {
        TrainingAttendee tu = TrainingAttendee.builder()
                .sessionId(sessionId)
                .userId(userId)
                .attendedAt(ZonedDateTime.now())
                .source(nguon)
                .build();
        return trainingAttendeeRepository.save(tu);
    }

    @Transactional
    public void removeAttendee(Long sessionId, Long userId) {
        com.trilong.kpibackend.modules.training.entity.TrainingAttendeeId id = new com.trilong.kpibackend.modules.training.entity.TrainingAttendeeId(sessionId, userId);
        TrainingAttendee attendee = trainingAttendeeRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Học viên chưa điểm danh buổi học này!"));

        ZonedDateTime moc = attendee.getAttendedAt() != null
                ? attendee.getAttendedAt() : mocCuaBuoi(sessionId);
        trainingAttendeeRepository.delete(attendee);
        trainingAttendeeRepository.flush(); // chấm lại phải thấy dòng đã bị gỡ

        // Không trừ lẻ nữa: gỡ khỏi một buổi có thể làm nhân sự nợ buổi đó và
        // mất trọn 15đ của tuần, mà cũng có thể chẳng ảnh hưởng gì nếu buổi ấy
        // chưa kết thúc. Chấm lại cả tuần rồi cộng/trừ đúng phần chênh.
        chamDiemDaoTaoTuan(userId, moc);
    }

    /** Tên buổi đào tạo để ghép vào nhật ký điểm; không có thì gọi theo mã. */
    private String tenBuoi(Long sessionId) {
        return trainingSessionRepository.findById(sessionId)
                .map(TrainingSession::getTitle)
                .filter(t -> t != null && !t.isBlank())
                .orElse("buổi đào tạo #" + sessionId);
    }

    @Transactional
    public void deleteSession(Long sessionId) {
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo có ID: " + sessionId));

        List<TrainingAttendee> attendees = trainingAttendeeRepository.findBySessionId(sessionId);
        ZonedDateTime moc = session.getStartTime() != null
                ? session.getStartTime() : ZonedDateTime.now(VN_ZONE);
        var lienQuan = attendees.stream().map(TrainingAttendee::getUserId).distinct().toList();

        // Xóa tất cả học viên điểm danh trước để tránh lỗi Foreign Key
        trainingAttendeeRepository.deleteAll(attendees);
        trainingSessionRepository.delete(session);
        trainingSessionRepository.flush();

        // Buổi biến mất khỏi tuần thì không ai còn nợ nó nữa — chấm lại cho
        // những người từng có tên, thay vì trừ lẻ điểm của từng người.
        for (Long uid : lienQuan) chamDiemDaoTaoTuan(uid, moc);
    }

    @Transactional
    public TrainingSession updateSessionStatus(Long sessionId, String status) {
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo có ID: " + sessionId));

        String oldStatus = session.getStatus();
        if (oldStatus.equals(status)) {
            return session;
        }

        session.setStatus(status);
        TrainingSession saved = trainingSessionRepository.save(session);

        // Hủy buổi thì buổi đó không còn là nghĩa vụ của ai — chấm lại cả tuần
        // cho mọi nhân sự, vì người VẮNG buổi bị hủy cũng phải được xóa nợ.
        if ("CANCELLED".equals(status)) {
            chamDiemDaoTaoTuanChoTatCa(session.getStartTime() != null
                    ? session.getStartTime() : ZonedDateTime.now(VN_ZONE));
        }

        return saved;
    }

    /**
     * Cập nhật thông tin chi tiết buổi đào tạo (Admin/Trưởng phòng).
     */
    @Transactional
    public TrainingSession updateSessionDetails(Long sessionId, CreateTrainingSessionDTO dto) {
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy buổi đào tạo có ID: " + sessionId));

        // Kiểm tra trùng roomCode nếu thay đổi roomCode
        if (dto.getRoomCode() != null && !dto.getRoomCode().equals(session.getRoomCode())) {
            if (trainingSessionRepository.findByRoomCode(dto.getRoomCode()).isPresent()) {
                throw new IllegalArgumentException("Mã phòng đào tạo '" + dto.getRoomCode() + "' đã tồn tại!");
            }
            session.setRoomCode(dto.getRoomCode());
        }

        if (dto.getTitle() != null) session.setTitle(dto.getTitle());
        if (dto.getDescription() != null) session.setDescription(dto.getDescription());
        if (dto.getPresenter() != null) session.setPresenter(dto.getPresenter());
        if (dto.getStartTime() != null) session.setStartTime(dto.getStartTime());
        if (dto.getLocation() != null) session.setLocation(dto.getLocation());
        if (dto.getMaxSlots() != null) session.setMaxSlots(dto.getMaxSlots());
        if (dto.getDurationMinutes() != null) session.setDurationMinutes(dto.getDurationMinutes());
        if (dto.getTrainingType() != null && !dto.getTrainingType().isBlank()) {
            session.setTrainingType("PROJECT".equalsIgnoreCase(dto.getTrainingType()) ? "PROJECT" : "SKILL");
        }
        if (dto.getSkillGroup() != null) {
            session.setSkillGroup(dto.getSkillGroup().isBlank() ? null : dto.getSkillGroup().trim());
            // Gán buổi vào một nhóm kỹ năng thì người đã học nhóm đó được đánh dấu ngay
            tuDiemDanhNguoiDaHocNhom(session);
        }
        if (dto.getPhotoUrl() != null) session.setPhotoUrl(dto.getPhotoUrl());
        // Cập nhật video URL (Admin điền sau khi buổi học kết thúc hoặc xóa)
        if (dto.getVideoUrl() != null) {
            session.setVideoUrl(dto.getVideoUrl().isBlank() ? null : dto.getVideoUrl());
        }
        // Cập nhật trạng thái buổi học (Admin thay đổi từ form Edit)
        boolean vuaHuy = false;
        if (dto.getStatus() != null && !dto.getStatus().isBlank()) {
            String oldStatus = session.getStatus();
            String newStatus = dto.getStatus();
            session.setStatus(newStatus);
            vuaHuy = "CANCELLED".equals(newStatus) && !"CANCELLED".equals(oldStatus);
        }

        TrainingSession daLuu = trainingSessionRepository.save(session);

        // Đổi giờ, đổi loại hay hủy buổi đều làm đổi nghĩa vụ của cả tuần, nên
        // chấm lại cho mọi người thay vì trừ lẻ điểm từng học viên.
        if (vuaHuy || dto.getStartTime() != null || dto.getDurationMinutes() != null
                || dto.getTrainingType() != null || dto.getSkillGroup() != null) {
            chamDiemDaoTaoTuanChoTatCa(daLuu.getStartTime() != null
                    ? daLuu.getStartTime() : ZonedDateTime.now(VN_ZONE));
        }
        return daLuu;
    }
}

