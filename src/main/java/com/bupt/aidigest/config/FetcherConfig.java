package com.bupt.aidigest.config;

import com.bupt.aidigest.fetcher.RetryOnTimeoutInterceptor;
import com.bupt.aidigest.fetcher.RssFetcher;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Configuration;

/**
 * M1/M2：数据源注册中心。
 *
 * <p>加一个新源 = 在这里加一个 @Bean，不需要写新类。RssFetcher 是同一个类、不同参数。
 *
 * <p>面试落点：开放封闭原则 —— 对扩展开放（加源加 Bean），对修改封闭（上层 DigestService
 * 只依赖 Fetcher 接口，永远不用改）。
 *
 * <p>G12：源分两类。旧的三个中文泛技术源（ruanyifeng/cnblogs/infoq）保留做对照，
 * 新加的五个是 AI 垂直源。跑一次对比两边的 AI 命中率，你就知道 G11 有多严重。
 */
@Slf4j
@Configuration
public class FetcherConfig {

    /**
     * OkHttpClient 全局只建一个，内部自带连接池，多个 RssFetcher 共用。
     *
     * <p>G20：代理做成配置项而不是写死。原因 —— 是否可达是**运行环境**的事，
     * 不是代码的事。同一份代码在笔记本上、在云服务器上，网络条件完全不同。
     * 留空 = 直连；填了 = 走代理。改配置即可，不改代码。
     */
    @Bean
    public OkHttpClient okHttpClient(
            @Value("${digest.http.proxy-host:}") String proxyHost,
            @Value("${digest.http.proxy-port:0}") int proxyPort) {
        OkHttpClient.Builder builder =
                new OkHttpClient.Builder()
                        .connectTimeout(5, TimeUnit.SECONDS)
                        // J7：读超时自动重试（仅 GET，上限 2 次，线性退避）。见 RetryOnTimeoutInterceptor。
                        // 它的职责边界要说清：只管网络层错误，**解析失败和 HTTP 5xx 不管** ——
                        // 那些由各自所在的层兜底，不要指望一个拦截器解决所有失败。
                        .addInterceptor(new RetryOnTimeoutInterceptor())
                        // readTimeout 20s：arXiv 的 feed 有 344KB，10s 在慢网络下会超时
                        // （实测首次 TimeoutException、第二次成功 —— 典型的"时快时慢"）。
                        // 一个源卡住不该拖垮整批，所以这个值不能无限调大。
                        .readTimeout(20, TimeUnit.SECONDS);
        if (proxyHost != null && !proxyHost.isBlank() && proxyPort > 0) {
            builder.proxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxyHost, proxyPort)));
            log.info("[config] HTTP proxy enabled: {}:{}", proxyHost, proxyPort);
        } else {
            log.info("[config] HTTP proxy disabled (direct connection)");
        }
        return builder.build();
    }

    // ————————————————————————————————————————————————
    // 旧源：中文泛技术（保留做对照实验，AI 命中率低，后期可关）
    // ————————————————————————————————————————————————

    /** 主源：阮一峰的网络日志（科技爱好者周刊）。带 UA 才放行。 */
    @Bean
    public RssFetcher ruanyifengFetcher(OkHttpClient client) {
        return new RssFetcher("ruanyifeng", "阮一峰的网络日志",
                "https://www.ruanyifeng.com/blog/atom.xml", client);
    }

    /**
     * 博客园首页 —— 2026-09-12 下线（需要时取消本段注释即可恢复）。
     *
     * <p>下线理由（不是因为 AI 内容少 —— 实测 16 条里 10 条 AI 相关，命中率 63% 并不低）：
     * 1. 它是聚合站，任何人都能发，与第 1 阶定的「权威源」冲突；
     * 2. 它与 InfoQ 角色重叠（都是中文技术 + AI 工程实践），
     *    同类源二选一，留编辑审核的那个。
     */
    // @Bean
    // public RssFetcher cnblogsFetcher(OkHttpClient client) {
    //     return new RssFetcher(
    //             "cnblogs",
    //             "博客园首页",
    //             "https://feed.cnblogs.com/blog/sitehome/rss",
    //             client);
    // }

    /** 第三源：InfoQ 中国。注意它是 RSS 2.0（条目标签叫 item），不是 Atom（entry）。 */
    @Bean
    public RssFetcher infoqFetcher(OkHttpClient client) {
        return new RssFetcher(
                "infoq",
                "InfoQ 中国",
                "https://www.infoq.cn/feed",
                client);
    }

    // ————————————————————————————————————————————————
    // 新源：AI 垂直（2026-09-11 实测可达，状态码 200）
    // ————————————————————————————————————————————————

    /**
     * OpenAI 官方 News。一手信源，权重最高。
     *
     * <p>注意：这个 feed 返回的是**全量历史**（实测 1189 条 / 723KB），不是"最近 N 条"。
     * 每天都要下载解析 723KB，只为了拿其中最近几条 —— 这是 G21 要解决的问题。
     */
    @Bean
    public RssFetcher openaiFetcher(OkHttpClient client) {
        return new RssFetcher("openai", "OpenAI News",
                "https://openai.com/news/rss.xml", client);
    }

    /** Google DeepMind 官方博客。实测 100 条 / 72KB，更新频率低（周级）。 */
    @Bean
    public RssFetcher deepmindFetcher(OkHttpClient client) {
        return new RssFetcher("deepmind", "Google DeepMind Blog",
                "https://deepmind.google/blog/rss.xml", client);
    }

    /**
     * arXiv cs.AI。论文预印本，实测 161 条/天 / 344KB。
     *
     * <p>这是**唯一一个日更且量大**的源，也是唯一一个"标题普通人看不懂"的源 ——
     * 摘要字段对它尤其重要。另外预印本未经同行评审，可信度低于官方博客，
     * 权重必须单独设（G22）。
     */
    // ⛔ 下线（2026-09-12 用户拍板）：arXiv cs.AI
    // 下线三条理由，都是实测结论，不是口味：
    //   1. 内容偏离需求：cs.AI 前两条是「搜索算法」「QUBO 组合优化」——
    //      分类名叫 AI，不等于内容是你第 1 阶要的「头部 AI 公司动态」。
    //   2. 周末不可靠：实测周六 cs.CL/cs.LG/math.CO 全返回 0 条，
    //      arXiv 在周末清 feed（channel 里写明 skipDays=Saturday,Sunday）。
    //   3. 版面失衡：单日 273 条占全库 82%，抢掉核心源的预算。
    // 保留代码是因为「砍源」应该是可逆的：需求变了取消注释即可，不用重写。
    // @Bean
    // public RssFetcher arxivFetcher(
    //         OkHttpClient client,
    //         @Value("${digest.source-quota.arxiv-csai:10}") int quota) {
    //     return new RssFetcher(
    //             "arxiv-csai",
    //             "arXiv cs.AI",
    //             "https://export.arxiv.org/rss/cs.AI",
    //             client,
    //             quota);
    // }

    /** TLDR AI（社区 Newsletter 镜像）。信噪比高，但 pubDate 只精确到天（00:00:00 GMT）。 */
    @Bean
    public RssFetcher tldrAiFetcher(OkHttpClient client) {
        return new RssFetcher("tldr-ai", "TLDR AI",
                "https://bullrich.dev/tldr-rss/ai.rss", client);
    }

    /** 量子位（中文 AI 媒体）。实测只返回最近 10 条，量小但都是中文 AI 资讯。 */
    @Bean
    public RssFetcher qbitaiFetcher(OkHttpClient client) {
        return new RssFetcher("qbitai", "量子位",
                "https://www.qbitai.com/feed", client);
    }

    /**
     * 【修正版】给**所有** RssFetcher 统一套用源级策略（配额 / 窗口 / 权重）。
     *
     * <p>为什么从"每个 @Bean 里手动调一次"改成后处理器：手动调用的第一版上线后，
     * 6 个源里有 1 个（infoq）漏调了 —— 表现是它的权重静默变成 0，
     * 启动日志里还看不出来（只有把 weights 整个打出来才对得上）。
     * **凡是"每个同类对象都要做一遍"的事，靠人记得写就一定会漏。**
     *
     * <p>用 BeanPostProcessor 之后，加新源只需要在下面加一个 @Bean，
     * 策略自动套上 —— 漏配这件事从"可能"变成"不可能"。
     * 代价是策略生效的时机不那么直观（在 bean 初始化之后），
     * 所以在启动日志里把每个源的最终策略打印出来（DigestService.logConfig），
     * 让不直观这件事变得可验证。
     */
    @Bean
    public BeanPostProcessor fetcherPolicyApplier(SourcePolicyProperties policy) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof RssFetcher f) {
                    f.withPolicy(
                            policy.quotaOf(f.sourceId(), 0),
                            policy.windowOf(f.sourceId(), 0),
                            policy.weightOf(f.sourceId()));
                }
                return bean;
            }
        };
    }
}
