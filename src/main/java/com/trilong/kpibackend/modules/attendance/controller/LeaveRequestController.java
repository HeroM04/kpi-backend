package com.trilong.kpibackend.modules.attendance.controller;

import com.trilong.kpibackend.core.security.UserPrincipal;
import com.trilong.kpibackend.modules.attendance.dto.LeaveRequestDTO;
import com.trilong.kpibackend.modules.attendance.entity.LeaveRequest;
import com.trilong.kpibackend.modules.attendance.service.LeaveRequestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/leave-requests")
@RequiredArgsConstructor
@Tag(name = "Leave Requests", description = "Đơn xin vắng — nhân sự gửi trên app, Admin duyệt trên web")
@SecurityRequirement(name = "Bearer Authentication")
public class LeaveRequestController {

    private final LeaveRequestService leaveRequestService;

    @Operation(summary = "Nhân sự gửi đơn xin vắng")
    @PostMapping
    @PreAuthorize("hasAuthority('attendance:checkin') or hasRole('ADMIN')")
    public ResponseEntity<?> submit(@AuthenticationPrincipal UserPrincipal currentUser,
                                    @Valid @RequestBody LeaveRequestDTO dto) {
        try {
            LeaveRequest req = leaveRequestService.submit(currentUser.getUserId(), dto);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Đã gửi đơn xin vắng, chờ Admin duyệt.",
                    "data", leaveRequestService.toDTO(req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Xem đơn xin vắng của bản thân")
    @GetMapping("/my")
    @PreAuthorize("hasAuthority('attendance:view-my') or hasRole('ADMIN')")
    public ResponseEntity<?> myRequests(@AuthenticationPrincipal UserPrincipal currentUser) {
        List<?> data = leaveRequestService.getMyRequests(currentUser.getUserId())
                .stream().map(leaveRequestService::toDTO).toList();
        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", data));
    }

    @Operation(summary = "Nhân sự hủy đơn đang chờ duyệt")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('attendance:checkin') or hasRole('ADMIN')")
    public ResponseEntity<?> cancel(@AuthenticationPrincipal UserPrincipal currentUser,
                                    @PathVariable Long id) {
        try {
            leaveRequestService.cancel(currentUser.getUserId(), id);
            return ResponseEntity.ok(Map.of("status", "SUCCESS", "message", "Đã hủy đơn xin vắng."));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Admin xem đơn chờ duyệt")
    @GetMapping("/pending")
    @PreAuthorize("hasAuthority('attendance:approve') or hasRole('ADMIN')")
    public ResponseEntity<?> pending() {
        List<?> data = leaveRequestService.getPending().stream().map(leaveRequestService::toDTO).toList();
        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", data));
    }

    @Operation(summary = "Admin xem toàn bộ đơn xin vắng", description = "Lọc theo khoảng ngày nếu truyền from/to (yyyy-MM-dd).")
    @GetMapping
    @PreAuthorize("hasAuthority('attendance:view-all') or hasRole('ADMIN')")
    public ResponseEntity<?> all(@RequestParam(required = false) String from,
                                 @RequestParam(required = false) String to,
                                 @RequestParam(required = false) Integer page,
                                 @RequestParam(required = false, defaultValue = "20") Integer size,
                                 @RequestParam(required = false) String loai,
                                 @RequestParam(required = false) String status,
                                 @RequestParam(required = false) String search,
                                 @RequestParam(required = false) Long departmentId) {
        LocalDate f = (from != null && !from.isBlank()) ? LocalDate.parse(from) : null;
        LocalDate t = (to != null && !to.isBlank()) ? LocalDate.parse(to) : null;

        // Có `page` → phân trang ở máy chủ (WebAdmin mới). Không có → trả cả
        // danh sách như trước, để bản web cũ còn cache không hỏng.
        if (page != null) {
            var kq = leaveRequestService.timKiem(loai, status, f, t, search, departmentId, page, size);
            int coSo = Math.min(Math.max(size, 1), 100);
            Map<String, Object> res = new HashMap<>();
            res.put("status", "SUCCESS");
            res.put("data", kq.banGhi());
            res.put("page", Map.of(
                    "number", Math.max(page, 0),
                    "size", coSo,
                    "totalElements", kq.tong(),
                    "totalPages", (int) ((kq.tong() + coSo - 1) / coSo)));
            return ResponseEntity.ok(res);
        }
        List<?> data = leaveRequestService.getAll(f, t).stream().map(leaveRequestService::toDTO).toList();
        return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", data));
    }

    @Operation(summary = "Bảng vắng mặt gộp theo người trong tháng",
               description = "Mỗi người một dòng: số ngày vắng không phép, có phép, và các ngày cụ thể. month dạng yyyy-MM.")
    @GetMapping("/absence-summary")
    @PreAuthorize("hasAuthority('attendance:view-all') or hasRole('ADMIN')")
    public ResponseEntity<?> tongHop(@RequestParam String month) {
        try {
            return ResponseEntity.ok(Map.of("status", "SUCCESS", "data", leaveRequestService.tongHopVangMat(month)));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", "Tháng không hợp lệ: " + month));
        }
    }

    @Operation(summary = "Admin duyệt đơn xin vắng", description = "Ghi nhận vắng có phép. Đơn gửi trong ngày nghỉ trừ 10đ KPI; đơn xin từ hôm trước và thứ Bảy không trừ.")
    @PutMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('attendance:approve') or hasRole('ADMIN')")
    public ResponseEntity<?> approve(@PathVariable Long id,
                                     @AuthenticationPrincipal UserPrincipal currentUser,
                                     @RequestBody(required = false) Map<String, Object> body) {
        try {
            Object n = body != null ? body.get("note") : null;
            String note = n != null ? String.valueOf(n) : null;
            boolean mienTru = body != null && "true".equalsIgnoreCase(String.valueOf(body.get("mienTru")));
            LeaveRequest req = leaveRequestService.approve(id, currentUser.getUserId(), note, mienTru);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", Boolean.TRUE.equals(req.getKpiApplied())
                            ? "Đã duyệt vắng có phép (−10đ KPI, đơn gửi trong ngày nghỉ)."
                            : LeaveRequestService.xinTruoc(req)
                            ? "Đã duyệt vắng có phép (xin trước ngày nghỉ, không trừ điểm KPI)."
                            : Boolean.TRUE.equals(req.getMienTru())
                            ? "Đã duyệt vắng có phép (Admin xác nhận đã xin trước, không trừ điểm KPI)."
                            : "Đã duyệt vắng có phép, không trừ điểm KPI.",
                    "data", leaveRequestService.toDTO(req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Admin miễn trừ điểm đơn nghỉ đã duyệt",
            description = "Đơn gửi trong ngày nghỉ đã bị trừ 10đ, nhưng người đó đã xin trước (báo trưởng phòng) "
                    + "chỉ quên gửi đơn trên app. Hoàn đúng số điểm đã trừ, giữ dấu miễn trừ. Body: {\"lyDo\": \"...\"}")
    @PutMapping("/{id}/mien-tru")
    @PreAuthorize("hasAuthority('attendance:approve') or hasRole('ADMIN')")
    public ResponseEntity<?> mienTru(@PathVariable Long id,
                                     @AuthenticationPrincipal UserPrincipal currentUser,
                                     @RequestBody(required = false) Map<String, Object> body) {
        try {
            Object l = body != null ? body.get("lyDo") : null;
            LeaveRequest req = leaveRequestService.mienTru(id, currentUser.getUserId(), l != null ? String.valueOf(l) : null);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Đã miễn trừ, hoàn lại điểm đã trừ cho đơn nghỉ này.",
                    "data", leaveRequestService.toDTO(req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Admin từ chối đơn xin vắng")
    @PutMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('attendance:approve') or hasRole('ADMIN')")
    public ResponseEntity<?> reject(@PathVariable Long id,
                                    @AuthenticationPrincipal UserPrincipal currentUser,
                                    @RequestBody(required = false) Map<String, String> body) {
        try {
            String note = com.trilong.kpibackend.core.utils.LyDoTuChoi.tuThan(body);
            LeaveRequest req = leaveRequestService.reject(id, currentUser.getUserId(), note);
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Đã từ chối đơn xin vắng.",
                    "data", leaveRequestService.toDTO(req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }

    @Operation(summary = "Admin chốt vắng mặt thủ công cho một ngày",
            description = "Chấm vắng không phép (−15đ) cho ai không chấm công và không có đơn được duyệt. "
                    + "Bình thường hệ thống tự chạy lúc 23:59 mỗi ngày, API này để chạy bù.")
    @PostMapping("/close-day")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<?> closeDay(@RequestParam(required = false) String date) {
        LocalDate d = (date != null && !date.isBlank())
                ? LocalDate.parse(date)
                : LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        int count = leaveRequestService.closeDay(d);
        Map<String, Object> res = new HashMap<>();
        res.put("status", "SUCCESS");
        res.put("message", "Đã chốt ngày " + d + ": " + count + " nhân sự vắng không phép.");
        res.put("data", Map.of("date", d.toString(), "unexcusedCount", count));
        return ResponseEntity.ok(res);
    }
}
