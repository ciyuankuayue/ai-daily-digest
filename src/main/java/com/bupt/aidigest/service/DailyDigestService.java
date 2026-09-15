package com.bupt.aidigest.service;

import com.bupt.aidigest.util.AppClock;

import com.bupt.aidigest.entity.ArticleEntity;
import com.bupt.aidigest.entity.DailyDigestEntity;
import com.bupt.aidigest.entity.DigestItemEntity;
import com.bupt.aidigest.fetcher.Fetcher;
import com.bupt.aidigest.model.DailyDigestView;
import com.bupt.aidigest.model.DigestEntryView;
import com.bupt.aidigest.repository.ArticleRepository;
import com.bupt.aidigest.repository.DailyDigestRepository;
import com.bupt.aidigest.repository.DigestItemRepository;
import jakarta.annotation.PostConstruct;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * G03：日报生成与查询 —— 系统里第一次有「今天的日报」这个可查询的实体。
 *
 * <p>它在整条链路里的位置：**抓取 → (这里) 编排成日报 → LLM 加工**。
 * 注意它排在 LLM **前面**：LLM 调用前必须知道"今天加工哪些条目"，这个集合就是日报实体。
 * 所以日报是 LLM 的**输入约束**，不是产物 —— 这一步不做，接 LLM 会被阻塞。
 *
 * <p>生成做的事只有三件（漏斗里「便宜排序截断」那一步的落地）：
 * <ol>
 *   <li>取今天抓到、且没进过任何日报的条目（未编排集合）；</li>
 *   <li>按发布时间倒序（G30 的排序键），截断到 maxItems；</li>
 *   <li>顺序**写死**到 digest_item.rank_no。</li>
 * </ol>
 * 不调 LLM、不做归并 —— 那些是后面更贵的层。**能在便宜的层做完的，不推给贵的层。**
 *
 * <p>幂等：同一天重复 generate 不会产生第二份日报（uk_digest_date + 先 delete 后 insert）。
 * 幂等性交给数据库和这条 delete-insert 顺序保证，不靠调用方自觉。
 */
@Slf4j
@Service
public class DailyDigestService {

    private final DailyDigestRepository digestRepo;
    private final DigestItemRepository itemRepo;
    private final ArticleRepository articleRepo;

    /** 一期日报最多几条。直接复用 llm.max-articles —— 超出这个数 LLM 也吃不下，编了没用。 */
    private final int maxItems;

    /**
     * G34：同一份日报里，单个源最多占几条。0 = 不限。
     *
     * <p>为什么除了抓取配额还需要这一层：抓取配额（maxItemsPerRun）管的是**入库数量**，
     * 管不了版面。实测 84 条候选里 InfoQ 有 20 条、 arXiv 有 10 条，
     * 按时间倒序取 Top 30 的结果是 InfoQ 独占 12 条、arXiv 占 10 条 ——
     * 而 TLDR 的 30 条**一条都没进去**（它的 pubDate 只精确到天，时间被记成当天 08:00，
     * 排序时天然输给带精确时间戳的源）。
     * 没有这一层，"每日 AI 简报"会变成"InfoQ 今日更新"。
     */
    private final int maxItemsPerSource;

    /** sourceId → 中文名。从 Fetcher 列表推导，加新源自动生效，不用维护第二份名单。 */
    private final Map<String, String> sourceNames;

    /**
     * G22：sourceId → 权重。同样从 Fetcher 推导。
     *
     * <p>注意与 max-items-per-source 的分工：那个管**每个源能进几条**（防霸占），
     * 权重管**都够格时谁排前面**（防一手信源被二手转载挤到后面）。
     * 只有条数限制没有权重，日报的头条会是"恰好发布时间最新的那条"，
     * 而不是"最该看的那条"。
     */
    private final Map<String, Integer> sourceWeights;

    /** G22：权重换算成时间加成的系数。weight=100 且本值=24 → 相当于发布时间新 24 小时。 */
    private final int weightBonusHours;

