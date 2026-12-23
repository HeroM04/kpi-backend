package com.trilong.kpibackend.modules.training.controller;

import com.trilong.kpibackend.core.security.UserPrincipal;
import com.trilong.kpibackend.core.utils.ThoiDiemNhanFilter;
import com.trilong.kpibackend.modules.training.dto.*;
import com.trilong.kpibackend.modules.training.entity.TrainingAttendee;
import com.trilong.kpibackend.modules.training.entity.TrainingSession;
import com.trilong.kpibackend.modules.training.service.TrainingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/training-sessions")
@RequiredArgsConstructor
@Tag(name = "Training Sessions", description = "Quản lý các buổi đào tạo & điểm danh QR Code")
@SecurityRequirement(name = "Bearer Authentication")
public class TrainingController {

    private final TrainingService trainingService;
    private final com.trilong.kpibackend.modules.training.scheduler.NoTrainingWeekScheduler noTrainingWeekScheduler;
    private final com.trilong.kpibackend.modules.training.service.BaoCaoThamGiaService baoCaoThamGiaService;

    // ══════════════════════════════════════════════════════════════════════
    //  BÁO CÁO ĐÃ THAM GIA — không quét được mã, gửi ảnh để Admin duyệt
    // ══════════════════════════════════════════════════════════════════════

