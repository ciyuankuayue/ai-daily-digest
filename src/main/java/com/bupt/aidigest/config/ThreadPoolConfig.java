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