    public DailyDigestService(DailyDigestRepository digestRepo,
                              DigestItemRepository itemRepo,
                              ArticleRepository articleRepo,
                              List<Fetcher> fetchers,
                              @Value("${llm.max-articles:30}") int maxItems,
                              @Value("${digest.max-items-per-source:8}") int maxItemsPerSource,
                              @Value("${digest.weight-bonus-hours:24}") int weightBonusHours) {
        this.digestRepo = digestRepo;
        this.itemRepo = itemRepo;
        this.articleRepo = articleRepo;
        this.maxItems = maxItems;
        this.maxItemsPerSource = maxItemsPerSource;
        this.weightBonusHours = weightBonusHours;
        this.sourceNames = fetchers == null
                ? Map.of()
                : fetchers.stream()
                        .collect(Collectors.toMap(Fetcher::sourceId, Fetcher::displayName, (a, b) -> a));
        this.sourceWeights = fetchers == null
                ? Map.of()
                : fetchers.stream()
                        .collect(Collectors.toMap(Fetcher::sourceId, Fetcher::weight, (a, b) -> a));
    }

    @PostConstruct
    public void logConfig() {
        log.info("[config] daily-digest max-items = {}（= LLM 预算条数，编多了 LLM 也吃不下）", maxItems);
        log.info("[config] daily-digest max-items-per-source = {}（0 = 不限。防单源霸占版面）", maxItemsPerSource);
        log.info("[config] daily-digest weight-bonus-hours = {}（权重 100 → 时间加成 {}h）",
                weightBonusHours, weightBonusHours);
        log.info("[config] daily-digest sources = {}", sourceNames.keySet());
        log.info("[config] daily-digest weights = {}", sourceWeights);
    }

    // ————————————————————————————————————————————
    // 写：生成一期日报
    // ————————————————————————————————————————————

    /**
     * 生成指定日期的日报。失败时抛异常由外层走降级（{@link DailyDigestFacade}），
     * 这里只管正常路径 —— **一个方法只做一件事，异常策略交给编排层**。
     */
    @Transactional
    public DailyDigestView generate(LocalDate date) {
        long start = System.currentTimeMillis();

        Optional<DailyDigestEntity> existing = digestRepo.findByDigestDate(date);
        DailyDigestEntity prev = existing.orElse(null);
        if (prev != null && "READY".equals(prev.getStatus())
                && !itemRepo.findByDigestIdOrderByRank(prev.getId()).isEmpty()) {
            log.info("[digest] {} 已是 READY（{} 条），跳过重复生成", date, prev.getItemCount());
            return loadView(prev);
        }

        // 候选要多取：下面还要做每源配额筛选，若只取满 30 条再筛，
        // 被筛掉的源就再也补不进来了（实测 TLDR 的 30 条就是这样整建制出局的）。
        List<ArticleEntity> candidates = articleRepo.findUnscheduledSince(
                date.atStartOfDay(), activeSourceIds(), candidatePage());
        List<ArticleEntity> ranked = rankByWeight(candidates);
        List<ArticleEntity> picked = applyDigestQuota(ranked);

        LocalDateTime now = AppClock.now();
        DailyDigestEntity d = prev != null ? prev : newDigest(date, now);
        // EMPTY 是一个**正常**结果，不是错误：源站今天没更新就是没更新。
        // 与 FAILED 分开的意义在于 —— 看到 EMPTY 不用半夜爬起来修机器。
        d.setStatus(picked.isEmpty() ? "EMPTY" : "READY");
        d.setItemCount(picked.size());
        d.setUpdatedAt(now);
        d.setErrorMsg(null);
        DailyDigestEntity saved = digestRepo.save(d);

        // 先清后插：上次失败可能留下半截数据，不清会让 rank_no 重复、顺序错乱，
        // 而且同一篇文章会因为 uk_digest_article 冲突直接把插入打挂。
        itemRepo.deleteByDigestId(saved.getId());

        List<DigestItemEntity> batch = new ArrayList<>();
        int rank = 1;
        for (ArticleEntity a : picked) {
            DigestItemEntity di = new DigestItemEntity();
            di.setDigestId(saved.getId());
            di.setArticleId(a.getId());
            di.setRankNo(rank++);
            di.setCreatedAt(now);
            batch.add(di);
        }
        itemRepo.saveAll(batch);
        // 显式 flush：下面 loadView 要立刻查回这批 item，不 flush 查不到刚写的行。
        itemRepo.flush();

        log.info("[digest] 生成日报 {}：{} 条（上限 {}），耗时 {} ms",
                date, batch.size(), maxItems, System.currentTimeMillis() - start);
        return loadView(saved);
    }

