package com.bupt.aidigest.service;

import com.bupt.aidigest.model.SourceArticle;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * M3：Redis 指纹去重闸门。
 *
 * <p>痛点：RSS 源永远返回"最近 N 条"，同一篇文章每次抓取都会再次出现。
 * 没有去重 → 下游（LLM 摘要、推送）对同一篇文章反复干活、反复推送。
 *
 * <p>核心命令 SETNX（SET if Not eXists）：key 不存在才写入并返回 true。
 * "抢到 = 第一次见 = 新文章放行；没抢到 = 见过 = 拦下"。天然幂等。
 *
 * <p>面试落点：
 * 1. 为什么用 SETNX 而不是先 GET 再 SET？—— 两步之间有间隙，并发下两个请求
 *    可能同时 GET 到"不存在"然后都放行（判重失效）；SETNX 一条命令原子完成，
 *    Redis 命令处理是单线程的，不存在并发间隙。
 * 2. 为什么必须设 TTL？—— 指纹永久留存量会一直涨，撑爆 Redis 内存；
 *    3 天足够覆盖 RSS 源的"最近 N 条"回看窗口。
 * 3. 这就是分布式锁的雏形：SETNX + 过期时间 + 唯一值 = 简版分布式锁，
 *    M3 的缓存击穿重建用的就是同一把武器。
 */
@Slf4j
@Service
public class DedupService {

    /** 指纹 key 前缀：业务隔离，避免和其它功能的 key 撞名 */
    private static final String KEY_PREFIX = "dedup:article:";

    /**
     * 指纹保留时长。**必须大于抓取时间窗**（G29-C）。
     *
     * <p>为什么：选了「窗口放宽到 72h、新鲜度交给去重指纹」这条路线之后，
     * 指纹就成了阻挡旧闻重复出现的**主要手段**。若 TTL < 窗口，就会出现
     * 「窗口说可以进、指纹早已过期」的重叠区，同一条内容隔几天又冒出来。
     *
     * <p>注意：**正确性由 MySQL 的 uk_fingerprint 唯一索引永久兜底**，
     * TTL 即使偏小也不会导致重复入库。TTL 调大是为了另外两件事：
     * ① 让 `newCount` 这个指标真实反映「今天新抓到的」而不是虚高；
     * ② 省掉每天一批无谓的 `findExistingFingerprints` 数据库查询。
     *
     * <p>改成 public 是为了让 DigestService 在启动时校验这个约束 ——
     * 隐式耦合不写成就绪检查，迟早有人改了窗口忘了改它。
     */
    public static final Duration FINGERPRINT_TTL = Duration.ofDays(7);

    private final StringRedisTemplate redis;

    public DedupService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 判断一篇文章是不是第一次见。
     *
     * @return true  = SETNX 抢到了（第一次见，放行）
     *         false = key 已存在（见过，拦下）
     */
    public boolean isNew(SourceArticle article) {
        String key = KEY_PREFIX + article.getId();
        Boolean first = redis.opsForValue().setIfAbsent(key, article.getSourceId(), FINGERPRINT_TTL);
        return Boolean.TRUE.equals(first);
    }
}
