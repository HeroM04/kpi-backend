package com.trilong.kpibackend.modules.attendance.service;

import com.trilong.kpibackend.modules.attendance.entity.CheckinLog;
import com.trilong.kpibackend.modules.attendance.entity.LeaveRequest;
import com.trilong.kpibackend.modules.attendance.repository.CheckinLogRepository;
import com.trilong.kpibackend.modules.attendance.repository.LeaveRequestRepository;
import com.trilong.kpibackend.modules.kpi.service.KpiCalculationService;
import com.trilong.kpibackend.modules.user.entity.User;
import com.trilong.kpibackend.modules.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Đơn xin vắng và chốt vắng không phép cuối ngày.
 *
 * <p>Luật: nghỉ có đơn được duyệt −10đ nếu đơn gửi ngay trong ngày nghỉ, 0đ nếu
 * xin từ hôm trước (giờ VN); vắng không đơn −15đ, Chủ nhật không tính. Thứ Bảy
 * vẫn ghi có phép / không phép trên bảng công nhưng không trừ điểm KPI. Mọi tình
 * huống duyệt / thu hồi duyệt / gửi lại phải cho ra đúng một kết quả đó, không
 * trừ trùng, không bỏ sót.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LeaveRequestServiceTest {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    @Mock LeaveRequestRepository leaveRepo;
    @Mock CheckinLogRepository checkinRepo;
    @Mock UserRepository userRepository;
    @Mock KpiCalculationService kpi;
    @Mock com.trilong.kpibackend.modules.attendance.repository.NgayNghiLeRepository ngayLe;
    @InjectMocks LeaveRequestService service;

    @BeforeEach
    void chuanBi() {
        when(leaveRepo.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private LeaveRequest don(long id, LocalDate ngay, String trangThai, boolean daTru) {
        LeaveRequest r = new LeaveRequest();
        r.setId(id);
        r.setUserId(7L);
        r.setLeaveDate(ngay);
        r.setStatus(trangThai);
        r.setKpiApplied(daTru);
        when(leaveRepo.findById(id)).thenReturn(Optional.of(r));
        return r;
    }

    /** Giờ VN hh:mm của ngày {@code ngay} — giờ gửi đơn. */
    private static ZonedDateTime luc(LocalDate ngay, int gio, int phut) {
        return ngay.atTime(gio, phut).atZone(VN);
    }

    private static boolean cuoiTuan(LocalDate d) {
        return d.getDayOfWeek() == java.time.DayOfWeek.SATURDAY || d.getDayOfWeek() == java.time.DayOfWeek.SUNDAY;
    }

    /** Ngày thường (thứ Hai–Sáu) gần nhất trước hôm nay. */
    private LocalDate homQuaKhongPhaiCN() {
        LocalDate d = LocalDate.now(VN).minusDays(1);
        while (cuoiTuan(d)) d = d.minusDays(1);
        return d;
    }

    /** Ngày thường đầu tiên từ hôm nay + {@code n} ngày trở đi. */
    private LocalDate ngayThuongSau(int n) {
        LocalDate d = LocalDate.now(VN).plusDays(n);
        while (cuoiTuan(d)) d = d.plusDays(1);
        return d;
    }

    /** Thứ Bảy gần nhất trước hôm nay. */
    private LocalDate thuBayTruoc() {
        LocalDate d = LocalDate.now(VN).minusDays(1);
        while (d.getDayOfWeek() != java.time.DayOfWeek.SATURDAY) d = d.minusDays(1);
        return d;
    }

    /** Thứ Bảy đầu tiên sau hôm nay. */
    private LocalDate thuBaySau() {
        LocalDate d = LocalDate.now(VN).plusDays(1);
        while (d.getDayOfWeek() != java.time.DayOfWeek.SATURDAY) d = d.plusDays(1);
        return d;
    }

    // ── Duyệt / từ chối ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("Duyệt và từ chối đơn")
    class DuyetTuChoi {

        @Test
        @DisplayName("Duyệt đơn gửi ngay trong ngày nghỉ → −10đ một lần; duyệt lại không trừ thêm")
        void duyet() {
            LocalDate ngay = ngayThuongSau(2);
            LeaveRequest r = don(1, ngay, "PENDING", false);
            r.setSubmittedAt(luc(ngay, 7, 30));
            service.approve(1L, 99L, null);
            service.approve(1L, 99L, null);

            assertThat(r.getStatus()).isEqualTo("APPROVED");
            verify(kpi, times(1)).updateKpiPoints(eq(7L), eq("attendance"), eq(-10), any(), anyString());
        }

        @Test
        @DisplayName("Đơn của ngày nghỉ lễ (gửi trong ngày) → duyệt không trừ; từ chối không thành vắng không phép")
        void donNgayNghiLe() {
            LocalDate le = homQuaKhongPhaiCN();
            when(ngayLe.existsByNgay(le)).thenReturn(true);
            when(checkinRepo.findByUserIdAndCheckinTimeBetween(anyLong(), any(), any())).thenReturn(List.of());

            LeaveRequest duyet = don(31, le, "PENDING", false);
            duyet.setSubmittedAt(luc(le, 7, 30));
            service.approve(31L, 99L, null);
            assertThat(duyet.getStatus()).isEqualTo("APPROVED");
            assertThat(duyet.getKpiApplied()).isFalse();

            LeaveRequest tuChoi = don(32, le, "PENDING", false);
            tuChoi.setSubmittedAt(luc(le, 7, 30));
            service.reject(32L, 99L, "Ngày lễ không cần xin");
            assertThat(tuChoi.getStatus()).isEqualTo("REJECTED");
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Đơn xin từ hôm trước → duyệt là có phép nhưng không trừ điểm")
        void duyetDonXinTruoc() {
            LocalDate ngay = ngayThuongSau(2);
            LeaveRequest r = don(20, ngay, "PENDING", false);
            r.setSubmittedAt(luc(ngay.minusDays(1), 17, 0));

            service.approve(20L, 99L, null);

            assertThat(r.getStatus()).isEqualTo("APPROVED");
            assertThat(r.getKpiApplied()).isFalse();
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Gửi trong ngày nhưng Admin xác nhận đã xin trước → không trừ; thu hồi rồi duyệt lại cũng không trừ")
        void duyetMienTru() {
            LocalDate ngay = ngayThuongSau(2);
            LeaveRequest r = don(40, ngay, "PENDING", false);
            r.setSubmittedAt(luc(ngay, 7, 30));

            service.approve(40L, 99L, "Đã nhắn trưởng phòng tối hôm trước", true);
            assertThat(r.getStatus()).isEqualTo("APPROVED");
            assertThat(r.getKpiApplied()).isFalse();
            assertThat(r.getMienTru()).isTrue();
            assertThat(r.getMienTruLyDo()).isEqualTo("Đã nhắn trưởng phòng tối hôm trước");

            service.reject(40L, 99L, "Bấm nhầm");
            service.approve(40L, 99L, null);
            assertThat(r.getStatus()).isEqualTo("APPROVED");
            verify(kpi, never()).updateKpiPoints(anyLong(), anyString(), anyInt(), any(), anyString());
        }

        @Test
        @DisplayName("Miễn trừ lúc duyệt mà không ghi lý do → báo lỗi, đơn giữ nguyên")
        void mienTruThieuLyDo() {
            LocalDate ngay = ngayThuongSau(2);
            LeaveRequest r = don(41, ngay, "PENDING", false);
            r.setSubmittedAt(luc(ngay, 7, 30));

            assertThatThrownBy(() -> service.approve(41L, 99L, " ", true)).hasMessageContaining("xin trước");
            assertThat(r.getStatus()).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("Đơn đã duyệt, đã trừ −10 → miễn trừ hoàn đúng số đã thực trừ")
        void mienTruDonDaDuyet() {
            LocalDate ngay = homQuaKhongPhaiCN();
            LeaveRequest r = don(42, ngay, "APPROVED", true);
            r.setSubmittedAt(luc(ngay, 7, 30));
            when(kpi.diemThucDaTru(eq(7L), eq("attendance"), startsWith("Nghỉ có phép ngày"), any(), eq(10))).thenReturn(6);

            service.mienTru(42L, 99L, "Đã báo trưởng phòng từ hôm trước");

            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(6), any(),
                    contains("Admin xác nhận đã xin trước: Đã báo trưởng phòng từ hôm trước"));
            assertThat(r.getKpiApplied()).isFalse();
            assertThat(r.getMienTru()).isTrue();
            assertThat(r.getStatus()).isEqualTo("APPROVED");
        }

        @Test
        @DisplayName("Miễn trừ đơn không bị trừ điểm / chưa duyệt → báo lỗi, không đụng điểm")
        void mienTruKhongHopLe() {
            LocalDate ngay = homQuaKhongPhaiCN();
            don(43, ngay, "APPROVED", false);
            don(44, ngay, "PENDING", false);

            assertThatThrownBy(() -> service.mienTru(43L, 99L, "x")).hasMessageContaining("không bị trừ");
            assertThatThrownBy(() -> service.mienTru(44L, 99L, "x")).hasMessageContaining("đã duyệt");
            assertThatThrownBy(() -> service.mienTru(43L, 99L, "")).hasMessageContaining("xin trước");
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Gửi 23:50 tối hôm trước (giờ VN) → xin trước; gửi 00:10 sáng ngày nghỉ → xin trong ngày, dù theo UTC vẫn là hôm trước")
        void xinTruocTinhTheoGioVN() {
            LocalDate ngay = ngayThuongSau(2);
            LeaveRequest khuya = new LeaveRequest();
            khuya.setLeaveDate(ngay);
            khuya.setSubmittedAt(luc(ngay.minusDays(1), 23, 50).withZoneSameInstant(ZoneId.of("UTC")));
            LeaveRequest sang = new LeaveRequest();
            sang.setLeaveDate(ngay);
            sang.setSubmittedAt(luc(ngay, 0, 10).withZoneSameInstant(ZoneId.of("UTC"))); // 17:10 UTC hôm trước

            assertThat(LeaveRequestService.xinTruoc(khuya)).isTrue();
            assertThat(LeaveRequestService.xinTruoc(sang)).isFalse();
        }

        @Test
        @DisplayName("Duyệt lại đơn xin trước mà ngày đó đã bị chốt không phép (−15) → hoàn 15, không trừ 10")
        void duyetLaiDonXinTruocSauChotVang() {
            LocalDate ngay = homQuaKhongPhaiCN();
            LeaveRequest r = don(21, ngay, "UNEXCUSED", true);
            r.setReason("Đi khám bệnh");
            r.setSubmittedAt(luc(ngay.minusDays(2), 9, 0));
            when(kpi.diemThucDaTru(eq(7L), eq("attendance"), startsWith("Vắng không phép ngày"), any(), eq(15))).thenReturn(15);

            service.approve(21L, 99L, null);

            assertThat(r.getStatus()).isEqualTo("APPROVED");
            assertThat(r.getKpiApplied()).isFalse();
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(15), any(), startsWith("Hoàn điểm vắng không phép"));
            verify(kpi, never()).updateKpiPoints(any(), any(), eq(-10), any(), any());
        }

        @Test
        @DisplayName("Thu hồi duyệt đơn xin trước (chưa trừ gì) ngày đã qua, không chấm công → không hoàn 10, chỉ −15")
        void thuHoiDonXinTruoc() {
            LocalDate ngay = homQuaKhongPhaiCN();
            LeaveRequest r = don(22, ngay, "APPROVED", false);
            r.setSubmittedAt(luc(ngay.minusDays(1), 10, 0));
            when(checkinRepo.findByUserIdAndCheckinTimeBetween(eq(7L), any(), any())).thenReturn(List.of());

            service.reject(22L, 99L, "Không có giấy xác nhận");

            assertThat(r.getStatus()).isEqualTo("UNEXCUSED");
            verify(kpi, never()).updateKpiPoints(any(), any(), eq(10), any(), any());
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(-15), any(), startsWith("Vắng không phép"));
        }

        @Test
        @DisplayName("Danh sách trả về cờ xinTruoc và điểm 0 cho đơn xin trước đã duyệt")
        void dtoXinTruoc() {
            LocalDate ngay = ngayThuongSau(2);
            LeaveRequest r = don(23, ngay, "APPROVED", false);
            r.setSubmittedAt(luc(ngay.minusDays(3), 9, 0));

            var dto = service.toDTO(r);

            assertThat(dto.getXinTruoc()).isTrue();
            assertThat(dto.getKpiPoints()).isZero();
        }

        @Test
        @DisplayName("Duyệt ngày đã bị chốt vắng không phép (−15) → hoàn đúng số đã trừ rồi −10, kết quả là nghỉ có phép")
        void duyetSauKhiDaChotVang() {
            LocalDate ngay = homQuaKhongPhaiCN();
            LeaveRequest r = don(9, ngay, "UNEXCUSED", true);
            when(kpi.diemThucDaTru(eq(7L), eq("attendance"), startsWith("Vắng không phép ngày"), any(), eq(15))).thenReturn(15);

            service.approve(9L, 99L, null);

            assertThat(r.getStatus()).isEqualTo("APPROVED");
            assertThat(r.getKpiApplied()).isTrue();
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(15), any(), startsWith("Hoàn điểm vắng không phép"));
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(-10), any(), anyString());
        }

        @Test
        @DisplayName("Lúc chốt vắng nhóm điểm chỉ còn 6đ (thực trừ −6) → duyệt chỉ hoàn 6, không hoàn dư")
        void duyetSauChotVangHoanDungSoThucTru() {
            LeaveRequest r = don(10, homQuaKhongPhaiCN(), "UNEXCUSED", true);
            when(kpi.diemThucDaTru(anyLong(), anyString(), anyString(), any(), anyInt())).thenReturn(6);

            service.approve(10L, 99L, null);

            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(6), any(), anyString());
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(-10), any(), anyString());
            assertThat(r.getStatus()).isEqualTo("APPROVED");
        }

        @Test
        @DisplayName("Từ chối đơn của ngày CHƯA tới → chỉ đổi trạng thái, để tác vụ cuối ngày tự xét")
        void tuChoiNgayChuaToi() {
            LeaveRequest r = don(2, LocalDate.now(VN).plusDays(3), "PENDING", false);
            service.reject(2L, 99L, "thiếu lý do");

            assertThat(r.getStatus()).isEqualTo("REJECTED");
            verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("Thu hồi duyệt đơn của ngày ĐÃ QUA mà hôm đó không chấm công → hoàn 10đ rồi thành vắng không phép −15đ")
        void thuHoiDuyetNgayDaQua() {
            LocalDate homQua = homQuaKhongPhaiCN();
            LeaveRequest r = don(3, homQua, "APPROVED", true);
            when(checkinRepo.findByUserIdAndCheckinTimeBetween(eq(7L), any(), any())).thenReturn(List.of());

            service.reject(3L, 99L, "không đúng quy trình");

            assertThat(r.getStatus()).isEqualTo("UNEXCUSED");
            assertThat(r.getKpiApplied()).isTrue();
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(10), any(), startsWith("Hoàn lại điểm đơn nghỉ"));
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(-15), any(), startsWith("Vắng không phép"));
        }

        @Test
        @DisplayName("Thu hồi duyệt ngày đã qua nhưng hôm đó CÓ chấm công → chỉ hoàn 10đ, không phạt vắng")
        void thuHoiNhungCoDiLam() {
            LeaveRequest r = don(4, homQuaKhongPhaiCN(), "APPROVED", true);
            CheckinLog c = new CheckinLog();
            c.setStatus("APPROVED");
            when(checkinRepo.findByUserIdAndCheckinTimeBetween(eq(7L), any(), any())).thenReturn(List.of(c));

            service.reject(4L, 99L, "Không có giấy xác nhận");

            assertThat(r.getStatus()).isEqualTo("REJECTED");
            verify(kpi, never()).updateKpiPoints(any(), any(), eq(-15), any(), any());
        }

        @Test
        @DisplayName("Không từ chối được bản ghi vắng không phép do máy ghi — tránh hoàn nhầm 10đ cho khoản trừ 15đ")
        void khongTuChoiVangKhongPhep() {
            don(5, homQuaKhongPhaiCN(), "UNEXCUSED", true);
            assertThatThrownBy(() -> service.reject(5L, 99L, "Sai ngày")).isInstanceOf(IllegalArgumentException.class);
            verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("Thứ Bảy vẫn là ngày công → vẫn nhận đơn xin vắng, không đụng điểm")
        void nhanDonThuBay() {
            com.trilong.kpibackend.modules.attendance.dto.LeaveRequestDTO dto =
                    new com.trilong.kpibackend.modules.attendance.dto.LeaveRequestDTO();
            dto.setLeaveDate(thuBaySau());
            dto.setReason("việc gia đình");

            LeaveRequest r = service.submit(7L, dto);

            assertThat(r.getStatus()).isEqualTo("PENDING");
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Duyệt đơn thứ Bảy → ghi có phép trên bảng công nhưng không trừ 10đ")
        void duyetDonThuBayKhongTru() {
            LeaveRequest r = don(8, thuBaySau(), "PENDING", false);
            service.approve(8L, 99L, null);

            assertThat(r.getStatus()).isEqualTo("APPROVED");
            assertThat(r.getKpiApplied()).isFalse();
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Từ chối đơn thứ Bảy đã qua, hôm đó không chấm công → ghi không phép nhưng không trừ 15đ")
        void tuChoiDonThuBayDaQua() {
            LeaveRequest r = don(9, thuBayTruoc(), "PENDING", false);
            when(checkinRepo.findByUserIdAndCheckinTimeBetween(eq(7L), any(), any())).thenReturn(List.of());

            service.reject(9L, 99L, "Không có giấy xác nhận");

            assertThat(r.getStatus()).isEqualTo("UNEXCUSED");
            assertThat(r.getKpiApplied()).isFalse();
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Hoàn −10đ cho đơn nghỉ thứ Bảy đã duyệt; đơn ngày thường giữ nguyên; chạy lại không hoàn trùng")
        void hoanDonNghiThuBay() {
            LocalDate tu = LocalDate.of(2026, 10, 11);
            LeaveRequest thuBay = don(10, LocalDate.of(2026, 10, 17), "APPROVED", true);
            LeaveRequest thuBayChuaTru = don(11, LocalDate.of(2026, 10, 24), "APPROVED", false);
            LeaveRequest thuSau = don(12, LocalDate.of(2026, 10, 16), "APPROVED", true);
            when(leaveRepo.findByLeaveDateBetweenAndStatusIn(eq(tu), any(), eq(List.of("APPROVED"))))
                    .thenReturn(List.of(thuBay, thuBayChuaTru, thuSau));

            assertThat(service.hoanDonNghiThuBay(tu)).isEqualTo(1);
            assertThat(service.hoanDonNghiThuBay(tu)).isZero();

            assertThat(thuBay.getKpiApplied()).isFalse();
            assertThat(thuSau.getKpiApplied()).isTrue();
            verify(kpi, times(1)).updateKpiPoints(eq(7L), eq("attendance"), eq(10), any(),
                    startsWith("Hoàn điểm đơn nghỉ thứ Bảy 17/10"));
            verifyNoMoreInteractions(kpi);
        }

        @Test
        @DisplayName("Hoàn mọi đơn có phép bị trừ theo luật cũ, đúng số thực trừ; giữ khoản trừ luật mới; chạy lại không hoàn trùng")
        void hoanDonCoPhepLuatCu() {
            LeaveRequest du10 = don(30, LocalDate.of(2026, 10, 5), "APPROVED", true);      // nhật ký −10
            LeaveRequest biSan = don(31, LocalDate.of(2026, 10, 6), "APPROVED", true);     // nhóm còn 4đ → thực trừ −4
            LeaveRequest truocNhatKy = don(32, LocalDate.of(2026, 8, 10), "APPROVED", true); // trước 21/08: không có nhật ký
            LeaveRequest luatMoi = don(33, LocalDate.of(2026, 11, 16), "APPROVED", true);  // gửi trong ngày, duyệt sau bản mới
            LeaveRequest xinTruoc = don(34, LocalDate.of(2026, 11, 17), "APPROVED", false); // chưa bị trừ
            when(leaveRepo.findByStatusOrderByLeaveDateAsc("APPROVED"))
                    .thenReturn(List.of(truocNhatKy, du10, biSan, luatMoi, xinTruoc));

            java.util.Map<String, Integer> nhatKyCu = java.util.Map.of("Nghỉ có phép ngày 05/10", 10, "Nghỉ có phép ngày 06/10", 4);
            when(kpi.diemThucDaTru(eq(7L), eq("attendance"), anyString(), any(), anyInt())).thenAnswer(i -> {
                String dauCau = i.getArgument(2);
                int macDinh = i.getArgument(4);
                if (dauCau.endsWith("— đơn gửi trong ngày nghỉ")) return dauCau.contains("16/11") ? 10 : macDinh;
                return nhatKyCu.getOrDefault(dauCau, macDinh);
            });

            assertThat(service.hoanDonCoPhepLuatCu()).isEqualTo(3);
            assertThat(service.hoanDonCoPhepLuatCu()).isZero();

            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(10), any(), startsWith("Hoàn điểm nghỉ có phép ngày 05/10"));
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(4), any(), startsWith("Hoàn điểm nghỉ có phép ngày 06/10"));
            verify(kpi).updateKpiPoints(eq(7L), eq("attendance"), eq(10), any(), startsWith("Hoàn điểm nghỉ có phép ngày 10/08"));
            verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), contains("16/11"));
            verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), contains("17/11"));
            assertThat(List.of(du10, biSan, truocNhatKy)).allMatch(r -> !r.getKpiApplied());
            assertThat(luatMoi.getKpiApplied()).isTrue();
        }

        @Test
        @DisplayName("Đơn cũ mà lúc trừ nhóm đã 0đ (thực trừ 0) → không cộng gì, chỉ bỏ cờ đã trừ")
        void hoanDonCuThucTruBangKhong() {
            LeaveRequest r = don(35, LocalDate.of(2026, 9, 14), "APPROVED", true);
            when(leaveRepo.findByStatusOrderByLeaveDateAsc("APPROVED")).thenReturn(List.of(r));
            when(kpi.diemThucDaTru(eq(7L), eq("attendance"), anyString(), any(), anyInt())).thenAnswer(i ->
                    ((String) i.getArgument(2)).endsWith("— đơn gửi trong ngày nghỉ") ? i.getArgument(4) : 0);

            assertThat(service.hoanDonCoPhepLuatCu()).isEqualTo(1);

            verify(kpi, never()).updateKpiPoints(any(), any(), anyInt(), any(), any());
            assertThat(r.getKpiApplied()).isFalse();
        }

        @Test
        @DisplayName("Chỉ người gửi mới hủy được đơn, và chỉ khi còn chờ duyệt")
        void huyDon() {
            don(6, LocalDate.now(VN).plusDays(1), "PENDING", false);
            assertThatThrownBy(() -> service.cancel(8L, 6L)).hasMessageContaining("không có quyền");

            don(7, LocalDate.now(VN).plusDays(1), "APPROVED", true);
            assertThatThrownBy(() -> service.cancel(7L, 7L)).hasMessageContaining("chờ duyệt");
        }
    }

    // ── Chốt vắng cuối ngày ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Chốt vắng không phép cuối ngày")
    class ChotNgay {

        private final LocalDate thuTu = LocalDate.of(2026, 9, 23);

        private User nguoi(long id, String vaiTro, String trangThai) {
            User u = User.builder().id(id).fullName("NS " + id).role(vaiTro).status(trangThai).build();
            u.setCreatedAt(ZonedDateTime.of(2026, 7, 1, 8, 0, 0, 0, VN));
            return u;
        }

        @Test
        @DisplayName("Chủ nhật → không chốt ai")
        void chuNhat() {
            assertThat(service.closeDay(LocalDate.of(2026, 9, 27))).isZero();
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Ngày nghỉ lễ (24/11/2026 nghỉ toàn quốc) → không chốt ai, không trừ điểm")
        void ngayNghiLe() {
            LocalDate le = LocalDate.of(2026, 11, 24);
            when(ngayLe.existsByNgay(le)).thenReturn(true);
            when(userRepository.findAll()).thenReturn(List.of(nguoi(1, "SALE", "ACTIVE")));
            when(checkinRepo.findByCheckinTimeBetween(any(), any())).thenReturn(List.of());

            assertThat(service.closeDay(le)).isZero();
            verify(leaveRepo, never()).save(any());
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Thứ Bảy → vẫn ghi vắng không phép cho bảng công nhưng không trừ điểm KPI")
        void thuBay() {
            when(userRepository.findAll()).thenReturn(List.of(nguoi(1, "SALE", "ACTIVE")));
            when(checkinRepo.findByCheckinTimeBetween(any(), any())).thenReturn(List.of());
            when(leaveRepo.findByUserIdAndLeaveDate(anyLong(), any())).thenReturn(Optional.empty());

            assertThat(service.closeDay(LocalDate.of(2026, 10, 17))).isEqualTo(1);

            ArgumentCaptor<LeaveRequest> luu = ArgumentCaptor.forClass(LeaveRequest.class);
            verify(leaveRepo).save(luu.capture());
            assertThat(luu.getValue().getStatus()).isEqualTo("UNEXCUSED");
            assertThat(luu.getValue().getKpiApplied()).isFalse();
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Chỉ phạt người vắng thật: bỏ qua Admin, người nghỉ việc, người đã chấm công, người có đơn được duyệt, người chưa vào công ty")
        void chiPhatNguoiVangThat() {
            User vang = nguoi(1, "SALE", "ACTIVE");
            User vanPhongVang = nguoi(2, "VAN_PHONG", "ACTIVE");   // Back-Office vẫn bị ghi vắng để tính công
            User admin = nguoi(3, "ADMIN", "ACTIVE");
            User nghiViec = nguoi(4, "SALE", "INACTIVE");
            User diLam = nguoi(5, "SALE", "ACTIVE");
            User coDon = nguoi(6, "SALE", "ACTIVE");
            User moiVao = nguoi(7, "SALE", "ACTIVE");
            moiVao.setCreatedAt(ZonedDateTime.of(2026, 9, 24, 8, 0, 0, 0, VN));
            User chamCongBiTuChoi = nguoi(8, "SALE", "ACTIVE");

            when(userRepository.findAll()).thenReturn(List.of(vang, vanPhongVang, admin, nghiViec, diLam, coDon, moiVao, chamCongBiTuChoi));

            CheckinLog hopLe = new CheckinLog(); hopLe.setUserId(5L); hopLe.setStatus("APPROVED");
            CheckinLog biTuChoi = new CheckinLog(); biTuChoi.setUserId(8L); biTuChoi.setStatus("REJECTED");
            when(checkinRepo.findByCheckinTimeBetween(any(), any())).thenReturn(List.of(hopLe, biTuChoi));

            LeaveRequest donDuyet = new LeaveRequest(); donDuyet.setUserId(6L); donDuyet.setStatus("APPROVED");
            when(leaveRepo.findByLeaveDate(thuTu)).thenReturn(List.of(donDuyet));
            when(leaveRepo.findByUserIdAndLeaveDate(anyLong(), any())).thenReturn(Optional.empty());

            int soNguoi = service.closeDay(thuTu);

            assertThat(soNguoi).isEqualTo(3); // người 1, 2, 8
            ArgumentCaptor<LeaveRequest> luu = ArgumentCaptor.forClass(LeaveRequest.class);
            verify(leaveRepo, times(3)).save(luu.capture());
            assertThat(luu.getAllValues()).extracting(LeaveRequest::getUserId).containsExactlyInAnyOrder(1L, 2L, 8L);
            assertThat(luu.getAllValues()).allMatch(r -> "UNEXCUSED".equals(r.getStatus()) && r.getKpiApplied());
            verify(kpi, times(3)).updateKpiPoints(anyLong(), eq("attendance"), eq(-15), any(), startsWith("Vắng không phép ngày 23/09"));
        }

        @Test
        @DisplayName("Chạy lại cùng ngày không phạt trùng")
        void chayLaiKhongTrung() {
            when(userRepository.findAll()).thenReturn(List.of(nguoi(1, "SALE", "ACTIVE")));
            when(checkinRepo.findByCheckinTimeBetween(any(), any())).thenReturn(List.of());
            LeaveRequest daChot = new LeaveRequest(); daChot.setUserId(1L); daChot.setStatus("UNEXCUSED");
            when(leaveRepo.findByLeaveDate(thuTu)).thenReturn(List.of(daChot));

            assertThat(service.closeDay(thuTu)).isZero();
            verifyNoInteractions(kpi);
        }

        @Test
        @DisplayName("Đơn còn CHỜ DUYỆT → không chốt vắng không phép, không trừ, đơn giữ nguyên trong hàng chờ")
        void donChoDuyetKhongBiChot() {
            when(userRepository.findAll()).thenReturn(List.of(nguoi(1, "SALE", "ACTIVE")));
            when(checkinRepo.findByCheckinTimeBetween(any(), any())).thenReturn(List.of());
            LeaveRequest cho = new LeaveRequest(); cho.setUserId(1L); cho.setStatus("PENDING"); cho.setKpiApplied(false);
            when(leaveRepo.findByLeaveDate(thuTu)).thenReturn(List.of(cho));
            when(leaveRepo.findByUserIdAndLeaveDate(1L, thuTu)).thenReturn(Optional.of(cho));

            assertThat(service.closeDay(thuTu)).isZero();
            assertThat(cho.getStatus()).isEqualTo("PENDING");
            verify(leaveRepo, never()).save(any());
            verifyNoInteractions(kpi);
        }
    }
}
