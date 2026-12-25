package com.trilong.kpibackend.modules.battle.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class SubmitFieldBattleDTO {

    private String customerName;

    private String customerPhone;

    private String project;

    /** MEETING = gặp khách (+10đ), SUPPORT = hỗ trợ khách (+5đ). Trống thì là MEETING. */
    private String battleType;

    @NotBlank(message = "Nội dung thực chiến không được để trống")
    private String content;

    private String photoUrl;

    private String location;

    private Double latitude;

    private Double longitude;

    /** Admin thêm tay trên web: nhân sự được chọn. App không gửi trường này. */
    private Long userId;

    /**
     * Admin thêm tay trên web: ngày giờ cuộc gặp, giờ Việt Nam (yyyy-MM-ddTHH:mm).
     * Người khác gửi thì bỏ qua — nhân sự không tự lùi ngày báo cáo được.
     *
     * <p>Không đặt tên {@code submittedAt}: form Sửa gửi lại cả bản ghi, trong đó
     * submittedAt có múi giờ, đọc vào LocalDateTime là lỗi cả lượt sửa.
     */
    private java.time.LocalDateTime thoiGianGap;
}
