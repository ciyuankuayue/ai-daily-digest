package com.bupt.aidigest.service;

import com.bupt.aidigest.entity.ArticleEntity;
import com.bupt.aidigest.model.SourceArticle;
import com.bupt.aidigest.repository.ArticleRepository;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * M5：文章落库。Redis 去重在前（快、挡绝大多数），MySQL 唯一索引在后（永久、兜底）。
 *
 * <p>为什么两层都要：
 * - Redis 指纹 **TTL 7 天**（见 DedupService.FINGERPRINT_TTL），TTL 是一堵会过期的墙，
 *   过期后同一篇文章再出现会重新通过闸门（内存不能无限涨，所以不能永久）；
 * - MySQL 唯一索引**没有过期时间**，是最后的防线 —— 就算 Redis 挂了、被清了、
 *   或者来了个没过 Redis 的调用方，数据库也不会存进第二条。
 * - 两者用同一个指纹值，判定口径一致，不会互相打架。
 *
 * <p>G29-C 之后分工更明确了：**窗口只负责拦掉明显太老的，新鲜度由这套两层去重把关**。
 *
 * <p>面试落点：
 * 1. **@Transactional 的作用**：这一批要么全插进去，要么一条都不进。
 *    中途抛异常 → 整批回滚，不会留下"插了一半"的脏数据。
 * 2. **为什么先查重再插，而不是直接 insert 忽略**：让"重复"变成一个
 *    **可观测的业务事件**（日志里能看到 new/skip 各多少），而不是被数据库悄悄吞掉。
 * 3. **唯一索引仍然是必须的**：查重和插入之间有时间差，并发下两个线程可能
 *    都查到"不存在"然后都插 —— 这时候靠 uk_fingerprint 抛
 *    DataIntegrityViolationException 拦住。查重是优化，唯一索引是正确性保证。
 */
@Slf4j
@Service
public class ArticlePersistService {

    private final ArticleRepository articleRepository;

    public ArticlePersistService(ArticleRepository articleRepository) {
        this.articleRepository = articleRepository;
    }

    /** @return 实际入库的条数 */
    @Transactional
    public int persist(List<SourceArticle> articles) {
        if (articles == null || articles.isEmpty()) {
            return 0;
        }

        List<String> fingerprints = articles.stream().map(SourceArticle::getId).toList();
        Set<String> existed = articleRepository.findExistingFingerprints(fingerprints);

        List<ArticleEntity> toSave = articles.stream()
                .filter(a -> !existed.contains(a.getId()))
                .map(ArticleEntity::from)
                .toList();

        if (toSave.isEmpty()) {
            log.info("[persist] {} 篇全部已存在，skip {} 篇", articles.size(), articles.size());
            return 0;
        }

        articleRepository.saveAll(toSave);

        // G39：回填热度。只重算这一批涉及的 URL，不扫全表 ——
        // 每批最多几十条，重算的代价可以忽略；写成全表 UPDATE 的话，
        // 数据涨到十万行时这一句会从毫秒变成分钟。
        List<String> urls = toSave.stream().map(ArticleEntity::getUrl).distinct().toList();
        int updated = articleRepository.recalculateHeat(urls);

        log.info("[persist] 入库 {} 篇，skip（已存在）{} 篇，热度回填 {} 行",
                toSave.size(), articles.size() - toSave.size(), updated);
        return toSave.size();
    }
}
