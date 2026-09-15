package com.bupt.aidigest.service;

import com.bupt.aidigest.entity.ArticleEntity;
import com.bupt.aidigest.entity.DailyDigestEntity;
import com.bupt.aidigest.entity.DigestItemEntity;
import com.bupt.aidigest.llm.LlmBudgetService;
import com.bupt.aidigest.llm.LlmService;
import com.bupt.aidigest.repository.ArticleRepository;
import com.bupt.aidigest.repository.DailyDigestRepository;
import com.bupt.aidigest.repository.DigestItemRepository;
import com.bupt.aidigest.util.LlmOutputGuard;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * J7 + J8：给日报条目补 LLM 摘要（ai_summary）。
 *
 * <p><b>为什么它和"生成日报"是两个动作</b>：生成日报（DailyDigestService）不调 LLM，
 * 这里才调。拆开的理由是**失败域不同** ——
 * <ul>
 *   <li>编排是纯数据库操作，几乎不会失败，失败了整个日报就没有；</li>
 *   <li>LLM 会超时、会限流、会欠费，失败率天生比数据库高一个数量级。</li>
 * </ul>
 * 合在一起的话，LLM 抖一下就把整份日报搭进去。
 * 分开之后最坏情况是"今天没有机器改写摘要"，而日报照样出 ——
 * **贵的那一层只能锦上添花，不能成为地基。**
 *
 * <p>J7 降级核心：**单条失败不影响其他条**。某条加工失败就把它的 ai_summary 留空，
 * 页面自动回退显示源站摘要，读者看到的内容依然完整、依然可核实。
 * 这就是 "LLM 只表达，不生产事实" 在代码里的样子 —— 它挂了，事实还在。
 *
 * <p>J8 成本控制：每加工一条前先申请预算，额度耗尽就停手，
 * 剩下的条目保持未加工状态，**下次有额度时会继续**（所以只挑 ai_summary 为空的条目加工）。
 */
@Slf4j
@Service
public class DailyDigestEnricher {

    /**
     * @param rejected G09：被守门员拦下的条数（空输出 / 复读标题 / 模型套话）。
     *                 单独计数而不并进 skipped —— skipped 里混着"文章没了"和"LLM 报错"，
     *                 而 rejected 是**第三种情况：LLM 给了答案，但我们判定它不能用**。
     *                 这个数字持续偏高说明 prompt 有问题，而不是系统有问题，两类故障的修法完全不同。
     */
    public record EnrichResult(LocalDate date, String engine, int pending, int rewritten,
                               int skipped, int rejected, boolean budgetExhausted, long costMs) {}

    private final DailyDigestRepository digestRepo;
    private final DigestItemRepository itemRepo;
    private final ArticleRepository articleRepo;
    private final LlmService llm;
    private final LlmBudgetService budget;

    public DailyDigestEnricher(DailyDigestRepository digestRepo,
                               DigestItemRepository itemRepo,
                               ArticleRepository articleRepo,
                               LlmService llm,
                               LlmBudgetService budget) {
        this.digestRepo = digestRepo;
        this.itemRepo = itemRepo;
        this.articleRepo = articleRepo;
        this.llm = llm;
        this.budget = budget;
    }

    /**
     * 给指定日期的日报补机改摘要。幂等：只挑 ai_summary 为空的条目，重复调用不会重复花钱。
     */
    public EnrichResult enrich(LocalDate date) {
        long start = System.currentTimeMillis();
        String engine = llm.engine();

        Optional<DailyDigestEntity> opt = digestRepo.findByDigestDate(date);
        if (opt.isEmpty()) {
            log.warn("[enrich] {} 还没有日报，先调用 /api/digest/generate", date);
            return new EnrichResult(date, engine, 0, 0, 0, 0, false, System.currentTimeMillis() - start);
        }

        List<DigestItemEntity> pending = itemRepo.findByDigestIdOrderByRank(opt.get().getId()).stream()
                .filter(di -> di.getAiSummary() == null || di.getAiSummary().isBlank())
                .toList();
        if (pending.isEmpty()) {
            log.info("[enrich] {} 所有条目已加工，跳过", date);
            return new EnrichResult(date, engine, 0, 0, 0, 0, false, System.currentTimeMillis() - start);
        }

        // 一次性把文章捞回来，不在循环里单条查（N+1）
        Map<Long, ArticleEntity> cache = articleRepo
                .findAllByIdIn(pending.stream().map(DigestItemEntity::getArticleId).toList())
                .stream()
                .collect(Collectors.toMap(ArticleEntity::getId, a -> a, (x, y) -> x));

        int rewritten = 0;
        int skipped = 0;
        int rejected = 0;
        boolean exhausted = false;

        for (DigestItemEntity di : pending) {
            ArticleEntity a = cache.get(di.getArticleId());
            if (a == null) {
                skipped++;
                continue;
            }
            if (!budget.tryConsume(1)) {
                exhausted = true;
                break;
            }
            try {
                String raw = llm.summarizeOne(a.getTitle(), a.getSummary());
                // G09：落库前过守门员。返回 null = 这份输出不配顶着「机器改写」的标记展示。
                // 注意顺序：先校验、后写库。写进去再发现有问题就已经晚了 ——
                // 读者可能已经看过并转发了那个错误版本。
                String s = LlmOutputGuard.validate(a.getTitle(), raw);
                if (s != null) {
                    di.setAiSummary(s.length() <= 1000 ? s : s.substring(0, 1000));
                    itemRepo.save(di);
                    rewritten++;
                } else {
                    // 空输出 / 复读标题 / 模型套话 —— 一律当成"这次没加工成功"，
                    // 保留 NULL 而不是写空串：NULL 的语义是"未加工"，空串会被前端当成"加工过但内容为空"。
                    rejected++;
                    skipped++;
                    log.warn("[enrich] 条目 {} 的 LLM 输出未通过校验（标题：{}），保留源站摘要",
                            di.getArticleId(), a.getTitle());
                }
            } catch (Exception e) {
                // 单条失败：留空 ai_summary，页面自动回退到源站摘要。不中断整批。
                skipped++;
                log.warn("[enrich] 条目 {} 加工失败，保留源站摘要：{}", di.getArticleId(), e.getMessage());
            }
        }

        long cost = System.currentTimeMillis() - start;
        log.info("[enrich] {} 完成：engine={} 改写 {} / 待加工 {}，跳过 {}（其中 {} 条未通过输出校验），预算耗尽={}，{} ms",
                date, engine, rewritten, pending.size(), skipped, rejected, exhausted, cost);
        return new EnrichResult(date, engine, pending.size(), rewritten, skipped, rejected,
                exhausted, cost);
    }
}
