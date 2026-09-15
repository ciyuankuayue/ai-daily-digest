package com.bupt.aidigest.service;

import com.bupt.aidigest.fetcher.Fetcher;
import com.bupt.aidigest.fetcher.RssFetcher;
import com.bupt.aidigest.model.FetchResult;
import com.bupt.aidigest.model.SourceArticle;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * M2：并发抓取编排 + M3：Redis 指纹去重。
 *
 * <p>面试落点：
 * 1. List&lt;Fetcher&gt; 直接注入 —— Spring 把容器里所有 Fetcher 实现都收进来，
 *    加新源自动生效（IoC 的威力）；
 * 2. supplyAsync(fetcher, pool) 把每个源提交到共享线程池 —— 各源互不等待；
 * 3. orTimeout(15s)：单源最慢 15 秒必须给结果，防某个源拖死整批（超时兜底）；
 * 4. exceptionally(...)：失败不向上抛，转成带 error 的 FetchResult（异常隔离）；
 * 5. M3 新增：每条抓到的文章过一遍 DedupService 的 SETNX 闸门，
 *    第一次见的放行，见过的拦下 —— count = newCount + dupCount 恒成立。
 */
@Slf4j
@Service
public class DigestService {

    private final List<Fetcher> fetchers;
    private final ExecutorService fetcherExecutor;
    private final DedupService dedupService;
    private final ArticlePersistService persistService;
    /** G17：源健康台账。每个源一轮结束就记一笔，"源站是不是挂了"从此可查询而不是靠翻日志。 */
    private final SourceHealthTracker healthTracker;

    /** G01：时间窗大小（小时）。只保留最近 N 小时内发布的文章。 */
    private final long windowHours;

    /**
     * G32：广告/赞助关键词。命中任一条，该条目直接剔除。
     *
     * <p>为什么做成配置项而不是硬编码 if：不同源的赞助标记写法不一样
     * （TLDR 用 `(Sponsor)`，别的站可能是 `Sponsored` / `[Ad]` / `Advertisement`）。
     * 硬编码意味着每接一个新源都要改代码 —— 而**加源应该是改配置的事**。
     */
    private final List<String> spamKeywords;

    /**
     * G05：FetchResult.titles 里放几条标题。
     *
     * <p>原来是硬编码 5。硬编码的害处实测过一次：我拿这 5 条去统计"博客园里 AI 内容占多少"，
     * 得出 63% 的结论 —— 那是**前 5 条的分布**，不是这个源的分布。
     * 样本口径藏在代码里，看接口的人根本不知道自己看的是截断后的东西。
     * 现在它是个可配项，且默认值取 0 表示"要多少由调用方给"—— 至少能让人意识到这是截断的。
     */
    private final int titlesPerSource;

