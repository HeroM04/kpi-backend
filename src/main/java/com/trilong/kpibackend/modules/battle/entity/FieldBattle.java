package com.trilong.kpibackend.modules.battle.entity;

import com.trilong.kpibackend.modules.user.entity.User;
import jakarta.persistence.*;
import lombok.*;

import java.time.ZonedDateTime;

@Entity
@Table(name = "field_battles")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FieldBattle {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "customer_name", nullable = false)
    private String customerName;

    @Column(name = "customer_phone", length = 20)
    private String customerPhone;

    @Column(nullable = false)
    private String project;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;

    @Column(name = "photo_url", length = 500)
    private String photoUrl;

    @Column(name = "location", length = 500)
    private String location; // Tên đường phố (reverse geocoding từ GPS Mobile)

    @Column(name = "latitude")
    private Double latitude;

    @Column(name = "longitude")
    private Double longitude;

    /**
     * Loại thực chiến, quyết định số điểm khi được duyệt:
     * <ul>
     *   <li>{@code MEETING} — trực tiếp gặp khách, <b>+10đ</b></li>
     *   <li>{@code SUPPORT} — hỗ trợ khách của người khác, <b>+5đ</b></li>
     * </ul>
     * Bản ghi cũ không có trường này thì mặc định là gặp khách.
     */
    @Column(name = "battle_type", length = 20)
    @Builder.Default
    private String battleType = "MEETING";

    @Column(length = 50)
    @Builder.Default
    private String status = "PENDING"; // PENDING, APPROVED, REJECTED

    /**
     * Lúc nộp — điểm tính vào tuần / tháng của mốc này. Trống thì lấy lúc lưu;
     * Admin thêm tay báo cáo cũ thì là ngày giờ cuộc gặp Admin chọn.
     */
    @Column(name = "submitted_at", updatable = false)
    private ZonedDateTime submittedAt;

    @Column(name = "approved_at")
    private ZonedDateTime approvedAt;

    /** Lý do Admin từ chối — nhân sự xem trong Lịch sử trên app. Null khi không bị từ chối. */
    @Column(name = "reject_reason", length = 500)
    private String rejectReason;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "approved_by")
    private User approvedBy;

    @PrePersist
    public void prePersist() {
        if (this.status == null) this.status = "PENDING";
        if (this.submittedAt == null) this.submittedAt = ZonedDateTime.now();
    }
}
