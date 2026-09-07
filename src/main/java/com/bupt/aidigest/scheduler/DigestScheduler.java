package com.bupt.aidigest.scheduler;

import com.bupt.aidigest.service.DigestService;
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

    private final DigestService digestService;

    public DigestScheduler(DigestService digestService) {
        this.digestService = digestService;
    }

    /** 每 4 小时跑一次；M4 接入 LLM 后这里会变成"抓取 -> 去重 -> 浓缩 -> 存 -> 推"全流程。 */
    @Scheduled(cron = "0 0 */4 * * *")
    public void runDailyDigest() {
        log.info("[scheduler] cron triggered");
        digestService.fetchAllConcurrently();
    }
}
