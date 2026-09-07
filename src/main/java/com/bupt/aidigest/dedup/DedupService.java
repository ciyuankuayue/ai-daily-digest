package com.bupt.aidigest.dedup;

/**
 * 类别四：性能/成本。Redis 去重，避免对重复文章重复调 LLM（省钱 + 降速率）。
 * TODO M3: Redis SET / 布隆过滤器；返回"是否首次出现"。
 */
public interface DedupService {
    boolean isNew(String fingerprint);
}
