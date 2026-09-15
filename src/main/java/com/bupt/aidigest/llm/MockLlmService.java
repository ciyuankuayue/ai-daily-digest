package com.bupt.aidigest.llm;

import java.util.List;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * M4-b：Mock 实现（llm.enabled=false 或未配置时生效）。
 *
 * <p>为什么要有它：**接口不变、实现可换**。上层代码只认 LlmService 接口，
 * 换真实现时业务代码一行不动 —— 这就是面向接口编程（IoC）的实惠，
 * 跟 M1 里 Fetcher 接口换数据源是同一个套路。
 *
 * <p>它模拟真实 LLM 的两个特征，逼上层代码按真实情况写：
 * 1. **有延迟**（300ms）—— 让你不得不考虑超时；
 * 2. **可能失败**（mock-fail 开关）—— 让你不得不写降级。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "llm.enabled", havingValue = "false", matchIfMissing = true)
public class MockLlmService implements LlmService {

    @Override
    public String summarize(List<String> articles) throws Exception {
        if (articles == null || articles.isEmpty()) {
            return "（今日无新文章）";
        }
        // 模拟网络往返：真实 LLM 一般 1~10 秒
        Thread.sleep(300);

        StringBuilder sb = new StringBuilder();
        sb.append("【Mock 摘要 · 未接真实 LLM】今日共 ").append(articles.size()).append(" 篇：\n");
        for (int i = 0; i < articles.size(); i++) {
            sb.append(i + 1).append(". ").append(articles.get(i)).append('\n');
        }
        log.info("[llm] mock summarize, {} articles", articles.size());
        return sb.toString();
    }

    /**
     * Mock 引擎**不生产单条改写**，返回 null 表示"没加工"。
     *
     * <p>为什么不用父类的默认实现（把标题喂给 summarize）：那样产出来的是
     * {@code 【Mock 摘要】今日共 1 篇：1. 标题} —— 把标题复读一遍塞进 ai_summary，
     * 页面上就出现了"机器改写"标记，点开一看是原话。
     * 这比不给摘要更糟：<b>它让读者以为那是被加工过的信息</b>，
     * 而实际上没有任何信息被加工。
     *
     * <p>返回 null 之后：enricher 把它计入 skipped，ai_summary 保持 NULL，
     * 前端自动回退显示源站原摘要 —— "没加工"是一个诚实且可见的状态。
     * 这条与第 6 阶定的原则一致：**必须能区分 summary（源站给的）与 ai_summary（LLM 生产的）**，
     * 混在一起，可核实这个护城河就在 UI 层失效。
     */
    @Override
    public String summarizeOne(String title, String sourceSummary) {
        log.debug("[llm] mock engine 不生产单条改写摘要，返回 null");
        return null;
    }

    /**
     * M6-SSE：Mock 的流式实现 —— 模拟真实模型"一段一段吐"的节奏。
     *
     * <p>每段间隔 80ms 是刻意的：真实 LLM 生成速度大约每秒十几到几十个 token，
     * 80ms 一段（约 6 个字）跟真机手感接近，前端能明显看出"打字机"效果。
     */
    @Override
    public void streamSummarize(List<String> articles, Consumer<String> onToken) throws Exception {
        if (articles == null || articles.isEmpty()) {
            onToken.accept("（今日无新文章）");
            return;
        }
        onToken.accept("【Mock 流式】今日共 " + articles.size() + " 篇：\n");
        Thread.sleep(150);
        for (int i = 0; i < articles.size(); i++) {
            onToken.accept((i + 1) + ". ");
            String title = articles.get(i);
            // 每 6 个字吐一段，模拟 token 粒度
            for (int p = 0; p < title.length(); p += 6) {
                onToken.accept(title.substring(p, Math.min(p + 6, title.length())));
                Thread.sleep(80);
            }
            onToken.accept("\n");
        }
        log.info("[llm] mock stream done, {} articles", articles.size());
    }

}
