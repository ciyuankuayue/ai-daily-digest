package com.bupt.aidigest.fetcher;

import com.bupt.aidigest.model.SourceArticle;
import java.util.List;

/**
 * 类别一/二：抓取接口契约。
 * 不同源（RSS / API / 网页）实现各自 Adapter，调度层只依赖这个接口，与具体源解耦。
 */
public interface Fetcher {
    String sourceId();
    List<SourceArticle> fetch() throws Exception;

    /**
     * G26：本源单轮最多贡献几条。0 或负数 = 不限。
     *
     * <p>为什么要放在 Fetcher 上（而不是配一张全局表）：配额是**源的属性**，
     * 谁产得多谁自己声明上限，加新源时顺手就定了，不会漏配。
     */
    default int maxItemsPerRun() {
        return 0;
    }

    /**
     * G24：本源的时间窗（小时）。0 或负数 = 跟随全局 {@code digest.window-hours}。
     *
     * <p>为什么全局窗口不够用：各源的更新频率差两个数量级。
     * 官方博客（DeepMind）周级更新，一周前的内容你可能根本没看过，值得进日报；
     * 聚合站（TLDR）日更，两天前的内容早就过期了。
     * 用一个窗口卡所有源的结果必然是：要么饿死低频源，要么放进来一堆旧闻。
     *
     * <p>默认返回 0 而不是写死某个数：绝大多数源跟全局就够了，
     * 只有被实测证明"不合适"的源才需要单独覆盖 —— **例外应当显式声明，而不是默认撒网**。
     */
    default long windowHours() {
        return 0;
    }

    /**
     * G22：源权重，数字越大越优先。用于 G27「挑哪几条」。
     *
     * <p>作用范围要说清：**只在同一个源内部排序时用**。
     * 跨源比较权重没有意义 —— 各源能进日报几条由配额决定，
     * 权重决定的只是「这个源自己超限了，留下哪几条」。
     *
     * <p>为什么需要它：G26 的配额只说了"最多拿 N 条"，没说"拿哪 N 条"。
     * 没有权重时实际取的是 feed 给的前 N 条 —— 那只是**源站的排序**，
     * 而源站的排序依据是它自己的商业逻辑，不是你关心的重要性。
     */
    default int weight() {
        return 0;
    }

    /**
     * 面向人看的源名，默认退回 sourceId。
     *
     * <p>为什么抬到接口上而不是让调用方写 {@code instanceof RssFetcher}：
     * 一旦上层出现 instanceof 判断具体实现类，加一种 Fetcher 就要回来改判断分支 ——
     * 接口就被架空了。名字本来就该是源自己声明的属性，放在接口上，
     * 任何实现想要中文名就自己覆盖，调用方永远只写 {@code fetcher.displayName()}。
     */
    default String displayName() {
        return sourceId();
    }
}
