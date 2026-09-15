package com.bupt.aidigest.model;

import java.time.LocalDateTime;

/**
 * G03：日报里的**一条**。这是第 1 阶定的交付物形态：**微列表**，不是文章。
 *
 * <p>字段取舍呼应第 6 阶那道字段题：
 * <ul>
 *   <li>title / url / sourceId / sourceName —— 第 1 阶的护城河「每条附来源」，
 *       必须有 URL，否则用户无法核实；</li>
 *   <li>publishTime + publishDate + relativeTime —— G30：发布时间是**排序键**不是装饰。
 *       窗口放宽到 72h 之后日报必然混着旧闻，不显示时间用户会误判时效性；</li>
 *   <li><b>sourceSummary 与 aiSummary 严格分开</b> —— 这是字段题里最重要的一条。
 *       sourceSummary 是源站给的原文摘要，aiSummary 是 LLM 改写的。
 *       合成一个字段，用户会把机器的改写当成原文引用，
 *       「可核实」这个护城河就在 UI 层失效了。分开之后 aiSummary 为 null 就是
 *       「还没加工」的显式状态，前端可以如实标注。</li>
 * </ul>
 *
 * <p>为什么 relativeTime 在后端算而不是前端算：时间的相对口径（今天/昨天）
 * 取决于**日报日期**与发布时间的差，而这个基准应该是服务端一致的。
 * 前端各浏览器时区不同，各自算会出现「同一份日报在不同机器显示不同」的问题。
 */
public record DigestEntryView(
        Long id,
        String sourceId,
        String sourceName,
        String title,
        String url,
        /** 源站原摘要（可能为 null：源站没给） */
        String sourceSummary,
        /** LLM 改写摘要（可能为 null：未加工） */
        String aiSummary,
        LocalDateTime publishTime,
        /** yyyy-MM-dd，供前端按日期分组 */
        String publishDate,
        /** 今天 / 昨天 / N 天前 */
        String relativeTime,
        /** G39：几个源报道过这条。1 = 独家；>1 = 多源共振，值得优先看 */
        int heatCount
) {
    /** 前端实际该显示的那句话：优先 LLM，没有就退回源站。 */
    public String displaySummary() {
        if (aiSummary != null && !aiSummary.isBlank()) {
            return aiSummary;
        }
        return sourceSummary == null ? "" : sourceSummary;
    }

    /**
     * G39：是否被多个源同时报道。
     *
     * <p>为什么把它做成"是否 >1"而不是直接暴露数字：对读者来说有意义的信息是
     * 「这件事不止一家在报」，而不是精确的 3 家还是 4 家 —— 后者是运营指标，不是阅读信号。
     * 把连续量降成二值，UI 上也更好表达（一个角标胜过一串数字）。
     */
    public boolean multiSource() {
        return heatCount > 1;
    }

    /** 内容是否经过 LLM 改写 —— 前端据此打标，不许让读者把改写当原文。 */
    public boolean aiRewritten() {
        return aiSummary != null && !aiSummary.isBlank();
    }
}
