package com.trilong.kpibackend.modules.kpi.service;

import com.trilong.kpibackend.modules.kpi.entity.KpiLedgerEntry;
import com.trilong.kpibackend.modules.kpi.repository.KpiLedgerEntryRepository;
import com.trilong.kpibackend.modules.kpi.repository.KpiScoreRepository;
import com.trilong.kpibackend.modules.kpi.repository.KpiWeeklyScoreRepository;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Ô "cộng" / ô "trừ" của màn hình Thông báo: khoản hoàn (duyệt lại, thu hồi,
 * sửa giờ…) bù vào đúng bên của khoản gốc, tổng ròng không đổi.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiLedgerServiceTest {

    @Mock KpiLedgerEntryRepository ledger;
    @Mock KpiWeeklyScoreRepository weekly;
    @Mock KpiScoreRepository monthly;
    @Mock UserRepository users;
    @Mock KpiCalculationService kpi;
    @InjectMocks KpiLedgerService service;

    private final List<KpiLedgerEntry> dong = new ArrayList<>();

    private void them(int thuc, String lyDo) {
        KpiLedgerEntry e = new KpiLedgerEntry();
        e.setUserId(1L);
        e.setCategory("attendance");
        e.setPoints(thuc);
        e.setEffectivePoints(thuc);
        e.setReason(lyDo);
        dong.add(e);
    }

    private Map<String, Object> tuanNay() {
        when(ledger.findByUserIdAndWeekOrderByCreatedAtDescIdDesc(anyLong(), anyString())).thenReturn(dong);
        when(weekly.findByUserIdAndWeek(anyLong(), anyString())).thenReturn(Optional.empty());
        return service.nhatKy(1L, "week", 0);
    }

    @Test
    @DisplayName("Duyệt lại vắng không phép: ô trừ giảm, ô cộng không tăng")
    void hoanVangGiamOTru() {
        them(5, "Đi làm đúng giờ — chấm công lúc 08:30");
        them(-15, "Vắng không phép ngày 15/12 — không chấm công và không có đơn xin nghỉ");
        them(15, "Hoàn điểm vắng không phép ngày 15/12 — Admin duyệt thành nghỉ có phép");
        them(-10, "Nghỉ có phép ngày 15/12");

        var kq = tuanNay();

        assertThat(kq.get("totalPlus")).isEqualTo(5);
        assertThat(kq.get("totalMinus")).isEqualTo(-10);
        assertThat(kq.get("net")).isEqualTo(-5);
    }

    @Test
    @DisplayName("Thu hồi một khoản cộng: ô cộng giảm, ô trừ không tăng")
    void thuHoiGiamOCong() {
        them(5, "Admin thêm chấm công tay — Đi làm đúng giờ — chấm công lúc 08:35");
        them(-5, "Admin thu hồi duyệt chấm công lúc 08:35 — thêm nhầm ngày");
        them(5, "Đi làm đúng giờ — chấm công lúc 08:40");

        var kq = tuanNay();

        assertThat(kq.get("totalPlus")).isEqualTo(5);
        assertThat(kq.get("totalMinus")).isEqualTo(0);
    }

    @Test
    @DisplayName("Đổi đúng giờ thành đi muộn (chênh −10): ô cộng về 0, ô trừ −5")
    void chiTinhCongDiMuon() {
        them(5, "Đi làm đúng giờ — chấm công lúc 08:44");
        them(-10, "Admin chỉ tính công lượt vào lúc 08:44 — tính là đi muộn: quên chấm");

        var kq = tuanNay();

        assertThat(kq.get("totalPlus")).isEqualTo(0);
        assertThat(kq.get("totalMinus")).isEqualTo(-5);
        assertThat(kq.get("net")).isEqualTo(-5);
    }

    @Test
    @DisplayName("Khoản hoàn không có khoản gốc trong kỳ thì vẫn hiện bên cộng")
    void hoanKhongCoGoc() {
        them(10, "Hoàn điểm nghỉ có phép ngày 01/12 — bỏ khoản trừ 10đ của đơn đã duyệt theo luật cũ");

        var kq = tuanNay();

        assertThat(kq.get("totalPlus")).isEqualTo(10);
        assertThat(kq.get("totalMinus")).isEqualTo(0);
    }

    @Test
    @DisplayName("Nhận đúng các dòng hoàn / thu lại, không nhầm dòng cộng trừ thường")
    void nhanDienKhoanHoan() {
        assertThat(KpiLedgerService.laKhoanHoan("Hoàn điểm vắng ngày 01/01 — Tết Dương lịch")).isTrue();
        assertThat(KpiLedgerService.laKhoanHoan("Admin gỡ duyệt: Bài đăng trên FACEBOOK")).isTrue();
        assertThat(KpiLedgerService.laKhoanHoan("Admin sửa giờ chấm công: gỡ khoản lúc 09:01 (giờ đúng 08:40) — quên")).isTrue();
        assertThat(KpiLedgerService.laKhoanHoan("Báo cáo đào tạo 1-1 “x” chuyển về chờ Admin duyệt — hoàn lại 5đ đã tự cộng.")).isTrue();
        assertThat(KpiLedgerService.laKhoanHoan("Thu lại điểm tăng ca ngày 15/12 — về trước 19:00")).isTrue();
        assertThat(KpiLedgerService.laKhoanHoan("Đi muộn ca sáng — chấm công lúc 09:02 (hạn 08:45)")).isFalse();
        assertThat(KpiLedgerService.laKhoanHoan("Admin duyệt thực chiến — gặp khách")).isFalse();
        assertThat(KpiLedgerService.laKhoanHoan("Admin sửa giờ chấm công — Đi làm đúng giờ — chấm công lúc 08:40")).isFalse();
        assertThat(KpiLedgerService.laKhoanHoan(null)).isFalse();
    }
}
