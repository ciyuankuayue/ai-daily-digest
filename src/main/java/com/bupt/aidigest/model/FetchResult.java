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
 * @param newCount   其中第一次见到的条数（SETNX 抢到锁）
 * @param dupCount   其中重复的条数（key 已存在，被拦下）
 * @param titles     前 5 条标题（演示/日志用，不返回全文省流量）
 * @param costMs     该源耗时
 * @param error      失败时的错误信息，成功为 null
 */
public record FetchResult(
        String sourceId,
        String sourceName,
        int count,
        int newCount,
        int dupCount,
        List<String> titles,
        long costMs,
        String error) {

    public boolean ok() {
        return error == null;
    }
}
