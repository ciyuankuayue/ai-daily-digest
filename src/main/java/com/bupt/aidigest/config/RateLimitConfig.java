package com.bupt.aidigest.config;

import com.bupt.aidigest.rate.TokenBucketLimiter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * M4-a：把限流器注册成 Bean。
 *
 * <p>为什么用 @Bean 而不是 @Component？（复用 M1 的判定四问）
 *   ① 自己写的类 → 两个都行
 *   ③ 构造需要**外部配置参数**（capacity / refillPerSec 来自 application.yml）→ 用 @Bean
 * 所以这里在配置类里 new，把配置值读进来传进去。
 */
@Configuration
public class RateLimitConfig {

    /** 桶容量：一次最多放行几个请求（突发容忍度） */
    @Value("${digest.rate-limit.capacity:3}")
    private double capacity;

    /** 补令牌速度：每秒补几个（0.2 = 5 秒补 1 个 ≈ 每 5 秒放行 1 次） */
    @Value("${digest.rate-limit.refill-per-sec:0.2}")
    private double refillPerSec;

    @Bean
    public TokenBucketLimiter fetchTriggerLimiter() {
        return new TokenBucketLimiter(capacity, refillPerSec);
    }
}
