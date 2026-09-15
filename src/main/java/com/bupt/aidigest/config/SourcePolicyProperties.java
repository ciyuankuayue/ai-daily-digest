package com.bupt.aidigest.config;

import java.util.HashMap;
import java.util.Map;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 源级策略的配置绑定：把 yml 里的三张 Map 收成一个对象。
 *
 * <p>为什么用 @ConfigurationProperties 而不是一串 @Value：
 * 这三个都是**按源 id 索引的映射**，源会增减。用 @Value 的话，
 * 每加一个源就要在代码里新增一行 {@code @Value("${digest.source-weight.xxx:0}")}
 * —— 而「加源只改配置、不改代码」是本项目从 G11 开始就立下的规矩。
 * 绑成 Map 之后，yml 里加一行 key 就生效，Java 代码一个字都不用动。
 *
 * <p>三个维度分别解决什么问题：
 * <ul>
 *   <li><b>quota</b>（G26）：这轮最多拿几条 —— 管**量**；</li>
 *   <li><b>window</b>（G24）：多久以前的还能要 —— 管**新鲜度**；</li>
 *   <li><b>weight</b>（G22/G27）：都想要的时候谁优先 —— 管**重要性**。</li>
 * </ul>
 * 三者正交，缺任何一个，「限流」就只能靠砍条数这一个笨办法。
 */
@Data
@Component
@ConfigurationProperties(prefix = "digest")
public class SourcePolicyProperties {

    /** 单源每次抓取最多贡献几条。0 / 不填 = 不限。 */
    private Map<String, Integer> sourceQuota = new HashMap<>();

    /** 单源时间窗（小时）。0 / 不填 = 跟随全局 digest.window-hours。 */
    private Map<String, Long> sourceWindow = new HashMap<>();

    /**
     * 源权重，用于「挑哪几条」（G27）。0 / 不填 = 默认权重 0。
     *
     * <p>语义只在**同一个源内部**比较 —— 不同源之间比权重没有意义
     * （配额已经保证了各源拿几条，权重只决定一个源自己超限时的取舍顺序）。
     */
    private Map<String, Integer> sourceWeight = new HashMap<>();

    /** 取不到配置时的兜底（yp 里没写这个源 = 用默认值，不是报错）。 */
    public int quotaOf(String sourceId, int fallback) {
        Integer v = sourceQuota.get(sourceId);
        return v == null ? fallback : v;
    }

    public long windowOf(String sourceId, long fallback) {
        Long v = sourceWindow.get(sourceId);
        return v == null ? fallback : v;
    }

    public int weightOf(String sourceId) {
        Integer v = sourceWeight.get(sourceId);
        return v == null ? 0 : v;
    }
}
