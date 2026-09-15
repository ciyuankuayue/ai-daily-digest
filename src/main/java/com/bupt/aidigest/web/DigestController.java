package com.bupt.aidigest.web;

import com.bupt.aidigest.util.AppClock;

import com.bupt.aidigest.llm.LlmBudgetService;
import com.bupt.aidigest.llm.LlmService;
import com.bupt.aidigest.model.DailyDigestView;
import com.bupt.aidigest.model.DigestEntryView;
import com.bupt.aidigest.model.FetchResult;
import com.bupt.aidigest.rate.TokenBucketLimiter;
import com.bupt.aidigest.service.DailyDigestEnricher;
import com.bupt.aidigest.service.DailyDigestFacade;
import com.bupt.aidigest.service.DigestService;
import com.bupt.aidigest.service.LatestCacheService;
import com.bupt.aidigest.service.SourceHealthTracker;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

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
@Slf4j
@RestController
@RequestMapping("/api/digest")
public class DigestController {

    private final DigestService digestService;
    private final LatestCacheService latestCacheService;
    private final TokenBucketLimiter limiter;
    private final LlmService llmService;
    private final ThreadPoolExecutor sseExecutor;
    private final DailyDigestFacade digestFacade;
    private final DailyDigestEnricher enricher;

    /**
     * G35：所有 LLM 出口共用同一个预算闸门。
     *
     * <p>为什么必须加到这里：**预算只有卡住全部出口才叫预算**。
     * 之前只有 DailyDigestEnricher 调 {@code budget.tryConsume()}，
     * 而 {@code /summary} 和 {@code /stream} 两个接口直接调 LLM —— 等于给钱箱子装了锁，
     * 又留了两扇不设门禁的门。接真 API 之后，狂点这两个口就能绕过 daily-budget。
     *
     * <p>这类漏洞的特征是：**它在 Mock 模式下完全看不出来**（不产生费用），
     * 只在真正启用 LLM 的那一刻生效 —— 而那一刻通常已经来不及了。
     */
    private final LlmBudgetService budget;

    /** G17：源健康台账，供 /health 查询。 */
    private final SourceHealthTracker healthTracker;

