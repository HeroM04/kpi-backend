package com.trilong.kpibackend.core.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AnhCloudinaryTest {

    private static final String GOC =
            "https://res.cloudinary.com/dckyblfat/image/upload/v1796442325/kpi-system/963ad496-ae0d-4415-9815-1c69da605e9d.png";

    @Test
    @DisplayName("Chèn phép biến đổi ngay sau /image/upload/")
    void chenBienDoi() {
        assertEquals(
                "https://res.cloudinary.com/dckyblfat/image/upload/c_limit,w_1024,h_3072,q_auto:eco,f_jpg"
                        + "/v1796442325/kpi-system/963ad496-ae0d-4415-9815-1c69da605e9d.png",
                AnhCloudinary.banBienDoi(GOC, AnhCloudinary.BAN_CHO_AI));
    }

    @Test
    @DisplayName("Đã có đúng phép biến đổi thì không chèn lần nữa")
    void khongChenHaiLan() {
        String mot = AnhCloudinary.banBienDoi(GOC, AnhCloudinary.BAN_CHO_AI);
        assertEquals(mot, AnhCloudinary.banBienDoi(mot, AnhCloudinary.BAN_CHO_AI));
    }

    @Test
    @DisplayName("Link không phải Cloudinary hoặc rỗng thì giữ nguyên")
    void giuNguyen() {
        String khac = "https://example.com/image/upload/a.png";
        assertSame(khac, AnhCloudinary.banBienDoi(khac, AnhCloudinary.BAN_CHO_AI));
        assertNull(AnhCloudinary.banBienDoi(null, AnhCloudinary.BAN_CHO_AI));
        assertEquals("", AnhCloudinary.banBienDoi("", AnhCloudinary.BAN_CHO_AI));
        assertFalse(AnhCloudinary.laCloudinary("https://res.cloudinary.com/x/video/upload/v1/a.mp4"));
    }
}
