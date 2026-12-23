package com.trilong.kpibackend.modules.training.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.ZonedDateTime;

/**
 * Báo cáo đã tham gia một buổi đào tạo nhưng KHÔNG quét được mã điểm danh
 * (điện thoại hỏng, mạng lỗi, đến muộn lúc mã đã đóng…).
 *
 * <p>Nhân sự gửi ảnh chụp tại buổi học, Admin xem ảnh rồi bấm duyệt thì được
 * tính có mặt ở buổi đó như quét mã. Chỉ gửi được trong TUẦN của buổi học (hết
 * Chủ nhật), vì điểm đào tạo chốt theo tuần. Còn chờ duyệt thì gửi lại được để
 * sửa ảnh; đã duyệt thì khóa; bị từ chối thì gửi lại được nếu còn trong tuần.
 */
@Entity
@Table(name = "training_attendance_reports",
        uniqueConstraints = @UniqueConstraint(name = "uk_bao_cao_tham_gia_buoi_nguoi",
                columnNames = {"session_id", "user_id"}),
        indexes = @Index(name = "idx_bao_cao_tham_gia_trang_thai", columnList = "status"))
@Data
@NoArgsConstructor
public class BaoCaoThamGiaDaoTao {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    /** Ảnh chụp tại buổi học — bằng chứng bắt buộc. */
    @Column(name = "photo_url", nullable = false, length = 500)
    private String photoUrl;

    /** Ghi chú của nhân sự, ví dụ "điện thoại hết pin, không quét được". */
    @Column(length = 500)
    private String note;

    /** PENDING chờ duyệt · APPROVED đã tính có mặt · REJECTED bị từ chối. */
    @Column(nullable = false, length = 10)
    private String status = "PENDING";

    @Column(name = "reviewed_by")
    private Long reviewedBy;

    @Column(name = "reviewed_at")
    private ZonedDateTime reviewedAt;

    /** Lý do từ chối / ghi chú của Admin. */
    @Column(name = "review_note", length = 300)
    private String reviewNote;

    @Column(name = "created_at", nullable = false)
    private ZonedDateTime createdAt;

    @Column(name = "updated_at")
    private ZonedDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (createdAt == null) createdAt = ZonedDateTime.now();
        if (status == null) status = "PENDING";
    }
}
