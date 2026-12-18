package com.trilong.kpibackend.modules.feedback.service;

import com.trilong.kpibackend.core.service.CloudinaryService;
import com.trilong.kpibackend.modules.feedback.dto.FeedbackResponseDTO;
import com.trilong.kpibackend.modules.feedback.entity.Feedback;
import com.trilong.kpibackend.modules.feedback.repository.FeedbackRepository;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
public class FeedbackService {

    /** Số ảnh đính kèm tối đa cho một góp ý. */
    public static final int TOI_DA_ANH = 5;

    private static final String KHONG_TIM_THAY = "Không tìm thấy góp ý có mã ";

    private final FeedbackRepository feedbackRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final CloudinaryService cloudinary;
    private final MucKhieuNai mucKhieuNai;

    /** Nhóm góp ý của khiếu nại gắn bài khi app không ghi nhóm. */
    static final String NHOM_KHIEU_NAI = "Khiếu nại điểm KPI";

    /** Góp ý không kèm ảnh (app cũ gửi JSON). */
    @Transactional
    public FeedbackResponseDTO createAndBroadcastFeedback(Long senderId, Map<String, Object> request) {
        return luuVaPhat(senderId, request, List.of(), kiemTraMuc(senderId, request));
    }

    /**
     * Góp ý kèm ảnh chụp màn hình, gửi một lượt cùng nội dung.
     *
     * <p>Ảnh lên Cloudinary như ảnh chấm công, thực chiến; DB chỉ giữ link. Ảnh
     * mang tên ngẫu nhiên nên góp ý ẩn danh không lộ người gửi qua link ảnh.
     * Lưu góp ý hỏng thì xóa những ảnh vừa đưa lên, không để ảnh mồ côi.
     */
    public FeedbackResponseDTO createWithImages(Long senderId, Map<String, Object> request,
                                                List<MultipartFile> anh) throws java.io.IOException {
        List<MultipartFile> coNoiDung = anh == null ? List.of()
                : anh.stream().filter(f -> f != null && !f.isEmpty()).toList();
        if (coNoiDung.size() > TOI_DA_ANH) {
            throw new IllegalArgumentException("Tối đa " + TOI_DA_ANH + " ảnh cho một góp ý.");
        }

        // Bài khiếu nại sai / không phải của mình thì báo ngay, chưa đưa ảnh nào lên
        Map<String, Object> muc = kiemTraMuc(senderId, request);

        List<String> link = new ArrayList<>();
        try {
            for (MultipartFile f : coNoiDung) {
                link.add(cloudinary.uploadImage(f));
            }
            return luuVaPhat(senderId, request, link, muc);
        } catch (RuntimeException | java.io.IOException e) {
            xoaAnh(link);
            throw e;
        }
    }

    /** Xóa ảnh (R2 hay Cloudinary) theo link; lỗi thì bỏ qua (CloudinaryService tự ghi log). */
    private void xoaAnh(List<String> link) {
        for (String url : link) {
            cloudinary.xoaTheoUrl(url);
        }
    }

    /**
     * Khiếu nại gửi từ hộp chi tiết một bài: kiểm tra bài có thật và đúng là bài
     * của người gửi. Trả tóm tắt bài, hoặc null nếu là góp ý chung không gắn bài.
     */
    Map<String, Object> kiemTraMuc(Long senderId, Map<String, Object> request) {
        String loai = MucKhieuNai.chuanLoai(request.get("mucLoai"));
        Long ma = MucKhieuNai.chuanMa(request.get("mucId"));
        if (loai == null && ma == null) return null;
        if (loai == null || ma == null) {
            throw new IllegalArgumentException("Khiếu nại gắn bài phải có cả loại bài và mã bài.");
        }
        Map<String, Object> muc = mucKhieuNai.tomTat(loai, ma);
        if (muc == null || (MucKhieuNai.phaiLaCuaMinh(loai) && !Objects.equals(muc.get("chuId"), senderId))) {
            throw new IllegalArgumentException("Không tìm thấy bài này trong lịch sử của bạn. Tải lại lịch sử rồi thử lại.");
        }
        return muc;
    }

