package com.bupt.aidigest.web;

import com.bupt.aidigest.model.FetchResult;
import com.bupt.aidigest.rate.TokenBucketLimiter;
import com.bupt.aidigest.service.DigestService;
import com.bupt.aidigest.service.LatestCacheService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * M2：手动触发入口 + M3：缓存读取入口 + M4-a：限流入口。
 *
 * <p>/run    = 强制回源抓一次（调试用，也是去重演示：连调两次看 newCount 变 0）
 *              —— 已上限流：拿不到令牌直接 429，保护外部源站不被我们打封 IP。
 * <p>/latest = 读缓存（缓存命中时 fromCache=true；缓存三兄弟的实战落点）
 *              —— 已上降级：源站全挂时返回上一次的旧结果，不报错。
 *
 * <p>生产上真正干活的是 DigestScheduler 的 @Scheduled；这两个接口让"想跑就跑"。
 */
@RestController
@RequestMapping("/api/digest")
public class DigestController {

    private final DigestService digestService;
    private final LatestCacheService latestCacheService;
    private final TokenBucketLimiter limiter;

    public DigestController(DigestService digestService,
                            LatestCacheService latestCacheService,
                            TokenBucketLimiter limiter) {
        this.digestService = digestService;
        this.latestCacheService = latestCacheService;
        this.limiter = limiter;
    }

    /**
     * M4-a 限流：手动触发接口是最容易被狂点的入口（人会连点、脚本会刷），
     * 每次点都会真的去打外部源站 —— 不限流轻则被对方限流，重则 IP 被拉黑。
     *
     * <p>限流放在**最外层**（Controller 一进来就判），拿到令牌才允许往下走，
     * 绝不先干活再拒绝 —— 这才是限流的意义：把压力挡在门外，不是干完了再扔。
     */
    @GetMapping("/run")
    public List<FetchResult> run() {
        if (!limiter.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "抓取太频繁，请稍后再试（令牌桶限流，保护外部源站）");
        }
        return digestService.fetchAllConcurrently();
    }

    /** M3：先查缓存，未命中才回源 —— 命中时响应里 fromCache=true；源站全挂时 degraded=true。 */
    @GetMapping("/latest")
    public LatestCacheService.LatestResponse latest() {
        return latestCacheService.getLatest();
    }
}
