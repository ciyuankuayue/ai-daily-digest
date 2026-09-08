package com.bupt.aidigest.web;

import com.bupt.aidigest.model.FetchResult;
import com.bupt.aidigest.service.DigestService;
import com.bupt.aidigest.service.LatestCacheService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M2：手动触发入口 + M3：缓存读取入口。
 *
 * <p>/run    = 强制回源抓一次（调试用，也是去重演示：连调两次看 newCount 变 0）
 * <p>/latest = 读缓存（缓存命中时 fromCache=true；缓存三兄弟的实战落点）
 *
 * <p>生产上真正干活的是 DigestScheduler 的 @Scheduled；这两个接口让"想跑就跑"。
 */
@RestController
@RequestMapping("/api/digest")
public class DigestController {

    private final DigestService digestService;
    private final LatestCacheService latestCacheService;

    public DigestController(DigestService digestService, LatestCacheService latestCacheService) {
        this.digestService = digestService;
        this.latestCacheService = latestCacheService;
    }

    @GetMapping("/run")
    public List<FetchResult> run() {
        return digestService.fetchAllConcurrently();
    }

    /** M3：先查缓存，未命中才回源 —— 命中时响应里 fromCache=true。 */
    @GetMapping("/latest")
    public LatestCacheService.LatestResponse latest() {
        return latestCacheService.getLatest();
    }
}
