package com.trilong.kpibackend.modules.feedback.service;

import com.trilong.kpibackend.core.utils.GioVN;
import com.trilong.kpibackend.modules.attendance.entity.CheckinLog;
import com.trilong.kpibackend.modules.attendance.repository.CheckinLogRepository;
import com.trilong.kpibackend.modules.battle.entity.FieldBattle;
import com.trilong.kpibackend.modules.battle.repository.FieldBattleRepository;
import com.trilong.kpibackend.modules.deal.entity.Deal;
import com.trilong.kpibackend.modules.deal.repository.DealRepository;
import com.trilong.kpibackend.modules.feedback.entity.Feedback;
import com.trilong.kpibackend.modules.post.entity.SocialPost;
import com.trilong.kpibackend.modules.post.repository.SocialPostRepository;
import com.trilong.kpibackend.modules.training.entity.OneOnOneTraining;
import com.trilong.kpibackend.modules.training.entity.TrainingSession;
import com.trilong.kpibackend.modules.training.repository.OneOnOneTrainingRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingAttendeeRepository;
import com.trilong.kpibackend.modules.training.repository.TrainingSessionRepository;
import com.trilong.kpibackend.modules.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;

/**
 * Bài cụ thể mà một khiếu nại nhắm tới: thực chiến, bài đăng, đào tạo 1-1, buổi
 * đào tạo (học nhóm, điểm danh QR), chốt căn hoặc một lượt chấm công.
 *
 * <p>Trước đây nhân viên khiếu nại bằng lời ("bài tiếp khách tối 13/11 bị từ
 * chối…"), Nhân sự phải mở trang Thực chiến, lọc theo người, theo ngày mới ra
 * đúng bài để duyệt lại. Giờ app gửi kèm loại + mã bài ngay từ hộp chi tiết bài
 * đó; trang Góp ý hiện luôn bài (ảnh, nội dung, lý do từ chối) cạnh lời khiếu nại,
 * bấm Duyệt lại là xong.
 */
@Component
@RequiredArgsConstructor
public class MucKhieuNai {

    public static final String THUC_CHIEN = "THUC_CHIEN";
    public static final String BAI_DANG = "BAI_DANG";
    public static final String DAO_TAO_1_1 = "DAO_TAO_1_1";
    /**
     * Buổi đào tạo nhóm. Khác các loại kia, buổi học không "thuộc" người khiếu
     * nại — thường họ khiếu nại vì KHÔNG có tên trong danh sách điểm danh — nên
     * ai cũng khiếu nại được; tóm tắt kèm {@code daDu} của chính người gửi.
     */
    public static final String DAO_TAO_NHOM = "DAO_TAO_NHOM";
    public static final String CHOT_CAN = "CHOT_CAN";
    public static final String CHAM_CONG = "CHAM_CONG";

    /** Tên cũ của DAO_TAO_1_1 (bản app build trước 16/12 chiều chưa phát hành, vẫn nhận cho chắc). */
    static final String DAO_TAO_CU = "DAO_TAO";

    static final Map<String, String> TEN_LOAI = Map.of(
            THUC_CHIEN, "Thực chiến",
            BAI_DANG, "Bài đăng",
            DAO_TAO_1_1, "Đào tạo 1-1",
            DAO_TAO_NHOM, "Đào tạo",
            CHOT_CAN, "Chốt căn",
            CHAM_CONG, "Chấm công");

    private static final DateTimeFormatter NGAY_GIO = DateTimeFormatter.ofPattern("dd/MM HH:mm");

    private final FieldBattleRepository thucChien;
    private final SocialPostRepository baiDang;
    private final OneOnOneTrainingRepository daoTao;
    private final TrainingSessionRepository buoiDaoTao;
    private final TrainingAttendeeRepository diemDanh;
    private final DealRepository chotCan;
    private final CheckinLogRepository chamCong;

    /** Loại bài viết hoa; trống thì null; không thuộc 5 loại thì báo lỗi. */
    public static String chuanLoai(Object v) {
        if (v == null || v.toString().isBlank()) return null;
        String loai = v.toString().trim().toUpperCase(Locale.ROOT);
        if (DAO_TAO_CU.equals(loai)) loai = DAO_TAO_1_1;
        if (!TEN_LOAI.containsKey(loai)) {
            throw new IllegalArgumentException("Loại bài khiếu nại không hợp lệ: " + v);
        }
        return loai;
    }

