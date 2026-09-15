package com.bupt.aidigest.scheduler;

import com.bupt.aidigest.util.AppClock;

import com.bupt.aidigest.model.DailyDigestView;
import com.bupt.aidigest.service.DailyDigestFacade;
import com.bupt.aidigest.service.DigestService;
import java.time.LocalDate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * M2：定时触发。
 *
 * <p>面试落点：
 * 1. @EnableScheduling 在主类上开总闸，@Scheduled 只管单方法 —— 谁开的、谁触发的要能说清；
 * 2. 这里只做"到点喊人"，真正的活（并发抓取）在 DigestService —— 调度与业务分离；
 * 3. 定时任务是单线程的：如果这个方法跑超过 cron 间隔，下一次触发会被跳过（不会重入），
 *    这是 @Scheduled 默认行为，理解它才能解释"为什么抓取慢了不会叠任务"。
 */
@Slf4j
@Component
public class DigestScheduler {

    /**
     * G13：两档共用一把锁，而不是各用各的。
     *
     * <p>原因：两档写的是**同一张表里的同一行**（daily_digest 按日期唯一）。
     * 若各用一把锁，理论上早档和晚档能同时进来，然后互相 delete-insert 对方的日报条目。
     * 锁的粒度应该跟着**要保护的资源**走，而不是跟着方法走 ——
     * 两个方法抢同一份数据，就该共用一把锁。
     */
    private static final String LOCK_KEY = "daily-run";

    private final DigestService digestService;
    private final DailyDigestFacade digestFacade;
    private final SchedulerLock schedulerLock;

    public DigestScheduler(DigestService digestService,
                           DailyDigestFacade digestFacade,
                           SchedulerLock schedulerLock) {
        this.digestService = digestService;
        this.digestFacade = digestFacade;
        this.schedulerLock = schedulerLock;
    }

    /**
     * 早间档：默认每天 07:00。完整链路 = 抓取 → **编排成日报**。
     *
     * <p>cron 为什么外置到配置而不是写死：出报时间是要跟着作息和时区调的，
     * 写死在代码里意味着每次调整都要改代码、重新编译、重新发版。
     *
     * <p>注意：**触发时间 ≠ 出报时间**。07:00 出报，意味着任务要提前启动，
     * 提前量 = 抓取耗时 + LLM 摘要耗时 + 余量。调这个 cron 时要把提前量算进去。
     *
     * <p>G03：抓完之后必须紧接着编排日报。之前只有抓取，抓完的结果散在 article 表里，
     * 系统里根本不存在「今天的日报」这个东西 —— LLM 也就无从下手（它不知道要加工哪些）。
     * 编排这一步是 LLM 的**前置输入**，不是收尾动作。
     */
    @Scheduled(cron = "${digest.cron.morning:0 0 7 * * *}")
    public void runMorningDigest() {
        log.info("[scheduler] morning cron triggered");
        // G13：多实例互斥。拿不到锁说明别的实例正在跑，本次直接返回。
        if (!schedulerLock.tryAcquire(LOCK_KEY)) {
            return;
        }
        digestService.fetchAllConcurrently();
        DailyDigestView view = digestFacade.generateSafely(AppClock.today());
        log.info("[scheduler] morning digest: date={} status={} items={} degraded={}",
                view.date(), view.status(), view.itemCount(), view.degraded());
    }

    /**
     * 晚间档：默认禁用。
     *
     * <p>默认值 "-" 是 Spring 的 {@code Scheduled.CRON_DISABLED} —— 表示「这个触发器不启用」。
     * 需要开第二档时，只改配置（`digest.cron.evening: 0 0 21 * * *`）即可，不用动代码、不用新建方法。
     * 这就是「先做一档，但保留扩展性」的做法：扩展点在配置里，不在代码结构里。
     *
     * <p>开这一档要考虑的代价（不是技术问题，是设计问题）：
     * 抓取次数 ×2、LLM 调用 ×2（真接 API 就是钱 ×2）、去重窗口需要重新切分，
     * 否则晚间档与次日早间档会重复收录同一批文章。
     */
    @Scheduled(cron = "${digest.cron.evening:-}")
    public void runEveningDigest() {
        log.info("[scheduler] evening cron triggered");
        if (!schedulerLock.tryAcquire(LOCK_KEY)) {
            return;
        }
        digestService.fetchAllConcurrently();
        DailyDigestView view = digestFacade.generateSafely(AppClock.today());
        log.info("[scheduler] evening digest: date={} status={} items={}",
                view.date(), view.status(), view.itemCount());
    }
}
