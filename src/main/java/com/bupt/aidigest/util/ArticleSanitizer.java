package com.bupt.aidigest.util;

import com.bupt.aidigest.util.AppClock;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * 入库前的**不可信输入清洗层**。外部源站给的任何字段都先过这一层。
 *
 * <p>为什么单独拎出来成一坨而不是散在 ArticleEntity.from() 里：
 * 这些都是**纯函数**（同样的输入必定同样的输出，不碰数据库、不碰网络），
 * 单独放意味着它们可以被单独测试 —— 「源站给了一坨垃圾，入库后是什么样」
 * 这件事应该有测试兜着，而不是靠肉眼看日报。
 *
 * <p>已经在这个项目里抓到的三类脏数据：
 * <ol>
 *   <li>HTML 标签塞进 description（G02）—— 前端用 innerHTML 渲染就是 XSS 口子；</li>
 *   <li>发布时间超前于现在（G33）—— 实测 OpenAI feed 里写过
 *       {@code Mon, 14 Sep 2026 00:00:00 GMT}（提前两天的排期），InfoQ 也超前一小时。
 *       危害是它会被当成"最新"排到日报第一条；</li>
 *   <li>伪摘要（G33）—— InfoQ 的 description 常年是 {@code 点击查看原文>}，
 *       实测 382 条里 46 条是这个。它不是摘要，是引导语，占版面还让人以为内容就这么点。</li>
 * </ol>
 *
 * <p>共同的处理哲学：<b>宁可留空，不可留假</b>。
 * 摘要不确定就置 NULL（前端不显示区块），时间不可信就退回 fetched_at（= 刚抓到）。
 * 假信息比没信息更糟 —— 读者不会分辨，只会照着信。
 */
@Slf4j
public final class ArticleSanitizer {

    private ArticleSanitizer() {
    }

    /**
     * 容忍的时钟超前量（小时）。源站服务器时钟比我们快一点点属于正常，
     * 超过这个值基本可以断定是"排期/预告"或者时区标错。
     */
    private static final long FUTURE_TOLERANCE_HOURS = 2;

    /** 短于此长度的摘要没有信息量，等同于没给 */
    private static final int MIN_SUMMARY_LEN = 15;

    /** 典型引导语而不是内容摘要 */
    private static final List<String> FAKE_SUMMARY_KEYWORDS =
            List.of("点击查看原文", "查看全文", "阅读全文", "查看全文>>", "read more");

    /**
     * 校正发布时间：源站时间超前超过容忍量时，退回***当前时刻***。
     *
     * <p>为什么退回到"现在"而不是直接丢弃/null：**publish_time 是排序键**，
     * 一旦为 NULL，这篇很可能是刚发布的内容反而被沉到日报底部（COALESCE 会用 fetched_at，
     * 其实一样，但显式写 fetched_at 语义更清楚 —— 它确实就是"我们刚刚拿到"的）。
     *
     * <p>为什么不保留原始值另设可信标记字段：那要多加一列、多加一个 stopped bool，
     * 而读者真正关心的只有一个问题 —— "这条有多新"。一个已经被校正过的时间字段
     * 比"两列数据要你自己判断信哪个"简单得多。
     */
    public static LocalDateTime trustedPublishTime(Instant publishedAt) {
        if (publishedAt == null) {
            return null;
        }
        LocalDateTime t = LocalDateTime.ofInstant(publishedAt, AppClock.ZONE);
        LocalDateTime now = AppClock.now();
        if (t.isAfter(now.plusHours(FUTURE_TOLERANCE_HOURS))) {
            log.warn("[sanitize] 源站发布时间超前不可信：{} > 现在+{}h（{}），退回抓取时间",
                    t, FUTURE_TOLERANCE_HOURS, now);
            return now;
        }
        return t;
    }

    /**
     * 清洗摘要：去 HTML 标签 → 剔除伪摘要 → 截断。
     *
     * @return 干净的摘要；无有效内容返回 null（调用方决定"没摘要"怎么展示）
     */
    public static String cleanSummary(String raw) {
        if (raw == null) {
            return null;
        }
        String s = stripHtml(raw);
        if (s.isBlank()) {
            return null;
        }
        if (s.length() < MIN_SUMMARY_LEN) {
            // 例：整段正文被 <a> 标签包住，去标签后只剩"原文"
            return null;
        }
        // 判据是「剔掉引导语之后还剩不剩东西」，而不是「出现关键词就枪毙」。
        // 直接 contains 会误杀：英文源的正常摘要结尾经常带着 "… Read more"，
        // 人家前面一整段是真内容。这里只在"除了引导语啥都没剩下"时才判为伪摘要。
        String rest = s.toLowerCase();
        for (String kw : FAKE_SUMMARY_KEYWORDS) {
            rest = rest.replace(kw.toLowerCase(), "");
        }
        rest = rest.replaceAll("[\\s>\\-—·、，,。.！!？?\"'：:|/\\\\]", "");
        if (rest.isEmpty()) {
            return null;
        }
        return s.length() <= 1000 ? s : s.substring(0, 1000);
    }

    /** 去掉 HTML 标签与常见实体，只留纯文本。 */
    public static String stripHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("(?is)<script.*?</script>", "")
                .replaceAll("(?is)<style.*?</style>", "")
                .replaceAll("(?s)<[^>]+>", "")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replaceAll("\\s+", " ")
                .trim();
    }
}