    private FeedbackResponseDTO luuVaPhat(Long senderId, Map<String, Object> request, List<String> linkAnh,
                                          Map<String, Object> muc) {
        String title = (String) request.get("title");
        String category = (String) request.get("category");
        Integer rating = request.get("rating") != null ? Integer.valueOf(request.get("rating").toString()) : 5;

        if (muc != null && (category == null || category.isBlank())) {
            category = NHOM_KHIEU_NAI;
        }
        if (title == null || title.trim().isEmpty()) {
            title = muc != null ? MucKhieuNai.tieuDeMacDinh(muc)
                    : category != null ? category : "Góp ý từ nhân viên";
        }

        // Nhận cả "content" lẫn "message"
        String content = (String) request.get("content");
        if (content == null) {
            content = (String) request.get("message");
        }
        if ((content == null || content.isBlank()) && !linkAnh.isEmpty()) {
            content = "(Xem ảnh đính kèm)";
        }

        String fbTargetType = (String) request.get("targetType");
        if (fbTargetType == null || fbTargetType.trim().isEmpty()) {
            fbTargetType = "COMPANY";
        }

        Feedback feedback = Feedback.builder()
                .senderId(senderId)
                .targetType(fbTargetType)
                .targetId(request.get("targetId") != null ? Long.valueOf(request.get("targetId").toString()) : null)
                .content(content)
                .status("UNREAD")
                // Khiếu nại một bài thì Nhân sự phải biết bài của ai — không ẩn danh
                .isAnonymous(muc == null && laDung(request.get("isAnonymous")))
                .title(title)
                .category(category)
                .rating(rating)
                .imageUrls(ghepLink(linkAnh))
                .mucLoai(muc == null ? null : (String) muc.get("loai"))
                .mucId(muc == null ? null : (Long) muc.get("id"))
                .build();

        Feedback savedFeedback = feedbackRepository.saveAndFlush(feedback);
        try { messagingTemplate.convertAndSend("/topic/admin/requests", (Object) Map.of("type", "FEEDBACK", "message", "Co y kien/gop y moi tu nhan su!")); } catch (Exception e) {}
        FeedbackResponseDTO responseDTO = mapToDTO(savedFeedback, muc);

        // Phát thời gian thực cho màn hình quản lý góp ý
        Map<String, Object> payload = Map.of(
                "id", responseDTO.getId(),
                "title", responseDTO.getTitle() != null ? responseDTO.getTitle() : "",
                "category", responseDTO.getCategory() != null ? responseDTO.getCategory() : "",
                "rating", responseDTO.getRating(),
                "content", responseDTO.getContent(),
                "targetType", responseDTO.getTargetType(),
                "status", responseDTO.getStatus(),
                "createdAt", responseDTO.getCreatedAt() != null ? responseDTO.getCreatedAt().toString() : ""
        );

        String targetType = savedFeedback.getTargetType();
        if ("HR".equals(targetType) || "COMPANY".equals(targetType)) {
            messagingTemplate.convertAndSend("/topic/feedbacks/hr", (Object) payload);
        } else if ("MANAGER".equals(targetType)) {
            Long managerId = savedFeedback.getTargetId();
            messagingTemplate.convertAndSend("/topic/feedbacks/manager/" + managerId, (Object) payload);
        }

        return responseDTO;
    }

    @Transactional(readOnly = true)
    public List<FeedbackResponseDTO> getAllFeedbacks() {
        return kemBai(feedbackRepository.findAll());
    }

    /** Đổi sang DTO kèm tóm tắt bài được khiếu nại — mỗi loại bài một câu truy vấn. */
    private List<FeedbackResponseDTO> kemBai(List<Feedback> list) {
        Map<String, Map<String, Object>> bai = mucKhieuNai == null ? Map.of() : mucKhieuNai.tomTatCho(list);
        return list.stream()
                .map(f -> mapToDTO(f, f.getMucLoai() == null ? null
                        : bai.get(MucKhieuNai.khoa(f.getMucLoai(), f.getMucId()))))
                .toList();
    }

    @Transactional
    public FeedbackResponseDTO replyFeedback(Long feedbackId, Long adminId, String replyText) {
        return ghiTraLoi(feedbackId, adminId, replyText, List.of());
    }

