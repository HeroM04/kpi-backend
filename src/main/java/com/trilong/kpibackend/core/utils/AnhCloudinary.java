package com.trilong.kpibackend.core.utils;

/**
 * Xin Cloudinary bản ảnh đã thu nhỏ bằng cách chèn phép biến đổi vào link
 * ({@code …/image/upload/<biến đổi>/v123/…}). Cloudinary tự làm và lưu sẵn bản
 * đó, máy chủ mình chỉ tải về bản nhỏ.
 *
 * <p>10/12/2026: Render đình chỉ máy chủ vì hết 5 GB băng thông gửi đi. 8,5 GB
 * trong số đó là ảnh bài đăng gửi sang Gemini để chấm điểm: ảnh chụp màn hình
 * PNG nặng trung bình 1,7 MB (có ảnh 4,4 MB), mã base64 thành ~2,3 MB, mỗi lần
 * mở chi tiết bài trên web là gửi lại. Bản {@link #BAN_CHO_AI} chỉ ~150 KB mà
 * chữ trên ảnh vẫn đọc được.
 */
public final class AnhCloudinary {

    private AnhCloudinary() {}

    /**
     * Bản gửi cho AI đọc: JPEG, ngang tối đa 1024 px, cao tối đa 3072 px (ảnh
     * chụp cuộn dài vẫn đọc được chữ), chất lượng "eco". Ảnh nhỏ hơn không bị
     * phóng to ({@code c_limit}).
     */
    public static final String BAN_CHO_AI = "c_limit,w_1024,h_3072,q_auto:eco,f_jpg";

    private static final String UPLOAD = "/image/upload/";

    /** Link có phải ảnh trên Cloudinary (đổi được kích thước) không. */
    public static boolean laCloudinary(String url) {
        return url != null && url.contains("res.cloudinary.com/") && url.contains(UPLOAD);
    }

    /**
     * Link bản đã biến đổi; link không phải Cloudinary thì trả nguyên. Đã có
     * đúng phép biến đổi này thì không chèn lần nữa.
     */
    public static String banBienDoi(String url, String bienDoi) {
        if (!laCloudinary(url) || bienDoi == null || bienDoi.isBlank()) return url;
        String s = url.trim();
        int i = s.indexOf(UPLOAD) + UPLOAD.length();
        if (s.startsWith(bienDoi + "/", i)) return s;
        return s.substring(0, i) + bienDoi + "/" + s.substring(i);
    }
}