    public DigestController(DigestService digestService,
                            LatestCacheService latestCacheService,
                            TokenBucketLimiter limiter,
                            LlmService llmService,
                            DailyDigestFacade digestFacade,
                            DailyDigestEnricher enricher,
                            LlmBudgetService budget,
                            SourceHealthTracker healthTracker,
                            @Qualifier("sseExecutor") ThreadPoolExecutor sseExecutor) {
        this.digestService = digestService;
        this.latestCacheService = latestCacheService;
        this.limiter = limiter;
        this.llmService = llmService;
        this.digestFacade = digestFacade;
        this.enricher = enricher;
        this.budget = budget;
        this.healthTracker = healthTracker;
        this.sseExecutor = sseExecutor;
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

    /**
     * M4-b：把缓存里的文章标题喂给 LLM，出一份日报摘要。
     *
     * <p>为什么取 latest 而不是重新抓？摘要是**读多写少**且贵的操作，
     * 数据直接复用 M3 的缓存结果，一次抓取既能出列表也能出摘要 —— 不重复打源站。
     *
     * <p>engine 字段会告诉你是 MockLlmService 还是 OpenAiLlmService 在干活。
     */
    /**
     * AD-54：/summary 与 /stream 的输入来源改为「**今日日报条目优先**」。
     *
     * <p>原来只读 {@code latestCacheService}（上一次抓取的**新增**文章标题），
     * 这在接真实 LLM 时暴露出一个必然复现的问题：
     * 当天只要抓过一次，第二次调用 newCount 就是 0，于是这两个接口永远返回「今日无新文章」——
     * **日报页面明明躺着 18 条，综述却说没有**。重启后更明显（缓存是 Redis + 内存态，会丢）。
     *
     * <p>为什么改成读日报而不是"抓一次再摘要"：
     * <ul>
     *   <li>日报条目是**已经过时间窗/赞助过滤/配额/去重/权重排序**的 curated 结果，
     *       拿它做综述比拿原始抓取结果更贴题；</li>
     *   <li>它是**数据库里的既定事实**，重复调用结果一致，不依赖"你上次什么时候抓的"；</li>
     *   <li>同样不重复打源站 —— 原来那条"不重复打源站"的理由依然成立。</li>
     * </ul>
     * 兜底：今天还没生成日报时，退回原来的 latest 缓存，行为不变。
     */
    /**
     * AD-56：融合接口的输入从「只有标题」升级为「编号 + 来源 + 源站摘要」。
     *
     * <p>为什么要加这些：**融合是幻觉风险最高的动作，而幻觉的主要来源是"没得可依据"**。
     * 原来只喂 18 个标题，却要求模型"按主题归类 + 说清对后端有什么用"——
     * 模型手上只有一句话的信息量，要产出一段有因果、有判断的文字，
     * 唯一能做的就是用常识去**补**。补出来的东西语法通顺、语气笃定，但可能是编的。
     *
     * <p>三样东西各自解决一个问题：
     * <ul>
     *   <li><b>编号</b>：让模型的每条结论都能指回具体条目（prompt 里强制标注 `[n]`），
     *       读者一眼能核对"这条结论到底对应哪篇" —— 编的内容通常找不到对应编号；</li>
     *   <li><b>来源名</b>：给模型判断可信度的依据（OpenAI 官方博客 vs 社区聚合，
     *       该不该采信不一样）；</li>
     *   <li><b>源站摘要</b>：把可依据的事实从"一行标题"扩到一小段正文线索，
     *       模型能引述就不必编。</li>
     * </ul>
     * 源站没给摘要时**明确写出"（无）"**而不是留空 —— 留空模型会自己脑补一段，
     * 写明没有反而会让它保守。
     */
    private List<String> summaryInputs() {
        try {
            DailyDigestView today = digestFacade.getSafely(AppClock.today());
            if (today != null && today.items() != null && !today.items().isEmpty()) {
                List<String> inputs = new ArrayList<>();
                int n = 0;
                for (DigestEntryView e : today.items()) {
                    if (e.title() == null || e.title().isBlank()) {
                        continue;
                    }
                    n++;
                    String summary = (e.sourceSummary() == null || e.sourceSummary().isBlank())
                            ? "（源站未提供摘要，只能依据标题，不确定就不要写）"
                            : e.sourceSummary().length() > 200
                                    ? e.sourceSummary().substring(0, 200) + "…"
                                    : e.sourceSummary();
                    inputs.add("[" + n + "] 来源：" + e.sourceName()
                            + " ｜ 标题：" + e.title()
                            + " ｜ 源站摘要：" + summary);
                }
                if (!inputs.isEmpty()) {
                    log.info("[summary] 输入来自今日日报，{} 条（含来源与源站摘要）", inputs.size());
                    return inputs;
                }
            }
        } catch (Exception ex) {
            log.warn("[summary] 读取今日日报失败，退回 latest 缓存：{}", ex.getMessage());
        }
        List<String> fromCache = latestCacheService.getLatest().data().stream()
                .flatMap(r -> r.titles().stream())
                .toList();
        log.info("[summary] 输入来自 latest 缓存，{} 条（无来源信息）", fromCache.size());
        return fromCache;
    }

    @GetMapping("/summary")
    public Map<String, Object> summary() throws Exception {
        List<String> inputs = summaryInputs();
        if (!budget.tryConsume(1)) {
            log.warn("[llm] /summary 被预算拦下（已用 {}/天）", budget.usedToday());
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "今日 LLM 预算已耗尽（llm.daily-budget），本接口需要预算才能调用");
        }
        long start = System.currentTimeMillis();
        String text = llmService.summarize(inputs);
        return Map.of(
                "engine", llmService.engine(),
                "articleCount", inputs.size(),
                "costMs", System.currentTimeMillis() - start,
                // AD-57：融合产物必须自带免责标记。
                // 理由同 AD-03/AD-24（机器改写必须单独标记）：跨条融合是模型在**生成新文本**，
                // 它不再逐字对应任何一篇原文，读者无从判断哪句是原文、哪句是模型的归纳。
                // 不标就等于让一段不可核实的内容顶着"日报"的名义出现，
                // 那正好是我们 J3 定案里最担心的那件事。
                "disclaimer", "本节为模型对当日条目的跨条融合产出，非原文；事实请以各条目原文链接为准。",
                "summary", text);
    }

