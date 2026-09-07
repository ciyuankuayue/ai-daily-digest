package com.bupt.aidigest.config;

import com.bupt.aidigest.fetcher.RssFetcher;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * M1/M2：数据源注册中心。
 *
 * <p>加一个新源 = 在这里加一个 @Bean，不需要写新类。RssFetcher 是同一个类、不同参数。
 *
 * <p>面试落点：开放封闭原则 —— 对扩展开放（加源加 Bean），对修改封闭（上层 DigestService
 * 只依赖 Fetcher 接口，永远不用改）。
 */
@Configuration
public class FetcherConfig {

    /** OkHttpClient 全局只建一个，内部自带连接池，多个 RssFetcher 共用。 */
    @Bean
    public OkHttpClient okHttpClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    /** 主源：阮一峰的网络日志（科技爱好者周刊）。带 UA 才放行。 */
    @Bean
    public RssFetcher ruanyifengFetcher(OkHttpClient client) {
        return new RssFetcher(
                "ruanyifeng",
                "阮一峰的网络日志",
                "https://www.ruanyifeng.com/blog/atom.xml",
                client);
    }

    /** 第二源：博客园首页聚合，用来演示 M2 的并发多源。 */
    @Bean
    public RssFetcher cnblogsFetcher(OkHttpClient client) {
        return new RssFetcher(
                "cnblogs",
                "博客园首页",
                "https://feed.cnblogs.com/blog/sitehome/rss",
                client);
    }

    /** 第三源：InfoQ 中国。注意它是 RSS 2.0（条目标签叫 item），不是 Atom（entry）。 */
    @Bean
    public RssFetcher infoqFetcher(OkHttpClient client) {
        return new RssFetcher(
                "infoq",
                "InfoQ 中国",
                "https://www.infoq.cn/feed",
                client);
    }
}
