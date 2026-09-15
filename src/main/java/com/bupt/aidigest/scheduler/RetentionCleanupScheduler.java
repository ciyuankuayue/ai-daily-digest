package com.bupt.aidigest.scheduler;

import com.bupt.aidigest.repository.DailyDigestRepository;
import com.bupt.aidigest.repository.DigestItemRepository;
import com.bupt.aidigest.util.AppClock;
import java.time.LocalDate;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * G38 / D8：生命周期清理 —— 把「保留多久」从一句话变成可执行的代码。
 *
 * <p>D8 的三层划分（这是本类的全部依据，改动前务必先读那条决策）：
 * <ol>
 *   <li><b>索引条（article 行）</b>：标题 + URL + 发布时间 + 摘要，**永久保留**。
 *       它是年报/回溯的唯一依据，也是"这条内容已归档，以下是当年保存的摘要"这句话的出处；</li>
 *   <li><b>日报成品（daily_digest + digest_item）</b>：到期删除。
 *       它是**索引条的一个视图**，需要时可以按日期重新编排出来（D8 方案乙）；</li>
 *   <li><b>正文快照</b>：尚未建立（无 article_content 表），本轮不实现。</li>
 * </ol>
 *
 * <p>为什么默认关闭（cron = "-"）：现在库里只有几百行，清理属于**过早优化**。
 * 但它必须先写好，理由是 —— 纸面上写着"保留半年"而代码里没有任何实现，
 * 这件事本身比"没做"更危险：读文档的人会以为数据半年后自动消失，
 * 而实际上它**永远都在**。要么实现，要么在文档里标"未实施"，不能悬着。
 *
 * <p>开启前必须想清楚的一件事：日报一旦删除，用户转发出去的**日报页链接**就查不到了。
 * 这也是 D9 定「转发走原文 URL 而不是日报页」的原因 —— 原文 URL 指向源站，
 * 不受我们清理策略的影响。两个决策是配套的，别只改一个。
 */
@Slf4j
@Component
public class RetentionCleanupScheduler {

    private final DailyDigestRepository digestRepo;
    private final DigestItemRepository itemRepo;
    private final SchedulerLock lock;

    /** 日报成品保留天数。0 或负数 = 永不清理。 */
    private final int retentionDays;

    public RetentionCleanupScheduler(DailyDigestRepository digestRepo,
                                     DigestItemRepository itemRepo,
                                     SchedulerLock lock,
                                     @Value("${digest.retention.digest-days:180}") int retentionDays) {
        this.digestRepo = digestRepo;
        this.itemRepo = itemRepo;
        this.lock = lock;
        this.retentionDays = retentionDays;
    }

    /**
     * 清理过期日报。默认 cron = "-" 禁用，配了表达式才会跑。
     *
     * <p>删除顺序：先删子表（digest_item）再删主表（daily_digest）。
     * 反过来的话，主表行没了而子表还挂着，就是一批指向不存在日报的孤儿条目 ——
     * 它们永远不会被查出来，也永远不会消失。
     */
    @Transactional
    @Scheduled(cron = "${digest.retention.cron:-}")
    public void cleanup() {
        if (retentionDays <= 0) {
            log.info("[retention] digest-days = {} → 不清理（0/负数 = 永不删除）", retentionDays);
            return;
        }
        if (!lock.tryAcquire("retention")) {
            return;
        }
        LocalDate cutoff = AppClock.today().minusDays(retentionDays);
        List<Long> expired = digestRepo.findIdsBefore(cutoff);
        if (expired.isEmpty()) {
            log.info("[retention] 没有早于 {} 的日报，无需清理", cutoff);
            return;
        }
        int items = itemRepo.deleteByDigestIds(expired);
        int digests = digestRepo.deleteByIds(expired);
        log.info("[retention] 清理完成：删除 {} 期日报 / {} 条日报条目（早于 {}）。"
                        + "article 索引条不受影响（D8：索引条永久）",
                digests, items, cutoff);
    }
}
