package com.trilong.kpibackend.modules.attendance.service;

import com.trilong.kpibackend.modules.attendance.dto.LeaveRequestDTO;
import com.trilong.kpibackend.modules.attendance.dto.LeaveRequestResponseDTO;
import com.trilong.kpibackend.modules.attendance.entity.LeaveRequest;
import com.trilong.kpibackend.modules.attendance.repository.CheckinLogRepository;
import com.trilong.kpibackend.modules.attendance.repository.LeaveRequestRepository;
import com.trilong.kpibackend.modules.kpi.service.KpiCalculationService;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LeaveRequestService — Xử lý đơn xin vắng và chấm điểm vắng mặt.
 *
 * <p>Theo quy định KPI của công ty:
 * <ul>
 *   <li><b>Vắng có phép, xin trước</b> (đơn gửi từ hôm trước ngày nghỉ trở về
 *       trước, được Admin duyệt): không trừ điểm — nghỉ có kế hoạch</li>
 *   <li><b>Vắng có phép, xin trong ngày</b> (đơn gửi ngay trong ngày nghỉ, được
 *       Admin duyệt): −10đ</li>
 *   <li><b>Vắng không phép</b> (không chấm công, không có đơn được duyệt): −15đ</li>
 * </ul>
 * Điểm trừ nằm trong nhóm "Phát triển cá nhân" (trần 30đ/tuần) và không kéo
 * điểm tuần xuống dưới 0 — cơ chế sàn nằm trong {@link KpiCalculationService}.
 *
 * <p>Chủ nhật không phải ngày làm việc: không nhận đơn, không chốt vắng.
 * <b>Thứ Bảy</b> (từ 15/10/2026) vẫn là ngày công — vẫn nhận đơn, vẫn ghi có
 * phép / không phép trên bảng công — nhưng <b>không trừ điểm KPI</b>.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LeaveRequestService {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /** Vắng có phép — đơn gửi ngay trong ngày nghỉ, đã được Admin duyệt (xin trước thì 0, xem {@link #xinTruoc}) */
    public static final int KPI_LEAVE_APPROVED = -10;

    /** Vắng không phép — không chấm công và không có đơn được duyệt */
    public static final int KPI_LEAVE_UNEXCUSED = -15;

    /** Đầu lý do của bản ghi vắng không phép do máy tự ghi (không phải đơn người gửi). */
    public static final String LY_DO_MAY_GHI = "Hệ thống tự ghi nhận";

    /**
     * Đuôi câu nhật ký của khoản −10đ theo luật mới (đơn gửi trong ngày nghỉ). Khoản trừ
     * theo luật cũ ghi "— Admin đã duyệt đơn"; {@link #hoanDonCoPhepLuatCu} dựa vào câu này để
     * chỉ hoàn khoản cũ, giữ khoản mới. Đổi câu thì đổi cả hai chỗ qua hằng này.
     */
    private static final String DUOI_TRU_TRONG_NGAY = " — đơn gửi trong ngày nghỉ";

    private final LeaveRequestRepository leaveRequestRepository;
    private final CheckinLogRepository checkinLogRepository;
    private final UserRepository userRepository;
    private final KpiCalculationService kpiCalculationService;
    private final com.trilong.kpibackend.modules.attendance.repository.NgayNghiLeRepository ngayNghiLeRepository;

    @Autowired(required = false)
    private SimpMessagingTemplate messagingTemplate;

    // ----------------------------------------------------------------- Nhân sự

    /** Nhân sự gửi đơn xin vắng. Mỗi người mỗi ngày chỉ một đơn. */
    @Transactional
    public LeaveRequest submit(Long userId, LeaveRequestDTO dto) {
        LocalDate date = dto.getLeaveDate();
        LocalDate today = LocalDate.now(VN_ZONE);

        if (date.isBefore(today)) {
            throw new IllegalArgumentException("Không thể xin vắng cho ngày đã qua.");
        }
        if (date.isAfter(today.plusMonths(3))) {
            throw new IllegalArgumentException("Chỉ được xin vắng trong vòng 3 tháng tới.");
        }
        if (date.getDayOfWeek() == DayOfWeek.SUNDAY) {
            throw new IllegalArgumentException("Chủ nhật không phải ngày làm việc, không cần xin vắng.");
        }

        LeaveRequest existing = leaveRequestRepository.findByUserIdAndLeaveDate(userId, date).orElse(null);
        if (existing != null) {
            if ("APPROVED".equals(existing.getStatus())) {
                throw new IllegalArgumentException("Đơn xin vắng ngày này đã được duyệt.");
            }
            if ("PENDING".equals(existing.getStatus())) {
                throw new IllegalArgumentException("Bạn đã gửi đơn xin vắng cho ngày này, đang chờ duyệt.");
            }
            // Máy đã chốt vắng không phép (−15đ) mà giờ nhân sự mới gửi đơn: hoàn
            // −15 trước. Không hoàn thì đơn được duyệt vẫn giữ −15 (duyệt thấy cờ
            // "đã trừ" nên bỏ qua), còn bị từ chối lại hoàn nhầm +10.
            if ("UNEXCUSED".equals(existing.getStatus()) && Boolean.TRUE.equals(existing.getKpiApplied())) {
                kpiCalculationService.updateKpiPoints(userId, "attendance", -KPI_LEAVE_UNEXCUSED, atNoon(date),
                        "Đã gửi đơn xin vắng ngày " + ngay(date) + " — hoàn điểm vắng không phép, chờ Admin duyệt");
                existing.setKpiApplied(false);
            }
            // Đơn cũ bị từ chối → cho gửi lại bằng cách ghi đè
            existing.setReason(dto.getReason());
            existing.setStatus("PENDING");
            existing.setSubmittedAt(ZonedDateTime.now());
            existing.setReviewedBy(null);
            existing.setReviewedAt(null);
            existing.setReviewNote(null);
            notifyAdmin();
            return leaveRequestRepository.save(existing);
        }

        LeaveRequest req = new LeaveRequest();
        req.setUserId(userId);
        req.setLeaveDate(date);
        req.setReason(dto.getReason());
        req.setStatus("PENDING");
        req.setKpiApplied(false);
        LeaveRequest saved = leaveRequestRepository.save(req);
        notifyAdmin();
        return saved;
    }

    /** Nhân sự tự hủy đơn khi còn PENDING. */
    @Transactional
    public void cancel(Long userId, Long requestId) {
        LeaveRequest req = leaveRequestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn xin vắng."));
        if (!req.getUserId().equals(userId)) {
            throw new IllegalArgumentException("Bạn không có quyền hủy đơn này.");
        }
        if (!"PENDING".equals(req.getStatus())) {
            throw new IllegalArgumentException("Chỉ hủy được đơn đang chờ duyệt.");
        }
        leaveRequestRepository.delete(req);
    }

    public List<LeaveRequest> getMyRequests(Long userId) {
        return leaveRequestRepository.findByUserIdOrderByLeaveDateDesc(userId);
    }

    // -------------------------------------------------------------------- Admin

    public List<LeaveRequest> getPending() {
        return leaveRequestRepository.findByStatusOrderByLeaveDateAsc("PENDING");
    }

    public List<LeaveRequest> getAll(LocalDate from, LocalDate to) {
        if (from != null && to != null) {
            return leaveRequestRepository.findByLeaveDateBetweenOrderByLeaveDateDesc(from, to);
        }
        return leaveRequestRepository.findAll().stream()
                .sorted((a, b) -> b.getLeaveDate().compareTo(a.getLeaveDate()))
                .toList();
    }

    // ── Danh sách phân trang cho WebAdmin ──────────────────────────────────
    //
    // Bảng này trộn hai loại dữ liệu khác bản chất: ĐƠN do người gửi (vài cái
    // một ngày, cần Admin duyệt) và BẢN GHI máy quét đêm sinh ra (hàng trăm một
    // ngày với công ty trăm người, không cần ai làm gì). Trả toàn bộ về trình
    // duyệt là vài tuần đã hàng nghìn dòng. Nên: phân trang ở máy chủ, và cho
    // lọc riêng "đơn người gửi" / "máy tự ghi".

    /** Kết quả một trang: bản ghi + tổng số dòng khớp bộ lọc. */
    public record TrangDon(List<LeaveRequestResponseDTO> banGhi, long tong) {}

    /**
     * @param loai      NGUOI_GUI = đơn người gửi (kể cả đơn đã thành vắng không phép: bị từ chối, hoặc
     *                  máy chốt khi đơn còn chờ — trước bản 03/11/2026) · TU_DONG = máy tự ghi (UNEXCUSED
     *                  không kèm lý do của người gửi) · null/ALL = tất cả
     * @param trangThai PENDING / APPROVED / REJECTED / UNEXCUSED, null = mọi trạng thái
     * @param search    tìm theo tên, không phân biệt dấu/hoa thường
     */
    public TrangDon timKiem(String loai, String trangThai, LocalDate tu, LocalDate den,
                            String search, Long departmentId, int page, int size) {
        // Tên tiếng Việt: DB không bỏ dấu được, nhân sự chỉ vài trăm người → lọc
        // id ở Java rồi đưa vào IN. Không ai khớp thì trả trang rỗng luôn.
        Set<Long> userIds = null;
        boolean coDkNguoi = (search != null && !search.isBlank()) || departmentId != null;
        if (coDkNguoi) {
            String k = boDau(search);
            userIds = new HashSet<>();
            for (User u : userRepository.findAll()) {
                if (departmentId != null && (u.getDepartment() == null || !departmentId.equals(u.getDepartment().getId()))) continue;
                if (!k.isEmpty() && !boDau(u.getFullName()).contains(k)) continue;
                userIds.add(u.getId());
            }
            if (userIds.isEmpty()) return new TrangDon(List.of(), 0);
        }
        final Set<Long> ids = userIds;

        org.springframework.data.jpa.domain.Specification<LeaveRequest> spec = (root, q, cb) -> {
            List<jakarta.persistence.criteria.Predicate> ds = new java.util.ArrayList<>();
            // Bản ghi máy tự ghi = vắng không phép mà lý do không phải của người gửi.
            // Đơn người gửi rồi thành vắng không phép vẫn giữ lý do của họ → vẫn là "đơn",
            // để Admin còn thấy và "Duyệt lại" được.
            var mayGhi = cb.and(cb.equal(root.get("status"), "UNEXCUSED"),
                    cb.or(cb.isNull(root.get("reason")), cb.like(root.get("reason"), LY_DO_MAY_GHI + "%")));
            if ("NGUOI_GUI".equals(loai)) ds.add(cb.not(mayGhi));
            else if ("TU_DONG".equals(loai)) ds.add(mayGhi);
            if (trangThai != null && !trangThai.isBlank()) ds.add(cb.equal(root.get("status"), trangThai));
            if (tu != null) ds.add(cb.greaterThanOrEqualTo(root.get("leaveDate"), tu));
            if (den != null) ds.add(cb.lessThanOrEqualTo(root.get("leaveDate"), den));
            if (ids != null) ds.add(root.get("userId").in(ids));
            return cb.and(ds.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
        var pageable = org.springframework.data.domain.PageRequest.of(
                Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                org.springframework.data.domain.Sort.by(
                        org.springframework.data.domain.Sort.Order.desc("leaveDate"),
                        org.springframework.data.domain.Sort.Order.desc("id")));
        var trang = leaveRequestRepository.findAll(spec, pageable);
        return new TrangDon(trang.getContent().stream().map(this::toDTO).toList(), trang.getTotalElements());
    }

    /**
     * Bảng vắng mặt gộp theo người trong một tháng: mỗi người một dòng — bao
     * nhiêu ngày không phép, bao nhiêu ngày có phép, và các ngày cụ thể.
     * Admin quét 100 dòng thay vì 2.500 dòng máy tự ghi.
     */
    public List<Map<String, Object>> tongHopVangMat(String thang) {
        java.time.YearMonth ym = java.time.YearMonth.parse(thang);
        List<LeaveRequest> rows = leaveRequestRepository.findByLeaveDateBetweenAndStatusIn(
                ym.atDay(1), ym.atEndOfMonth(), List.of("UNEXCUSED", "APPROVED"));

        Map<Long, List<LeaveRequest>> theoNguoi = new java.util.LinkedHashMap<>();
        for (LeaveRequest r : rows) theoNguoi.computeIfAbsent(r.getUserId(), x -> new java.util.ArrayList<>()).add(r);
        if (theoNguoi.isEmpty()) return List.of();

        Map<Long, User> nguoi = new java.util.HashMap<>();
        for (User u : userRepository.findAllById(theoNguoi.keySet())) nguoi.put(u.getId(), u);

        List<Map<String, Object>> kq = new java.util.ArrayList<>();
        for (var e : theoNguoi.entrySet()) {
            User u = nguoi.get(e.getKey());
            List<String> khongPhep = e.getValue().stream().filter(r -> "UNEXCUSED".equals(r.getStatus()))
                    .map(r -> r.getLeaveDate().toString()).sorted().toList();
            List<String> coPhep = e.getValue().stream().filter(r -> "APPROVED".equals(r.getStatus()))
                    .map(r -> r.getLeaveDate().toString()).sorted().toList();
            Map<String, Object> d = new java.util.LinkedHashMap<>();
            d.put("userId", e.getKey());
            d.put("fullName", u != null ? u.getFullName() : "#" + e.getKey());
            d.put("departmentName", u != null && u.getDepartment() != null ? u.getDepartment().getName() : null);
            d.put("role", u != null ? u.getRole() : null);
            d.put("status", u != null ? u.getStatus() : null);
            d.put("soKhongPhep", khongPhep.size());
            d.put("soCoPhep", coPhep.size());
            d.put("ngayKhongPhep", khongPhep);
            d.put("ngayCoPhep", coPhep);
            kq.add(d);
        }
        kq.sort((a, b) -> {
            int c = Integer.compare((int) b.get("soKhongPhep"), (int) a.get("soKhongPhep"));
            return c != 0 ? c : String.valueOf(a.get("fullName")).compareTo(String.valueOf(b.get("fullName")));
        });
        return kq;
    }

    /** Bỏ dấu tiếng Việt, hạ chữ thường — để so tên không phụ thuộc cách gõ. */
    private static String boDau(String s) {
        if (s == null) return "";
        String t = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replace('đ', 'd').replace('Đ', 'D');
        return t.toLowerCase().trim();
    }

    /**
     * Admin duyệt đơn → ghi nhận vắng có phép. Đơn xin trước ngày nghỉ không
     * trừ điểm; đơn gửi ngay trong ngày nghỉ trừ 10đ; thứ Bảy không trừ.
     */
    @Transactional
    public LeaveRequest approve(Long requestId, Long adminId, String note) {
        return approve(requestId, adminId, note, false);
    }

    /**
     * @param mienTru Admin xác nhận người này đã xin nghỉ từ trước (báo trưởng phòng)
     *                nhưng quên gửi đơn trên app — duyệt không trừ điểm. Bắt buộc có ghi chú.
     */
    @Transactional
    public LeaveRequest approve(Long requestId, Long adminId, String note, boolean mienTru) {
        LeaveRequest req = leaveRequestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn xin vắng."));

        if ("APPROVED".equals(req.getStatus())) {
            return req;
        }
        if (mienTru) {
            if (note == null || note.isBlank()) {
                throw new IllegalArgumentException("Ghi rõ đã xin trước với ai, lúc nào để miễn trừ điểm.");
            }
            req.setMienTru(true);
            req.setMienTruLyDo(note.trim());
        }

        // Ngày đã bị chốt vắng không phép (−15) rồi Admin mới duyệt: hoàn đúng số đã
        // trừ trước, rồi trừ −10 như nghỉ có phép. Trước đây cờ "đã trừ" làm bỏ qua
        // bước −10, nên người được duyệt vẫn gánh nguyên −15.
        if ("UNEXCUSED".equals(req.getStatus()) && Boolean.TRUE.equals(req.getKpiApplied())) {
            LocalDate d = req.getLeaveDate();
            int daTru = kpiCalculationService.diemThucDaTru(req.getUserId(), "attendance",
                    "Vắng không phép ngày " + ngay(d), atNoon(d), -KPI_LEAVE_UNEXCUSED);
            if (daTru > 0) {
                kpiCalculationService.updateKpiPoints(req.getUserId(), "attendance", daTru, atNoon(d),
                        "Hoàn điểm vắng không phép ngày " + ngay(d) + " — Admin duyệt thành nghỉ có phép");
            }
            req.setKpiApplied(false);
        }

        req.setStatus("APPROVED");
        req.setReviewedBy(adminId);
        req.setReviewedAt(ZonedDateTime.now());
        req.setReviewNote(note);

        // Thứ Bảy, hoặc đơn xin trước ngày nghỉ (nghỉ có kế hoạch): vẫn ghi có
        // phép trên bảng công nhưng không trừ điểm KPI
        // Ngày nghỉ lễ của công ty: xin vắng ngày lễ là thừa, duyệt cũng không trừ
        boolean truDiem = !laThuBay(req.getLeaveDate()) && !xinTruoc(req)
                && !Boolean.TRUE.equals(req.getMienTru())
                && !ngayNghiLeRepository.existsByNgay(req.getLeaveDate());
        if (!Boolean.TRUE.equals(req.getKpiApplied()) && truDiem) {
            kpiCalculationService.updateKpiPoints(req.getUserId(), "attendance",
                    KPI_LEAVE_APPROVED, atNoon(req.getLeaveDate()),
                    "Nghỉ có phép ngày " + ngay(req.getLeaveDate()) + DUOI_TRU_TRONG_NGAY + ", Admin đã duyệt");
            req.setKpiApplied(true);
            log.info("[Leave] Duyệt đơn vắng userId={} ngày={} → {} KPI (vắng có phép, xin trong ngày)",
                    req.getUserId(), req.getLeaveDate(), KPI_LEAVE_APPROVED);
        } else if (xinTruoc(req) || Boolean.TRUE.equals(req.getMienTru())) {
            log.info("[Leave] Duyệt đơn vắng userId={} ngày={} → 0 KPI ({})", req.getUserId(), req.getLeaveDate(),
                    xinTruoc(req) ? "xin trước ngày nghỉ" : "Admin miễn trừ: đã xin trước");
        }

        return leaveRequestRepository.save(req);
    }

    /**
     * Đơn đã duyệt và đã trừ −10đ (gửi trong ngày nghỉ), nhưng người đó phản ánh đã
     * xin nghỉ từ trước (báo trưởng phòng / quản lý), chỉ quên gửi đơn trên app.
     * Admin xác nhận → hoàn đúng số điểm đã thực trừ, đánh dấu miễn trừ để thu hồi
     * duyệt rồi duyệt lại cũng không bị trừ nữa.
     */
    @Transactional
    public LeaveRequest mienTru(Long requestId, Long adminId, String lyDo) {
        if (lyDo == null || lyDo.isBlank()) {
            throw new IllegalArgumentException("Ghi rõ đã xin trước với ai, lúc nào để miễn trừ điểm.");
        }
        LeaveRequest req = leaveRequestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn xin vắng."));
        if (!"APPROVED".equals(req.getStatus())) {
            throw new IllegalArgumentException("Chỉ miễn trừ được đơn đã duyệt. Đơn chờ duyệt thì tích \"Đã xin trước\" lúc duyệt.");
        }
        if (!Boolean.TRUE.equals(req.getKpiApplied())) {
            throw new IllegalArgumentException("Đơn này không bị trừ điểm nên không cần miễn trừ.");
        }
        LocalDate d = req.getLeaveDate();
        int daTru = kpiCalculationService.diemThucDaTru(req.getUserId(), "attendance",
                "Nghỉ có phép ngày " + ngay(d), atNoon(d), -KPI_LEAVE_APPROVED);
        if (daTru > 0) {
            kpiCalculationService.updateKpiPoints(req.getUserId(), "attendance", daTru, atNoon(d),
                    "Hoàn điểm nghỉ có phép ngày " + ngay(d) + " — Admin xác nhận đã xin trước: " + lyDo.trim());
        }
        req.setKpiApplied(false);
        req.setMienTru(true);
        req.setMienTruLyDo(lyDo.trim());
        log.info("[Leave] Miễn trừ đơn #{} userId={} ngày={}: hoàn {}đ (admin {})",
                requestId, req.getUserId(), d, daTru, adminId);
        return leaveRequestRepository.save(req);
    }

    /**
     * Admin từ chối đơn. Nếu trước đó đã duyệt thì hoàn lại điểm nghỉ có phép.
     *
     * <p><b>Ngày nghỉ đã qua mà không chấm công → thành vắng không phép (−15đ).</b>
     * Trước đây chỉ hoàn 10đ rồi thôi: Admin duyệt đơn, hôm sau bấm "Thu hồi
     * duyệt" là người đó không bị trừ gì cho một ngày vắng giờ không còn được
     * duyệt. Tác vụ chốt vắng cuối ngày không cứu được vì nó chỉ chốt ngày hôm
     * nay. Ngày chưa tới (hoặc là hôm nay) thì để tác vụ cuối ngày tự xét.
     */
    @Transactional
    public LeaveRequest reject(Long requestId, Long adminId, String note) {
        note = com.trilong.kpibackend.core.utils.LyDoTuChoi.batBuoc(note);
        LeaveRequest req = leaveRequestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn xin vắng."));
        if ("UNEXCUSED".equals(req.getStatus())) {
            throw new IllegalArgumentException("Đây là vắng không phép do hệ thống ghi nhận, không phải đơn xin vắng.");
        }

        if (Boolean.TRUE.equals(req.getKpiApplied())) {
            kpiCalculationService.updateKpiPoints(req.getUserId(), "attendance",
                    -KPI_LEAVE_APPROVED, atNoon(req.getLeaveDate()),
                    "Hoàn lại điểm đơn nghỉ ngày " + ngay(req.getLeaveDate()) + " — Admin đổi sang từ chối");
            req.setKpiApplied(false);
        }

        req.setStatus("REJECTED");
        req.setReviewedBy(adminId);
        req.setReviewedAt(ZonedDateTime.now());
        req.setReviewNote(note);

        LocalDate ngayNghi = req.getLeaveDate();
        // Ngày nghỉ lễ thì từ chối đơn cũng không thành vắng không phép
        if (ngayNghi.isBefore(LocalDate.now(VN_ZONE)) && ngayNghi.getDayOfWeek() != DayOfWeek.SUNDAY
                && !ngayNghiLeRepository.existsByNgay(ngayNghi)
                && !coChamCongTrongNgay(req.getUserId(), ngayNghi)) {
            req.setStatus("UNEXCUSED");
            // Thứ Bảy: vẫn ghi không phép trên bảng công nhưng không trừ điểm KPI
            boolean truDiem = !laThuBay(ngayNghi);
            req.setKpiApplied(truDiem);
            if (truDiem) {
                kpiCalculationService.updateKpiPoints(req.getUserId(), "attendance",
                        KPI_LEAVE_UNEXCUSED, atNoon(ngayNghi),
                        "Vắng không phép ngày " + ngay(ngayNghi) + " — đơn xin vắng bị từ chối, hôm đó không chấm công");
            }
        }
        return leaveRequestRepository.save(req);
    }

    /** Có bản ghi chấm công hợp lệ (không bị từ chối) trong ngày, giờ VN. */
    private boolean coChamCongTrongNgay(Long userId, LocalDate ngay) {
        return checkinLogRepository.findByUserIdAndCheckinTimeBetween(userId,
                        ngay.atStartOfDay(VN_ZONE), ngay.plusDays(1).atStartOfDay(VN_ZONE))
                .stream().anyMatch(c -> !"REJECTED".equals(c.getStatus()));
    }

    // --------------------------------------------------------------- Cuối ngày

    /**
     * Chốt vắng mặt của một ngày làm việc: ai không có bản ghi chấm công và
     * cũng không có đơn xin vắng (được duyệt hoặc đang chờ duyệt) thì bị trừ 15đ
     * (vắng không phép). Đơn đang chờ để Admin quyết khi duyệt / từ chối.
     *
     * <p>Chạy được nhiều lần cho cùng một ngày mà không trừ trùng — mỗi lần trừ
     * đều ghi lại thành một bản ghi {@code LeaveRequest} trạng thái
     * {@code UNEXCUSED} với {@code kpiApplied = true}.
     *
     * @return số nhân sự bị chấm vắng không phép
     */
    @Transactional
    public int closeDay(LocalDate date) {
        if (date.getDayOfWeek() == DayOfWeek.SUNDAY) {
            log.info("[Leave] {} là Chủ nhật — bỏ qua chốt vắng mặt.", date);
            return 0;
        }
        // Ngày nghỉ lễ của công ty (Admin khai trên web): không ai vắng không phép.
        // Trước đây 24/11/2026 nghỉ toàn quốc mà cả công ty bị trừ −15đ.
        if (ngayNghiLeRepository.existsByNgay(date)) {
            log.info("[Leave] {} là ngày nghỉ lễ — bỏ qua chốt vắng mặt.", date);
            return 0;
        }
        // Thứ Bảy vẫn chốt vắng để bảng công ghi không phép, chỉ không trừ điểm KPI
        boolean truDiem = !laThuBay(date);

        ZonedDateTime start = date.atStartOfDay(VN_ZONE);
        ZonedDateTime end = date.plusDays(1).atStartOfDay(VN_ZONE);

        Set<Long> checkedIn = new HashSet<>();
        for (var logRow : checkinLogRepository.findByCheckinTimeBetween(start, end)) {
            if (!"REJECTED".equals(logRow.getStatus())) {
                checkedIn.add(logRow.getUserId());
            }
        }

        Set<Long> hasRecord = new HashSet<>();
        int choDuyet = 0;
        for (LeaveRequest r : leaveRequestRepository.findByLeaveDate(date)) {
            // Đơn được duyệt hoặc đã chấm vắng không phép rồi → không xử lý lại.
            // Đơn còn CHỜ DUYỆT cũng bỏ qua: chưa duyệt không có nghĩa là không phép.
            // Trước đây máy ghi đè đơn chờ thành vắng không phép (−15) và đơn biến
            // khỏi hàng chờ. Giờ để Admin quyết: duyệt → −10, từ chối → −15 (xem reject).
            if ("APPROVED".equals(r.getStatus()) || "UNEXCUSED".equals(r.getStatus())) {
                hasRecord.add(r.getUserId());
            } else if ("PENDING".equals(r.getStatus())) {
                hasRecord.add(r.getUserId());
                choDuyet++;
            }
        }

        int count = 0;
        for (User user : userRepository.findAll()) {
            if (!"ACTIVE".equals(user.getStatus())) continue;
            // Tài khoản quản trị không thuộc diện chấm công nên không chấm vắng
            if ("ADMIN".equals(user.getRole())) continue;
            if (checkedIn.contains(user.getId())) continue;
            if (hasRecord.contains(user.getId())) continue;
            if (user.getCreatedAt() != null
                    && user.getCreatedAt().withZoneSameInstant(VN_ZONE).toLocalDate().isAfter(date)) {
                continue; // chưa vào công ty ngày đó
            }

            LeaveRequest mark = leaveRequestRepository.findByUserIdAndLeaveDate(user.getId(), date)
                    .orElseGet(LeaveRequest::new);
            mark.setUserId(user.getId());
            mark.setLeaveDate(date);
            mark.setReason(mark.getReason() != null ? mark.getReason()
                    : LY_DO_MAY_GHI + ": không chấm công và không có đơn xin vắng được duyệt");
            mark.setStatus("UNEXCUSED");
            mark.setReviewedAt(ZonedDateTime.now());
            mark.setKpiApplied(truDiem);
            leaveRequestRepository.save(mark);

            if (truDiem) {
                kpiCalculationService.updateKpiPoints(user.getId(), "attendance",
                        KPI_LEAVE_UNEXCUSED, atNoon(date),
                        "Vắng không phép ngày " + ngay(date) + " — không chấm công và không có đơn xin nghỉ");
            }
            count++;
        }

        log.info("[Leave] Chốt ngày {}: {} nhân sự vắng không phép ({} KPI mỗi người), {} đơn còn chờ duyệt để Admin quyết.",
                date, count, truDiem ? KPI_LEAVE_UNEXCUSED : 0, choDuyet);
        return count;
    }

    /**
     * Đơn nghỉ thứ Bảy đã duyệt (đã trừ −10đ) cho các ngày từ {@code tuNgay} trở
     * đi: hoàn lại điểm, vì từ 15/10/2026 thứ Bảy nghỉ không bị trừ. Cờ
     * {@code kpiApplied} về false nên chạy lại không hoàn trùng.
     *
     * @return số đơn được hoàn
     */
    @Transactional
    public int hoanDonNghiThuBay(LocalDate tuNgay) {
        int dem = 0;
        // Đơn chỉ gửi được trong 3 tháng tới, lấy rộng 4 tháng cho chắc
        for (LeaveRequest r : leaveRequestRepository.findByLeaveDateBetweenAndStatusIn(
                tuNgay, tuNgay.plusMonths(4), List.of("APPROVED"))) {
            if (!laThuBay(r.getLeaveDate()) || !Boolean.TRUE.equals(r.getKpiApplied())) continue;
            kpiCalculationService.updateKpiPoints(r.getUserId(), "attendance",
                    -KPI_LEAVE_APPROVED, atNoon(r.getLeaveDate()),
                    "Hoàn điểm đơn nghỉ thứ Bảy " + ngay(r.getLeaveDate()) + " — thứ Bảy nghỉ không bị trừ điểm");
            r.setKpiApplied(false);
            leaveRequestRepository.save(r);
            dem++;
        }
        log.info("[Leave] Hoàn điểm {} đơn nghỉ thứ Bảy từ {}.", dem, tuNgay);
        return dem;
    }

    /**
     * Hoàn điểm cho MỌI đơn nghỉ có phép đã bị trừ theo luật cũ (duyệt là −10đ, không
     * xét ngày gửi) — người dùng chốt 16/11/2026: hoàn tất cả, không giới hạn ngày.
     *
     * <ul>
     *   <li>Khoản −10 theo luật mới (đơn gửi trong ngày nghỉ, duyệt sau bản này) giữ
     *       nguyên: nhận ra qua câu nhật ký có {@link #DUOI_TRU_TRONG_NGAY}.</li>
     *   <li>Hoàn đúng số đã thực trừ theo nhật ký điểm (nhóm đang 0đ thì −10 có khi chỉ
     *       vào −4). Đơn duyệt trước khi có nhật ký (21/08/2026) thì hoàn đủ 10.</li>
     *   <li>Cờ {@code kpiApplied} về false sau khi hoàn, nên chạy lại không hoàn trùng,
     *       và thu hồi duyệt sau đó cũng không hoàn thêm lần nữa.</li>
     * </ul>
     *
     * @return số đơn được hoàn
     */
    @Transactional
    public int hoanDonCoPhepLuatCu() {
        int dem = 0;
        int tongDiem = 0;
        for (LeaveRequest r : leaveRequestRepository.findByStatusOrderByLeaveDateAsc("APPROVED")) {
            if (!Boolean.TRUE.equals(r.getKpiApplied())) continue;
            LocalDate d = r.getLeaveDate();
            ZonedDateTime moc = atNoon(d);
            String dauCau = "Nghỉ có phép ngày " + ngay(d);

            // −1 = không có dòng nhật ký nào như vậy; có dòng thì là khoản trừ theo luật mới → giữ
            int truLuatMoi = kpiCalculationService.diemThucDaTru(r.getUserId(), "attendance",
                    dauCau + DUOI_TRU_TRONG_NGAY, moc, -1);
            if (truLuatMoi >= 0) continue;

            int daTru = kpiCalculationService.diemThucDaTru(r.getUserId(), "attendance",
                    dauCau, moc, -KPI_LEAVE_APPROVED);
            if (daTru > 0) {
                kpiCalculationService.updateKpiPoints(r.getUserId(), "attendance", daTru, moc,
                        "Hoàn điểm nghỉ có phép ngày " + ngay(d) + " — bỏ khoản trừ 10đ của đơn đã duyệt theo luật cũ");
                tongDiem += daTru;
            }
            r.setKpiApplied(false);
            leaveRequestRepository.save(r);
            dem++;
        }
        log.info("[Leave] Hoàn điểm {} đơn nghỉ có phép theo luật cũ, tổng {} điểm.", dem, tongDiem);
        return dem;
    }

    private static boolean laThuBay(LocalDate d) {
        return d != null && d.getDayOfWeek() == DayOfWeek.SATURDAY;
    }

    /**
     * Đơn gửi từ hôm trước ngày nghỉ trở về trước — nghỉ có kế hoạch, duyệt thì
     * không trừ điểm. So theo NGÀY GIỜ VN: máy chủ Render chạy giờ UTC, 00:10 sáng
     * ngày nghỉ ở VN là 17:10 hôm trước theo UTC, so thẳng thì đọc nhầm thành xin trước.
     *
     * <p>Đơn bị từ chối rồi gửi lại thì tính theo lần gửi lại (submit ghi đè
     * {@code submittedAt}). Không có giờ gửi (dữ liệu rất cũ) thì coi như xin trong ngày.
     */
    public static boolean xinTruoc(LeaveRequest r) {
        if (r == null || r.getSubmittedAt() == null || r.getLeaveDate() == null) return false;
        return r.getSubmittedAt().withZoneSameInstant(VN_ZONE).toLocalDate().isBefore(r.getLeaveDate());
    }

    /** Ngày dạng dd/MM để ghép vào câu diễn giải điểm. */
    private String ngay(LocalDate d) {
        return d == null ? "?" : d.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM"));
    }

    // ------------------------------------------------------------------ Tiện ích

    /** Quy về 12:00 giờ VN để {@code getWeekString} luôn rơi đúng ngày. */
    private ZonedDateTime atNoon(LocalDate date) {
        return date.atTime(12, 0).atZone(VN_ZONE);
    }

    public LeaveRequestResponseDTO toDTO(LeaveRequest r) {
        User u = userRepository.findById(r.getUserId()).orElse(null);
        String dept = (u != null && u.getDepartment() != null) ? u.getDepartment().getName() : null;
        String reviewer = r.getReviewedBy() == null ? null
                : userRepository.findById(r.getReviewedBy()).map(User::getFullName).orElse(null);
        int penalty = "UNEXCUSED".equals(r.getStatus()) ? KPI_LEAVE_UNEXCUSED : KPI_LEAVE_APPROVED;
        LeaveRequestResponseDTO dto = LeaveRequestResponseDTO.from(r, u != null ? u.getFullName() : null, dept, reviewer, penalty);
        dto.setXinTruoc(xinTruoc(r));
        return dto;
    }

    private void notifyAdmin() {
        if (messagingTemplate == null) return;
        try {
            messagingTemplate.convertAndSend("/topic/admin/requests",
                    (Object) Map.of("type", "LEAVE", "message", "Có đơn xin vắng mới!"));
        } catch (Exception ignored) {
        }
    }
}