    /**
     * Trả lời kèm ảnh (ảnh chụp bảng điểm, màn hình…). Ảnh lên kho ảnh như ảnh
     * góp ý; có ảnh thì lời trả lời được để trống. Lưu hỏng thì xóa những ảnh
     * vừa đưa lên, không để ảnh mồ côi.
     */
    public FeedbackResponseDTO replyWithImages(Long feedbackId, Long adminId, String replyText,
                                               List<MultipartFile> anh) throws java.io.IOException {
        List<MultipartFile> coNoiDung = anh == null ? List.of()
                : anh.stream().filter(f -> f != null && !f.isEmpty()).toList();
        if (coNoiDung.size() > TOI_DA_ANH) {
            throw new IllegalArgumentException("Tối đa " + TOI_DA_ANH + " ảnh cho một lời trả lời.");
        }
        String loi = replyText == null ? "" : replyText.trim();
        if (loi.isEmpty() && coNoiDung.isEmpty()) {
            throw new IllegalArgumentException("Nội dung phản hồi không được để trống.");
        }
        if (loi.isEmpty()) loi = "(Xem ảnh đính kèm)";
        // Góp ý không còn thì báo ngay, chưa đưa ảnh nào lên
        if (!feedbackRepository.existsById(feedbackId)) {
            throw new IllegalArgumentException(KHONG_TIM_THAY + feedbackId);
        }

        List<String> link = new ArrayList<>();
        try {
            for (MultipartFile f : coNoiDung) {
                link.add(cloudinary.uploadImage(f));
            }
            return ghiTraLoi(feedbackId, adminId, loi, link);
        } catch (RuntimeException | java.io.IOException e) {
            xoaAnh(link);
            throw e;
        }
    }

    private FeedbackResponseDTO ghiTraLoi(Long feedbackId, Long adminId, String replyText, List<String> linkAnh) {
        Feedback feedback = feedbackRepository.findById(feedbackId)
                .orElseThrow(() -> new IllegalArgumentException(KHONG_TIM_THAY + feedbackId));

        User admin = userRepository.findById(adminId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài khoản quản trị"));

        // Trả lời lại kèm ảnh mới thì ảnh của lời trả lời cũ bỏ đi; trả lời chỉ chữ thì giữ ảnh cũ
        List<String> anhCu = linkAnh.isEmpty() ? List.of() : tachLink(feedback.getReplyImageUrls());
        if (!linkAnh.isEmpty()) feedback.setReplyImageUrls(ghepLink(linkAnh));
        feedback.setAdminReply(replyText);
        feedback.setStatus("RESOLVED");
        feedback.setResolvedBy(admin);
        feedback.setResolvedAt(ZonedDateTime.now());

        Feedback savedFeedback = feedbackRepository.save(feedback);
        xoaAnh(anhCu.stream().filter(u -> !linkAnh.contains(u)).toList());
        try { messagingTemplate.convertAndSend("/topic/admin/requests", (Object) Map.of("type", "FEEDBACK", "message", "Co y kien/gop y moi tu nhan su!")); } catch (Exception e) {}
        FeedbackResponseDTO responseDTO = mapToDTO(savedFeedback);

        // Báo cho người gửi biết góp ý đã được trả lời
        if (feedback.getSenderId() != null) {
            try {
                messagingTemplate.convertAndSend("/topic/feedbacks/user/" + feedback.getSenderId(), (Object) Map.of(
                        "id", responseDTO.getId(),
                        "status", responseDTO.getStatus(),
                        "adminReply", responseDTO.getAdminReply(),
                        "replyImageUrls", responseDTO.getReplyImageUrls(),
                        "resolvedAt", responseDTO.getResolvedAt().toString()
                ));
            } catch (Exception e) {
                log.warn("[Góp ý] Không báo được cho người gửi #{}: {}", feedbackId, e.getMessage());
            }
        }

        return responseDTO;
    }

    public FeedbackResponseDTO mapToDTO(Feedback f) {
        Map<String, Object> muc = f.getMucLoai() == null || mucKhieuNai == null ? null
                : mucKhieuNai.tomTat(f.getMucLoai(), f.getMucId());
        return mapToDTO(f, muc);
    }

    private FeedbackResponseDTO mapToDTO(Feedback f, Map<String, Object> muc) {
        if (muc != null && MucKhieuNai.DAO_TAO_NHOM.equals(muc.get("loai"))) {
            // Buổi học nhóm: người gửi đã có tên điểm danh chưa (Nhân sự bấm "Ghi nhận đã dự" thì có)
            muc = new java.util.LinkedHashMap<>(muc);
            muc.put("daDu", mucKhieuNai.daDu(f.getMucId(), f.getSenderId()));
        }
        String senderName = null;
        if (!f.isAnonymous() && f.getSenderId() != null) {
            senderName = userRepository.findById(f.getSenderId())
                    .map(User::getFullName)
                    .orElse("Nhân viên ẩn danh");
        }

        return FeedbackResponseDTO.builder()
                .id(f.getId())
                .senderId(f.isAnonymous() ? null : f.getSenderId())
                .senderFullName(senderName)
                .targetType(f.getTargetType())
                .targetId(f.getTargetId())
                .content(f.getContent())
                .status(f.getStatus())
                .isAnonymous(f.isAnonymous())
                .createdAt(com.trilong.kpibackend.core.utils.GioVN.coMuiGio(f.getCreatedAt()))
                .title(f.getTitle())
                .category(f.getCategory())
                .rating(f.getRating())
                .adminReply(f.getAdminReply())
                .replyImageUrls(tachLink(f.getReplyImageUrls()))
                .resolvedAt(f.getResolvedAt())
                .resolvedById(f.getResolvedBy() != null ? f.getResolvedBy().getId() : null)
                .resolvedByFullName(f.getResolvedBy() != null ? f.getResolvedBy().getFullName() : null)
                .imageUrls(tachLink(f.getImageUrls()))
                .mucLoai(f.getMucLoai())
                .mucId(f.getMucId())
                .muc(muc)
                .build();
    }

    /** Góp ý của chính người đang đăng nhập. */
    @Transactional(readOnly = true)
    public List<FeedbackResponseDTO> getFeedbacksBySender(Long senderId) {
        return kemBai(feedbackRepository.findBySenderIdOrderByCreatedAtDesc(senderId));
    }

    @Transactional(readOnly = true)
    public FeedbackResponseDTO getFeedbackById(Long id) {
        Feedback feedback = feedbackRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(KHONG_TIM_THAY + id));
        return mapToDTO(feedback);
    }

