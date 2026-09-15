package com.bupt.aidigest.config;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * M2：抓取专用线程池。
 *
 * <p>面试落点 —— 7 个参数为什么这么定：
 * 1. corePoolSize=4、maximumPoolSize=8：抓取是 IO 密集型（大部分时间在等网络），
 *    线程数可以大于核数；核多的一般机器上 4~8 足够把多个源打满，太多反而抢连接池。
 * 2. 队列用有界 ArrayBlockingQueue(200)：Executors.newFixedThreadPool 默认无界队列，
 *    任务无限堆积会 OOM —— 这就是面试题「为什么禁止用 Executors」的答案。
 * 3. CallerRunsPolicy：队列满时让提交任务的线程自己执行，不丢任务 + 天然背压
 *    （调度线程被占住，自然就不会再产生新任务）。
 * 4. 自定义线程名 fetcher-N：日志里一眼分清是哪个池在干活（面试点：线程池命名规范）。
 */
@Configuration
public class ThreadPoolConfig {

    @Bean("fetcherExecutor")
    public ThreadPoolExecutor fetcherExecutor() {
        return new ThreadPoolExecutor(
                4,                              // 核心线程数：常驻
                8,                              // 最大线程数：高峰期可扩
                60L, TimeUnit.SECONDS,          // 空闲线程存活时间：超过 60s 回收多余线程
                new ArrayBlockingQueue<>(200),  // 任务队列：有界，防 OOM
                namedThreadFactory("fetcher-"), // 线程工厂：起名
                new ThreadPoolExecutor.CallerRunsPolicy()); // 拒绝策略：调用者自己跑
    }

    /**
     * M6-SSE：流式推送专用线程池。
     *
     * <p>为什么不跟 fetcherExecutor 共用一个池？—— **线程池隔离（舱壁模式）**：
     * 1. **任务性质不同**：抓取是"几百毫秒就完事"的短任务；SSE 是"占着线程几十秒"的长任务。
     *    混在一个池里，几个流式请求就能把抓取线程全占死，定时任务直接不干活。
     * 2. **拒绝策略不同**：fetcher 用 CallerRuns（让提交者自己跑，不丢任务）；
     *    但 SSE 让 Tomcat 线程自己跑 = 把 HTTP 连接池打满，这里必须 Abort（拒绝就拒绝）。
     */
    @Bean("sseExecutor")
    public ThreadPoolExecutor sseExecutor() {
        return new ThreadPoolExecutor(
                4,                              // 核心：同时能撑 4 条流
                16,                             // 最大：峰值扩到 16 条
                60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(100),  // 有界：最多再排 100 条，防 OOM
                namedThreadFactory("sse-"),
                new ThreadPoolExecutor.AbortPolicy()); // 满了直接拒绝，浏览器会重连
    }

    private ThreadFactory namedThreadFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            Thread t = new Thread(runnable, prefix + seq.getAndIncrement());
            if (!t.isDaemon()) {
                t.setDaemon(false); // 非守护线程：JVM 退出前会等它跑完，日志不丢
            }
            return t;
        };
    }
}
