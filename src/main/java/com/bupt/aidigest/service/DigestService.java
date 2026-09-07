package com.bupt.aidigest.service;

import com.bupt.aidigest.fetcher.Fetcher;
import com.bupt.aidigest.fetcher.RssFetcher;
import com.bupt.aidigest.model.FetchResult;
import com.bupt.aidigest.model.SourceArticle;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * M2：并发抓取编排。
 *
 * <p>面试落点：
 * 1. List&lt;Fetcher&gt; 直接注入 —— Spring 把容器里所有 Fetcher 实现都收进来，
 *    加新源自动生效（体现 IoC 的威力，和手写 new 的对比就是学习系统里 IoC/DI 那一课）；
 * 2. supplyAsync(fetcher, pool) 把每个源提交到共享线程池 —— 各源互不等待；
 * 3. orTimeout(15s)：单源最慢 15 秒必须给结果，防某个源拖死整批（超时兜底）；
 * 4. exceptionally(...)：失败不向上抛，转成带 error 的 FetchResult —— 一个源挂了，
 *    不影响其它源正常返回（异常隔离）。
 */
@Slf4j
@Service
public class DigestService {

    private final List<Fetcher> fetchers;
    private final ExecutorService fetcherExecutor;

    public DigestService(
            List<Fetcher> fetchers,
            @Qualifier("fetcherExecutor") ExecutorService fetcherExecutor) {
        this.fetchers = fetchers;
        this.fetcherExecutor = fetcherExecutor;
    }

    /** 并发抓所有源，等全部结束（或超时）后统一返回。 */
    public List<FetchResult> fetchAllConcurrently() {
        log.info("==> digest run start, {} sources, pool={}",
                fetchers.size(), Thread.currentThread().getName());

        // 每个源提交一个异步任务；任务内部失败已被 exceptionally 兜住，所以下面 join 不会炸
        List<CompletableFuture<FetchResult>> futures = fetchers.stream()
                .map(this::submitOne)
                .toList();

        // 全部等完再返回（join 在这里不会抛异常，因为上面的 exceptionally 都接住了）
        List<FetchResult> results = futures.stream()
                .map(CompletableFuture::join)
                .toList();

        long ok = results.stream().filter(FetchResult::ok).count();
        log.info("<== digest run done, {} ok / {} failed", ok, results.size() - ok);
        return results;
    }

    private CompletableFuture<FetchResult> submitOne(Fetcher fetcher) {
        return CompletableFuture.supplyAsync(() -> fetchOne(fetcher), fetcherExecutor)
                // 单源最多等 15 秒；超时后 orTimeout 让 future 以异常结束，走下面的兜底
                .orTimeout(15, TimeUnit.SECONDS)
                .exceptionally(ex -> failedResult(fetcher, ex));
    }

    /** 真正执行一次抓取，记录线程名与耗时 —— 日志里能直接看到"并发"证据。 */
    private FetchResult fetchOne(Fetcher fetcher) {
        long start = System.currentTimeMillis();
        String name = displayName(fetcher);
        log.info("[{}] fetch start on thread {}", name, Thread.currentThread().getName());
        try {
            List<SourceArticle> articles = fetcher.fetch();
            long costMs = System.currentTimeMillis() - start;
            List<String> titles = articles.stream().limit(5).map(SourceArticle::getTitle).toList();
            log.info("[{}] fetch done: {} articles, {} ms", name, articles.size(), costMs);
            return new FetchResult(fetcher.sourceId(), name, articles.size(), titles, costMs, null);
        } catch (Exception e) {
            long costMs = System.currentTimeMillis() - start;
            log.warn("[{}] fetch failed after {} ms: {}", name, costMs, e.getMessage());
            return new FetchResult(fetcher.sourceId(), name, 0, List.of(), costMs, e.getMessage());
        }
    }

    private FetchResult failedResult(Fetcher fetcher, Throwable ex) {
        String name = displayName(fetcher);
        log.warn("[{}] future completed exceptionally: {}", name, rootMessage(ex));
        return new FetchResult(fetcher.sourceId(), name, 0, List.of(), -1, rootMessage(ex));
    }

    private String displayName(Fetcher fetcher) {
        // RssFetcher 有中文显示名，别的实现退化为 sourceId
        return fetcher instanceof RssFetcher rss ? rss.sourceName() : fetcher.sourceId();
    }

    private String rootMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }
}
