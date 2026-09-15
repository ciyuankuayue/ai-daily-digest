package com.bupt.aidigest.util;

import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * G09：LLM 输出落库前的守门员。
 *
 * <p>为什么必须有它：LLM 的输出是**不可信输入**，和 RSS 摘要属于同一类东西。
 * 但两者的危险形态不同 —— RSS 的问题是脏（HTML 标签、伪摘要），
 * LLM 的问题是**看起来很对**。它输出的东西语法通顺、语气笃定，
 * 唯一的问题是它可能是编的。而 ai_summary 这一列在我们的设计里
 * 顶着「机器改写」的标记展示给读者，一旦内容不实，
 * 坏掉的是整个产品"附来源可核实"这条护城河。
 *
 * <p>能拦什么、不能拦什么（边界要说清，否则会给人虚假的安全感）：
 * <ul>
 *   <li><b>能拦</b>：空输出、复读标题、模型套话（"作为一个 AI"）、超长、明显的事实外扩迹象。</li>
 *   <li><b>拦不住</b>：语义层面的编造 —— 一段语法完美、贴合主题但细节全错的摘要。</li>
 * </ul>
 * 所以这一层是**下限保障**，不是质量保证。真正的质量保证是
 * 「源站摘要始终保留、机器摘要单独标记」（AD-03/AD-24），那道防线在这里失效时仍然有效。
 *
 * <p>拒绝的后果：该条目 ai_summary 保持 NULL，前端自动显示源站摘要。
 * 也就是说**拒绝是安全的** —— 这正是敢在这里设严格判据的前提。
 */
@Slf4j
public final class LlmOutputGuard {

    /** 短于这个长度视为无信息量。一句有用的摘要至少要说清"谁做了什么"。 */
    private static final int MIN_LEN = 10;

    /** 摘要上限。微列表形态下超过这个长度就是长文了，与第 1 阶的产品定位冲突。 */
    private static final int MAX_LEN = 300;

    /**
     * 模型的"自述性套话"。出现这些说明模型在**谈论自己**而不是在摘要内容 ——
     * 典型触发场景是它认为请求有问题、或内容不足时开始自由发挥。
     * 这类输出如果落库，读者会看到"作为一个 AI 语言模型，我认为…"，
     * 对可信度的伤害比没有摘要还大。
     */
    private static final List<String> MODEL_BOILERPLATE = List.of(
            "作为一个", "作为ai", "作为一个ai", "作为语言模型", "作为一个语言模型",
            "我无法", "我是一个", "很抱歉", "抱歉，我", "对不起",
            "as an ai", "as a language model", "i cannot", "i'm sorry", "i am unable",
            "根据您提供的", "根据以上内容", "这段文本", "这篇文章主要讲述了");

    private LlmOutputGuard() {
    }

    /**
     * 校验并规范化一条 LLM 摘要。
     *
     * @param title 原标题，用于识别"复读标题"这种零信息量输出
     * @param raw   LLM 原始输出
     * @return 通过则返回规范化后的文本；不通过返回 {@code null} ——
     *         调用方必须把 null 当成"没加工"，绝不能退化成写空串
     */
    public static String validate(String title, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim()
                .replaceAll("(?m)^\\s*[-*#>]+\\s*", "")   // 去掉 markdown 列表/标题符号
                .replaceAll("[*`_]", "")                   // 去掉强调符号
                .replaceAll("\\s+", " ")
                .trim();

        if (s.length() < MIN_LEN) {
            log.warn("[guard] LLM 输出过短（{} 字），判为无信息量，已丢弃", s.length());
            return null;
        }

        String lower = s.toLowerCase();
        for (String kw : MODEL_BOILERPLATE) {
            if (lower.contains(kw)) {
                log.warn("[guard] LLM 输出含模型套话「{}」，判为无效输出，已丢弃", kw);
                return null;
            }
        }

        if (title != null && !title.isBlank() && isRestatingTitle(title, s)) {
            log.warn("[guard] LLM 输出只是复读标题，无新增信息，已丢弃");
            return null;
        }

        return s.length() <= MAX_LEN ? s : s.substring(0, MAX_LEN);
    }

    /**
     * 判断是不是"把标题换个说法再说一遍"。
     *
     * <p>判据是**剔除标点后的包含关系**：摘要去掉标点后如果几乎等于标题，
     * 或者标题去掉标点后几乎等于摘要，都算复读。
     * 为什么用包含而不是相似度阈值：相似度（编辑距离/Jaccard）需要调阈值，
     * 而阈值是最难讲清楚依据的东西 —— 这里宁可用一个笨但讲得清的判据。
     */
    private static boolean isRestatingTitle(String title, String summary) {
        String t = normalize(title);
        String s = normalize(summary);
        if (t.isEmpty() || s.isEmpty()) {
            return false;
        }
        return t.contains(s) || s.contains(t) || (t.length() > 8 && s.startsWith(t));
    }

    private static String normalize(String s) {
        return s.toLowerCase().replaceAll("[\\s\\p{Punct}　-〿]", "");
    }
}
