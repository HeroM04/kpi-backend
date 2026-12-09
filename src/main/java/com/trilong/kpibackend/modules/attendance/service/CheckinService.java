package com.trilong.kpibackend.modules.attendance.service;

import com.trilong.kpibackend.core.utils.HaversineUtils;
import com.trilong.kpibackend.modules.attendance.dto.CheckinRequestDTO;
import com.trilong.kpibackend.modules.attendance.entity.CheckinLog;
import com.trilong.kpibackend.modules.attendance.repository.CheckinLogRepository;
import com.trilong.kpibackend.modules.kpi.repository.KpiLedgerEntryRepository;
import com.trilong.kpibackend.modules.kpi.service.KpiCalculationService;
import com.trilong.kpibackend.modules.user.entity.Department;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.trilong.kpibackend.core.service.FaceRecognitionService;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * CheckinService — Xử lý toàn bộ logic chấm công.
 *
 * <h3>Luồng nghiệp vụ:</h3>
 * <p><b>Luồng 1 — Tại văn phòng (GPS ≤ 50m):</b>
 * <ul>
 *   <li>Status: {@code APPROVED} ngay lập tức</li>
 *   <li>Loại: {@code OFFICE}</li>
 *   <li>KPI: Tự động cộng điểm attendance</li>
 *   <li>Mốc giờ quan trọng: 08:30 (đúng giờ) | 17:30 (tan làm)</li>
 * </ul>
 *
 * <p><b>Luồng 2 — Ngoại tuyến/Thị trường (GPS > 50m):</b>
 * <ul>
 *   <li>Status: {@code PENDING} — chờ Admin/Trưởng phòng duyệt</li>
 *   <li>Loại: {@code FIELD}</li>
 *   <li>Bắt buộc: {@code note} phải có nội dung lý do</li>
 *   <li>KPI: Chỉ cộng điểm SAU KHI được duyệt</li>
 * </ul>
 *
 * <h3>Bảo mật client-side (thực hiện trên Mobile App — không xử lý ở đây):</h3>
 * <ul>
 *   <li>Anti-mock location: Block nếu isMockLocation = true</li>
 *   <li>Camera-only: Không cho chọn ảnh từ gallery</li>
 *   <li>ML Kit face detection: Phải có ≥ 1 khuôn mặt trong ảnh</li>
 *   <li>Watermark: Vẽ timestamp + địa chỉ lên ảnh trước khi upload</li>
 * </ul>
 */
@Service
@Slf4j
public class CheckinService {

    // ── Ngưỡng khoảng cách (mét) ─────────────────────────────────────────────
    /** Bán kính mặc định khi phòng ban chưa cấu hình: trong vòng 2000m → APPROVED tự động */
    private static final double OFFICE_RADIUS_METERS = 2000.0;

    // ── Tọa độ văn phòng mặc định (fallback khi phòng ban chưa set) ──────────
    private static final double DEFAULT_OFFICE_LAT = 20.999042; // Hà Nội
    private static final double DEFAULT_OFFICE_LNG = 105.806702;

    /**
     * Cấu hình văn phòng áp dụng cho một nhân viên (tọa độ + bán kính cho phép).
     * Đọc từ phòng ban của nhân viên trong DB, để đổi địa điểm văn phòng chỉ cần
     * sửa trên Web Admin, KHÔNG phải sửa code và build lại app.
     */
    private record OfficeConfig(double lat, double lng, double radiusMeters, String source) {}

    /**
     * Lấy cấu hình văn phòng cho nhân viên.
     * Ưu tiên tọa độ/bán kính của phòng ban; thiếu thì dùng giá trị mặc định.
     */
    private OfficeConfig resolveOfficeConfig(User user) {
        Department dept = (user != null) ? user.getDepartment() : null;

        if (dept != null && dept.getOfficeLat() != null && dept.getOfficeLng() != null) {
            double radius = (dept.getAllowedRadius() != null && dept.getAllowedRadius() > 0)
                    ? dept.getAllowedRadius().doubleValue()
                    : OFFICE_RADIUS_METERS;
            return new OfficeConfig(dept.getOfficeLat(), dept.getOfficeLng(), radius,
                    "phòng ban '" + dept.getName() + "'");
        }

        return new OfficeConfig(DEFAULT_OFFICE_LAT, DEFAULT_OFFICE_LNG, OFFICE_RADIUS_METERS,
                "mặc định (phòng ban chưa cấu hình tọa độ)");
    }

    // ── Mốc giờ chấm công (theo quy định công ty) ───────────────────────────
    //
    // Một ngày có HAI khung chấm công vào: ca sáng và ca chiều. Nhân sự chỉ được
    // tính điểm chuyên cần MỘT LẦN mỗi ngày — lần chấm công vào đầu tiên quyết
    // định điểm, các lần sau chỉ ghi nhận giờ chứ không cộng thêm.

    /** Điểm danh từ 08:30; đến HẾT phút 08:45 (08:45:59) vẫn tính ĐÚNG GIỜ, 08:46 mới muộn. */
    private static final LocalTime ON_TIME_LIMIT = LocalTime.of(8, 45);
    /**
     * Mốc châm chước riêng: một số nhân sự được Admin cho phép đến 09:00 mới
     * tính đi muộn (nhà xa, ca đặc thù). Bật/tắt từng người trên Web Admin.
     */
    private static final LocalTime ON_TIME_LIMIT_EXTENDED = LocalTime.of(9, 0);
    /** Ranh giới giữa ca sáng và ca chiều. */
    private static final LocalTime NOON = LocalTime.of(12, 0);
    /** Ca chiều: chấm công đến 13:45 vẫn tính ĐÚNG GIỜ. */
    private static final LocalTime AFTERNOON_ON_TIME_LIMIT = LocalTime.of(13, 45);
    /** Kết thúc giờ làm. */
    private static final LocalTime CUTOFF_CHECKOUT = LocalTime.of(17, 30);

    // ── Điểm KPI chuyên cần ─────────────────────────────────────────────────
    /** Đi làm đúng giờ — ca sáng đến 08:45 (hoặc 09:00), ca chiều 12:00–13:45 */
    private static final int KPI_ON_TIME = 5;
    /** Đi làm muộn so với khung của ca */
    private static final int KPI_LATE = -5;

    // ── Tăng ca (thuộc nhóm Thực chiến) ─────────────────────────────────────
    /** Mốc giờ về tối thiểu để được tính một khung tăng ca. */
    private static final LocalTime OVERTIME_LIMIT = LocalTime.of(20, 0);
    /** Điểm cho mỗi khung tăng ca. */
    private static final int KPI_OVERTIME = 5;

    // ── Zone ─────────────────────────────────────────────────────────────────
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired
    private CheckinLogRepository checkinLogRepository;

    @Autowired
    private UserRepository userRepository;

    /** Dùng cho truy vấn gộp theo ngày công — JPQL không diễn đạt được GROUP BY này. */
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    @Autowired
    private KpiCalculationService kpiCalculationService;

    @Autowired
    private org.springframework.messaging.simp.SimpMessagingTemplate messagingTemplate;

    @Autowired
    private FaceRecognitionService faceRecognitionService;

    @Autowired
    private TangCaService tangCaService;

    @Autowired
    private com.trilong.kpibackend.modules.attendance.repository.LeaveRequestRepository leaveRequestRepository;

    @Autowired
    private KpiLedgerEntryRepository ledgerRepository;

    /**
     * Cùng người, cùng loại (vào / ra) gửi lại trong khoảng này thì coi là gửi
     * lặp: bấm Xác nhận nhiều lần, hoặc app hết thời gian chờ khi mạng yếu nên
     * người dùng bấm lại trong khi lượt trước đã lưu.
     */
    private static final java.time.Duration CUA_SO_GUI_LAP = java.time.Duration.ofMinutes(2);

    @Value("${app.rekognition.enabled:false}")
    private boolean isRekognitionEnabled;

