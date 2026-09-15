package com.bupt.aidigest.model;

import com.bupt.aidigest.util.AppClock;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * G03：一份日报的完整视图。整个「今天的日报」这个概念第一次成为可返回的数据。
 *
 * <p>status 三种：
 * <ul>
 *   <li>READY —— 有内容，正常出报；</li>
 *   <li>EMPTY —— 今天确实没抓到东西（源站都没更新）。<b>这不是错误</b>，
 *       与"系统坏了"必须区分开，否则运维看到 0 条日报不知道该不该报警；
 *       这也是 G28「源站没内容 vs 我解析没了」在日报层的延伸；</li>
 *   <li>FAILED —— 生成过程真的抛了异常（DB 挂了等）。此时 itemCount 可能为 0，
 *       但 errorMsg 会留下原因，**绝不静默**。</li>
 * </ul>
 *
 * <p>degraded=true 表示这次返回的是旧数据（生成失败后回退给上一次的结果）。
 * 呼应 M4-a 的降级原则：**能力降级但服务不中断** —— 用户看到昨天的内容，
 * 好过看到一个 500 错误页。
 */
public record DailyDigestView(
        LocalDate date,
        String status,
        int itemCount,
        LocalDateTime updatedAt,
        String errorMsg,
        boolean degraded,
        List<DigestEntryView> items
) {
    public static DailyDigestView empty(LocalDate date) {
        return new DailyDigestView(date, "EMPTY", 0, AppClock.now(), null, false, List.of());
    }
}
