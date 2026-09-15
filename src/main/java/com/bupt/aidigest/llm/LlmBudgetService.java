package com.bupt.aidigest.llm;

import com.bupt.aidigest.util.AppClock;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.LocalDate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * J8：LLM 每日成本闸门。
 *
 * <p>为什么必须有这道闸：接真实 API 之后，**每一篇加工都是钱**。
 * 而这条链路每天自动跑一次，一旦出现"某个 bug 导致重复加工"或者"日报条目暴涨到 300 条"，
 * 没有闸门就是账单失控，而且是第二天早上才发现。
 * 额度这件事必须在**调用之前**卡住，不能指望事后对账。
 *
 * <p>为什么用 Redis 计数而不是数据库：
 * <ul>
 *   <li>这是**限流计数**，不是业务数据。丢了最坏结果是当天少加工几篇，可以接受；</li>
 *   <li>写库要给每条加工增加一次事务，为一个计数器不值；</li>
 *   <li>INCR 是原子的，并发下不会超发。</li>
 * </ul>
 *
 * <p><b>Redis 挂了怎么办 —— 放行。</b>这是刻意的取舍：预算的作用是"兜住失控的账单"，
 * 不是"保证服务正常"。Redis 挂掉时如果因为拿不到计数就拒绝加工，
 * 等于把 Redis 变成了强依赖，日报直接出不来 —— 一个省钱措施把主功能搞挂了，本末倒置。
 * 宁可超一点预算，也不能让日报出不来。
 */
@Slf4j
@Service
public class LlmBudgetService {

    /** 计数 key 保留 2 天：跨过当天即可，不需要长期留档 */
    private static final Duration TTL = Duration.ofDays(2);

    private final StringRedisTemplate redis;
    private final boolean llmEnabled;
    private final int dailyBudget;

    public LlmBudgetService(StringRedisTemplate redis,
                            @Value("${llm.enabled:false}") boolean llmEnabled,
                            @Value("${llm.daily-budget:50}") int dailyBudget) {
        this.redis = redis;
        this.llmEnabled = llmEnabled;
        this.dailyBudget = dailyBudget;
    }

    @PostConstruct
    public void logConfig() {
        log.info("[config] llm.enabled = {}（false = 走 Mock，不花钱）", llmEnabled);
        log.info("[config] llm.daily-budget = {}（{}）",
                dailyBudget, dailyBudget <= 0 ? "不限" : "每天最多加工这么多条");
    }

    /**
     * 申请额度。返回 true = 放行。
     *
     * <p>注意实现是**先加后判**：记的数可能略大于预算，多出来的部分正好反映"超支了多少"，
     * 是本该拦下却因为并发抢跑的请求 —— 这个数本身就是有用的排障信息。
     */
    public boolean tryConsume(int units) {
        if (!llmEnabled) {
            return true;   // 走 Mock 引擎，不产生真实费用，不该被预算拦住
        }
        if (dailyBudget <= 0) {
            return true;   // 0 = 不限（显式的不限，不是忘了配）
        }
        String key = keyOfToday();
        try {
            Long used = redis.opsForValue().increment(key, units);
            if (used != null && used == units) {
                // 第一次写入才设过期，避免每次调用都刷一遍 TTL 让它永不过期
                redis.expire(key, TTL);
            }
            if (used != null && used > dailyBudget) {
                log.warn("[llm-budget] 今日预算耗尽：已用 {} / {}，本次及后续条目不加工", used, dailyBudget);
                return false;
            }
            return true;
        } catch (Exception e) {
            // Redis 不可用 → 放行。理由见类注释：预算是省钱措施，不能反向变成可用性瓶颈。
            log.warn("[llm-budget] 预算计数不可用（{}），本次放行", e.getMessage());
            return true;
        }
    }

    /** 今天已用额度。查不到 = 0（拿不到就当没用，同上：不让它阻塞主流程）。 */
    public long usedToday() {
        try {
            String v = redis.opsForValue().get(keyOfToday());
            return v == null ? 0L : Long.parseLong(v);
        } catch (Exception e) {
            return 0L;
        }
    }

    private String keyOfToday() {
        return "llm:budget:" + AppClock.today();
    }
}
