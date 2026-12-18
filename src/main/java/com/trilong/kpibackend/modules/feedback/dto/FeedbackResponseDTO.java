package com.trilong.kpibackend.modules.feedback.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackResponseDTO {
    private Long id;
    private Long senderId;
    private String senderFullName; // Ẩn nếu isAnonymous = true
    private String targetType;
    private Long targetId;
    private String content;
    private String status;
    private boolean isAnonymous;
    /** Có độ lệch múi giờ (xem GioVN.coMuiGio) — app và web đọc đúng giờ VN. */
    private OffsetDateTime createdAt;
    private String title;
    private String category;
    private Integer rating;
    private String adminReply;
    /** Ảnh Admin gửi kèm lời trả lời. Không có ảnh thì rỗng. */
    @Builder.Default
    private List<String> replyImageUrls = List.of();
    private ZonedDateTime resolvedAt;
    private Long resolvedById;
    private String resolvedByFullName;
    /** Link Cloudinary của ảnh đính kèm. Không có ảnh thì rỗng. */
    @Builder.Default
    private List<String> imageUrls = List.of();

    /** Bài mà khiếu nại nhắm tới (THUC_CHIEN, BAI_DANG, DAO_TAO, CHOT_CAN, CHAM_CONG). */
    private String mucLoai;
    private Long mucId;

    /**
     * Tóm tắt bài đó lúc này: tenLoai, trangThai, lyDoTuChoi, guiLuc, noiDung,
     * anh, link, thongTin (chấm công thêm chiTinhCong). Null nếu không gắn bài
     * hoặc bài đã bị xóa.
     */
    private Map<String, Object> muc;
}
