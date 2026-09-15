package com.bupt.aidigest.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * G17：源级健康台账 —— 把"源站是否还活着"从日志里抬到**可查询的状态**。
 *
 * <p>为什么需要它：源站故障现在的唯一痕迹是一行 WARN 日志。
 * 日志是给人**事后翻**的，没有任何东西会主动告诉你"某个源已经连续三天没抓到东西了"。
 * 而一个静默失效的源，表现和"这个源最近没更新"完全一样 —— 你会一直以为它正常。
 *
 * <p>为什么放内存不放库：这是**运行时状态**，不是业务数据。
 * 重启即丢失是可接受的（重启后第一次抓取会重新填充），
 * 为了它建一张表反而是把运维信号和业务数据混在了一起。
 *
 * <p>它回答三个问题：
 * <ol>
 *   <li>这个源上次成功是什么时候？（多久没成功 = 可疑）</li>
 *   <li>它连续失败了几次？（偶发失败 vs 彻底挂了）</li>
 *   <li>它每次贡献多少条？（产量骤降 = 源站改版或内容策略变了）</li>
 * </ol>
 */
@Slf4j
@Component
public class SourceHealthTracker {

    /** 连续失败达到这个次数就打 ERROR —— 从"正常抖动"升级为"需要人看一眼"。 */
    private static final int FAIL_ALERT_THRESHOLD = 3;

    private final Map<String, SourceHealth> health = new ConcurrentHashMap<>();

    public void recordSuccess(String sourceId, String name, int count, long costMs,
                              long bytes, boolean notModified) {
        SourceHealth h = health.computeIfAbsent(sourceId, k -> new SourceHealth(sourceId, name));
        h.ok(count, costMs, bytes, notModified);
    }

    public void recordFailure(String sourceId, String name, String error) {
        SourceHealth h = health.computeIfAbsent(sourceId, k -> new SourceHealth(sourceId, name));
        h.fail(error);
        if (h.consecutiveFailures >= FAIL_ALERT_THRESHOLD) {
            // 单条 WARN 会被淹没在日志里；连续失败必须升级告警级别，
            // 否则"源已经死了三天"和"源抖了一下"在日志里看起来一模一样。
            log.error("[health] 源 {} 连续失败 {} 次，最近错误：{} —— 需要人工确认源站是否还有效",
                    sourceId, h.consecutiveFailures, error);
        }
    }

    /** 健康快照，按源 id 排序（输出稳定，便于对比两次结果）。 */
    public List<SourceHealth> snapshot() {
        List<SourceHealth> list = new ArrayList<>(health.values());
        list.sort(Comparator.comparing(SourceHealth::sourceId));
        return List.copyOf(list);
    }

    /**
     * 单个源的健康状态。
     *
     * <p>用可变对象 + synchronized 而不是不可变 record：这些字段每次抓取都会被并发更新
     * （多个源在不同线程里跑）。这里的数据量极小、锁竞争可忽略，
     * 简单粗暴地加锁比引入原子引用数组更容易读，也不容易写错。
     */
    public static class SourceHealth {
        private final String sourceId;
        private final String name;
        private volatile String lastStatus = "NEVER_RUN";
        private volatile long lastSuccessAt = 0;
        private volatile long lastAttemptAt = 0;
        private volatile String lastError;
        private volatile int lastCount;
        private volatile long lastCostMs;
        private volatile long lastBytes;
        private volatile boolean lastNotModified;
        private volatile int consecutiveFailures;
        private volatile long totalOk;
        private volatile long totalFail;

        SourceHealth(String sourceId, String name) {
            this.sourceId = sourceId;
            this.name = name;
        }

        synchronized void ok(int count, long costMs, long bytes, boolean notModified) {
            this.lastStatus = "OK";
            this.lastSuccessAt = System.currentTimeMillis();
            this.lastAttemptAt = lastSuccessAt;
            this.lastCount = count;
            this.lastCostMs = costMs;
            this.lastBytes = bytes;
            this.lastNotModified = notModified;
            this.consecutiveFailures = 0;
            this.lastError = null;
            this.totalOk++;
        }

        synchronized void fail(String error) {
            this.lastStatus = "FAILED";
            this.lastAttemptAt = System.currentTimeMillis();
            this.lastError = error;
            this.consecutiveFailures++;
            this.totalFail++;
        }

        public String sourceId() {
            return sourceId;
        }

        public String name() {
            return name;
        }

        public String lastStatus() {
            return lastStatus;
        }

        /** 上次成功距现在多少分钟。-1 = 从来没成功过（比"很久之前"更值得警惕）。 */
        public long minutesSinceLastSuccess() {
            return lastSuccessAt == 0 ? -1
                    : (System.currentTimeMillis() - lastSuccessAt) / 60_000;
        }

        public long lastAttemptAt() {
            return lastAttemptAt;
        }

        public String lastError() {
            return lastError;
        }

        public int lastCount() {
            return lastCount;
        }

        public long lastCostMs() {
            return lastCostMs;
        }

        public long lastBytes() {
            return lastBytes;
        }

        public boolean lastNotModified() {
            return lastNotModified;
        }

        public int consecutiveFailures() {
            return consecutiveFailures;
        }

        public long totalOk() {
            return totalOk;
        }

        public long totalFail() {
            return totalFail;
        }
    }
}