    public DigestService(
            List<Fetcher> fetchers,
            @Qualifier("fetcherExecutor") ExecutorService fetcherExecutor,
            DedupService dedupService,
            ArticlePersistService persistService,
            SourceHealthTracker healthTracker,
            // G29-C 的定案值是 72h（见 application.yml）。这里的兜底默认必须跟着改 ——
            // 否则换台机器、yml 少了这一行，跑起来的就是**已经被推翻的旧策略**（24h 会饿死日更源）。
            // 教训：配置项被推翻时，**代码里的默认值也算方案的一部分**，不能漏改。
            @Value("${digest.window-hours:72}") long windowHours,
            @Value("${digest.spam-keywords:(Sponsor),Sponsored,[Ad]}") String spamKeywords,
            @Value("${digest.latest-titles-per-source:5}") int titlesPerSource) {
        this.fetchers = fetchers;
        this.fetcherExecutor = fetcherExecutor;
        this.dedupService = dedupService;
        this.persistService = persistService;
        this.healthTracker = healthTracker;
        this.windowHours = windowHours;
        this.titlesPerSource = titlesPerSource;
        this.spamKeywords = Arrays.stream(spamKeywords.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /**
     * 启动时把生效的时间窗打印出来。
     *
     * <p>为什么要有这一行：@Value 是**启动时**注入的，改了 application.yml 不重启就不会生效。
     * 没有这行日志，你会以为改了配置就会变 —— 然后盯着两次一模一样的输出百思不得其解。
     * 配置必须可观测，否则「改了没生效」和「改了但没效果」根本区分不开。
     */
    @PostConstruct
    public void logConfig() {
        log.info("[config] digest.window-hours = {}（只保留最近 {} 小时内发布的文章）",
                windowHours, windowHours);
        log.info("[config] digest.spam-keywords = {}（命中即剔除，为空表示不过滤）", spamKeywords);

        // G29-C：选择「窗口放宽 + 新鲜度交给去重」之后，这两个值之间就有了约束关系。
        // 不写成自检的话，将来有人把窗口调到 168h 而 TTL 还是 7 天，
        // 系统会**静默**退化：旧闻重新通过闸门，而日志里看不出任何异常。
        long ttlHours = DedupService.FINGERPRINT_TTL.toHours();
        if (ttlHours < windowHours) {
            log.warn("[config] ⚠ 去重指纹 TTL({}h) < 抓取时间窗({}h)："
                            + "超出 TTL 的文章会重新通过去重闸门。正确性是 MySQL 唯一索引兜住的，"
                            + "但 newCount 会虚高、每天多一批无谓的查库。请把 TTL 调到大于窗口。",
                    ttlHours, windowHours);
        } else {
            log.info("[config] 去重指纹 TTL = {}h ≥ 时间窗 {}h ✓（新鲜度由去重指纹把关）",
                    ttlHours, windowHours);
        }

        // G24/G22/G26：源级策略必须一并打印。
        // 这三张表是"按源 id 索引"的，配错了（比如写成 source_window 或拼错源 id）
        // 不会报错，只会**静默用默认值** —— 唯一能发现它的地方就是这一行日志。
        for (Fetcher f : fetchers) {
            long wh = f.windowHours() > 0 ? f.windowHours() : windowHours;
            log.info("[config] source {}: window={}h{} quota={} weight={}",
                    f.sourceId(), wh,
                    f.windowHours() > 0 ? "(源级覆盖)" : "(跟随全局)",
                    f.maxItemsPerRun() <= 0 ? "不限" : f.maxItemsPerRun() + " 条",
                    f.weight());
        }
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

    /** 真正执行一次抓取 + 去重，记录线程名与耗时 —— 日志里能直接看到"并发"证据。 */
    private FetchResult fetchOne(Fetcher fetcher) {
        long start = System.currentTimeMillis();
        String name = displayName(fetcher);
        log.info("[{}] fetch start on thread {}", name, Thread.currentThread().getName());
        try {
            List<SourceArticle> articles = fetcher.fetch();

            // G01：时间窗 —— 先剔掉太老的，再进去重闸门。
            // 顺序不能反：被时间窗拦下的条目**不写指纹**，窗口放宽后它还有机会进来；
            // 反过来的话，一篇老文章第一次就被记了指纹，之后永远进不来（误杀不可逆）。
            List<SourceArticle> recent = articles.stream()
                    .filter(a -> withinWindow(a, fetcher)).toList();
            int outdated = articles.size() - recent.size();

            // G32：规则筛第 1 层 —— 剔除赞助/广告内容。
            // 为什么要这一层：实测 TLDR feed 里 13% 的 item 是付费赞助位，
            // 而且在 feed 中排得靠前，会直接占据日报第一条。广告是噪声的极端形态 ——
            // 它不是低质量内容，是**根本不该出现的内容**。
            // 为什么在这里做：这是整条漏斗最便宜的一层（字符串匹配，不花钱、不调 LLM）。
            // 原则：**能在便宜的层解决的，绝不要推给贵的层。**
            List<SourceArticle> nonSpam = recent.stream().filter(a -> !isSpam(a)).toList();
            int spamCut = recent.size() - nonSpam.size();
            if (spamCut > 0) {
                log.info("[{}] spam filter removed {} item(s) by keywords {}",
                        name, spamCut, spamKeywords);
            }

            // G26：per-source 配额 —— 单源每次最多贡献 N 条。
            // 位置同样不能反：**在去重之前**截断。被配额挤掉的条目不写指纹，
            // 将来配额调宽它还有机会进来；若先写指纹再截断，它就永远进不来了。
            List<SourceArticle> capped = applyQuota(fetcher, nonSpam);
            int quotaCut = nonSpam.size() - capped.size();

            // M3：指纹去重闸门 —— 每条过一遍 SETNX，第一次见的放行
            List<SourceArticle> fresh = capped.stream().filter(dedupService::isNew).toList();
            int dupCount = capped.size() - fresh.size();

            // M5：落库 —— Redis 挡第一道（TTL 7 天，G29-C 起必须 ≥ 抓取时间窗），
            // MySQL 唯一索引兜永久的底。
            //
            // ⚠ newCount 报的是 fresh.size()（过了 Redis 闸门的数量），**不等于 saved**。
            // Redis 指纹过期而 MySQL 里已存在时，条数会记在 newCount 里但被唯一索引挡住没入库。
            // 这是刻意的取舍：newCount 的语义是「本次抓取判断为新的」，
            // 若要「真正新增行数」应该看 saved —— 两个口径差的就是 MySQL 兜底的那些行。
            int saved = persistService.persist(fresh);

            long costMs = System.currentTimeMillis() - start;
            List<String> titles = fresh.stream()
                    .limit(titlesPerSource).map(SourceArticle::getTitle).toList();
            log.info("[{}] fetch done: {} raw ({} outdated / {} spam / {} quota-cut / {} new / {} dup), 入库 {} 篇, {} ms, {} 字节{}",
                    name, articles.size(), outdated, spamCut, quotaCut, fresh.size(), dupCount,
                    saved, costMs, fetchBytes(fetcher), notModified(fetcher) ? "（304 未下载）" : "");
            healthTracker.recordSuccess(fetcher.sourceId(), name, fresh.size(), costMs,
                    fetchBytes(fetcher), notModified(fetcher));
            return new FetchResult(fetcher.sourceId(), name, articles.size(),
                    outdated, spamCut, quotaCut, fresh.size(), dupCount, titles, costMs, null,
                    notModified(fetcher), fetchBytes(fetcher));
        } catch (Exception e) {
            long costMs = System.currentTimeMillis() - start;
            healthTracker.recordFailure(fetcher.sourceId(), name, e.getMessage());
            log.warn("[{}] fetch failed after {} ms: {}", name, costMs, e.getMessage());
            return new FetchResult(fetcher.sourceId(), name, 0, 0, 0, 0, 0, 0, List.of(), costMs, e.getMessage());
        }
    }

    /**
     * G26 + G27：先按质量排序，再按源上限截断。
     *
     * <p>G27 补的是「挑哪几条」。原来的实现是 {@code articles.stream().limit(max)}，
     * 那等于**把选择权交给了源站** —— 拿的是 feed 自己排的前 N 条，
     * 而源站的排序依据是它自己的商业逻辑（置顶、推广、编辑推荐），不是你关心的重要性。
     * 配额只解决了"拿几条"，没解决"拿哪几条"，这是两个问题。
     *
     * <p>当前排序信号（都是**免费**的，不调 LLM，符合"便宜的层先做"）：
     * <ol>
     *   <li>有摘要的优先 —— 没摘要的条目进了日报就是一行光秃秃的标题，读者无法判断要不要点；</li>
     *   <li>发布时间新的优先 —— 同质量下要最新的；</li>
     *   <li>都相同时保持 feed 原序（稳定排序，不引入随机性）。</li>
     * </ol>
     *
     * <p>为什么不做关键词打分 / LLM 打分：那需要一份"什么是重要 AI 新闻"的标准，
     * 而这份标准目前只存在于你脑子里，写进代码就是拍脑袋的魔法数字。
     * 等真实的点击/收藏数据回来再加权，比现在猜要靠谱。
     */
    private List<SourceArticle> applyQuota(Fetcher fetcher, List<SourceArticle> articles) {
        int max = fetcher.maxItemsPerRun();
        if (max <= 0 || articles.size() <= max) {
            return articles;
        }
        List<SourceArticle> ranked = articles.stream().sorted(QUALITY_RANKING).toList();
        List<String> dropped = ranked.subList(max, ranked.size()).stream()
                .map(SourceArticle::getTitle).toList();
        log.info("[{}] quota applied: {} -> {} (maxItemsPerRun={})，被挤掉的是：{}",
                fetcher.sourceId(), articles.size(), max, max, dropped);
        return ranked.subList(0, max);
    }

    /**
     * G27：条目质量排序。有摘要 > 无摘要，其次新 > 旧。
     *
     * <p>Comparator 用 {@code Comparator.comparing(...).reversed()} 链而不是手写 if：
     * 手写多条件比较迟早会写出**不满足传递性**的比较器，
     * 然后排序结果依赖 JVM 实现、偶发崩成 IllegalArgumentException。这条链不会。
     */
    private static final java.util.Comparator<SourceArticle> QUALITY_RANKING =
            java.util.Comparator
                    .comparing((SourceArticle a) -> hasUsableSummary(a) ? 0 : 1)
                    .thenComparing(a -> a.getPublishedAt() == null
                            ? Instant.EPOCH
                            : a.getPublishedAt(),
                            java.util.Comparator.reverseOrder());

    /** 「有摘要」的判定复用入库清洗的口径，避免两处标准不一致。 */
    private static boolean hasUsableSummary(SourceArticle a) {
        return a.getContent() != null
                && !a.getContent().isBlank()
                && a.getContent().length() >= 15;
    }

    /**
     * G32：命中任一赞助关键词即判为广告。
     *
     * <p>只匹配标题 —— 赞助位的可识别标记就在标题里，且标题是唯一保证非空的字段。
     * 做「包含匹配」而非「相等」，且大小写不敏感（实测不同源写法不一）。
     *
     * <p>边界意识：这里只拦**明确标注了身份**的广告位，不做「看起来像软文」的猜测。
     * 猜错会吃掉真实内容，那是不可逆的误杀。
     * 注意区别于第 3 阶的「宁可漏不可噪」——那条针对**质量**（连续光谱），
     * 这条针对**身份**（二值判断，不存在模糊空间）。
     */
    private boolean isSpam(SourceArticle a) {
        String title = a.getTitle();
        if (title == null || title.isBlank() || spamKeywords.isEmpty()) {
            return false;
        }
        String lower = title.toLowerCase();
        return spamKeywords.stream().anyMatch(k -> lower.contains(k.toLowerCase()));
    }

    /**
     * G01 / G24：时间窗判定。源级窗口优先于全局窗口。
     *
     * <p>时间基准优先用源站给的 publishedAt —— 这才符合「N 小时内发布」的语义。
     * 源站没给时间时（publishedAt == null）退回用 fetchedAt：刚抓到的按新的放行。
     * 两个都没有才丢弃 —— 无法判断年龄的内容不入库，避免污染日报。
     *
     * @param fetcher 当前源，用于取它的源级窗口（G24）。返回 0 表示跟随全局。
     */
    private boolean withinWindow(SourceArticle a, Fetcher fetcher) {
        Instant time = a.getPublishedAt() != null ? a.getPublishedAt() : a.getFetchedAt();
        if (time == null) {
            return false;
        }
        long hours = fetcher.windowHours() > 0 ? fetcher.windowHours() : windowHours;
        return time.isAfter(Instant.now().minus(Duration.ofHours(hours)));
    }

    private FetchResult failedResult(Fetcher fetcher, Throwable ex) {
        String name = displayName(fetcher);
        healthTracker.recordFailure(fetcher.sourceId(), name, rootMessage(ex));
        log.warn("[{}] future completed exceptionally: {}", name, rootMessage(ex));
        return new FetchResult(fetcher.sourceId(), name, 0, 0, 0, 0, 0, 0, List.of(), -1, rootMessage(ex));
    }

    private String displayName(Fetcher fetcher) {
        // RssFetcher 有中文显示名，别的实现退化为 sourceId
        return fetcher instanceof RssFetcher rss ? rss.sourceName() : fetcher.sourceId();
    }

    /**
     * G21：读本次是否命中 304。只有 RssFetcher 支持条件请求，
     * 别的 Fetcher 实现一律返回 false —— 不支持不等于失败，退化为全量下载即可。
     */
    private boolean notModified(Fetcher fetcher) {
        return fetcher instanceof RssFetcher rss && rss.lastNotModified();
    }

    /** G21：本次实际下载字节数。 */
    private long fetchBytes(Fetcher fetcher) {
        return fetcher instanceof RssFetcher rss ? rss.lastBytes() : 0L;
    }

    private String rootMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }
}
