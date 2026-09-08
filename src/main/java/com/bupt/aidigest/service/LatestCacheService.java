package com.bupt.aidigest.service;

import com.bupt.aidigest.model.FetchResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * M3：latest 摘要缓存 —— 缓存三兄弟（穿透/击穿/雪崩）的实战落点。
 * M4-a：降级 —— 源站全挂时返回上一次的旧结果（陈旧但可用），不把错误抛给用户。
 *
 * <p>读路径：GET /api/digest/latest
 *   ① 先查缓存（Redis GET）→ 命中直接返回，不惊动源站；
 *   ② 未命中 → SETNX 抢互斥锁 → 同一时刻只放一个请求回源重建（防击穿）；
 *   ③ 抢不到锁的线程：短暂等待重试读缓存 → 等不到才自己重建（兜底）；
 *   ④ 重建完成 → 写缓存，TTL = 30min + 随机 0~5min（防雪崩：过期时间打散）。
 *
 * <p>M4-a 降级路径（本文件新增）：
 *   回源时如果**所有源都失败** → 不去写缓存（脏数据不能污染缓存），
 *   而是读"降级备份 key"（STALE_KEY，永不过期，只在重建成功时更新）返回旧结果，
 *   并标记 degraded=true —— 用户拿到的是几分钟前的旧数据，但不是错误页。
 *   这就是降级：**能力降级但服务不中断**。
 *
 * <p>面试落点：
 * - 为什么这里要互斥锁？latest 是热点 key（所有人都读它），过期瞬间若有
 *   N 个请求同时未命中，没锁就有 N 个请求同时回源抓取 —— 这就是击穿。
 * - 为什么 TTL 加随机？如果一批 key 同一时刻写入、同一时刻过期，
 *   过期瞬间请求洪峰全部打到源站 —— 这就是雪崩。
 * - 穿透是什么？查一个"从来不存在"的数据，缓存永远不可能有，每次都打源站。
 *   本接口 key 固定不存在此风险；如果以后加"按 id 查文章"，就要防
 *   （缓存空值 or 布隆过滤器）。
 * - 限流 vs 降级（M4-a）：**限流 = 少接客**（放不下的请求直接拒，返回 429）；
 *   **降级 = 接了客也给个便宜答案**（源站挂了给旧数据，宁可"不新鲜"也不"不可用"）。
 */
@Slf4j
@Service
public class LatestCacheService {

    /** 缓存 key：存最近一次抓取结果的 JSON */
    private static final String CACHE_KEY = "digest:latest:result";
    /** 降级备份 key：永不过期的"旧货"，只在重建成功时更新，供源站全挂时兜底 */
    private static final String STALE_KEY = "digest:latest:stale";
    /** 重建互斥锁 key：防击穿 */
    private static final String LOCK_KEY = "digest:latest:rebuild-lock";
    /** 锁自动过期时间：持锁线程挂了锁也会自己释放，不会死锁 */
    private static final Duration LOCK_TTL = Duration.ofSeconds(15);
    /** 缓存基础 TTL：30 分钟 */
    private static final Duration BASE_TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final DigestService digestService;
    private final ObjectMapper objectMapper;

    /** 降级演练开关：本地演示/面试讲解时打开，模拟"外部源站全部挂掉"。生产永远 false。 */
    @Value("${digest.simulate-down:false}")
    private boolean simulateDown;

    public LatestCacheService(StringRedisTemplate redis,
                              DigestService digestService,
                              ObjectMapper objectMapper) {
        this.redis = redis;
        this.digestService = digestService;
        this.objectMapper = objectMapper;
    }

    /**
     * 缓存响应：
     * fromCache=true 表示命中缓存（没打源站）；
     * degraded=true 表示源站失败、返回的是上一次的旧结果（降级）。
     */
    public record LatestResponse(boolean fromCache, boolean degraded, List<FetchResult> data) {}

