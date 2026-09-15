package com.bupt.aidigest.llm;

import java.util.List;
import java.util.function.Consumer;

/**
 * 类别六：核心 AI 特性与集成。
 * TODO M4: 调 LLM API 把文章列表浓缩为日报；带 Prompt 模板、重试、降级。
 */
public interface LlmService {

    /** 把文章标题列表浓缩成一份日报摘要。 */
    String summarize(List<String> articles) throws Exception;

    /**
     * J7-LLM：给**单条**文章生成一句话摘要，写进 digest_item.ai_summary。
     *
     * <p>为什么不复用 summarize(List)：那是把一整天的标题压成"一份日报综述"，
     * 而这里要的是"每条一句话"，产物数量完全不同（1 份 vs N 条）。
     * 硬用前者会导致 ai_summary 里存的是整份日报的总结，页面一崩。
     *
     * <p>default 实现是**最弱兼容版**：把单条喂给 summarize。
     * 真实实现（OpenAiLlmService）可以用更贴题的 prompt（带上源站摘要一起给），
     * 但**接口的语义在这两种实现下是一致的** —— 调用方不需要知道走的哪条路。
     */
    default String summarizeOne(String title, String sourceSummary) throws Exception {
        return summarize(List.of(title));
    }

    /**
     * M6-SSE：流式摘要。**每生成一小段就回调一次 onToken**，不等全部生成完。
     *
     * <p>为什么要单独一个方法？因为"流式"不是"把结果切碎了慢慢发"，
     * 而是模型**本来就是一段一段生成的** —— 同步调用是我们在门口等它写完，
     * 流式是它写一个字我们就拿走一个字。这是两种调用方式，不是一个东西的两种包装。
     *
     * <p>default 实现是**兜底方案**：拿完整结果后切成小段吐出（"伪流式"）。
     * 真流式由 {@link OpenAiLlmService} 覆写 —— 走 stream=true，读一行解析一行。
     */
    default void streamSummarize(List<String> articles, Consumer<String> onToken) throws Exception {
        String full = summarize(articles);
        for (int i = 0; i < full.length(); i += 8) {
            onToken.accept(full.substring(i, Math.min(i + 8, full.length())));
        }
    }

    /** 当前生效的是哪个实现（Mock 还是真实）—— 接口返回里带上，一眼看出走的哪条路。 */
    default String engine() {
        return getClass().getSimpleName();
    }
}