    /**
     * M6-SSE：流式摘要（打字机效果）—— 浏览器看到的是一个字一个字往外蹦。
     *
     * <p>四个不能踩的坑（面试讲这四段，比背 SSE 定义值钱）：
     * 1. **必须换线程**：这条连接要开几十秒。在 Tomcat 的请求线程里生成 = 占着茅坑，
     *    200 个并发就把 Web 容器线程池打满，整个应用假死。所以丢给 sseExecutor。
     * 2. **必须收尾**：complete() / completeWithError() 二选一必调，
     *    漏了这条连接永远挂着，浏览器一直转圈、线程也不释放。
     * 3. **生产要关 Nginx 缓冲**：Nginx 默认攒够一块再发，流式被它一缓冲就退化成同步。
     *    解法是响应头加 `X-Accel-Buffering: no`（本接口已加）。
     * 4. **超时要设**：SseEmitter(60_000) = 60 秒还没吐完就掐断，
     *    因为一条流就是一个线程 + 一个连接，不能无限期占着。
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(HttpServletResponse response) {
        // Nginx 默认会攒够一块再发给浏览器，流式被它一缓冲就退化成"等全部生成完"。
        // 这个响应头就是告诉 Nginx：别缓冲，来一点发一点。
        response.setHeader("X-Accel-Buffering", "no");
        // AD-58：60s → 120s。AD-56 把输入从「纯标题」扩成「编号+来源+源站摘要」之后，
        // token 数明显上涨，生成时间随之变长 —— 实测纯标题版整份综述已要 33.8s（占 60s 上限的 56%），
        // 输入变长后随时可能顶穿。SseEmitter 超时=整个流的总时长上限，
        // 掐断的后果是用户看到半截内容，且这条流占的线程要等到超时才释放。
        SseEmitter emitter = new SseEmitter(120_000L);
        List<String> titles = summaryInputs();   // AD-54/AD-56：与 /summary 同源同格式

        // G35：在**占住线程之前**扣额度。
        // 顺序不能反：这条 SSE 要开几十秒的连接和一个线程，
        // 先提交任务再判预算，等于白白占用资源之后才说「没额度」。
        if (!budget.tryConsume(1)) {
            log.warn("[llm] /stream 被预算拦下（已用 {}/天）", budget.usedToday());
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "今日 LLM 预算已耗尽（llm.daily-budget），本接口需要预算才能调用");
        }

        sseExecutor.submit(() -> {
            try {
                emitter.send(SseEmitter.event()
                        .name("start")
                        .data(Map.of("engine", llmService.engine(), "articleCount", titles.size())));
                llmService.streamSummarize(titles, token -> {
                    try {
                        emitter.send(SseEmitter.event().name("token").data(token));
                    } catch (Exception e) {
                        throw new IllegalStateException("send failed", e);
                    }
                });
                // AD-61：显式发一个 done 事件再关闭。
                // 只调 complete() 的话，前端收到的是"连接断了" —— 它分不清
                // **"模型说完了"** 和 **"网络断了/服务端超时掐断"**，两种情况都只触发 onclose。
                // 后果：被 SseEmitter 超时掐断的半截内容，前端会当成完整结果渲染。
                // 多一个事件，前端就能把这两种结局分开处理。
                emitter.send(SseEmitter.event().name("done")
                        .data(Map.of("engine", llmService.engine(), "finished", true)));
                emitter.complete();
            } catch (Exception e) {
                log.warn("[sse] stream aborted: {}", e.toString());
                emitter.completeWithError(e);
            }
        });

        emitter.onTimeout(() -> log.warn("[sse] timeout, connection will be closed by container"));
        emitter.onError(e -> log.warn("[sse] client error: {}", e.toString()));
        return emitter;
    }

    // ————————————————————————————————————————————
    // G03：日报（前端真正要用的读接口）
    // ————————————————————————————————————————————

    /**
     * 读一期日报。
     *
     * <p>为什么不能拿 /latest 给前端用（G05）：那个接口返回的是**源级统计**
     * （每个源抓了多少、权重多少、前 5 个标题），是个排障视图，不是内容接口。
     * 用 5 条标题做架构判断会得出偏差结论 —— 这个坑已经栽过一次（误判博客园 AI 占比）。
     * 前端读日报必须走这里：返回的是条目全文视图，含 URL、来源、发布时间、摘要。
     */
    @GetMapping("/daily")
    public DailyDigestView daily(@RequestParam(required = false) String date) {
        return digestFacade.getSafely(parseDate(date));
    }

