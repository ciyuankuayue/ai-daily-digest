package com.bupt.aidigest.model;

import java.util.List;

/**
 * 一次抓取任务的汇总结果。Controller 直接返回这个结构给调用方看。
 *
 * <p>M3 新增去重统计：count 是抓到的总条数，newCount / dupCount 是 Redis
 * 去重闸门放行/拦下的条数 —— 连续调两次 /run，第二次 newCount=0 就是
 * 去重生效的铁证（面试演示就用这个）。
 *
 * @param sourceId   源标识
 * @param sourceName 源显示名（日志/页面展示用）
 * @param count      抓到多少条
 * @param outdated   其中超出时间窗（太老）被拦下的条数
 * @param spamCut    其中命中广告/赞助关键词被拦下的条数（G32）
 * @param quotaCut   剩余条数里，被单源配额挤掉的条数（G26）
 * @param newCount   通过配额后，第一次见到的条数（SETNX 抢到锁）
 * @param dupCount   通过配额后，重复的条数（key 已存在，被拦下）
 * @param titles     前 5 条标题（演示/日志用，不返回全文省流量）
 * @param costMs     该源耗时
 * @param error      失败时的错误信息，成功为 null
 * @param notModified G21：本次是否命中 304（源站内容没变，整个响应体没下载）
 * @param bytes       G21：本次实际下载的字节数。304 时为 0 —— 这个数字是省带宽的收益凭证
 *
 * <p>数学关系恒等式：count = outdated + spamCut + quotaCut + newCount + dupCount。
 * 每一级都单独计数，是为了让「这一层淘汰了多少」可见 —— 见 G23/G28 的教训：
 * **静默丢弃比报错危险得多。**
 */
public record FetchResult(
        String sourceId,
        String sourceName,
        int count,
        int outdated,
        int spamCut,
        int quotaCut,
        int newCount,
        int dupCount,
        List<String> titles,
        long costMs,
        String error,
        boolean notModified,
        long bytes) {

    /** 没有条件请求参与时的便捷构造（失败兜底、降级路径用）。 */
    public FetchResult(String sourceId, String sourceName, int count, int outdated,
                       int spamCut, int quotaCut, int newCount, int dupCount,
                       List<String> titles, long costMs, String error) {
        this(sourceId, sourceName, count, outdated, spamCut, quotaCut, newCount, dupCount,
                titles, costMs, error, false, 0L);
    }

    public boolean ok() {
        return error == null;
    }
}