    /**
     * J7：失败留痕。由外层在异常时调用（独立的调用 = 独立的事务），
     * 因为 generate 的那个事务已经回滚了，**回滚的事务里写不进任何东西**。
     *
     * <p>关键取舍：<b>已有 READY 内容时不把它改成 FAILED</b>。
     * 一次重试失败不该抹掉用户已经能看的日报 —— 降级的原则是保住可用的部分，
     * 不是追求状态机的干净。
     */
    @Transactional
    public void markFailed(LocalDate date, Throwable ex) {
        String msg = rootMessage(ex);
        LocalDateTime now = AppClock.now();
        DailyDigestEntity d = digestRepo.findByDigestDate(date).orElseGet(() -> newDigest(date, now));
        if ("READY".equals(d.getStatus()) && d.getItemCount() > 0) {
            log.warn("[digest] {} 已有 READY 日报，本次失败不覆盖：{}", date, msg);
            return;
        }
        d.setStatus("FAILED");
        d.setErrorMsg(msg == null ? null : (msg.length() <= 500 ? msg : msg.substring(0, 500)));
        d.setUpdatedAt(now);
        digestRepo.save(d);
        log.error("[digest] 生成 {} 日报失败：{}", date, msg);
    }

    // ————————————————————————————————————————————
    // 读
    // ————————————————————————————————————————————

    /** 查某天的日报；不存在返回 EMPTY 视图（不抛异常 —— 前端不该因为"今天还没出报"就报错）。 */
    @Transactional(readOnly = true)
    public DailyDigestView get(LocalDate date) {
        return digestRepo.findByDigestDate(date)
                .map(this::loadView)
                .orElseGet(() -> DailyDigestView.empty(date));
    }

    /** 有哪些日期出过日报（前端日期选择器用）。 */
    @Transactional(readOnly = true)
    public List<LocalDate> listDates(int limit) {
        return digestRepo.findByOrderByDigestDateDesc(PageRequest.of(0, Math.max(limit, 1)))
                .stream()
                .map(DailyDigestEntity::getDigestDate)
                .toList();
    }

    private DailyDigestView loadView(DailyDigestEntity d) {
        List<DigestItemEntity> items = itemRepo.findByDigestIdOrderByRank(d.getId());
        if (items.isEmpty()) {
            return new DailyDigestView(d.getDigestDate(), d.getStatus(), 0,
                    d.getUpdatedAt(), d.getErrorMsg(), false, List.of());
        }
        List<Long> ids = items.stream().map(DigestItemEntity::getArticleId).toList();
        Map<Long, ArticleEntity> cache = articleRepo.findAllByIdIn(ids).stream()
                .collect(Collectors.toMap(ArticleEntity::getId, a -> a, (x, y) -> x));

        List<DigestEntryView> entries = new ArrayList<>();
        for (DigestItemEntity di : items) {
            ArticleEntity a = cache.get(di.getArticleId());
            if (a == null) {
                // 索引条理论上永久（D8），走到这里说明有人手删了数据 —— 宁可少一条也不让整份日报 500
                log.warn("[digest] article {} 已不存在，跳过该条目", di.getArticleId());
                continue;
            }
            entries.add(toEntry(a, di.getAiSummary(), d.getDigestDate()));
        }
        return new DailyDigestView(d.getDigestDate(), d.getStatus(), entries.size(),
                d.getUpdatedAt(), d.getErrorMsg(), false, entries);
    }

    private DigestEntryView toEntry(ArticleEntity a, String aiSummary, LocalDate digestDate) {
        LocalDateTime pub = a.getPublishTime();
        return new DigestEntryView(
                a.getId(),
                a.getSourceId(),
                sourceNames.getOrDefault(a.getSourceId(), a.getSourceId()),
                a.getTitle(),
                a.getUrl(),
                a.getSummary(),
                aiSummary,
                pub,
                pub == null ? null : pub.toLocalDate().toString(),
                relativeTime(pub, digestDate),
                a.getHeatCount());
    }

    /**
     * G30：相对时间。为什么必须给相对口径而不是只给时间戳 ——
     * 窗口是 72h，日报里混着 2~3 天前的内容；"09-10 08:00" 这种格式读者要自己在脑子里做减法，
     * 而做减法这件事**正是不显示时间才会犯的错**：把三天前的旧闻当成今天的消息。
     * "昨天"/"3 天前" 一眼就知道，不需要心算。
     */
    private String relativeTime(LocalDateTime pub, LocalDate baseDate) {
        if (pub == null) {
            return "时间未知";
        }
        long days = ChronoUnit.DAYS.between(pub.toLocalDate(), baseDate);
        if (days < 0) {
            // 源站标注的未来时间（排期/时区标错）。绝不谎报成"今天" ——
            // 报错比不报更糟：读者会以为这是刚出的消息。直接给日期，至少信息是真的。
            return pub.toLocalDate().toString();
        }
        if (days == 0) {
            return "今天";
        }
        if (days == 1) {
            return "昨天";
        }
        if (days == 2) {
            return "前天";
        }
        return days + " 天前";
    }

