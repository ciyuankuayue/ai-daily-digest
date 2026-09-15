package com.bupt.aidigest.entity;

import com.bupt.aidigest.util.AppClock;

import com.bupt.aidigest.model.SourceArticle;
import com.bupt.aidigest.util.ArticleSanitizer;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * M5：文章落库实体，对应表 article。
 *
 * <p>面试落点：
 * 1. **主键为什么是自增而不是指纹**：主键 = 聚簇索引，叶子节点存整行数据。
 *    自增保证顺序写，页满了就往新页写，不挪动旧数据（不页分裂）；
 *    如果用 MD5 指纹这种随机值当主键，新记录要插到已有页中间，
 *    页满了就得分裂搬运 —— 写入放大、碎片变多。所以**主键归主键，业务唯一性归唯一索引**。
 * 2. **唯一索引才是去重防线**：Redis 指纹有 3 天 TTL，过期后同一篇文章会被当成新的；
 *    MySQL 的 uk_fingerprint 是**永久**的，最后一次兜底。两者用**同一个值**
 *    （MD5(sourceId|url)），判定口径绝不会打架。
 * 3. ddl-auto=none：表结构由人工 SQL 管，不让 Hibernate 自作主张改生产表。
 */
@Data
@Entity
@Table(name = "article",
        uniqueConstraints = @UniqueConstraint(name = "uk_fingerprint", columnNames = "fingerprint"))
public class ArticleEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "source_id", nullable = false, length = 32)
    private String sourceId;

    @Column(nullable = false, length = 500)
    private String title;

    @Column(nullable = false, length = 1000)
    private String url;

    /**
     * G02：RSS 摘要（已清洗 HTML 标签）。
     *
     * <p>为什么必须清洗：RSS 的 description/summary 字段经常直接塞一段 HTML。
     * 原样入库有两个后果 —— ① 网页渲染时标签会显示成乱码或被浏览器当标记吃掉；
     * ② 更严重的是，如果前端用 innerHTML 渲染，等于给外站内容开了一个 XSS 口子。
     * 摘要是**外站输入的不可信内容**，入库前先去标签是底线。
     */
    @Column(length = 1000)
    private String summary;

    /** 业务唯一键 = MD5(sourceId|url)，与 Redis 去重指纹完全同源 */
    @Column(nullable = false, length = 32)
    private String fingerprint;

    @Column(name = "publish_time")
    private LocalDateTime publishTime;

    @Column(name = "fetched_at", nullable = false)
    private LocalDateTime fetchedAt;

    /**
     * G39：热度 —— 同一个 URL 被几个不同源报道过。入库时默认 1，之后由
     * {@link com.bupt.aidigest.service.ArticlePersistService} 回填。
     *
     * <p>它是 J5「多源同事件归并」目前**唯一落地的产物**。
     * 完整的归并（SimHash 聚类）按 J5 结论暂缓 —— 那条路会引入"这两条是不是一件事"的模糊判断，
     * 判错就是不可逆的误杀。而 URL 完全相同是**二值判据**，不存在误判空间。
     * 宁可只识别出 4 条确定的，也不要识别出 40 条"看起来像"的。
     */
    @Column(name = "heat_count", nullable = false)
    private int heatCount = 1;

    /**
     * 领域模型 → 实体。
     *
     * <p>注意每个来自外站的字段都先进 {@link ArticleSanitizer}：
     * publish_time 要校正源站超前的时间（G33），summary 要去标签并剔伪摘要（G02/G33）。
     * 清洗集中在入库这一次做，之后所有下游（排序、展示、导出）拿到的都是干净数据 ——
     * 不要在展示层反复补救，补救一次漏一处。
     *
     * <p>超长字段截断：避免"标题太长直接把插入打挂"。
     */
    public static ArticleEntity from(SourceArticle a) {
        ArticleEntity e = new ArticleEntity();
        e.setSourceId(cut(a.getSourceId(), 32));
        e.setTitle(cut(a.getTitle(), 500));
        e.setUrl(cut(a.getUrl(), 1000));
        e.setFingerprint(a.getId());
        e.setPublishTime(ArticleSanitizer.trustedPublishTime(a.getPublishedAt()));
        e.setFetchedAt(AppClock.now());
        e.setSummary(ArticleSanitizer.cleanSummary(a.getContent()));
        return e;
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
