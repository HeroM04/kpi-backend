package com.trilong.kpibackend.core.utils;

import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Đổi link Facebook RÚT GỌN ({@code facebook.com/share/p/…}, nút "Sao chép liên
 * kết" trên điện thoại) thành link THẲNG tới bài ({@code story.php?story_fbid=…&id=…}).
 *
 * <p>10/12/2026: người duyệt bài đăng mở liên tiếp vài chục link rút gọn thì
 * Facebook chặn tạm tài khoản của họ ("Bạn tạm thời bị chặn… sử dụng quá
 * nhanh") — mỗi lần mở là một lần Facebook phải giải link rút gọn, tính vào
 * giới hạn của tài khoản đang xem. Hơn 2/3 link Facebook nhân sự dán là loại
 * này. Máy chủ giải sẵn mỗi link một lần lúc nhận bài, người duyệt mở thẳng
 * bài viết, không qua bước giải link nữa.
 *
 * <p>Giải không được (mạng, Facebook đòi đăng nhập, bài đã xóa) thì giữ link
 * gốc — không bao giờ làm hỏng link nhân sự đã dán.
 */
@Slf4j
public final class LinkFacebook {

    private LinkFacebook() {}

    private static final Pattern RUT_GON = Pattern.compile(
            "^https?://(www\\.|m\\.|web\\.)?facebook\\.com/share/", Pattern.CASE_INSENSITIVE);

    private static final Pattern STORY = Pattern.compile(
            "^https?://(www\\.|m\\.|web\\.)?facebook\\.com/story\\.php\\?", Pattern.CASE_INSENSITIVE);

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /** Link dạng facebook.com/share/… (p, r, v…) — phải qua Facebook giải mới ra bài. */
    public static boolean laRutGon(String link) {
        return link != null && RUT_GON.matcher(link.trim()).find();
    }

    /**
     * Bỏ phần đuôi Facebook gắn thêm khi chuyển hướng từ link rút gọn
     * ({@code rdid}, {@code share_url}, {@code mibextid}…): mở link còn đuôi đó
     * Facebook vẫn coi là một lần mở link chia sẻ. Chỉ giữ {@code story_fbid} và
     * {@code id}. Link không phải story.php thì trả nguyên.
     */
    public static String gonLinkBai(String link) {
        if (link == null || !STORY.matcher(link.trim()).find()) return link;
        String s = link.trim();
        String query = s.substring(s.indexOf('?') + 1);
        int thang = query.indexOf('#');
        if (thang >= 0) query = query.substring(0, thang);
        Map<String, String> thamSo = new LinkedHashMap<>();
        for (String cap : query.split("&")) {
            int bang = cap.indexOf('=');
            if (bang <= 0) continue;
            String ten = cap.substring(0, bang);
            if (ten.equals("story_fbid") || ten.equals("id")) {
                thamSo.put(ten, URLDecoder.decode(cap.substring(bang + 1), StandardCharsets.UTF_8));
            }
        }
        String bai = thamSo.get("story_fbid");
        String trang = thamSo.get("id");
        if (bai == null || trang == null || bai.isBlank() || trang.isBlank()) return link;
        return "https://www.facebook.com/story.php?story_fbid=" + bai + "&id=" + trang;
    }

    /**
     * Hỏi Facebook link rút gọn trỏ tới đâu (không mở bài, chỉ đọc lệnh chuyển
     * hướng). Trả link thẳng đã gọn, hoặc {@code null} nếu không giải được.
     */
    public static String giaiRutGon(String link) {
        if (!laRutGon(link)) return null;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(link.trim()))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .header("Accept-Language", "vi-VN,vi;q=0.9")
                    .header("Sec-Fetch-Mode", "navigate")
                    .GET()
                    .build();
            HttpResponse<Void> res = HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            if (res.statusCode() / 100 != 3) return null;
            String toi = res.headers().firstValue("Location").orElse(null);
            if (toi == null || laRutGon(toi) || toi.contains("/login")) return null;
            String gon = gonLinkBai(toi);
            // Chỉ nhận đích là một bài / video cụ thể trên facebook.com
            return gon != null && gon.matches("(?i)^https://(www\\.|m\\.|web\\.)?facebook\\.com/.+") ? gon : null;
        } catch (Exception e) {
            log.info("[LinkFacebook] Không giải được {}: {}", link, e.getMessage());
            return null;
        }
    }

    /** Link nên lưu: rút gọn thì giải ra link thẳng, story.php thì bỏ đuôi; hỏng thì giữ nguyên. */
    public static String chuanHoa(String link) {
        if (link == null || link.isBlank()) return link;
        if (laRutGon(link)) {
            String thang = giaiRutGon(link);
            return thang != null ? thang : link.trim();
        }
        return gonLinkBai(link.trim());
    }
}