    /**
     * G22：按「加权后的有效时间」重排候选。
     *
     * <p>为什么不在 SQL 里排：排序键要用到源权重，而权重是**配置**（Java 侧的东西），
     * 数据库里没有这一列。要么把权重写进表（多一处要同步的事实源），
     * 要么拉回来在内存里排 —— 候选最多几百条，内存排序的成本可以忽略，选后者。
     *
     * <p>加权的量纲刻意选了"小时"而不是"分值"：这样权重和时间可以放在同一个刻度上比较，
     * 「权重值 100 = 相当于内容新 24 小时」这句话能被直白地讲出来，
     * 换成抽象分值就变成了调参玄学 —— **可调的东西必须有一个说得清的物理含义**。
     */
    private List<ArticleEntity> rankByWeight(List<ArticleEntity> candidates) {
        if (sourceWeights.isEmpty() || weightBonusHours <= 0 || candidates.size() < 2) {
            return candidates;
        }
        return candidates.stream()
                .sorted(Comparator.comparing(this::effectiveTime, Comparator.reverseOrder()))
                .toList();
    }

    /** 加权后的排序键：发布时间 + 源权重折算的小时数。 */
    private LocalDateTime effectiveTime(ArticleEntity a) {
        LocalDateTime base = a.getPublishTime() != null ? a.getPublishTime() : a.getFetchedAt();
        if (base == null) {
            return LocalDateTime.MIN;
        }
        int w = sourceWeights.getOrDefault(a.getSourceId(), 0);
        return base.plusHours(w * weightBonusHours / 100L);
    }

    /**
     * G34：从候选里挑出真正进日报的条目 —— 每个源最多 maxItemsPerSource 条，总数最多 maxItems 条。
     *
     * <p>注意 candidates 已经按发布时间倒序排好，所以这里是在**有序序列上做贪心**，
     * 不是随机挑：每个源配额内最靠前的先入选。被挤掉的条目**保持"未编排"状态**
     * （digest_item 里没有它），将来调宽配额时还有机会进来 ——
     * 与配额/窗口那两处同一个原则：**不可逆的事情要在最前面卡，可重试的要留出回头路。**
     */
    private List<ArticleEntity> applyDigestQuota(List<ArticleEntity> candidates) {
        if (maxItemsPerSource <= 0) {
            return candidates.size() <= maxItems ? candidates : candidates.subList(0, maxItems);
        }
        Map<String, Integer> used = new HashMap<>();
        List<ArticleEntity> picked = new ArrayList<>();
        int excluded = 0;
        for (ArticleEntity a : candidates) {
            if (picked.size() >= maxItems) {
                break;
            }
            int n = used.getOrDefault(a.getSourceId(), 0);
            if (n >= maxItemsPerSource) {
                excluded++;
                continue;
            }
            used.put(a.getSourceId(), n + 1);
            picked.add(a);
        }
        if (excluded > 0) {
            log.info("[digest] 每源配额 {} 生效：{} 条被挤掉（保留未编排状态，调宽配额后可再进）",
                    maxItemsPerSource, excluded);
        }
        return picked;
    }

    /** 候选查询的页大小：配额筛选要从更大的池子里挑，取太小会让后面的源没机会。 */
    private PageRequest candidatePage() {
        int limit = Math.max(maxItems, 1) * 6;
        return PageRequest.of(0, Math.min(limit, 500));
    }

    /** 当前活跃源。一个都没配时用哨兵值，避免拼出 {@code in ()} 这种语法错误的 SQL。 */
    private Collection<String> activeSourceIds() {
        return sourceNames.isEmpty() ? Set.of("__no_active_source__") : sourceNames.keySet();
    }

    private DailyDigestEntity newDigest(LocalDate date, LocalDateTime now) {
        DailyDigestEntity e = new DailyDigestEntity();
        e.setDigestDate(date);
        e.setCreatedAt(now);
        return e;
    }

    private String rootMessage(Throwable ex) {
        if (ex == null) {
            return "unknown";
        }
        Throwable cur = ex;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }
}
