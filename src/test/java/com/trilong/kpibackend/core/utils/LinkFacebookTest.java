package com.trilong.kpibackend.core.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LinkFacebookTest {

    @Test
    @DisplayName("Nhận ra link rút gọn facebook.com/share/…")
    void laRutGon() {
        assertTrue(LinkFacebook.laRutGon("https://www.facebook.com/share/p/1AM98UyLhW/?mibextid=wwXIfr"));
        assertTrue(LinkFacebook.laRutGon("https://m.facebook.com/share/r/abc/"));
        assertTrue(LinkFacebook.laRutGon("  https://facebook.com/share/v/xyz  "));
        assertFalse(LinkFacebook.laRutGon("https://www.facebook.com/story.php?story_fbid=1&id=2"));
        assertFalse(LinkFacebook.laRutGon("https://www.tiktok.com/@a/video/1"));
        assertFalse(LinkFacebook.laRutGon(null));
    }

    @Test
    @DisplayName("story.php sau chuyển hướng: bỏ rdid / share_url / mibextid, giữ story_fbid + id")
    void gonLinkBai() {
        String sauChuyenHuong = "https://www.facebook.com/story.php?story_fbid=1478745097790230&id=100069642623609"
                + "&mibextid=wwXIfr&rdid=kvmm9H6GjlYXOrta&share_url=https%3A%2F%2Fwww.facebook.com%2Fshare%2Fp%2F1AM98UyLhW%2F";
        assertEquals("https://www.facebook.com/story.php?story_fbid=1478745097790230&id=100069642623609",
                LinkFacebook.gonLinkBai(sauChuyenHuong));
    }

    @Test
    @DisplayName("Link khác hoặc story.php thiếu tham số thì giữ nguyên")
    void giuNguyen() {
        String posts = "https://www.facebook.com/abc/posts/pfbid02xyz";
        assertEquals(posts, LinkFacebook.gonLinkBai(posts));
        String thieu = "https://www.facebook.com/story.php?story_fbid=123";
        assertEquals(thieu, LinkFacebook.gonLinkBai(thieu));
        assertNull(LinkFacebook.gonLinkBai(null));
        assertEquals("", LinkFacebook.gonLinkBai(""));
    }

    @Test
    @DisplayName("Không phải link rút gọn thì không hỏi Facebook")
    void khongGiai() {
        assertNull(LinkFacebook.giaiRutGon("https://www.facebook.com/story.php?story_fbid=1&id=2"));
        assertNull(LinkFacebook.giaiRutGon(""));
    }
}