    /** Mã bài dạng số; trống thì null. */
    public static Long chuanMa(Object v) {
        if (v == null || v.toString().isBlank()) return null;
        try {
            return Long.valueOf(v.toString().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Mã bài khiếu nại không hợp lệ: " + v);
        }
    }

    /** "Khiếu nại Thực chiến 13/11 21:10" — tiêu đề mặc định khi app không ghi. */
    public static String tieuDeMacDinh(Map<String, Object> muc) {
        String ten = String.valueOf(muc.getOrDefault("tenLoai", "bài"));
        Object luc = muc.get("guiLuc");
        return luc instanceof ZonedDateTime t
                ? "Khiếu nại " + ten + " " + t.withZoneSameInstant(GioVN.VN).format(NGAY_GIO)
                : "Khiếu nại " + ten;
    }

    /** Bài này có cần là bài của chính người khiếu nại không (buổi đào tạo nhóm thì không). */
    public static boolean phaiLaCuaMinh(String loai) {
        return !DAO_TAO_NHOM.equals(loai);
    }

    /** Người này đã có tên trong danh sách điểm danh buổi đào tạo chưa. */
    @Transactional(readOnly = true)
    public boolean daDu(Long buoiId, Long nguoiId) {
        return buoiId != null && nguoiId != null && diemDanh.existsBySessionIdAndUserId(buoiId, nguoiId);
    }

    /** Tóm tắt một bài; null nếu không có bài đó. */
    @Transactional(readOnly = true)
    public Map<String, Object> tomTat(String loai, Long id) {
        if (loai == null || id == null) return null;
        return tomTatNhieu(Map.of(loai, Set.of(id))).get(khoa(loai, id));
    }

    /**
     * Tóm tắt các bài mà danh sách khiếu nại trỏ tới, mỗi loại một câu truy vấn
     * (trang Góp ý tải cả trăm khiếu nại một lúc). Khóa: {@code "LOAI:id"}.
     */
    @Transactional(readOnly = true)
    public Map<String, Map<String, Object>> tomTatCho(Collection<Feedback> ds) {
        Map<String, Set<Long>> can = new HashMap<>();
        for (Feedback f : ds) {
            if (f.getMucLoai() != null && f.getMucId() != null && TEN_LOAI.containsKey(f.getMucLoai())) {
                can.computeIfAbsent(f.getMucLoai(), k -> new HashSet<>()).add(f.getMucId());
            }
        }
        return can.isEmpty() ? Map.of() : tomTatNhieu(can);
    }

    public static String khoa(String loai, Long id) {
        return loai + ":" + id;
    }

    private Map<String, Map<String, Object>> tomTatNhieu(Map<String, Set<Long>> can) {
        Map<String, Map<String, Object>> kq = new HashMap<>();
        gom(kq, THUC_CHIEN, can.get(THUC_CHIEN), thucChien::findAllById, FieldBattle::getId, MucKhieuNai::cuaThucChien);
        gom(kq, BAI_DANG, can.get(BAI_DANG), baiDang::findAllById, SocialPost::getId, MucKhieuNai::cuaBaiDang);
        gom(kq, DAO_TAO_1_1, can.get(DAO_TAO_1_1), daoTao::findAllById, OneOnOneTraining::getId, MucKhieuNai::cuaDaoTao);
        gom(kq, DAO_TAO_NHOM, can.get(DAO_TAO_NHOM), buoiDaoTao::findAllById, TrainingSession::getId,
                MucKhieuNai::cuaBuoiDaoTao);
        gom(kq, CHOT_CAN, can.get(CHOT_CAN), chotCan::findAllById, Deal::getId, MucKhieuNai::cuaChotCan);
        gom(kq, CHAM_CONG, can.get(CHAM_CONG), chamCong::findAllById, CheckinLog::getId, MucKhieuNai::cuaChamCong);
        return kq;
    }

    private static <T> void gom(Map<String, Map<String, Object>> kq, String loai, Set<Long> ma,
                                Function<Iterable<Long>, List<T>> tim, Function<T, Long> layMa,
                                Function<T, Map<String, Object>> tomTat) {
        if (ma == null || ma.isEmpty()) return;
        for (T bai : tim.apply(ma)) {
            Map<String, Object> m = tomTat.apply(bai);
            m.put("loai", loai);
            m.put("tenLoai", TEN_LOAI.get(loai));
            kq.put(khoa(loai, layMa.apply(bai)), m);
        }
    }

    // ── Từng loại: chỉ đọc cột của chính bài, không chạm quan hệ khác ─────────

    static Map<String, Object> cuaThucChien(FieldBattle b) {
        Map<String, Object> m = dung(b.getId(), maNguoi(b.getUser()), b.getStatus(), b.getRejectReason(), b.getSubmittedAt(),
                b.getContent(), b.getPhotoUrl(), null,
                noi(nhan("Loại", tenLoaiThucChien(b.getBattleType())), nhan("Khách", b.getCustomerName()),
                        nhan("Dự án", b.getProject())));
        // Loại (MEETING / SUPPORT): trang Góp ý đổi loại ngay lúc duyệt lại khi nhân sự chọn nhầm
        m.put("loaiThucChien", "SUPPORT".equalsIgnoreCase(b.getBattleType()) ? "SUPPORT" : "MEETING");
        return m;
    }

    static Map<String, Object> cuaBaiDang(SocialPost p) {
        Map<String, Object> m = dung(p.getId(), maNguoi(p.getUser()), p.getStatus(), p.getRejectReason(), p.getSubmittedAt(),
                p.getCaption(), p.getScreenshotUrl(), p.getLink(),
                noi(nhan("Kênh", p.getPlatform()), nhan("Dạng", p.getContentType())));
        // Dạng bài (POST / VIDEO): trang Góp ý đổi dạng ngay lúc duyệt lại khi nhân sự chọn nhầm mục
        if (p.getContentType() != null) m.put("dang", p.getContentType());
        return m;
    }

    static Map<String, Object> cuaDaoTao(OneOnOneTraining t) {
        return dung(t.getId(), t.getUserId(), t.getStatus(), t.getRejectReason(), t.getSubmittedAt(),
                t.getContent(), t.getPhotoUrl(), null, null);
    }

    /** Buổi học nhóm: tên buổi, giờ học, người dạy. Trạng thái = trạng thái buổi; daDu gắn sau theo người gửi. */
    static Map<String, Object> cuaBuoiDaoTao(TrainingSession b) {
        return dung(b.getId(), null, b.getStatus(), null, b.getStartTime(),
                b.getTitle(), b.getPhotoUrl(), null,
                noi("PROJECT".equals(b.getTrainingType()) ? "Đào tạo dự án" : "Đào tạo kỹ năng",
                        nhan("Người dạy", b.getPresenter()), nhan("Địa điểm", b.getLocation())));
    }

    static Map<String, Object> cuaChotCan(Deal d) {
        return dung(d.getId(), maNguoi(d.getUser()), d.getStatus(), d.getRejectReason(), d.getSubmittedAt(),
                noi(d.getProjectName(), d.getUnit()), d.getContractPhotoUrl(), null,
                nhan("Khách", d.getCustomerName()));
    }

    static Map<String, Object> cuaChamCong(CheckinLog c) {
        Map<String, Object> m = dung(c.getId(), c.getUserId(), c.getStatus(), c.getRejectReason(), c.getCheckinTime(),
                c.getNote(), c.getPhotoUrl(), null,
                noi("CHECK_OUT".equals(c.getActionType()) ? "Check-out" : "Check-in",
                        "FIELD".equals(c.getCheckinType()) ? "ngoài văn phòng" : null,
                        c.getAddress()));
        if (c.getChiTinhCong() != null) {
            m.put("chiTinhCong", c.getChiTinhCong());
            if (c.getChiTinhCongLyDo() != null) m.put("chiTinhCongLyDo", c.getChiTinhCongLyDo());
        }
        return m;
    }

    private static Map<String, Object> dung(Long id, Long chuId, String trangThai, String lyDo, ZonedDateTime guiLuc,
                                            String noiDung, String anh, String link, String thongTin) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        if (chuId != null) m.put("chuId", chuId);
        m.put("trangThai", trangThai == null ? "PENDING" : trangThai);
        if (lyDo != null && !lyDo.isBlank()) m.put("lyDoTuChoi", lyDo);
        if (guiLuc != null) m.put("guiLuc", guiLuc);
        if (noiDung != null && !noiDung.isBlank()) m.put("noiDung", noiDung);
        if (anh != null && !anh.isBlank()) m.put("anh", anh);
        if (link != null && !link.isBlank()) m.put("link", link);
        if (thongTin != null && !thongTin.isBlank()) m.put("thongTin", thongTin);
        return m;
    }

    /** Mã người dùng của quan hệ lười — Hibernate trả mã mà không phải tải cả người. */
    private static Long maNguoi(User u) {
        return u == null ? null : u.getId();
    }

    private static String tenLoaiThucChien(String t) {
        if (t == null) return null;
        return switch (t) {
            case "MEETING" -> "Gặp khách";
            case "SUPPORT" -> "Hỗ trợ";
            default -> t;
        };
    }

    private static String nhan(String ten, String giaTri) {
        return giaTri == null || giaTri.isBlank() ? null : ten + ": " + giaTri.trim();
    }

    private static String noi(String... phan) {
        String s = String.join(" · ", Arrays.stream(phan).filter(p -> p != null && !p.isBlank()).toList());
        return s.isEmpty() ? null : s;
    }
}
