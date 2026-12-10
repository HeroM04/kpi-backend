package com.trilong.kpibackend.modules.post.scheduler;

import com.trilong.kpibackend.core.utils.LinkFacebook;
import com.trilong.kpibackend.modules.post.entity.SocialPost;
import com.trilong.kpibackend.modules.post.repository.SocialPostRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Giải ngầm link Facebook rút gọn của bài đăng CHỜ DUYỆT thành link thẳng tới bài
 * (xem {@link LinkFacebook}) để người duyệt mở liên tiếp nhiều bài mà Facebook
 * không chặn tài khoản của họ.
 *
 * <p>Làm ngầm, cứ 2 phút một lượt, mỗi lượt tối đa {@link #MOI_LUOT} bài, mỗi bài
 * cách nhau 1,5 giây — nhân sự gửi bài không phải chờ, và máy chủ không dồn dập
 * hỏi Facebook. Bài giải không được thì ghi nhớ để không hỏi lại mãi (khởi động
 * lại máy chủ thì thử lại một lần); link gốc vẫn giữ nguyên, mở vẫn được.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GiaiLinkFacebookScheduler {

    static final int MOI_LUOT = 30;

    private final SocialPostRepository socialPostRepository;

    /** Id bài đã thử giải mà không được — không thử lại cho tới lần khởi động sau. */
    private final Set<Long> khongGiaiDuoc = ConcurrentHashMap.newKeySet();

    @Scheduled(initialDelay = 60_000, fixedDelay = 120_000)
    public void giaiLinkChoDuyet() {
        List<SocialPost> can = socialPostRepository
                .findByStatusAndLinkContainingIgnoreCase("PENDING", "facebook.com/share/")
                .stream()
                .filter(p -> LinkFacebook.laRutGon(p.getLink()) && !khongGiaiDuoc.contains(p.getId()))
                .limit(MOI_LUOT)
                .toList();
        if (can.isEmpty()) return;

        int duoc = 0;
        for (SocialPost p : can) {
            String thang = LinkFacebook.giaiRutGon(p.getLink());
            if (thang == null) {
                khongGiaiDuoc.add(p.getId());
            } else {
                // Đọc lại bài: Admin có thể vừa duyệt / sửa link trong lúc đang chờ
                SocialPost moi = socialPostRepository.findById(p.getId()).orElse(null);
                if (moi != null && p.getLink().equals(moi.getLink())) {
                    moi.setLink(thang);
                    socialPostRepository.save(moi);
                    duoc++;
                }
            }
            try {
                Thread.sleep(1_500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.info("[LinkFacebook] Giải {}/{} link rút gọn của bài chờ duyệt", duoc, can.size());
    }
}
