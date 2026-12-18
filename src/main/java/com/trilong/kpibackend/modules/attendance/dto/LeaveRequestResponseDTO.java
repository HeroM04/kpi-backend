package com.trilong.kpibackend.modules.attendance.dto;

import com.trilong.kpibackend.modules.attendance.entity.LeaveRequest;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.ZonedDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeaveRequestResponseDTO {
    private Long id;
    private Long userId;
    private String userFullName;
    private String departmentName;
    private LocalDate leaveDate;
    private String reason;
    private String status;
    private ZonedDateTime submittedAt;
    private Long reviewedBy;
    private String reviewedByFullName;
    private ZonedDateTime reviewedAt;
    private String reviewNote;
    /** Điểm KPI đã áp cho ngày này (-10 nếu có phép xin trong ngày, 0 nếu xin trước / thứ Bảy / chưa duyệt) */
    private Integer kpiPoints;
    /** Đơn gửi từ hôm trước ngày nghỉ trở về trước (giờ VN) — duyệt thì không trừ điểm */
    private Boolean xinTruoc;
    /** Admin xác nhận đã xin trước (quên gửi đơn trên app) — không trừ điểm */
    private Boolean mienTru;
    private String mienTruLyDo;

    public static LeaveRequestResponseDTO from(LeaveRequest r, String userFullName,
                                               String departmentName, String reviewerFullName,
                                               int approvedPenalty) {
        if (r == null) return null;
        return LeaveRequestResponseDTO.builder()
                .id(r.getId())
                .userId(r.getUserId())
                .userFullName(userFullName)
                .departmentName(departmentName)
                .leaveDate(r.getLeaveDate())
                .reason(r.getReason())
                .status(r.getStatus())
                .submittedAt(r.getSubmittedAt())
                .reviewedBy(r.getReviewedBy())
                .reviewedByFullName(reviewerFullName)
                .reviewedAt(r.getReviewedAt())
                .reviewNote(r.getReviewNote())
                .kpiPoints(Boolean.TRUE.equals(r.getKpiApplied()) ? approvedPenalty : 0)
                .mienTru(Boolean.TRUE.equals(r.getMienTru()))
                .mienTruLyDo(r.getMienTruLyDo())
                .build();
    }
}