    public LatestResponse getLatest() {
        // ① 先查缓存
        String cached = redis.opsForValue().get(CACHE_KEY);
        if (cached != null) {
            List<FetchResult> data = deserialize(cached);
            if (data != null) {
                log.info("[latest] cache HIT");
                return new LatestResponse(true, false, data);
            }
            // 缓存内容损坏 → 当作未命中，删掉继续走重建
            redis.delete(CACHE_KEY);
        }

        log.info("[latest] cache MISS, trying rebuild lock");
        // ② 未命中 → 互斥重建（防击穿：同一时刻只放一个请求回源）
        Boolean gotLock = redis.opsForValue().setIfAbsent(LOCK_KEY, "1", LOCK_TTL);
        if (Boolean.TRUE.equals(gotLock)) {
            try {
                LatestResponse rebuilt = rebuild();
                if (rebuilt != null) {
                    return rebuilt;
                }
                // 源站全挂 → 走降级：拿旧货给用户（下面 ④ 之前的独立分支）
                return fallbackToStale();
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
                    return new LatestResponse(true, false, data);
                }
            }
        }

        // ④ 兜底：等不到就自己重建 —— 宁可多打一次源，也不能让用户空手而归
        log.info("[latest] lock wait timeout, rebuild directly");
        LatestResponse rebuilt = rebuild();
        if (rebuilt != null) {
            return rebuilt;
        }
        return fallbackToStale();
    }

    /**
     * 回源重建：真正执行一次抓取 → 写缓存（TTL 加随机，防雪崩）+ 写降级备份。
     *
     * @return 重建成功返回响应；**源站全部失败返回 null**（由调用方走降级）
     */
    private LatestResponse rebuild() {
        List<FetchResult> fresh;
        if (simulateDown) {
            log.warn("[latest] simulate-down=true，模拟外部源站全部失败");
            fresh = null;
        } else {
            fresh = digestService.fetchAllConcurrently();
            if (isAllFailed(fresh)) {
                log.error("[latest] all sources failed, will degrade");
                fresh = null;
            }
        }
        if (fresh == null) {
            return null; // 不写缓存：失败结果不能污染缓存（否则缓存里存的是"空"）
        }

        long ttlSeconds = BASE_TTL.toSeconds() + ThreadLocalRandom.current().nextLong(300);
        try {
            String json = objectMapper.writeValueAsString(fresh);
            redis.opsForValue().set(CACHE_KEY, json, Duration.ofSeconds(ttlSeconds));
            // 降级备份：不带 TTL，永远保留最后一次成功的结果
            redis.opsForValue().set(STALE_KEY, json);
            log.info("[latest] rebuilt and cached, ttl={}s", ttlSeconds);
        } catch (Exception e) {
            // 序列化失败不拦截返回 —— 缓存写不进去只损失性能，不该让请求失败
            log.warn("[latest] serialize/cache failed, respond without caching: {}", e.getMessage());
        }
        return new LatestResponse(false, false, fresh);
    }

    /** 降级：读永不过期的备份，返回旧数据。备份也没有 → 返回空列表（仍然不报错）。 */
    private LatestResponse fallbackToStale() {
        String stale = redis.opsForValue().get(STALE_KEY);
        if (stale != null) {
            List<FetchResult> data = deserialize(stale);
            if (data != null) {
                log.warn("[latest] DEGRADED: 源站全挂，返回上一次的旧结果");
                return new LatestResponse(false, true, data);
            }
        }
        log.error("[latest] DEGRADED and no stale backup, return empty");
        return new LatestResponse(false, true, List.of());
    }

    /** 判定"全部源失败"：一个都没抓到，且每个源都带了错误信息。 */
    private boolean isAllFailed(List<FetchResult> results) {
        if (results == null || results.isEmpty()) {
            return true;
        }
        // 注意：FetchResult 是 record，取值是 r.error() 这种"同名方法"，不是 getError()
        return results.stream().noneMatch(FetchResult::ok);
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