    /** Đổi trạng thái góp ý (Admin/HR). */
    @Transactional
    public FeedbackResponseDTO updateStatus(Long id, String status) {
        Feedback feedback = feedbackRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(KHONG_TIM_THAY + id));
        feedback.setStatus(status);
        Feedback saved = feedbackRepository.save(feedback);
        try { messagingTemplate.convertAndSend("/topic/admin/requests", (Object) Map.of("type", "FEEDBACK", "message", "Co y kien/gop y moi tu nhan su!")); } catch (Exception e) {}
        return mapToDTO(saved);
    }

    /** Xóa góp ý (Admin/HR), ảnh đính kèm trên Cloudinary xóa theo sau khi DB đã xóa xong. */
    @Transactional
    public void deleteFeedback(Long id) {
        Feedback feedback = feedbackRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(KHONG_TIM_THAY + id));
        List<String> anh = new ArrayList<>(tachLink(feedback.getImageUrls()));
        anh.addAll(tachLink(feedback.getReplyImageUrls()));
        feedbackRepository.delete(feedback);

        if (anh.isEmpty()) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { xoaAnh(anh); }
            });
        } else {
            xoaAnh(anh);
        }
    }

    // ── Phần thuần ───────────────────────────────────────────────────────────

    static List<String> tachLink(String s) {
        if (s == null || s.isBlank()) return List.of();
        return Arrays.stream(s.split(",")).map(String::trim).filter(k -> !k.isEmpty()).toList();
    }

    static String ghepLink(List<String> link) {
        return link == null || link.isEmpty() ? null : String.join(",", link);
    }

    /** Form multipart gửi "true"/"false" dạng chữ, JSON gửi boolean. */
    static boolean laDung(Object v) {
        if (v instanceof Boolean b) return b;
        return v != null && "true".equalsIgnoreCase(v.toString().trim());
    }
}
