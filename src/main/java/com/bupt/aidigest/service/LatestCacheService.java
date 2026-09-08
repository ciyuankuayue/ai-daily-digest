package com.bupt.aidigest.service;

import com.bupt.aidigest.model.FetchResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * M3：latest 摘要缓存 —— 缓存三兄弟（穿透/击穿/雪崩）的实战落点。
 *
 * <p>读路径：GET /api/digest/latest
 *   ① 先查缓存（Redis GET）→ 命中直接返回，不惊动源站；
 *   ② 未命中 → SETNX 抢互斥锁 → 同一时刻只放一个请求回源重建（防击穿）；
 *   ③ 抢不到锁的线程：短暂等待重试读缓存 → 等不到才自己重建（兜底）；
 *   ④ 重建完成 → 写缓存，TTL = 30min + 随机 0~5min（防雪崩：过期时间打散）。
 *
 * <p>面试落点：
 * - 为什么这里要互斥锁？latest 是热点 key（所有人都读它），过期瞬间若有
 *   N 个请求同时未命中，没锁就有 N 个请求同时回源抓取 —— 这就是击穿。
 * - 为什么 TTL 加随机？如果一批 key 同一时刻写入、同一时刻过期，
 *   过期瞬间请求洪峰全部打到源站 —— 这就是雪崩。
 * - 穿透是什么？查一个"从来不存在"的数据，缓存永远不可能有，每次都打源站。
 *   本接口 key 固定不存在此风险；如果以后加"按 id 查文章"，就要防
 *   （缓存空值 or 布隆过滤器）。
 */
@Slf4j
@Service
public class LatestCacheService {

    /** 缓存 key：存最近一次抓取结果的 JSON */
    private static final String CACHE_KEY = "digest:latest:result";
    /** 重建互斥锁 key：防击穿 */
    private static final String LOCK_KEY = "digest:latest:rebuild-lock";
    /** 锁自动过期时间：持锁线程挂了锁也会自己释放，不会死锁 */
    private static final Duration LOCK_TTL = Duration.ofSeconds(15);
    /** 缓存基础 TTL：30 分钟 */
    private static final Duration BASE_TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final DigestService digestService;
    private final ObjectMapper objectMapper;

    public LatestCacheService(StringRedisTemplate redis,
                              DigestService digestService,
                              ObjectMapper objectMapper) {
        this.redis = redis;
        this.digestService = digestService;
        this.objectMapper = objectMapper;
    }

    /**
     * 缓存响应：fromCache=true 表示命中缓存（没打源站），false 表示刚回源重建。
     */
    public record LatestResponse(boolean fromCache, List<FetchResult> data) {}

    public LatestResponse getLatest() {
        // ① 先查缓存
        String cached = redis.opsForValue().get(CACHE_KEY);
        if (cached != null) {
            List<FetchResult> data = deserialize(cached);
            if (data != null) {
                log.info("[latest] cache HIT");
                return new LatestResponse(true, data);
            }
            // 缓存内容损坏 → 当作未命中，删掉继续走重建
            redis.delete(CACHE_KEY);
        }

        log.info("[latest] cache MISS, trying rebuild lock");
        // ② 未命中 → 互斥重建（防击穿：同一时刻只放一个请求回源）
        Boolean gotLock = redis.opsForValue().setIfAbsent(LOCK_KEY, "1", LOCK_TTL);
        if (Boolean.TRUE.equals(gotLock)) {
            try {
                return rebuild();
            } finally {
                redis.delete(LOCK_KEY); // 用完立刻释放，不等 TTL 自然过期
            }
        }

        // ③ 没抢到锁：等持锁者写完缓存，短暂重试读
        for (int i = 0; i < 3; i++) {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            String retry = redis.opsForValue().get(CACHE_KEY);
            if (retry != null) {
                List<FetchResult> data = deserialize(retry);
                if (data != null) {
                    log.info("[latest] cache HIT after {} retry", i + 1);
                    return new LatestResponse(true, data);
                }
            }
        }

        // ④ 兜底：等不到就自己重建 —— 宁可多打一次源，也不能让用户空手而归
        log.info("[latest] lock wait timeout, rebuild directly");
        return rebuild();
    }

    /** 回源重建：真正执行一次抓取 → 写缓存（TTL 加随机，防雪崩）。 */
    private LatestResponse rebuild() {
        List<FetchResult> fresh = digestService.fetchAllConcurrently();
        long ttlSeconds = BASE_TTL.toSeconds() + ThreadLocalRandom.current().nextLong(300);
        try {
            redis.opsForValue().set(CACHE_KEY, objectMapper.writeValueAsString(fresh),
                    Duration.ofSeconds(ttlSeconds));
            log.info("[latest] rebuilt and cached, ttl={}s", ttlSeconds);
        } catch (Exception e) {
            // 序列化失败不拦截返回 —— 缓存写不进去只损失性能，不该让请求失败
            log.warn("[latest] serialize/cache failed, respond without caching: {}", e.getMessage());
        }
        return new LatestResponse(false, fresh);
    }

    private List<FetchResult> deserialize(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<List<FetchResult>>() {});
        } catch (Exception e) {
            log.warn("[latest] cached json broken, treat as MISS: {}", e.getMessage());
            return null;
        }
    }
}
