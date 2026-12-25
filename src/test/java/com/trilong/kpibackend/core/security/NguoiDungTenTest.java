package com.trilong.kpibackend.core.security;

import com.trilong.kpibackend.modules.battle.controller.FieldBattleController;
import com.trilong.kpibackend.modules.battle.dto.SubmitFieldBattleDTO;
import com.trilong.kpibackend.modules.battle.entity.FieldBattle;
import com.trilong.kpibackend.modules.battle.service.FieldBattleService;
import com.trilong.kpibackend.modules.deal.controller.DealController;
import com.trilong.kpibackend.modules.deal.dto.SubmitDealDTO;
import com.trilong.kpibackend.modules.deal.entity.Deal;
import com.trilong.kpibackend.modules.deal.service.DealService;
import com.trilong.kpibackend.modules.post.controller.SocialPostController;
import com.trilong.kpibackend.modules.post.dto.SubmitPostDTO;
import com.trilong.kpibackend.modules.post.entity.SocialPost;
import com.trilong.kpibackend.modules.post.service.SocialPostService;
import com.trilong.kpibackend.modules.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Admin "thêm tay" trên web phải ghi cho người được chọn, không ghi vào tên Admin. */
class NguoiDungTenTest {

    private final UserPrincipal admin = UserPrincipal.builder().userId(1L).role("ADMIN").build();
    private final UserPrincipal sale = UserPrincipal.builder().userId(7L).role("SALE").build();
    private final User nhanSu = User.builder().id(9L).fullName("Sale B").build();

    @Test
    @DisplayName("Không chọn ai (app gửi) → chính người đang đăng nhập")
    void khongChon() {
        assertThat(sale.nguoiDungTen(null)).isEqualTo(7L);
        assertThat(sale.nguoiDungTen(7L)).isEqualTo(7L);
        assertThat(admin.nguoiDungTen(null)).isEqualTo(1L);
    }

    @Test
    @DisplayName("Admin chọn nhân sự → đúng nhân sự đó")
    void adminChon() {
        assertThat(admin.nguoiDungTen(9L)).isEqualTo(9L);
    }

    @Test
    @DisplayName("Nhân sự, trưởng phòng gửi hộ người khác → báo lỗi, không ghi gì")
    void nguoiKhacGuiHo() {
        UserPrincipal truongPhong = UserPrincipal.builder().userId(8L).role("TRUONG_PHONG").build();
        for (UserPrincipal ai : new UserPrincipal[]{sale, truongPhong}) {
            assertThatThrownBy(() -> ai.nguoiDungTen(9L)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("Ba đường thêm tay: thực chiến, bài đăng, chốt căn đều ghi cho người được chọn")
    void baDuongThemTay() {
        FieldBattleService thucChien = mock(FieldBattleService.class);
        when(thucChien.submitBattle(anyLong(), any())).thenReturn(FieldBattle.builder().id(1L).user(nhanSu).build());
        SubmitFieldBattleDTO bc = new SubmitFieldBattleDTO();
        bc.setUserId(9L);
        new FieldBattleController(thucChien).submitBattle(admin, bc);
        verify(thucChien).submitBattle(9L, bc);

        SocialPostService baiDang = mock(SocialPostService.class);
        when(baiDang.submitPost(anyLong(), any(), anyBoolean())).thenReturn(SocialPost.builder().id(1L).user(nhanSu).build());
        SubmitPostDTO bai = new SubmitPostDTO();
        bai.setUserId(9L);
        new SocialPostController(baiDang).submitPost(admin, bai);
        verify(baiDang).submitPost(eq(9L), eq(bai), eq(true));

        DealService chotCan = mock(DealService.class);
        when(chotCan.submitDeal(anyLong(), any())).thenReturn(Deal.builder().id(1L).user(nhanSu).build());
        SubmitDealDTO can = new SubmitDealDTO();
        can.setUserId(9L);
        new DealController(chotCan).submitDeal(admin, can);
        verify(chotCan).submitDeal(9L, can);
    }

    @Test
    @DisplayName("Nhân sự gửi bài từ app → vẫn bắt ảnh như cũ (không được coi là Admin nhập tay)")
    void nhanSuGuiBai() {
        SocialPostService baiDang = mock(SocialPostService.class);
        when(baiDang.submitPost(anyLong(), any(), anyBoolean())).thenReturn(SocialPost.builder().id(1L).user(nhanSu).build());
        SubmitPostDTO bai = new SubmitPostDTO();
        new SocialPostController(baiDang).submitPost(sale, bai);
        verify(baiDang).submitPost(eq(7L), eq(bai), eq(false));
    }
}