    @Operation(summary = "Báo đã tham gia buổi đào tạo nhưng không quét được mã",
            description = """
                    Gửi ảnh chụp tại buổi học (`photoUrl`, bắt buộc) và ghi chú (`note`). Admin duyệt
                    thì được tính có mặt như quét mã. Chỉ gửi được sau khi buổi học bắt đầu và trong
                    tuần có buổi học (hết Chủ nhật). Gửi lại khi còn chờ duyệt = sửa ảnh/ghi chú;
                    bị từ chối thì gửi lại được nếu còn trong tuần.
                    """)
    @PostMapping("/{sessionId}/bao-cao-tham-gia")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> guiBaoCaoThamGia(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @PathVariable Long sessionId,
            @RequestBody Map<String, String> body) {
        var bc = baoCaoThamGiaService.gui(sessionId, currentUser.getUserId(),
                body.get("photoUrl"), body.get("note"), java.time.ZonedDateTime.now());
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "message", "Đã gửi báo cáo, chờ Admin duyệt.",
                "data", baoCaoThamGiaService.dto(bc)));
    }

    @Operation(summary = "Báo cáo tham gia của chính mình")
    @GetMapping("/bao-cao-tham-gia/cua-toi")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> baoCaoThamGiaCuaToi(@AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "data", baoCaoThamGiaService.cuaToi(currentUser.getUserId())));
    }

    @Operation(summary = "Báo cáo tham gia theo trạng thái (Admin)",
            description = "status = PENDING · APPROVED · REJECTED · ALL (mặc định PENDING)")
    @GetMapping("/bao-cao-tham-gia")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> dsBaoCaoThamGia(@RequestParam(required = false, defaultValue = "PENDING") String status) {
        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", baoCaoThamGiaService.danhSach(status)));
    }

    @Operation(summary = "Duyệt / từ chối báo cáo tham gia (Admin)",
            description = "Duyệt thì nhân sự được tính có mặt ở buổi đó và chấm lại điểm đào tạo tuần. Từ chối bắt buộc `note`.")
    @PutMapping("/bao-cao-tham-gia/{id}")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> duyetBaoCaoThamGia(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @PathVariable Long id,
            @RequestParam boolean approve,
            @RequestParam(required = false) String note) {
        var bc = baoCaoThamGiaService.duyet(id, currentUser.getUserId(), approve, note);
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "message", approve ? "Đã duyệt, nhân sự được tính có mặt." : "Đã từ chối báo cáo.",
                "data", baoCaoThamGiaService.dto(bc)));
    }

    // ══════════════════════════════════════════════════════════════════════
    //  ĐÀO TẠO DỰ ÁN — đăng ký tham gia / xin vắng
    // ══════════════════════════════════════════════════════════════════════

    @Operation(
            summary = "Trả lời có tham gia buổi đào tạo hay không",
            description = """
                    Đào tạo dự án bắt buộc mọi người dự, nhưng ai không bán dự án đó thì
                    không có lý do phải ngồi học. Hệ thống không tự biết ai bán dự án nào,
                    nên để nhân sự tự khai rồi Admin duyệt.

                    - `choice = JOIN` → sẽ tham gia, đến buổi học quét mã điểm danh
                    - `choice = DECLINE` → xin vắng, BẮT BUỘC nhập `reason`

                    Đơn xin vắng được Admin duyệt thì tính là có điểm danh và vẫn được
                    điểm đào tạo; bị từ chối thì coi như vắng buổi đó.
                    """
    )
    @PostMapping("/{sessionId}/rsvp")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> traLoiThamGia(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @PathVariable Long sessionId,
            @RequestBody Map<String, String> body) {
        try {
            var rsvp = trainingService.traLoiThamGia(sessionId, currentUser.getUserId(),
                    body.get("choice"), body.get("reason"));
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "DECLINE".equals(rsvp.getChoice())
                            ? "Đã gửi lý do xin vắng, chờ Admin duyệt."
                            : "Đã ghi nhận bạn sẽ tham gia buổi đào tạo này.",
                    "data", TrainingRsvpResponseDTO.from(rsvp, null, null)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Câu trả lời của chính mình cho một buổi đào tạo")
    @GetMapping("/{sessionId}/rsvp/my")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> traLoiCuaToi(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @PathVariable Long sessionId) {
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "data", trainingService.traLoiCuaToi(sessionId, currentUser.getUserId())
                        .map(r -> TrainingRsvpResponseDTO.from(r, null, null)).orElse(null)));
    }

    @Operation(summary = "Đơn xin vắng đào tạo đang chờ duyệt (Admin)")
    @GetMapping("/rsvp/pending")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> donChoDuyet() {
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "data", trainingService.donXinVangChoDuyetDayDu()));
    }

    @Operation(summary = "Đơn xin vắng đào tạo theo trạng thái (Admin)",
            description = "status = PENDING · APPROVED · REJECTED · ALL (mặc định ALL)")
    @GetMapping("/rsvp")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> donXinVang(@RequestParam(required = false) String status) {
        try {
            return ResponseEntity.ok(Map.of("status", "SUCCESS",
                    "data", trainingService.donXinVangDayDu(status)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Toàn bộ câu trả lời của một buổi đào tạo (Admin)")
    @GetMapping("/{sessionId}/rsvp")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> traLoiCuaBuoi(@PathVariable Long sessionId) {
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "data", trainingService.traLoiCuaBuoiDayDu(sessionId)));
    }

    @Operation(
            summary = "Duyệt / từ chối đơn xin vắng đào tạo (Admin)",
            description = "Duyệt thì nhân sự được tính có điểm danh và vẫn được điểm đào tạo."
    )
    @PutMapping("/rsvp/{rsvpId}")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> duyetDon(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @PathVariable Long rsvpId,
            @RequestParam boolean approve,
            @RequestParam(required = false) String note) {
        try {
            var rsvp = trainingService.duyetDonXinVang(rsvpId, currentUser.getUserId(), approve, note);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", approve ? "Đã duyệt đơn xin vắng." : "Đã từ chối đơn xin vắng.",
                    "data", TrainingRsvpResponseDTO.from(rsvp, null, null)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(
            summary = "Chấm lại điểm đào tạo tuần (Admin)",
            description = """
                    Tính lại xem nhân sự đã dự đủ các buổi đào tạo bắt buộc của tuần chưa,
                    rồi cộng hoặc thu hồi cho khớp. Chạy lại bao nhiêu lần cũng ra cùng kết
                    quả nên gọi thoải mái.

                    Bỏ trống `userId` thì chấm cho toàn bộ nhân sự đang làm việc.
                    Bỏ trống `date` thì chấm cho tuần hiện tại.

                    Dùng khi cần chấm bù một tuần mà tác vụ nền lỡ không chạy, hoặc sau khi
                    sửa lại dữ liệu điểm danh.
                    """
    )
    @PostMapping("/cham-lai-diem-tuan")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> chamLaiDiemTuan(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String date) {
        try {
            var vnZone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
            var moc = (date == null || date.isBlank())
                    ? java.time.ZonedDateTime.now(vnZone)
                    : LocalDate.parse(date).atTime(12, 0).atZone(vnZone);

            if (userId != null) {
                trainingService.chamDiemDaoTaoTuan(userId, moc);
                return ResponseEntity.ok(Map.of("status", "SUCCESS",
                        "message", "Đã chấm lại điểm đào tạo tuần cho nhân sự #" + userId));
            }
            int n = trainingService.chamDiemDaoTaoTuanChoTatCa(moc);
            return ResponseEntity.ok(Map.of("status", "SUCCESS",
                    "message", "Đã chấm lại điểm đào tạo tuần cho " + n + " nhân sự."));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(
            summary = "Nhập bù buổi đào tạo đã diễn ra (Admin)",
            description = """
                    Lớp học diễn ra mà chưa lên lịch trên app: nhập buổi học kèm danh sách người
                    đã dự trong MỘT lần. Lưu xong, máy chủ chấm lại điểm đào tạo của tuần đó cho
                    toàn công ty (chạy nền vài phút): người đã dự giữ nguyên điểm, người vắng bị
                    thu hồi đúng số điểm đào tạo tuần đã cộng. Không gửi thông báo "buổi mới".
                    """
    )
    @PostMapping("/nhap-bu")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> nhapBuBuoiDaDienRa(@Valid @RequestBody NhapBuBuoiDaoTaoDTO dto) {
        try {
            var kq = trainingService.nhapBuBuoiDaDienRa(dto);
            TrainingSession s = kq.buoi();
            noTrainingWeekScheduler.chamLaiTuanNen(s.getStartTime(), "nhập bù buổi #" + s.getId());
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Đã nhập bù buổi \"" + s.getTitle() + "\" với " + kq.soNguoiDu()
                            + " người đã dự. Máy chủ đang chấm lại điểm đào tạo tuần đó cho cả công ty"
                            + " (vài phút) — ai không có trong danh sách sẽ bị thu hồi đúng số điểm đã cộng.",
                    "data", TrainingSessionResponseDTO.from(s, trainingService.getAttendeeCount(s.getId()))
            ));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Tạo phòng đào tạo mới", description = "Dành cho Admin/Trưởng phòng.")
    @PostMapping
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> createSession(@Valid @RequestBody CreateTrainingSessionDTO dto) {
        TrainingSession session = trainingService.createSession(dto);
        long count = trainingService.getAttendeeCount(session.getId());
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Tạo phòng học đào tạo thành công!",
                "data", TrainingSessionResponseDTO.from(session, count)
        ));
    }

    @Operation(
            summary = "Kho tài liệu đào tạo (Mobile)",
            description = "Lấy danh sách buổi đào tạo ĐÃ KẾT THÚC kèm link video YouTube, sắp xếp mới nhất trước."
    )
    @GetMapping("/completed")
    @PreAuthorize("hasAuthority('training:view')")
    public ResponseEntity<?> getCompletedSessions() {
        List<TrainingSession> sessions = trainingService.getCompletedSessions();

        List<TrainingSessionResponseDTO> dtos = sessions.stream()
                .map(s -> {
                    long count = trainingService.getAttendeeCount(s.getId());
                    TrainingSessionResponseDTO dto = TrainingSessionResponseDTO.from(s, count);
                    // Kho tài liệu không cần load full attendees list — giảm tải DB
                    return dto;
                }).toList();

        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", dtos));
    }

    @Operation(summary = "Lấy danh sách buổi đào tạo đang hiển thị (Mobile)",
            description = "Chỉ trả về buổi UPCOMING từ hôm nay trở đi. Buổi quá ngày sẽ bị ẩn tự động.")
    @GetMapping("/active")
    @PreAuthorize("hasAuthority('training:view')")
    public ResponseEntity<?> getActiveSessions(@RequestParam(required = false) String date) {
        // date=yyyy-MM-dd: xem lịch của tuần chứa ngày đó (chọn tuần trên app); bỏ trống = tuần này
        List<TrainingSession> sessions;
        if (date != null && !date.isBlank()) {
            LocalDate ngay;
            try {
                ngay = LocalDate.parse(date.trim());
            } catch (java.time.format.DateTimeParseException e) {
                return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", "Ngày không hợp lệ: " + date));
            }
            sessions = trainingService.getSessionsTrongTuan(ngay);
        } else {
            sessions = trainingService.getActiveSessions();
        }

        List<TrainingSessionResponseDTO> dtos = sessions.stream()
                .map(s -> {
                    long count = trainingService.getAttendeeCount(s.getId());
                    TrainingSessionResponseDTO dto = TrainingSessionResponseDTO.from(s, count);
                    List<com.trilong.kpibackend.modules.training.entity.TrainingAttendee> attendees = trainingService.getSessionAttendees(s.getId());
                    List<TrainingAttendeeResponseDTO> attendeeDtos = attendees.stream()
                            .map(TrainingAttendeeResponseDTO::from)
                            .toList();
                    dto.setAttendees(attendeeDtos);
                    return dto;
                }).toList();

        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", dtos));
    }

    @Operation(summary = "Lấy danh sách các buổi đào tạo", description = "Xem danh sách lớp học hiện tại và lịch sử.")
    @GetMapping
    @PreAuthorize("hasAuthority('training:view')")
    public ResponseEntity<?> getAllSessions(@RequestParam(required = false) String status) {
        List<TrainingSession> sessions;
        if (status != null && !status.trim().isEmpty()) {
            sessions = trainingService.getSessionsByStatus(status);
        } else {
            sessions = trainingService.getAllSessions();
        }

        List<TrainingSessionResponseDTO> dtos = sessions.stream()
                .map(s -> {
                    long count = trainingService.getAttendeeCount(s.getId());
                    TrainingSessionResponseDTO dto = TrainingSessionResponseDTO.from(s, count);
                    List<com.trilong.kpibackend.modules.training.entity.TrainingAttendee> attendees = trainingService.getSessionAttendees(s.getId());
                    List<TrainingAttendeeResponseDTO> attendeeDtos = attendees.stream()
                            .map(TrainingAttendeeResponseDTO::from)
                            .toList();
                    dto.setAttendees(attendeeDtos);
                    return dto;
                }).toList();

        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", dtos));
    }

    @Operation(summary = "Lấy lịch sử đào tạo cá nhân", description = """
            Các buổi đào tạo đã được tính điểm danh, mỗi dòng kèm tên buổi (`sessionTitle`),
            người hướng dẫn, loại buổi và ghi chú vắng nếu có (`note`, `noteStatus`).

            `kemGhiChu=true`: thêm cả các buổi chỉ mới có ghi chú vắng, chưa được tính
            (`source = NOTE`, `attendedAt` trống, lọc theo ngày của buổi học). App cũ
            không gửi tham số này nên vẫn nhận đúng danh sách như trước.
            """)
    @GetMapping("/my-trainings")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> getMyTrainings(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String month,
            @RequestParam(required = false, defaultValue = "false") boolean kemGhiChu) {
        // Ngày theo giờ VN — máy chủ chạy UTC, lấy thẳng toLocalDate() là lệch 7 tiếng
        var loc = com.trilong.kpibackend.core.utils.GioVN.locNgayHoacThang(date, month); // month=yyyy-MM: cả tháng
        return ResponseEntity.ok(Map.of("status", "SUCCESS",
                "data", trainingService.lichSuDaoTaoCuaToi(currentUser.getUserId(), loc, kemGhiChu)));
    }

    @Operation(summary = "Xem chi tiết buổi đào tạo", description = "Lấy thông tin và danh sách nhân viên đã điểm danh.")
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('training:view')")
    public ResponseEntity<?> getSessionById(@PathVariable Long id) {
        TrainingSession session = trainingService.getSessionById(id);
        long count = trainingService.getAttendeeCount(id);

        TrainingSessionResponseDTO dto = TrainingSessionResponseDTO.from(session, count);

        // Nạp danh sách học viên
        List<TrainingAttendee> attendees = trainingService.getSessionAttendees(id);
        List<TrainingAttendeeResponseDTO> attendeeDtos = attendees.stream()
                .map(TrainingAttendeeResponseDTO::from)
                .toList();
        dto.setAttendees(attendeeDtos);

        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", dto));
    }

    @Operation(summary = "Quét mã điểm danh", description = "Học viên quét mã QR (roomCode) để điểm danh lớp học.")
    @PostMapping("/attend")
    @PreAuthorize("hasAuthority('training:attend')")
    public ResponseEntity<?> attendTraining(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @Valid @RequestBody AttendRequestDTO request,
            HttpServletRequest httpRequest) {
        TrainingAttendee attendee = trainingService.attendTraining(currentUser.getUserId(),
                request.getRoomCode(), ThoiDiemNhanFilter.cua(httpRequest));
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Điểm danh buổi học thành công!",
                "data", TrainingAttendeeResponseDTO.from(attendee)
        ));
    }

    @Operation(summary = "Thêm học viên thủ công (Admin)", description = "Dành cho Admin khi quét hộ hoặc xử lý lỗi.")
    @PostMapping("/{sessionId}/attendees/{userId}")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> addManualAttendee(@PathVariable Long sessionId, @PathVariable Long userId) {
        try {
            TrainingAttendee attendee = trainingService.addManualAttendee(sessionId, userId);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Điểm danh thủ công thành công!",
                    "data", TrainingAttendeeResponseDTO.from(attendee)
            ));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Xóa học viên khỏi buổi đào tạo (Admin)", description = "Xóa điểm danh và thu hồi điểm KPI.")
    @DeleteMapping("/{sessionId}/attendees/{userId}")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> removeAttendee(@PathVariable Long sessionId, @PathVariable Long userId) {
        try {
            trainingService.removeAttendee(sessionId, userId);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Đã xóa học viên khỏi buổi đào tạo."
            ));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Cập nhật thông tin chi tiết buổi đào tạo", description = "Dành cho Admin/Trưởng phòng.")
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> updateSession(
            @PathVariable Long id,
            @RequestBody CreateTrainingSessionDTO dto) {
        try {
            TrainingSession session = trainingService.updateSessionDetails(id, dto);
            long count = trainingService.getAttendeeCount(id);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Cập nhật thông tin phòng học thành công!",
                    "data", TrainingSessionResponseDTO.from(session, count)
            ));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Cập nhật trạng thái buổi đào tạo", description = "Dành cho Admin/Trưởng phòng (UPCOMING, COMPLETED, CANCELLED).")
    @PutMapping("/{id}/status")
    @PreAuthorize("hasAuthority('training:manage') or hasRole('ADMIN')")
    public ResponseEntity<?> updateStatus(
            @PathVariable Long id,
            @RequestParam String status) {

        TrainingSession session = trainingService.updateSessionStatus(id, status);
        long count = trainingService.getAttendeeCount(id);
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Cập nhật trạng thái phòng học thành công!",
                "data", TrainingSessionResponseDTO.from(session, count)
        ));
    }

    @Operation(summary = "Xóa buổi đào tạo", description = "Dành cho Admin. Xóa phòng và thu hồi điểm KPI của tất cả học viên đã điểm danh.")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<?> deleteSession(@PathVariable Long id) {
        trainingService.deleteSession(id);
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Đã xóa phòng đào tạo và thu hồi điểm của học viên liên quan."
        ));
    }
}