    /**
     * 手动触发生成某一期日报。幂等 —— 同一天重复调用不会产出第二份。
     *
     * <p>定时任务走的也是同一个 Facade（见 DigestScheduler），
     * 保证「手动」和「定时」两个入口共用一套降级策略。
     */
    @PostMapping("/generate")
    public DailyDigestView generate(@RequestParam(required = false) String date) {
        return digestFacade.generateSafely(parseDate(date));
    }

    /**
     * J7 + J8：给日报条目补 LLM 摘要。
     *
     * <p>为什么和 /generate 分成两个接口而不是一步做完（**失败域不同**）：
     * 编排是纯数据库操作几乎不会挂；LLM 会超时、会限流、会欠费，失败率高一个数量级。
     * 合在一起的话 LLM 抖一下整份日报就出不来。
     * 分开之后最坏情况是"今天没有机器改写摘要"，而日报照常 ——
     * **贵的那一层只能锦上添花，不能当地基。**
     *
     * <p>幂等：只挑 ai_summary 为空的条目加工，重复调用不会重复花钱。
     * 预算耗尽会中途停下，剩下的下次有额度时继续。
     */
    @PostMapping("/enrich")
    public DailyDigestEnricher.EnrichResult enrich(@RequestParam(required = false) String date) {
        return enricher.enrich(parseDate(date));
    }

    /** 出过日报的日期列表，前端日期归档导航用。 */
    @GetMapping("/dates")
    public List<LocalDate> dates(@RequestParam(defaultValue = "30") int limit) {
        return digestFacade.listDatesSafely(Math.min(limit, 365));
    }

    /**
     * G17：源健康面板。
     *
     * <p>为什么单独开一个接口而不是塞进 /daily：这是**运维视图**，不是读者视图。
     * 读者关心"今天有什么"，运维关心"哪个源已经三天没出东西了"。
     * 混在一起的结果是两边都不好用 —— 读者被迫看一堆他不懂的字段，
     * 运维则在日报 JSON 里翻找埋在深处的状态码。
     *
     * <p>关键字段是 minutesSinceLastSuccess：**多久没成功过**比"上次失败的原因"更重要。
     * 失败原因是技术细节，而"三天没成功"是明确的、需要人介入的信号。
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        List<SourceHealthTracker.SourceHealth> all = healthTracker.snapshot();
        List<Map<String, Object>> sources = new ArrayList<>();
        long unhealthy = 0;
        for (SourceHealthTracker.SourceHealth h : all) {
            boolean bad = "FAILED".equals(h.lastStatus()) || h.consecutiveFailures() > 0;
            if (bad) {
                unhealthy++;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceId", h.sourceId());
            m.put("name", h.name());
            m.put("lastStatus", h.lastStatus());
            m.put("minutesSinceLastSuccess", h.minutesSinceLastSuccess());
            m.put("consecutiveFailures", h.consecutiveFailures());
            m.put("lastCount", h.lastCount());
            m.put("lastCostMs", h.lastCostMs());
            m.put("lastBytes", h.lastBytes());
            m.put("lastNotModified", h.lastNotModified());
            // 状态文案：304 导致的"0 条"是正常的（源站没更新），
            // 非 304 的"0 条"才可疑（可能是源站改版或地址失效）。
            // 不加这个区分，运维看到 lastCount=0 就要去翻日志 —— 而这两种情况的处置完全不同。
            m.put("statusText", "FAILED".equals(h.lastStatus()) ? "失败"
                    : h.lastNotModified() ? "未更新（304）"
                    : h.lastCount() == 0 ? "无内容（需确认）" : "正常");
            m.put("totalOk", h.totalOk());
            m.put("totalFail", h.totalFail());
            m.put("lastError", h.lastError());
            m.put("healthy", !bad);
            sources.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", AppClock.now().toString());
        out.put("sourceCount", all.size());
        out.put("unhealthyCount", unhealthy);
        out.put("sources", sources);
        return out;
    }

    /**
     * 日期解析失败就退化成今天，而不是抛 400。
     *
     * <p>这是**读**接口：用户手抖把日期打错，得到今天的日报远好过一个红色错误页。
     * 写接口的校验才需要严格（那里错一个字符可能就写错数据），读接口讲究容错。
     */
    private LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) {
            return AppClock.today();
        }
        try {
            return LocalDate.parse(date.trim());
        } catch (DateTimeParseException e) {
            log.warn("[digest] 日期参数无法解析 '{}'，退回今天", date);
            return AppClock.today();
        }
    }
}
