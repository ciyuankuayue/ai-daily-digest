package com.bupt.aidigest.scheduler;

import java.net.InetAddress;
import java.time.Duration;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * G13：定时任务的多实例互斥锁。
 *
 * <p>问题：@Scheduled 的锁是**进程内**的。起两个实例（哪怕只是本地重启时
 * 新旧进程短暂并存），同一个 cron 就会被跑两遍 —— 抓取两遍、日报生成两遍。
 * 抓两遍的后果还算温和（去重 + 唯一索引挡住重复入库），
 * 但日报生成两遍意味着第二次会撞上 uk_digest_date，或者把用户已经在看的日报重排一遍。
 *
 * <p>做法：Redis SET key value NX EX —— 原子抢占 + 自动过期。
 * 为什么必须带过期时间：进程拿到锁之后崩了，锁就永远不释放，
 * 之后所有的实例都拿不到锁 —— **定时任务静默地再也不跑了**，比重复执行更可怕。
 * TTL 是"最多可能卡多久"的上界，这里给 15 分钟（正常一轮抓取 10 秒内结束）。
 *
 * <p>为什么不用 Redlock：那是为了**强一致**场景设计的复杂方案。
 * 这里的语义是"尽量只跑一次"，漏跑一次的代价（日报晚一点）也远小于
 * 引入一套分布式一致性协议带来的复杂度和故障面。够用就好，不要为了显得专业而上重武器。
 *
 * <p>Redis 挂了怎么办：**放行**（返回 true），不锁。
 * 理由见下 —— 这是本类最重要的一个决定。
 */
@Slf4j
@Component
public class SchedulerLock {

    private static final String PREFIX = "lock:digest:";
    private static final Duration TTL = Duration.ofMinutes(15);

    /** 锁的持有者标识。出现"谁占着锁不放"的时候，这个值就是唯一的排查线索。 */
    private final String owner;
    private final StringRedisTemplate redis;

    public SchedulerLock(StringRedisTemplate redis) {
        this.redis = redis;
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown-host";
        }
        this.owner = host + "#" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 尝试抢占任务锁。
     *
     * <p>Redis 不可用时的取舍（重要）：**选择放行而不是拒绝**。
     * 拒绝的话，Redis 一挂所有定时任务全部停摆 —— 一个辅助组件把主流程拖死了；
     * 放行的话，最坏是多实例重复跑一次，而重复跑的后果有去重指纹和 MySQL 唯一索引兜着。
     * 「辅助组件故障不应该阻断主流程」是这个取舍的依据。
     *
     * @return true = 抢到了，可以执行；false = 别的实例正在跑，本次跳过
     */
    public boolean tryAcquire(String task) {
        String key = PREFIX + task;
        try {
            Boolean acquired = redis.opsForValue()
                    .setIfAbsent(key, owner + "@" + System.currentTimeMillis(), TTL);
            boolean ok = Boolean.TRUE.equals(acquired);
            if (ok) {
                log.info("[lock] acquired {} by {}", key, owner);
            } else {
                log.info("[lock] {} already held by another instance, skip this round", key);
            }
            return ok;
        } catch (Exception e) {
            // Redis 连不上：降级放行。宁可重复跑一次，也不要让日报出不来。
            log.warn("[lock] Redis unavailable ({}), fail-open: task {} will run without lock",
                    e.getMessage(), task);
            return true;
        }
    }
}