    // ─────────────────────────────────────────────────────────────────────────
    // PUBLIC API
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Xử lý yêu cầu chấm công — entry point chính.
     *
     * <p>Hàm này tự quyết định luồng dựa trên khoảng cách GPS:
     * <ul>
     *   <li>≤ 50m → gọi {@link #processOfficeCheckin(Long, CheckinRequestDTO, double, GioBam)}</li>
     *   <li>> 50m → gọi {@link #processFieldCheckin(Long, CheckinRequestDTO, double, GioBam)}</li>
     * </ul>
     *
     * @return {@link CheckinLog} đã lưu vào DB
     * @throws IllegalArgumentException nếu FIELD checkin thiếu note
     */
    @Transactional
    public CheckinLog submitCheckin(Long userId, CheckinRequestDTO request) {
        // Khóa người gửi tới hết giao dịch: các lượt gửi dồn dập xếp hàng, lượt
        // sau thấy lượt trước đã lưu. Không khóa thì hai lượt tới cùng giây đều
        // không thấy nhau và cùng được lưu.
        User user = userRepository.khoaTheoId(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy nhân viên"));

        String actionType = resolveActionType(request.getActionType());

        // Lần bấm này app đã gửi tới nơi rồi (mất phản hồi nên gửi lại) → trả lượt cũ
        String maLuot = request.getMaLuot() == null || request.getMaLuot().isBlank()
                ? null : request.getMaLuot().trim();
        if (maLuot != null) {
            var daNhan = checkinLogRepository.findFirstByUserIdAndMaLuot(userId, maLuot);
            if (daNhan.isPresent()) {
                log.info("[Checkin] Lần bấm {} của userId={} đã nhận ở lượt #{} — trả lại lượt cũ", maLuot, userId, daNhan.get().getId());
                return daNhan.get();
            }
        }

        ZonedDateTime bayGio = ZonedDateTime.now(VN_ZONE);
        GioBam gioBam = guiMuonQuaNgay(xetGioBam(bayGio, request.getLucBam(), request.getDaChoGiay()), bayGio);

        CheckinLog vuaGui = timLuotVuaGui(userId, actionType, gioBam.gio());
        if (vuaGui != null) {
            // Trả lại đúng lượt đã có (app vẫn báo thành công), không tạo lượt trùng
            log.info("[Checkin] Bỏ lượt gửi lặp {} của userId={} — trùng lượt #{}", actionType, userId, vuaGui.getId());
            return vuaGui;
        }
        // Xác thực khuôn mặt bằng AWS Rekognition (nếu được bật trong properties và không phải CHECK_OUT)
        if (isRekognitionEnabled && !"CHECK_OUT".equals(actionType)) {
            if (user.getAvatarUrl() == null || user.getAvatarUrl().isEmpty()) {
                throw new IllegalArgumentException("Bạn chưa cập nhật ảnh đại diện (Avatar). Vui lòng cập nhật để sử dụng tính năng nhận diện khuôn mặt!");
            }
            log.info("[Checkin] Đang gọi AWS Rekognition để xác thực khuôn mặt user {}...", userId);
            var ketQua = faceRecognitionService.soKhuonMat(user.getAvatarUrl(), request.getPhotoUrl());
            if (ketQua == FaceRecognitionService.KetQuaSoMat.KHONG_KHOP) {
                throw new IllegalArgumentException("Xác thực khuôn mặt thất bại! Người trong ảnh không khớp với ảnh đại diện của bạn.");
            }
            if (ketQua == FaceRecognitionService.KetQuaSoMat.KHONG_SO_DUOC) {
                // 30/11/2026: tài khoản AWS bị khóa, máy chủ từ chối mọi lượt chấm công
                // vào. Dịch vụ so mặt hỏng không phải lỗi của nhân sự — cho qua như khi
                // tắt so mặt (app vẫn bắt ảnh có mặt người, Admin vẫn xem được ảnh).
                log.error("[Checkin] Không so được khuôn mặt user {} (dịch vụ nhận diện lỗi) — vẫn ghi nhận chấm công", userId);
            } else {
                log.info("[Checkin] Xác thực khuôn mặt thành công cho user {}!", userId);
            }
        }

        // Tọa độ + bán kính lấy theo phòng ban của nhân viên (sửa được trên Web Admin)
        OfficeConfig office = resolveOfficeConfig(user);

        double distance = HaversineUtils.calculateDistanceInMeters(
                request.getLatitude(), request.getLongitude(), office.lat(), office.lng()
        );

        log.info("[Checkin] userId={}, distance={}m, lat={}, lng={} | văn phòng: {} ({}, {}) bán kính {}m",
                userId, String.format("%.1f", distance), request.getLatitude(), request.getLongitude(),
                office.source(), office.lat(), office.lng(), String.format("%.0f", office.radiusMeters()));

        if (gioBam.guiChamGiay() != null) {
            log.info("[Checkin] userId={} gửi chậm {} giây do mạng — tính theo giờ bấm {}{}",
                    userId, gioBam.guiChamGiay(), gio(gioBam.gio()), gioBam.canDuyet() ? " (cần duyệt)" : "");
        }

        CheckinLog luu = distance <= office.radiusMeters()
                ? processOfficeCheckin(userId, request, distance, gioBam)
                : processFieldCheckin(userId, request, distance, gioBam);
        return luu;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // GỬI CHẬM DO MẠNG — tính theo giờ BẤM, không theo giờ máy chủ nhận được
    // ─────────────────────────────────────────────────────────────────────────

    /** Gửi chậm tới mức này (30 phút) vẫn tự nhận như bình thường; quá thì chờ duyệt. */
    static final int GUI_CHAM_TU_NHAN_GIAY = 30 * 60;

    /** Dưới mức này coi như gửi ngay (thời gian tải ảnh lên) — không gắn nhãn gửi chậm. */
    static final int GUI_CHAM_GHI_NHAN_GIAY = 60;

    /**
     * Giờ chấm công của một lượt và có phải chờ duyệt vì gửi chậm không.
     *
     * @param guiChamGiay null khi gửi ngay (dưới 1 phút) hoặc app cũ
     * @param lyDo        câu ghi vào lượt chấm công khi phải chờ duyệt
     */
    record GioBam(ZonedDateTime gio, Integer guiChamGiay, boolean canDuyet, String lyDo) {}

    /**
     * Sát giờ chấm công mà mạng kẹt: bấm lúc 08:44, 08:47 mới gửi được. Tính theo
     * lúc nhận thì thành đi muộn dù người ta có mặt đúng giờ.
     *
     * <ul>
     *   <li>App gửi kèm {@code daChoGiay} — đo bằng đồng hồ tính từ lúc bật máy,
     *       không chỉnh được — thì giờ bấm = giờ MÁY CHỦ trừ đi số đó; đồng hồ
     *       điện thoại sai hay bị chỉnh cũng không ảnh hưởng. Chậm tới 30 phút tự
     *       nhận như thường, quá 30 phút thì chờ duyệt.</li>
     *   <li>Không đo được (máy khởi động lại giữa chừng) mà {@code lucBam} cách giờ
     *       máy chủ hơn 2 phút → lấy giờ điện thoại, nhưng phải chờ duyệt.</li>
     *   <li>App cũ / gửi ngay → giờ máy chủ như trước.</li>
     * </ul>
     */
    static GioBam xetGioBam(ZonedDateTime bayGio, ZonedDateTime lucBam, Long daChoGiay) {
        ZonedDateTime nay = bayGio.withZoneSameInstant(VN_ZONE);
        // Không giới hạn trên: lượt bấm từ hôm trước ra giờ của hôm trước, và nơi
        // gọi từ chối vì khác ngày — không được rơi về "giờ máy chủ" thành lượt hôm nay
        if (daChoGiay != null && daChoGiay >= 0) {
            ZonedDateTime gio = nay.minusSeconds(daChoGiay);
            if (daChoGiay < GUI_CHAM_GHI_NHAN_GIAY) return new GioBam(gio, null, false, null);
            boolean qua = daChoGiay > GUI_CHAM_TU_NHAN_GIAY;
            return new GioBam(gio, (int) Math.min(daChoGiay, Integer.MAX_VALUE), qua,
                    qua ? "Gửi chậm " + phut(daChoGiay) + " do mạng (bấm lúc " + gio(gio)
                            + ") — quá 30 phút nên cần duyệt" : null);
        }
        if (lucBam != null) {
            long tre = java.time.Duration.between(lucBam, nay).getSeconds();
            if (tre > 120) {
                ZonedDateTime gio = lucBam.withZoneSameInstant(VN_ZONE);
                return new GioBam(gio, (int) Math.min(tre, Integer.MAX_VALUE), true,
                        "Gửi chậm " + phut(tre) + " do mạng (bấm lúc " + gio(gio)
                                + " theo đồng hồ điện thoại, máy đã khởi động lại) — cần duyệt");
            }
        }
        return new GioBam(nay, null, false, null);
    }

    /** Lượt bấm từ hôm trước gửi tới muộn nhất trong chừng này ngày thì nhận, chờ duyệt. */
    static final int GUI_MUON_TOI_DA_NGAY = 7;

    /**
     * Lượt bấm của NGÀY TRƯỚC mới gửi tới được (app giữ lại vì mất mạng, người
     * dùng tắt app, sáng hôm sau mở app mới gửi lại).
     *
     * <p>Trước 09/12/2026 máy chủ từ chối hẳn: app đã báo nhân sự "không cần chụp
     * lại", sáng hôm sau lại báo "không được nhận" — lượt chấm công mất trắng,
     * phải đi báo Admin thêm tay. Nay nhận với trạng thái <b>chờ duyệt</b>, giữ
     * đúng giờ bấm, ảnh, vị trí; Admin bấm duyệt là điểm tính như lượt bình
     * thường (và gỡ vắng không phép nếu ngày đó đã bị chốt — xem
     * {@link #goVangKhongPhep}). Quá {@link #GUI_MUON_TOI_DA_NGAY} ngày thì vẫn từ chối.
     */
    static GioBam guiMuonQuaNgay(GioBam gb, ZonedDateTime bayGio) {
        LocalDate ngayBam = gb.gio().withZoneSameInstant(VN_ZONE).toLocalDate();
        LocalDate homNay = bayGio.withZoneSameInstant(VN_ZONE).toLocalDate();
        if (!ngayBam.isBefore(homNay)) return gb;
        String ngay = gb.gio().withZoneSameInstant(VN_ZONE)
                .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM"));
        if (ngayBam.isBefore(homNay.minusDays(GUI_MUON_TOI_DA_NGAY))) {
            throw new IllegalArgumentException("Lượt chấm công lúc " + gio(gb.gio()) + " ngày " + ngay
                    + " gửi quá muộn (hơn " + GUI_MUON_TOI_DA_NGAY + " ngày) nên không nhận. Báo Admin thêm chấm công tay cho ngày đó.");
        }
        return new GioBam(gb.gio(), gb.guiChamGiay(), true,
                "Gửi muộn sang ngày hôm sau do mạng (bấm lúc " + gio(gb.gio()) + " ngày " + ngay + ") — cần duyệt");
    }

    /**
     * Ngày đã bị chốt vắng không phép mà nay có lượt chấm công được duyệt (Admin
     * thêm tay, hoặc duyệt lượt gửi muộn) → hoàn đúng số điểm đã thực trừ và bỏ
     * dấu vắng trên bảng công: người ta có đi làm, chỉ là chưa chấm được.
     */
    @Transactional
    public void goVangKhongPhep(Long userId, LocalDate ngay, String viSao) {
        var r = leaveRequestRepository.findByUserIdAndLeaveDate(userId, ngay).orElse(null);
        if (r == null || !"UNEXCUSED".equals(r.getStatus())) return;
        String ddMM = ngay.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM"));
        if (Boolean.TRUE.equals(r.getKpiApplied())) {
            ZonedDateTime trua = ngay.atTime(12, 0).atZone(VN_ZONE);
            int daTru = kpiCalculationService.diemThucDaTru(userId, "attendance",
                    "Vắng không phép ngày " + ddMM, trua, -LeaveRequestService.KPI_LEAVE_UNEXCUSED);
            if (daTru > 0) {
                kpiCalculationService.updateKpiPoints(userId, "attendance", daTru, trua,
                        "Hoàn điểm vắng không phép ngày " + ddMM + " — " + viSao);
            }
        }
        // Bản ghi máy tự tạo thì xóa; vốn là đơn xin vắng bị từ chối thì trả về "từ chối"
        if (r.getReason() == null || r.getReason().startsWith("Hệ thống tự ghi nhận")) {
            leaveRequestRepository.delete(r);
        } else {
            r.setStatus("REJECTED");
            r.setKpiApplied(false);
            leaveRequestRepository.save(r);
        }
    }

    private static String phut(long giay) {
        return Math.max(1, Math.round(giay / 60.0)) + " phút";
    }

    /**
     * Kiểm tra nhanh xem tọa độ có trong phạm vi văn phòng của nhân viên không.
     * Dùng cấu hình phòng ban; phòng ban chưa set thì dùng giá trị mặc định.
     */
    public boolean isWithinOfficeRange(Long userId, double lat, double lng) {
        User user = userRepository.findById(userId).orElse(null);
        OfficeConfig office = resolveOfficeConfig(user);
        double distance = HaversineUtils.calculateDistanceInMeters(lat, lng, office.lat(), office.lng());
        return distance <= office.radiusMeters();
    }

    /** Lấy lịch sử checkin của user trong một ngày cụ thể */
    public List<CheckinLog> getCheckinsByUserIdAndDate(Long userId, LocalDate date) {
        ZonedDateTime start = date.atStartOfDay(VN_ZONE);
        ZonedDateTime end   = date.plusDays(1).atStartOfDay(VN_ZONE);
        return checkinLogRepository.findByUserIdAndCheckinTimeBetween(userId, start, end);
    }

    /**
     * Lịch sử chấm công của user trong một tháng dương lịch (giờ VN), sớm → muộn.
     * App dùng cho chế độ xem "Theo tháng" ở tab Lịch sử, tự gom theo ngày.
     */
    public List<CheckinLog> getCheckinsByUserIdAndMonth(Long userId, java.time.YearMonth thang) {
        ZonedDateTime start = thang.atDay(1).atStartOfDay(VN_ZONE);
        ZonedDateTime end   = thang.plusMonths(1).atDay(1).atStartOfDay(VN_ZONE);
        return checkinLogRepository.findByUserIdAndCheckinTimeBetween(userId, start, end).stream()
                .sorted(java.util.Comparator.comparing(CheckinLog::getCheckinTime,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .toList();
    }

    /** Lấy toàn bộ lịch sử checkin của user */
    public List<CheckinLog> getCheckinsByUserId(Long userId) {
        return checkinLogRepository.findByUserIdOrderByCheckinTimeDesc(userId);
    }

    /** Lấy danh sách chờ duyệt (cho Admin/Trưởng phòng) */
    public List<CheckinLog> getPendingCheckins() {
        return checkinLogRepository.findByStatusOrderByCheckinTimeDesc("PENDING");
    }

    /** Lấy toàn bộ danh sách checkin (Admin) */
    /**
     * Lấy một trang bản ghi chấm công theo bộ lọc.
     *
     * <p>Lọc theo phòng ban hoặc theo tên được quy về danh sách userId trước
     * (bảng nhân sự nhỏ), rồi để cơ sở dữ liệu lọc và phân trang. Nhờ vậy dù
     * bảng chấm công có hàng trăm nghìn dòng, mỗi lần gọi chỉ đọc đúng số dòng
     * của trang đang xem.
     */
    public org.springframework.data.domain.Page<CheckinLog> timTheoTrang(
            Long userId, Long departmentId, String search,
            String month, String from, String to, String status,
            int page, int size) {

        int coSo = Math.min(Math.max(size, 1), 200);
        var pageable = org.springframework.data.domain.PageRequest.of(Math.max(page, 0), coSo);

        // Khoảng thời gian: ưu tiên from/to, không có thì suy từ month
        ZonedDateTime tuNgay = null, denNgay = null;
        if (from != null && !from.isBlank()) tuNgay = LocalDate.parse(from).atStartOfDay(VN_ZONE);
        if (to != null && !to.isBlank()) denNgay = LocalDate.parse(to).plusDays(1).atStartOfDay(VN_ZONE);
        if (tuNgay == null && denNgay == null && month != null && !month.isBlank()) {
            var ym = java.time.YearMonth.parse(month);
            tuNgay = ym.atDay(1).atStartOfDay(VN_ZONE);
            denNgay = ym.plusMonths(1).atDay(1).atStartOfDay(VN_ZONE);
        }

        String trangThai = (status != null && !status.isBlank()) ? status.toUpperCase() : null;

        // Quy phòng ban / tên / userId về một danh sách nhân sự cụ thể
        List<Long> danhSachNhanSu = null;
        if (userId != null) {
            danhSachNhanSu = List.of(userId);
        } else if (departmentId != null || (search != null && !search.isBlank())) {
            String tuKhoa = search == null ? null : search.trim().toLowerCase();
            danhSachNhanSu = userRepository.findAll().stream()
                    .filter(u -> departmentId == null
                            || (u.getDepartment() != null && departmentId.equals(u.getDepartment().getId())))
                    .filter(u -> tuKhoa == null || tuKhoa.isEmpty()
                            || (u.getFullName() != null && u.getFullName().toLowerCase().contains(tuKhoa)))
                    .map(User::getId)
                    .toList();
            // Không ai khớp thì khỏi truy vấn, trả về trang rỗng luôn
            if (danhSachNhanSu.isEmpty()) {
                return org.springframework.data.domain.Page.empty(pageable);
            }
        }

        // Dựng điều kiện lọc động: chỉ thêm điều kiện nào thực sự được chọn
        final List<Long> nhanSu = danhSachNhanSu;
        final ZonedDateTime tu = tuNgay, den = denNgay;
        final String tt = trangThai;

        org.springframework.data.jpa.domain.Specification<CheckinLog> dieuKien = (root, query, cb) -> {
            var ds = new java.util.ArrayList<jakarta.persistence.criteria.Predicate>();
            if (nhanSu != null) ds.add(root.get("userId").in(nhanSu));
            if (tt != null) ds.add(cb.equal(root.get("status"), tt));
            if (tu != null) ds.add(cb.greaterThanOrEqualTo(root.get("checkinTime"), tu));
            if (den != null) ds.add(cb.lessThan(root.get("checkinTime"), den));
            return ds.isEmpty() ? cb.conjunction() : cb.and(ds.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };

        var sapXep = org.springframework.data.domain.Sort.by(
                org.springframework.data.domain.Sort.Direction.DESC, "checkinTime");
        return checkinLogRepository.findAll(dieuKien,
                org.springframework.data.domain.PageRequest.of(Math.max(page, 0), coSo, sapXep));
    }

    // ══════════════════════════════════════════════════════════════════════
    //  PHÂN TRANG THEO NGÀY CÔNG
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Một trang danh sách chấm công, đếm theo NGÀY CÔNG chứ không theo bản ghi.
     *
     * @param banGhi     mọi bản ghi thuộc các ngày công của trang này
     * @param tongNgayCong tổng số ngày công khớp bộ lọc (để dựng thanh phân trang)
     * @param soCho / soDuyet / soTuChoi  thống kê ngày công theo trạng thái,
     *        tính trên toàn bộ dữ liệu khớp bộ lọc trừ bộ lọc trạng thái
     */
    public record TrangNgayCong(List<CheckinLog> banGhi, long tongNgayCong,
                                long soCho, long soDuyet, long soTuChoi) {}

    /** Biểu thức quy giờ chấm công về NGÀY theo giờ Việt Nam. */
    private static final String COT_NGAY =
            "(c.checkin_time AT TIME ZONE 'Asia/Ho_Chi_Minh')::date";

    /**
     * Lấy một trang danh sách chấm công, mỗi dòng là MỘT NGÀY CÔNG của một người
     * (gộp bản ghi vào và bản ghi ra) — đúng cách màn hình quản trị hiển thị.
     *
     * <p>Phải phân trang theo ngày công chứ không theo từng bản ghi, nếu không
     * ranh giới trang sẽ cắt đôi một cặp vào/ra và bảng hiện thiếu giờ.
     *
     * <p>Việc chia trang do cơ sở dữ liệu làm bằng GROUP BY … LIMIT/OFFSET, nên
     * trang thứ mấy cũng đọc đúng phần dữ liệu của trang đó. Cách làm cũ là nạp
     * một cụm bản ghi đầu bảng rồi cắt trong bộ nhớ — trang 2 trở đi không bao
     * giờ với tới được dữ liệu cũ hơn, và tổng số trang cũng sai.
     *
     * <p>Trả về TẤT CẢ bản ghi của những ngày công trong trang, kể cả bản ghi có
     * trạng thái khác với bộ lọc: một ngày có giờ vào đã duyệt và giờ ra đang
     * chờ vẫn phải hiện đủ hai mốc giờ thì người duyệt mới nhìn ra vấn đề.
     */
    @Transactional(readOnly = true)
    public TrangNgayCong timTheoNgayCong(
            Long userId, Long departmentId, String search,
            String month, String from, String to, String status,
            int page, int size) {

        int coSo = Math.min(Math.max(size, 1), 100);
        int trang = Math.max(page, 0);

        // Khoảng thời gian: ưu tiên from/to, không có thì suy từ month
        ZonedDateTime tuNgay = null, denNgay = null;
        if (from != null && !from.isBlank()) tuNgay = LocalDate.parse(from).atStartOfDay(VN_ZONE);
        if (to != null && !to.isBlank()) denNgay = LocalDate.parse(to).plusDays(1).atStartOfDay(VN_ZONE);
        if (tuNgay == null && denNgay == null && month != null && !month.isBlank()) {
            var ym = java.time.YearMonth.parse(month);
            tuNgay = ym.atDay(1).atStartOfDay(VN_ZONE);
            denNgay = ym.plusMonths(1).atDay(1).atStartOfDay(VN_ZONE);
        }

        String trangThai = (status != null && !status.isBlank()) ? status.toUpperCase() : null;
        List<Long> nhanSu = quyVeDanhSachNhanSu(userId, departmentId, search);
        if (nhanSu != null && nhanSu.isEmpty()) {
            return new TrangNgayCong(List.of(), 0, 0, 0, 0);
        }

        // Điều kiện lọc dùng chung; chỉ ghép mệnh đề nào thực sự được chọn nên
        // không bao giờ phải truyền tham số null vào SQL.
        StringBuilder loc = new StringBuilder(" WHERE 1=1");
        Map<String, Object> thamSo = new java.util.LinkedHashMap<>();
        if (nhanSu != null) { loc.append(" AND c.user_id IN (:nhanSu)"); thamSo.put("nhanSu", nhanSu); }
        if (tuNgay != null) { loc.append(" AND c.checkin_time >= :tu"); thamSo.put("tu", tuNgay); }
        if (denNgay != null) { loc.append(" AND c.checkin_time < :den"); thamSo.put("den", denNgay); }
        String locKhongTrangThai = loc.toString();
        if (trangThai != null) { loc.append(" AND c.status = :tt"); thamSo.put("tt", trangThai); }
        String locDayDu = loc.toString();

        // 1) Tổng số ngày công khớp bộ lọc — để biết có bao nhiêu trang
        var qTong = em.createNativeQuery(
                "SELECT COUNT(*) FROM (SELECT c.user_id, " + COT_NGAY
                        + " FROM checkin_logs c" + locDayDu + " GROUP BY 1, 2) t");
        ganThamSo(qTong, thamSo, locDayDu);
        long tongNgayCong = ((Number) qTong.getSingleResult()).longValue();

        // 2) Thống kê theo trạng thái của ngày công. Bỏ qua bộ lọc trạng thái để
        //    các ô đếm luôn hiện đủ bức tranh, không đổi theo tab đang chọn.
        //    Một ngày có bản ghi chờ thì tính là chờ; có bản ghi bị từ chối thì
        //    tính là từ chối; còn lại là đã duyệt — khớp cách web gộp dòng.
        var qTk = em.createNativeQuery(
                "SELECT COUNT(*) FILTER (WHERE co_cho),"
                        + " COUNT(*) FILTER (WHERE NOT co_cho AND co_tuchoi),"
                        + " COUNT(*) FILTER (WHERE NOT co_cho AND NOT co_tuchoi)"
                        + " FROM (SELECT c.user_id, " + COT_NGAY + " AS ngay,"
                        + " bool_or(c.status = 'PENDING') AS co_cho,"
                        + " bool_or(c.status = 'REJECTED') AS co_tuchoi"
                        + " FROM checkin_logs c" + locKhongTrangThai + " GROUP BY 1, 2) t");
        ganThamSo(qTk, thamSo, locKhongTrangThai);
        Object[] tk = (Object[]) qTk.getSingleResult();
        long soCho = ((Number) tk[0]).longValue();
        long soTuChoi = ((Number) tk[1]).longValue();
        long soDuyet = ((Number) tk[2]).longValue();

        if (tongNgayCong == 0) {
            return new TrangNgayCong(List.of(), 0, soCho, soDuyet, soTuChoi);
        }

        // 3) Đúng những ngày công thuộc trang đang xem
        var qNgay = em.createNativeQuery(
                "SELECT c.user_id, " + COT_NGAY + " AS ngay FROM checkin_logs c" + locDayDu
                        + " GROUP BY 1, 2 ORDER BY ngay DESC, c.user_id LIMIT :lim OFFSET :bo");
        ganThamSo(qNgay, thamSo, locDayDu);
        qNgay.setParameter("lim", coSo);
        qNgay.setParameter("bo", (long) trang * coSo);
        @SuppressWarnings("unchecked")
        List<Object[]> cacNgay = qNgay.getResultList();
        if (cacNgay.isEmpty()) {
            return new TrangNgayCong(List.of(), tongNgayCong, soCho, soDuyet, soTuChoi);
        }

        // 4) Mọi bản ghi của đúng những cặp (nhân sự, ngày) đó
        StringBuilder cap = new StringBuilder();
        for (int i = 0; i < cacNgay.size(); i++) {
            cap.append(i == 0 ? " (" : " OR (")
               .append("c.user_id = :u").append(i)
               .append(" AND ").append(COT_NGAY).append(" = CAST(:d").append(i).append(" AS date))");
        }
        var qBanGhi = em.createNativeQuery(
                "SELECT c.* FROM checkin_logs c WHERE" + cap + " ORDER BY c.checkin_time DESC",
                CheckinLog.class);
        for (int i = 0; i < cacNgay.size(); i++) {
            qBanGhi.setParameter("u" + i, ((Number) cacNgay.get(i)[0]).longValue());
            qBanGhi.setParameter("d" + i, cacNgay.get(i)[1]);
        }
        @SuppressWarnings("unchecked")
        List<CheckinLog> banGhi = qBanGhi.getResultList();

        return new TrangNgayCong(banGhi, tongNgayCong, soCho, soDuyet, soTuChoi);
    }

    /**
     * Duyệt một lượt MỌI bản ghi đang chờ khớp bộ lọc Admin đang xem trên web
     * (phòng ban, tên, khoảng ngày) — không chỉ trang đang hiện.
     *
     * <p>Duyệt từ cũ tới mới, mỗi bản ghi qua đúng {@link #updateStatus} như bấm
     * duyệt từng lượt, nên điểm tính y hệt: mỗi ngày chỉ lượt chấm công vào đầu
     * tiên được tính chuyên cần, tăng ca một lần. Cùng một giao dịch: một lượt
     * lỗi thì không lượt nào bị duyệt, Admin bấm lại sau.
     *
     * @return số bản ghi đã duyệt
     */
    @Transactional
    public int duyetTatCaDangCho(Long departmentId, String search, String from, String to) {
        ZonedDateTime tuNgay = (from != null && !from.isBlank()) ? LocalDate.parse(from).atStartOfDay(VN_ZONE) : null;
        ZonedDateTime denNgay = (to != null && !to.isBlank()) ? LocalDate.parse(to).plusDays(1).atStartOfDay(VN_ZONE) : null;
        List<Long> nhanSu = quyVeDanhSachNhanSu(null, departmentId, search);
        if (nhanSu != null && nhanSu.isEmpty()) return 0;
        java.util.Set<Long> trongLoc = nhanSu == null ? null : new java.util.HashSet<>(nhanSu);

        List<CheckinLog> cho = checkinLogRepository.findByStatusOrderByCheckinTimeDesc("PENDING").stream()
                .filter(c -> c.getCheckinTime() != null)
                .filter(c -> trongLoc == null || trongLoc.contains(c.getUserId()))
                .filter(c -> tuNgay == null || !c.getCheckinTime().isBefore(tuNgay))
                .filter(c -> denNgay == null || c.getCheckinTime().isBefore(denNgay))
                .sorted(java.util.Comparator.comparing(CheckinLog::getCheckinTime))
                .toList();
        for (CheckinLog c : cho) {
            updateStatus(c.getId(), "APPROVED", null);
        }
        log.info("[Checkin] Admin duyệt tất cả: {} lượt chờ (phòng {}, tìm '{}', {} – {})",
                cho.size(), departmentId, search, from, to);
        return cho.size();
    }

    /** Chỉ gán những tham số thực sự có mặt trong câu lệnh. */
    private void ganThamSo(jakarta.persistence.Query q, Map<String, Object> thamSo, String cauLenh) {
        thamSo.forEach((ten, gt) -> {
            if (cauLenh.contains(":" + ten)) q.setParameter(ten, gt);
        });
    }

    /**
     * Quy bộ lọc phòng ban / tên / một người về danh sách userId cụ thể.
     * Trả về null nghĩa là không lọc theo người nào cả.
     */
    private List<Long> quyVeDanhSachNhanSu(Long userId, Long departmentId, String search) {
        if (userId != null) return List.of(userId);
        boolean coTuKhoa = search != null && !search.isBlank();
        if (departmentId == null && !coTuKhoa) return null;

        String tuKhoa = coTuKhoa ? search.trim().toLowerCase() : null;
        return userRepository.findAll().stream()
                .filter(u -> departmentId == null
                        || (u.getDepartment() != null && departmentId.equals(u.getDepartment().getId())))
                .filter(u -> tuKhoa == null
                        || (u.getFullName() != null && u.getFullName().toLowerCase().contains(tuKhoa)))
                .map(User::getId)
                .toList();
    }


    /**
     * @deprecated Nạp cả bảng vào bộ nhớ — chỉ còn dùng cho báo cáo nội bộ với
     *     dữ liệu đã giới hạn. Màn hình danh sách phải dùng {@link #timTheoTrang}.
     */
    @Deprecated
    public List<CheckinLog> getAllCheckins() {
        return checkinLogRepository.findAll();
    }

    /** Lấy chi tiết bản ghi checkin theo ID */
    public CheckinLog getCheckinById(Long id) {
        return checkinLogRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy bản ghi chấm công có ID: " + id));
    }

    /**
     * Admin/Trưởng phòng duyệt hoặc từ chối yêu cầu chấm công ngoại tuyến.
     *
     * <p>Khi APPROVE: cộng điểm KPI attendance.
     * Khi REJECT: nếu trước đó đã APPROVED thì trừ điểm lại.
     */
    @Transactional
    public CheckinLog updateStatus(Long id, String newStatus, String reason) {
        CheckinLog checkinLog = checkinLogRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy bản ghi chấm công"));

        String oldStatus = checkinLog.getStatus();
        // Từ chối phải có lý do (nhân sự xem trong Lịch sử); trạng thái khác thì gỡ lý do cũ
        String lyDo = "REJECTED".equalsIgnoreCase(newStatus)
                ? com.trilong.kpibackend.core.utils.LyDoTuChoi.batBuoc(reason) : null;
        checkinLog.setStatus(newStatus.toUpperCase());
        checkinLog.setRejectReason(lyDo);

        CheckinLog saved = checkinLogRepository.save(checkinLog);

        // Xử lý cộng/trừ KPI
        if (!"APPROVED".equals(oldStatus) && "APPROVED".equals(newStatus.toUpperCase())) {
            // Phải quy về giờ Việt Nam: giá trị đọc từ DB đang ở múi giờ UTC,
            // nếu lấy thẳng toLocalTime() thì 09:30 VN thành 02:30 và bị chấm
            // nhầm thành "đi đúng giờ".
            LocalTime mocDungGio = mocDungGioCua(checkinLog.getUserId());
            int kpiPoints = diemTheoLuat(checkinLog, checkinLog.getCheckinTime(), mocDungGio);
            if (!"CHECK_OUT".equals(checkinLog.getActionType())
                    && daTinhDiemTrongNgay(checkinLog.getUserId(), checkinLog.getCheckinTime(), checkinLog.getId())) {
                kpiPoints = 0; // ngày này đã được tính điểm chuyên cần rồi
            }
            // Thứ Bảy: vẫn ghi nhận chấm công nhưng không tính điểm chuyên cần
            if (com.trilong.kpibackend.core.utils.GioVN.laThuBay(checkinLog.getCheckinTime())) kpiPoints = 0;
            if (kpiPoints != 0) {
                String dauCau = ChamCongTayService.LOAI.equals(checkinLog.getCheckinType())
                        ? "Admin thêm chấm công tay — "
                        : "OFFICE".equals(checkinLog.getCheckinType()) && checkinLog.getGuiChamGiay() != null
                        ? "Admin duyệt chấm công gửi chậm do mạng — "
                        : "Admin duyệt chấm công ngoại tuyến — ";
                kpiCalculationService.updateKpiPoints(
                        checkinLog.getUserId(), "attendance", kpiPoints, checkinLog.getCheckinTime(),
                        dauCau + dienGiaiLuot(checkinLog, checkinLog.getCheckinTime(), mocDungGio)
                );
            }
            // Duyệt bản ghi check-out muộn cũng được tính tăng ca như chấm công tại chỗ
            awardOvertimeIfEligible(checkinLog.getUserId(), checkinLog.getActionType(),
                    checkinLog.getCheckinTime().withZoneSameInstant(VN_ZONE), checkinLog.getId());
            // Duyệt lượt của ngày đã qua (gửi muộn, ngoại tuyến, thêm tay) mà ngày đó
            // đã bị chốt vắng không phép → gỡ vắng, hoàn điểm
            LocalDate ngayLuot = com.trilong.kpibackend.core.utils.GioVN.ngayCua(checkinLog.getCheckinTime());
            if (ngayLuot.isBefore(LocalDate.now(VN_ZONE))) {
                goVangKhongPhep(checkinLog.getUserId(), ngayLuot,
                        ChamCongTayService.LOAI.equals(checkinLog.getCheckinType())
                                ? "Admin đã thêm chấm công tay" : "Admin đã duyệt chấm công ngày đó");
            }
            log.info("[Checkin]  Duyệt {} #{} → {} KPI cho userId={}", checkinLog.getActionType(), id, (kpiPoints > 0 ? "+" + kpiPoints : kpiPoints), checkinLog.getUserId());
        } else if ("APPROVED".equals(oldStatus) && !"APPROVED".equals(newStatus.toUpperCase())) {
            // Phải quy về giờ Việt Nam: giá trị đọc từ DB đang ở múi giờ UTC,
            // nếu lấy thẳng toLocalTime() thì 09:30 VN thành 02:30 và bị chấm
            // nhầm thành "đi đúng giờ".
            // Gỡ đúng mức lượt này đã được tính lúc duyệt: theo giờ chấm, hoặc
            // theo "Chỉ tính công" nếu Admin đã bấm; lượt vào không phải lượt
            // đầu ngày thì lúc duyệt được 0đ nên thu hồi cũng không gỡ gì.
            int kpiPoints = diemTheoLuat(checkinLog, checkinLog.getCheckinTime(),
                    mocDungGioCua(checkinLog.getUserId()));
            if (!"CHECK_OUT".equals(checkinLog.getActionType())
                    && daTinhDiemTrongNgay(checkinLog.getUserId(), checkinLog.getCheckinTime(), checkinLog.getId())) {
                kpiPoints = 0;
            }
            // Thứ Bảy không tính điểm chuyên cần nên thu hồi cũng không có gì để gỡ
            if (com.trilong.kpibackend.core.utils.GioVN.laThuBay(checkinLog.getCheckinTime())) kpiPoints = 0;
            if (kpiPoints != 0) {
                kpiCalculationService.updateKpiPoints(
                        checkinLog.getUserId(), "attendance", -kpiPoints, checkinLog.getCheckinTime(),
                        "Admin thu hồi duyệt chấm công lúc " + gio(checkinLog.getCheckinTime())
                                + (reason != null && !reason.isBlank() ? " — " + reason.trim() : "")
                );
            }
            log.info("[Checkin]  Thu hồi {} #{} → {} KPI cho userId={}", checkinLog.getActionType(), id, (-kpiPoints > 0 ? "+" + (-kpiPoints) : (-kpiPoints)), checkinLog.getUserId());
            // Lượt về đủ giờ tăng ca bị thu hồi: ngày đó hết lượt về nào khác thì
            // thu lại luôn điểm tăng ca — trước đây điểm này cứ thế ở lại.
            if (duDieuKienTangCa(checkinLog.getActionType(), checkinLog.getCheckinTime())) {
                tangCaService.thuLaiNeuHetLuot(checkinLog.getUserId(),
                        com.trilong.kpibackend.core.utils.GioVN.ngayCua(checkinLog.getCheckinTime()));
            }
        }

        return saved;
    }

    /**
     * Duyệt checkin theo request body dạng Map (backward compatible với API cũ).
     */
    @Transactional
    public void processApproval(Map<String, Object> request) {
        Long logId   = ((Number) request.get("logId")).longValue();
        String status  = (String) request.get("status");
        String reason  = (String) request.get("reason");
        updateStatus(logId, status, reason);
    }

    /** Kết quả Admin sửa giờ một lượt chấm công. diemGo / diemCong là số điểm chuyên cần đã gỡ / đã cộng lại. */
    public record KetQuaSuaGio(CheckinLog luot, String gioCu, String gioMoi, int diemGo, int diemCong, String moTa) {}

    /**
     * Admin sửa giờ một lượt chấm công (giữ nguyên ngày), bắt buộc ghi lý do —
     * ví dụ nhân sự tới lúc 08:45 nhưng app chậm, 08:46 máy chủ mới nhận nên bị
     * tính đi muộn −5.
     *
     * <p>Lượt VÀO đã duyệt thì tính lại điểm chuyên cần ngay:
     * <ul>
     *   <li>Gỡ đúng số điểm lượt này đang thực có (tra nhật ký điểm theo mốc giờ
     *       cũ, gồm cả các lần thu hồi / sửa trước đó) — không gỡ đại 5đ.</li>
     *   <li>Tính lại theo giờ mới như lúc chấm thật: đúng giờ +5, muộn −5, chỉ
     *       khi đây là lượt vào đầu tiên trong ngày; thứ Bảy không tính điểm.</li>
     * </ul>
     * Lượt RA đã duyệt: dời qua / về dưới mốc 20:00 thì cộng / thu lại tăng ca
     * (mỗi ngày một lần). Lượt chờ duyệt chỉ đổi giờ — duyệt sau sẽ tính theo
     * giờ mới. Giờ cũ và lý do được ghi vào ghi chú của lượt để tra lại.
     */
    @Transactional
    public KetQuaSuaGio suaGio(Long id, LocalTime gioMoi, String lyDo) {
        if (gioMoi == null) throw new IllegalArgumentException("Chưa nhập giờ mới.");
        if (lyDo == null || lyDo.isBlank()) throw new IllegalArgumentException("Nhập lý do sửa giờ.");
        CheckinLog c = checkinLogRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy bản ghi chấm công."));
        if (c.getCheckinTime() == null) throw new IllegalArgumentException("Bản ghi chưa có giờ để sửa.");

        ZonedDateTime cu = c.getCheckinTime().withZoneSameInstant(VN_ZONE);
        ZonedDateTime moi = cu.toLocalDate()
                .atTime(gioMoi.truncatedTo(java.time.temporal.ChronoUnit.MINUTES)).atZone(VN_ZONE);
        if (moi.isAfter(ZonedDateTime.now(VN_ZONE))) {
            throw new IllegalArgumentException("Không đặt giờ ở thời điểm chưa tới.");
        }
        String gioCu = gio(cu), gioMoiChu = gio(moi);
        boolean laRa = "CHECK_OUT".equals(c.getActionType());
        if (gioCu.equals(gioMoiChu)) return new KetQuaSuaGio(c, gioCu, gioMoiChu, 0, 0, "Giờ không đổi.");

        Long userId = c.getUserId();
        boolean daDuyet = "APPROVED".equals(c.getStatus());
        boolean tinhChuyenCan = daDuyet && !laRa && !com.trilong.kpibackend.core.utils.GioVN.laThuBay(cu);
        int dangCo = tinhChuyenCan ? diemChuyenCanCuaLuot(userId, cu) : 0;

        c.setCheckinTime(moi);
        String ghi = "Admin sửa giờ " + gioCu + " → " + gioMoiChu + ": " + lyDo.trim();
        c.setNote(c.getNote() == null || c.getNote().isBlank() ? ghi : c.getNote() + " · " + ghi);
        CheckinLog saved = checkinLogRepository.save(c);

        int diemGo = 0, diemCong = 0;
        if (tinhChuyenCan) {
            if (dangCo != 0) {
                // Mang "lúc <giờ cũ>" để lần sửa sau tra theo mốc này thấy đã gỡ rồi
                kpiCalculationService.updateKpiPoints(userId, "attendance", -dangCo, cu,
                        "Admin sửa giờ chấm công: gỡ khoản lúc " + gioCu + " (giờ đúng " + gioMoiChu + ") — " + lyDo.trim());
                diemGo = dangCo;
            }
            LocalTime moc = mocDungGioCua(userId);
            int diemMoi = daTinhDiemTrongNgay(userId, moi, saved.getId())
                    ? 0 : diemTheoLuat(saved, moi, moc);
            if (diemMoi != 0) {
                kpiCalculationService.updateKpiPoints(userId, "attendance", diemMoi, moi,
                        "Admin sửa giờ chấm công — " + dienGiaiLuot(saved, moi, moc));
                diemCong = diemMoi;
            }
        }
        if (daDuyet && laRa) {
            boolean cuDu = duDieuKienTangCa("CHECK_OUT", cu), moiDu = duDieuKienTangCa("CHECK_OUT", moi);
            if (cuDu && !moiDu) tangCaService.thuLaiNeuHetLuot(userId, cu.toLocalDate());
            if (!cuDu && moiDu) awardOvertimeIfEligible(userId, "CHECK_OUT", moi, saved.getId());
        }

        StringBuilder moTa = new StringBuilder("Đã sửa giờ " + (laRa ? "ra" : "vào") + " " + gioCu + " → " + gioMoiChu + ".");
        if (!daDuyet) moTa.append(" Lượt này chưa duyệt — điểm sẽ tính theo giờ mới khi duyệt.");
        if (diemGo != 0) moTa.append(" Gỡ khoản cũ ").append(diemGo > 0 ? "+" : "").append(diemGo).append("đ.");
        if (diemCong != 0) moTa.append(" Tính lại: ").append(diemCong > 0 ? "+" : "").append(diemCong).append("đ.");
        log.info("[Checkin] Admin sửa giờ #{} userId={}: {} → {} ({}) gỡ {} cộng {}",
                id, userId, gioCu, gioMoiChu, lyDo, diemGo, diemCong);
        return new KetQuaSuaGio(saved, gioCu, gioMoiChu, diemGo, diemCong, moTa.toString());
    }

    /**
     * Điểm chuyên cần một lượt vào đang thực có: cộng các khoản nhóm chuyên cần
     * ghi đúng mốc giờ đó và mang chữ "lúc HH:mm" — khoản chấm công / duyệt /
     * thêm tay, khoản Admin thu hồi, khoản gỡ khi sửa giờ đều ghi như vậy.
     */
    private int diemChuyenCanCuaLuot(Long userId, ZonedDateTime luc) {
        String tuan = kpiCalculationService.getWeekString(luc);
        String chu = "lúc " + gio(luc);
        long moc = luc.toInstant().toEpochMilli();
        return ledgerRepository.findByUserIdAndCategoryAndWeekOrderByIdAsc(userId, "attendance", tuan).stream()
                .filter(e -> e.getOccurredAt() != null
                        && Math.abs(e.getOccurredAt().toInstant().toEpochMilli() - moc) <= 60_000)
                .filter(e -> e.getReason() != null && e.getReason().contains(chu))
                .mapToInt(e -> e.getEffectivePoints() == null ? 0 : e.getEffectivePoints())
                .sum();
    }

    // ── Chỉ tính công ──────────────────────────────────────────────────────
    /** "Chỉ tính công" 0 điểm: không cộng đúng giờ, không trừ đi muộn. */
    public static final String CHI_CONG_KHONG_DIEM = "KHONG_DIEM";
    /** "Chỉ tính công" tính là đi muộn: −5, bảng công ghi M. */
    public static final String CHI_CONG_DI_MUON = "DI_MUON";
    private static final int LY_DO_TOI_DA = 500;

    /** Kết quả Admin bấm "Chỉ tính công". diemTruoc / diemSau: điểm chuyên cần lượt này trước / sau khi bấm. */
    public record KetQuaChiTinhCong(CheckinLog luot, int diemTruoc, int diemSau, String moTa) {}

    /**
     * Admin "Chỉ tính công" cho một lượt VÀO của người có KPI (Sale, Trưởng
     * phòng): vẫn tính ngày công nhưng không cho điểm đúng giờ — ví dụ chấm
     * công ở cửa lúc 08:45, lên tới nơi đã muộn. Giờ chấm thật giữ nguyên.
     *
     * <ul>
     *   <li>{@code KHONG_DIEM}: lượt này 0 điểm (gỡ +5 nếu đã cộng).</li>
     *   <li>{@code DI_MUON}: tính là đi muộn −5; bảng công ghi M.</li>
     *   <li>null / {@code BO}: bỏ chỉ tính công, tính lại theo giờ chấm.</li>
     * </ul>
     * Lượt đã duyệt: gỡ / trừ ngay đúng phần chênh so với số điểm lượt đang
     * thực có (tra nhật ký như khi sửa giờ). Lượt chờ duyệt: bấm là duyệt luôn
     * theo mức đã chọn. Đặt chế độ thì bắt buộc lý do — nhân sự thấy trên app.
     */
    @Transactional
    public KetQuaChiTinhCong chiTinhCong(Long id, String cheDo, String lyDo) {
        String che = cheDo == null || cheDo.isBlank() || "BO".equalsIgnoreCase(cheDo.trim())
                ? null : cheDo.trim().toUpperCase();
        if (che != null && !CHI_CONG_KHONG_DIEM.equals(che) && !CHI_CONG_DI_MUON.equals(che)) {
            throw new IllegalArgumentException("Chọn 0 điểm hoặc tính đi muộn.");
        }
        String ly = lyDo == null ? "" : lyDo.trim();
        if (che != null && ly.isEmpty()) {
            throw new IllegalArgumentException("Nhập lý do chỉ tính công để nhân sự biết vì sao không được điểm đúng giờ.");
        }
        if (ly.length() > LY_DO_TOI_DA) {
            throw new IllegalArgumentException("Lý do tối đa " + LY_DO_TOI_DA + " ký tự.");
        }

        CheckinLog c = checkinLogRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy bản ghi chấm công."));
        if ("CHECK_OUT".equals(c.getActionType())) {
            throw new IllegalArgumentException("Chỉ tính công áp cho lượt chấm công VÀO — lượt ra không có điểm đúng giờ.");
        }
        if ("REJECTED".equals(c.getStatus())) {
            throw new IllegalArgumentException("Lượt này đã bị từ chối nên không tính công.");
        }
        User u = userRepository.findById(c.getUserId())
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy nhân sự của lượt chấm công."));
        if (!KpiCalculationService.duocChamKpi(u)) {
            throw new IllegalArgumentException("Nhân sự này không làm KPI — chấm công vốn chỉ tính công, không có điểm.");
        }
        ZonedDateTime t = c.getCheckinTime();
        if (com.trilong.kpibackend.core.utils.GioVN.laThuBay(t)) {
            throw new IllegalArgumentException("Thứ Bảy không tính điểm đúng giờ / đi muộn nên không cần chỉ tính công.");
        }
        if (daTinhDiemTrongNgay(c.getUserId(), t, c.getId())) {
            throw new IllegalArgumentException("Ngày này đã có lượt vào sớm hơn được tính điểm — chọn lượt vào đầu tiên trong ngày.");
        }

        String cheCu = c.getChiTinhCong();
        c.setChiTinhCong(che);
        c.setChiTinhCongLyDo(che == null ? null : ly);
        String gioChu = gio(t);
        String nhan = che == null ? "tính theo giờ chấm"
                : CHI_CONG_DI_MUON.equals(che) ? "tính là đi muộn" : "0 điểm";

        if (!"APPROVED".equals(c.getStatus())) {
            // Chờ duyệt: đặt chế độ thì duyệt luôn — updateStatus tính điểm theo chế độ
            CheckinLog luu = checkinLogRepository.save(c);
            if (che == null) return new KetQuaChiTinhCong(luu, 0, 0, "Đã bỏ chỉ tính công. Lượt này vẫn chờ duyệt.");
            CheckinLog duyet = updateStatus(id, "APPROVED", null);
            int diem = CHI_CONG_DI_MUON.equals(che) ? KPI_LATE : 0;
            log.info("[Checkin] Admin duyệt chỉ tính công #{} userId={} lúc {} ({}) — {}", id, c.getUserId(), gioChu, che, ly);
            return new KetQuaChiTinhCong(duyet, 0, diem,
                    "Đã duyệt chỉ tính công lượt vào " + gioChu + " (" + nhan + ")."
                            + (diem != 0 ? " Điểm chuyên cần " + diem + "đ." : ""));
        }

        CheckinLog luu = checkinLogRepository.save(c);
        int dangCo = diemChuyenCanCuaLuot(c.getUserId(), t);
        int muc = diemTheoLuat(luu, t, mocDungGioCua(c.getUserId()));
        int chenh = muc - dangCo;
        if (chenh != 0) {
            // Mang "lúc <giờ chấm>" và đúng mốc giờ chấm để lần sau tra thấy đã gỡ
            String cau = che == null
                    ? "Admin bỏ chỉ tính công lượt vào lúc " + gioChu + " — tính lại theo giờ chấm"
                    : "Admin chỉ tính công lượt vào lúc " + gioChu + " — " + nhan + ": " + ly;
            kpiCalculationService.updateKpiPoints(c.getUserId(), "attendance", chenh, t, cau);
        }
        log.info("[Checkin] Admin chỉ tính công #{} userId={} lúc {}: {} → {} ({} → {}đ)",
                id, c.getUserId(), gioChu, cheCu, che, dangCo, muc);
        String moTa = (che == null ? "Đã bỏ chỉ tính công lượt vào " + gioChu + "."
                : "Đã chỉ tính công lượt vào " + gioChu + " (" + nhan + ").")
                + (chenh != 0 ? " Điểm chuyên cần " + (dangCo > 0 ? "+" : "") + dangCo + "đ → "
                        + (muc > 0 ? "+" : "") + muc + "đ." : " Điểm không đổi.");
        return new KetQuaChiTinhCong(luu, dangCo, muc, moTa);
    }

    /** Xóa bản ghi checkin (Admin) */
    @Transactional
    public void deleteCheckin(Long id) {
        CheckinLog checkinLog = checkinLogRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy bản ghi chấm công có ID: " + id));
        checkinLogRepository.delete(checkinLog);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PRIVATE HELPERS
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Luồng 1: GPS ≤ 50m — tự động APPROVED, cộng KPI ngay.
     */
    @Transactional
    private CheckinLog processOfficeCheckin(Long userId, CheckinRequestDTO req, double distance, GioBam gioBam) {
        // Giờ BẤM chấm công (gửi chậm do mạng thì sớm hơn lúc máy chủ nhận)
        ZonedDateTime now = gioBam.gio();

        CheckinLog checkinLog = new CheckinLog();
        checkinLog.setUserId(userId);
        checkinLog.setCheckinTime(now);
        checkinLog.setCheckinType("OFFICE");
        String finalActionType = resolveActionType(req.getActionType());
        checkinLog.setActionType(finalActionType);
        checkinLog.setLatitude(req.getLatitude());
        checkinLog.setLongitude(req.getLongitude());
        checkinLog.setDistanceToOffice(distance);
        checkinLog.setAddress(req.getAddress());
        checkinLog.setPhotoUrl(req.getPhotoUrl());
        checkinLog.setNote(req.getNote());
        checkinLog.setGuiChamGiay(gioBam.guiChamGiay());
        checkinLog.setMaLuot(req.getMaLuot());

        if (gioBam.canDuyet()) {
            // Gửi chậm quá 30 phút (hoặc không đo được): chờ duyệt, chưa cộng điểm.
            // Duyệt xong đi đường updateStatus — tính điểm theo đúng giờ bấm.
            checkinLog.setStatus("PENDING");
            checkinLog.setNote(ghepLyDo(checkinLog.getNote(), gioBam.lyDo()));
            CheckinLog cho = checkinLogRepository.save(checkinLog);
            log.info("[Checkin]  OFFICE {} userId={} bấm lúc {} → PENDING (gửi chậm {} giây)",
                    finalActionType, userId, now.toLocalTime(), gioBam.guiChamGiay());
            notifyAdmin("CHECKIN_PENDING_NEW");
            return cho;
        }
        checkinLog.setStatus("APPROVED");

        CheckinLog saved = checkinLogRepository.save(checkinLog);

        // Điểm chuyên cần theo giờ check-in
        LocalTime mocDungGio = mocDungGioCua(userId);
        int kpiPoints = calculateAttendanceKpi(finalActionType, now.toLocalTime(), mocDungGio);
        // Mỗi ngày chỉ tính điểm chuyên cần một lần — lần chấm công vào đầu tiên
        if (!"CHECK_OUT".equals(finalActionType) && daTinhDiemTrongNgay(userId, now, saved.getId())) {
            kpiPoints = 0;
        }
        // Thứ Bảy: vẫn ghi nhận chấm công nhưng không tính điểm chuyên cần
        if (com.trilong.kpibackend.core.utils.GioVN.laThuBay(now)) kpiPoints = 0;
        if (kpiPoints != 0) {
            kpiCalculationService.updateKpiPoints(userId, "attendance", kpiPoints, now,
                    dienGiaiChuyenCan(finalActionType, now, mocDungGio));
        }

        // Điểm tăng ca theo giờ check-out (tính vào nhóm Thực chiến)
        awardOvertimeIfEligible(userId, finalActionType, now, saved.getId());

        log.info("[Checkin]  OFFICE {} userId={} lúc {} → {} KPI | distance={}m",
                finalActionType, userId, now.toLocalTime(), (kpiPoints > 0 ? "+" + kpiPoints : kpiPoints), String.format("%.1f", distance));

        // Notify WebSocket
        notifyAdmin("CHECKIN_OFFICE");
        return saved;
    }

    /**
     * Luồng 2: GPS > 50m — PENDING, cần Admin duyệt.
     */
    @Transactional
    private CheckinLog processFieldCheckin(Long userId, CheckinRequestDTO req, double distance, GioBam gioBam) {
        // Bắt buộc phải có lý do khi ngoại tuyến
        if (req.getNote() == null || req.getNote().trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "Bạn đang ở ngoài phạm vi văn phòng (" + String.format("%.0f", distance) + "m). " +
                    "Vui lòng nhập lý do chấm công ngoại tuyến."
            );
        }

        // Giờ BẤM chấm công; lượt ngoài văn phòng vốn đã chờ duyệt
        ZonedDateTime now = gioBam.gio();

        CheckinLog checkinLog = new CheckinLog();
        checkinLog.setUserId(userId);
        checkinLog.setCheckinTime(now);
        checkinLog.setCheckinType("FIELD");
        checkinLog.setActionType(resolveActionType(req.getActionType()));
        checkinLog.setLatitude(req.getLatitude());
        checkinLog.setLongitude(req.getLongitude());
        checkinLog.setDistanceToOffice(distance);
        checkinLog.setAddress(req.getAddress());
        checkinLog.setPhotoUrl(req.getPhotoUrl());
        checkinLog.setNote(gioBam.canDuyet() ? ghepLyDo(req.getNote(), gioBam.lyDo()) : req.getNote());
        checkinLog.setGuiChamGiay(gioBam.guiChamGiay());
        checkinLog.setMaLuot(req.getMaLuot());
        checkinLog.setStatus("PENDING");

        CheckinLog saved = checkinLogRepository.save(checkinLog);

        log.info("[Checkin]  FIELD checkin userId={} lúc {} → PENDING | distance={}m | note={}",
                userId, now.toLocalTime(), String.format("%.1f", distance), req.getNote());

        // Notify WebSocket cho Admin biết có yêu cầu mới
        notifyAdmin("CHECKIN_PENDING_NEW");
        return saved;
    }

    /** Ghi chú của nhân sự + lý do phải chờ duyệt (gửi chậm / gửi muộn qua ngày). */
    static String ghepLyDo(String note, String lyDo) {
        if (lyDo == null || lyDo.isBlank()) return note;
        if (note == null || note.isBlank()) return lyDo;
        return note.trim() + " · " + lyDo;
    }

    /**
     * Lượt cùng loại (vào / ra) của người này vừa gửi trong {@link #CUA_SO_GUI_LAP},
     * chưa bị từ chối. Bỏ qua lượt Admin thêm tay — giờ của nó do Admin chọn.
     */
    private CheckinLog timLuotVuaGui(Long userId, String actionType, ZonedDateTime gioBam) {
        // Từ trước giờ bấm 2 phút tới bây giờ: lượt gửi chậm cũng bắt được lượt
        // trùng đã lưu theo giờ bấm của nó
        ZonedDateTime bayGio = ZonedDateTime.now(VN_ZONE);
        ZonedDateTime tu = (gioBam != null && gioBam.isBefore(bayGio) ? gioBam : bayGio).minus(CUA_SO_GUI_LAP);
        return checkinLogRepository
                .findByUserIdAndCheckinTimeBetween(userId, tu, bayGio.plusSeconds(1))
                .stream()
                .filter(c -> actionType.equals(c.getActionType())
                        && !"REJECTED".equals(c.getStatus())
                        && !ChamCongTayService.LOAI.equals(c.getCheckinType()))
                .findFirst()
                .orElse(null);
    }

    private String resolveActionType(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "CHECK_IN";
        return raw.trim().toUpperCase();
    }

    /** Gửi thông báo WebSocket realtime cho Admin */
    private void notifyAdmin(String eventType) {
        try {
            messagingTemplate.convertAndSend("/topic/admin/attendance", eventType);
        } catch (Exception e) {
            log.warn("[Checkin] Không gửi được WebSocket notify: {}", e.getMessage());
        }
    }

    /**
     * Cộng điểm tăng ca nếu ca làm kéo dài tới mốc quy định.
     *
     * <p>Quy định: khung làm thêm 18h–20h, về từ <b>20:00</b> trở đi được tính
     * một khung (+5đ), áp dụng các ngày làm việc trong tuần. Riêng thứ Năm và
     * thứ Sáu công ty kỳ vọng có một buổi kéo tới 21h — chỉ cần một trong hai
     * ngày đó đạt là đủ, nên về mặt điểm số vẫn tính từ mốc 20:00.
     *
     * <p>Điểm tăng ca thuộc nhóm <b>Thực chiến</b> (trần 40đ/tuần).
     * Chỉ tính khi CHECK_OUT, không tính vào cuối tuần, và <b>mỗi ngày một
     * lần</b>, tự động, không cần Admin lọc trùng: ngày đó đã có lượt về khác
     * (đã duyệt, đủ giờ) hoặc nhật ký điểm ngày đó đã có khoản tăng ca chưa bị
     * thu lại thì lượt về này không cộng nữa. Vế nhật ký chặn cả khi lượt về đã
     * được cộng bị Admin xóa hẳn khỏi bảng chấm công (xóa không thu lại điểm).
     *
     * @param logId lượt về đang xét — bỏ qua chính nó khi tìm lượt về khác
     */
    private void awardOvertimeIfEligible(Long userId, String actionType, ZonedDateTime time, Long logId) {
        if (!duDieuKienTangCa(actionType, time)) return;
        LocalDate ngay = com.trilong.kpibackend.core.utils.GioVN.ngayCua(time);
        if (tangCaService.conLuotVeTangCa(userId, ngay, logId) || tangCaService.daCongTrongNgay(userId, ngay)) {
            log.info("[Checkin]  Tăng ca userId={} ngày {} đã tính rồi — lượt về {} không cộng thêm",
                    userId, time.toLocalDate(), gio(time));
            return;
        }

        kpiCalculationService.updateKpiPoints(userId, "meeting", KPI_OVERTIME, time,
                TangCaService.DAU_CONG + gio(time));
        log.info("[Checkin]  Tăng ca userId={} về lúc {} → +{} KPI (nhóm Thực chiến)",
                userId, time.toLocalTime(), KPI_OVERTIME);
    }

    /**
     * Lần chấm công này có được tính tăng ca không: CHECK-OUT từ 20:00 giờ VN
     * trở đi, ngày thường (không tính thứ Bảy, Chủ nhật). Quy về giờ VN ngay tại
     * đây — máy chủ chạy UTC, so thẳng giờ UTC thì 20:30 tối VN thành 13:30 và
     * không bao giờ đủ điều kiện.
     */
    static boolean duDieuKienTangCa(String actionType, ZonedDateTime time) {
        if (!"CHECK_OUT".equals(actionType) || time == null) return false;
        ZonedDateTime vn = time.withZoneSameInstant(VN_ZONE);
        DayOfWeek day = vn.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return false;
        return !vn.toLocalTime().isBefore(OVERTIME_LIMIT);
    }

    /**
     * Điểm chuyên cần theo giờ chấm công vào, đúng quy định công ty:
     * <ul>
     *   <li><b>Ca sáng</b> — đến hết phút 08:45 (hoặc 09:00 với người được châm
     *       chước riêng) là đúng giờ <b>+5đ</b>; từ 08:46 (09:01), trong buổi sáng, <b>−5đ</b></li>
     *   <li><b>Ca chiều</b> — từ 12:00 đến hết phút 13:45 đúng giờ <b>+5đ</b>;
     *       từ 13:46 <b>−5đ</b></li>
     * </ul>
     * Mốc tính theo phút, không theo giây — xem {@link #quaMoc}.
     *
     * <p>Không chấm công cả ngày mới là vắng không phép (−15đ), và việc đó do
     * {@code LeaveRequestService.closeDay} chốt lúc cuối ngày xử lý — đã đến
     * công ty dù muộn thì không bị coi là vắng.
     *
     * <p>Check-out không tính điểm, chỉ ghi nhận giờ về.
     *
     * @param mocDungGio mốc đúng giờ ca sáng của riêng nhân sự này
     */
    private int calculateAttendanceKpi(String actionType, LocalTime time, LocalTime mocDungGio) {
        if ("CHECK_OUT".equals(actionType)) {
            return 0;
        }
        if (time.isBefore(NOON)) {
            return quaMoc(time, mocDungGio) ? KPI_LATE : KPI_ON_TIME;
        }
        return quaMoc(time, AFTERNOON_ON_TIME_LIMIT) ? KPI_LATE : KPI_ON_TIME;
    }

    /**
     * Điểm chuyên cần đúng luật của một lượt tại giờ {@code t}: Admin đã bấm
     * "Chỉ tính công" thì 0 / −5 theo chế độ, không thì tính theo giờ chấm.
     * Chưa xét "lượt vào đầu ngày" và thứ Bảy — chỗ gọi tự xét.
     */
    private int diemTheoLuat(CheckinLog c, ZonedDateTime t, LocalTime mocDungGio) {
        if (!"CHECK_OUT".equals(c.getActionType())) {
            if (CHI_CONG_KHONG_DIEM.equals(c.getChiTinhCong())) return 0;
            if (CHI_CONG_DI_MUON.equals(c.getChiTinhCong())) return KPI_LATE;
        }
        return calculateAttendanceKpi(c.getActionType(), t.withZoneSameInstant(VN_ZONE).toLocalTime(), mocDungGio);
    }

    /** Câu diễn giải khớp {@link #diemTheoLuat}: lượt chỉ tính công thì nói rõ vì sao bị tính muộn. */
    private String dienGiaiLuot(CheckinLog c, ZonedDateTime t, LocalTime mocDungGio) {
        if (!"CHECK_OUT".equals(c.getActionType()) && CHI_CONG_DI_MUON.equals(c.getChiTinhCong())) {
            return "Chỉ tính công, tính là đi muộn — chấm công lúc " + gio(t)
                    + (c.getChiTinhCongLyDo() != null ? " (" + c.getChiTinhCongLyDo() + ")" : "");
        }
        return dienGiaiChuyenCan(c.getActionType(), t, mocDungGio);
    }

    /**
     * Muộn khi đã QUA HẾT phút của mốc: hạn 08:45 thì 08:45:59 vẫn đúng giờ,
     * 08:46:00 mới là muộn. Trước đây so tới từng giây nên 08:45:30 bị trừ 5đ
     * với lời giải thích "chấm công lúc 08:45 (hạn 08:45)" — người đọc thấy vô lý.
     */
    static boolean quaMoc(LocalTime gio, LocalTime moc) {
        return gio.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).isAfter(moc);
    }

    /**
     * Giờ vào này đúng giờ hay muộn theo mốc của chính người đó — cùng luật với
     * chấm điểm chuyên cần, để bảng công tháng và điểm KPI không bao giờ nói
     * hai kiểu về cùng một lần chấm công.
     */
    public boolean laDungGio(User user, ZonedDateTime checkinTime) {
        LocalTime t = checkinTime.withZoneSameInstant(VN_ZONE).toLocalTime();
        LocalTime moc = (user != null && Boolean.TRUE.equals(user.getAllowCheckinUntil9()))
                ? ON_TIME_LIMIT_EXTENDED : ON_TIME_LIMIT;
        return calculateAttendanceKpi("CHECK_IN", t, moc) > 0;
    }

    /**
     * Mốc đúng giờ ca sáng áp cho một nhân sự: mặc định 08:45, riêng ai được
     * Admin bật châm chước thì 09:00.
     */
    private LocalTime mocDungGioCua(Long userId) {
        return userRepository.findById(userId)
                .filter(u -> Boolean.TRUE.equals(u.getAllowCheckinUntil9()))
                .map(u -> ON_TIME_LIMIT_EXTENDED)
                .orElse(ON_TIME_LIMIT);
    }

    /**
     * Nhân sự đã được tính điểm chuyên cần trong ngày chưa.
     *
     * <p>Quy định: mỗi ngày chỉ tính điểm chuyên cần MỘT LẦN. Ca chiều dành cho
     * người không có ca sáng; ai đã chấm công buổi sáng rồi thì lần chấm công
     * chiều chỉ ghi nhận giờ, không cộng thêm 5đ nữa.
     *
     * @param boQuaId bản ghi đang xét — không tự tính chính nó là "lần trước"
     */
    private boolean daTinhDiemTrongNgay(Long userId, ZonedDateTime moc, Long boQuaId) {
        LocalDate ngay = moc.withZoneSameInstant(VN_ZONE).toLocalDate();
        return checkinLogRepository
                .findByUserIdAndCheckinTimeBetween(userId,
                        ngay.atStartOfDay(VN_ZONE), ngay.plusDays(1).atStartOfDay(VN_ZONE))
                .stream()
                .anyMatch(c -> !"CHECK_OUT".equals(c.getActionType())
                        && !"REJECTED".equals(c.getStatus())
                        && (boQuaId == null || !boQuaId.equals(c.getId()))
                        && c.getCheckinTime() != null
                        && c.getCheckinTime().isBefore(moc));
    }

    /** Giờ Việt Nam dạng HH:mm để ghép vào câu diễn giải điểm. */
    private static String gio(ZonedDateTime t) {
        return t.withZoneSameInstant(VN_ZONE).toLocalTime()
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
    }

    /**
     * Câu giải thích khoản điểm chuyên cần, khớp với {@link #calculateAttendanceKpi}.
     * Nhân sự đọc là biết ngay vì sao được cộng hay bị trừ.
     */
    private String dienGiaiChuyenCan(String actionType, ZonedDateTime time, LocalTime mocDungGio) {
        String hhmm = gio(time);
        if ("CHECK_OUT".equals(actionType)) {
            return "Chấm công ra ca lúc " + hhmm;
        }
        LocalTime t = time.withZoneSameInstant(VN_ZONE).toLocalTime();
        if (t.isBefore(NOON)) {
            return quaMoc(t, mocDungGio)
                    ? "Đi muộn ca sáng — chấm công lúc " + hhmm + " (hạn " + mocDungGio + ")"
                    : "Đi làm đúng giờ — chấm công lúc " + hhmm;
        }
        return quaMoc(t, AFTERNOON_ON_TIME_LIMIT)
                ? "Đi muộn ca chiều — chấm công lúc " + hhmm + " (hạn " + AFTERNOON_ON_TIME_LIMIT + ")"
                : "Vào ca chiều đúng giờ — chấm công lúc " + hhmm;
    }
}
