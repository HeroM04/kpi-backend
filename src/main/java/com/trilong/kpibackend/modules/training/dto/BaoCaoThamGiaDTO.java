package com.trilong.kpibackend.modules.training.dto;

import com.trilong.kpibackend.modules.training.entity.BaoCaoThamGiaDaoTao;
import com.trilong.kpibackend.modules.training.entity.TrainingSession;
import com.trilong.kpibackend.modules.user.entity.User;
import lombok.Builder;
import lombok.Data;

import java.time.ZonedDateTime;

/** Báo cáo đã tham gia buổi đào tạo (không quét được mã), kèm tên người và tên buổi. */
@Data
@Builder
public class BaoCaoThamGiaDTO {
    private Long id;
    private Long sessionId;
    private String sessionTitle;
    private ZonedDateTime sessionStartTime;
    private String trainingType;
    private Long userId;
    private String userFullName;
    private String departmentName;
    private String photoUrl;
    private String note;
    /** PENDING · APPROVED · REJECTED */
    private String status;
    private String reviewedByFullName;
    private ZonedDateTime reviewedAt;
    private String reviewNote;
    private ZonedDateTime createdAt;
    /** Hạn gửi / gửi lại: hết Chủ nhật của tuần có buổi học (giờ VN). */
    private ZonedDateTime hanGui;

    public static BaoCaoThamGiaDTO from(BaoCaoThamGiaDaoTao b, User nguoi, TrainingSession buoi,
                                        String tenNguoiDuyet, ZonedDateTime hanGui) {
        return BaoCaoThamGiaDTO.builder()
                .id(b.getId())
                .sessionId(b.getSessionId())
                .sessionTitle(buoi != null ? buoi.getTitle() : null)
                .sessionStartTime(buoi != null ? buoi.getStartTime() : null)
                .trainingType(buoi != null && buoi.getTrainingType() != null ? buoi.getTrainingType() : "SKILL")
                .userId(b.getUserId())
                .userFullName(nguoi != null ? nguoi.getFullName() : null)
                .departmentName(nguoi != null && nguoi.getDepartment() != null ? nguoi.getDepartment().getName() : null)
                .photoUrl(b.getPhotoUrl())
                .note(b.getNote())
                .status(b.getStatus())
                .reviewedByFullName(tenNguoiDuyet)
                .reviewedAt(b.getReviewedAt())
                .reviewNote(b.getReviewNote())
                .createdAt(b.getCreatedAt())
                .hanGui(hanGui)
                .build();
    }
}
