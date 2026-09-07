package com.bupt.aidigest.model;

import java.util.List;

/**
 * 一次抓取任务的汇总结果。Controller 直接返回这个结构给调用方看。
 *
 * @param sourceId   源标识
 * @param sourceName 源显示名（日志/页面展示用）
 * @param count      抓到多少条
 * @param titles     前 5 条标题（演示/日志用，不返回全文省流量）
 * @param costMs     该源耗时
 * @param error      失败时的错误信息，成功为 null
 */
public record FetchResult(
        String sourceId,
        String sourceName,
        int count,
        List<String> titles,
        long costMs,
        String error) {

    public boolean ok() {
        return error == null;
    }
}
