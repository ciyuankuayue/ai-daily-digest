package com.bupt.aidigest.repository;

import com.bupt.aidigest.entity.ArticleEntity;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * M5：文章表的 JPA Repository。
 *
 * <p>面试落点：这一条查询就是"批量查重"—— 一次 SQL 把这一批指纹里
 * **已经存在**的捞出来，而不是每篇发一条 SELECT（N+1 问题）。
 * 43 篇文章：1 条查重 + 1 条批量插入，而不是 43 条。
 */
public interface ArticleRepository extends JpaRepository<ArticleEntity, Long> {

    @Query("select a.fingerprint from ArticleEntity a where a.fingerprint in :fps")
    Set<String> findExistingFingerprints(@Param("fps") Collection<String> fps);

    /**
     * G03：查「某时刻之后抓到、且**还没进过任何日报**」的条目，按发布时间倒序。
     *
     * <p>两个条件各自的来由：
     * <ul>
     *   <li><b>fetchedAt &gt;= since</b>：日报收录的是**今天这次抓取拿到的**，
     *       不是"今天发布"的。G29-C 之后窗口是 72h，日报里必然混着 2~3 天前发布的条目，
     *       如果按 publish_time = 今天 来圈，这批内容会永远进不了日报。</li>
     *   <li><b>not exists digest_item</b>：进过日报的不再重复编入。
     *       这是"未编排"的唯一判定依据，不需要在 article 上多加状态字段。
     *       注意它的副作用——日报成品被删掉后，条目会重新变成"未编排"，
     *       这正是 D8「日报可过期、索引条永久」想要的行为。</li>
     * </ul>
     *
     * <p><b>排序为什么用 coalesce(publishTime, fetchedAt)</b>（G30 的排序键）：
     * 有的源不给发布时间，publishTime 是 NULL。MySQL 里 NULL 排在最后，
     * 这批条目会被沉到日报底部；但它们其实是刚抓到的新鲜内容。
     * 用 fetchedAt 兜底，语义就统一了：**按"这篇文章的时间"倒序，实在没有就按抓到的时间**。
     *
     * <p>Pageable 而不是写 LIMIT：条数上限由调用方给（= LLM 的 max-articles），
     * 这里不对数量做任何假设。
     */
    /**
     * <b>sourceIds 的作用（G34）</b>：日报只收录**当前还在配置的源**。
     * 源下线只是把 @Bean 注释掉，数据库里的历史条目还躺着；不在这里做限制，
     * 一个已经决定不要的源（比如 arXiv）会继续占掉三分之一的版面 ——
     * **日报必须反映现在的配置，不是历史快照。**
     *
     * @param sourceIds 当前活跃源的 id 集合，**必须非空**（Service 层从 Fetcher 列表推导，保证非空；
     *                  空集合会导致 SQL 里出现 {@code in ()} 语法错误）
     */
    @Query("select a from ArticleEntity a "
            + "where a.fetchedAt >= :since "
            + "and a.sourceId in :sourceIds "
            + "and not exists (select 1 from DigestItemEntity di where di.articleId = a.id) "
            + "order by coalesce(a.publishTime, a.fetchedAt) desc")
    List<ArticleEntity> findUnscheduledSince(@Param("since") LocalDateTime since,
                                             @Param("sourceIds") Collection<String> sourceIds,
                                             Pageable pageable);

    /** G03：按 id 批量取，拼日报详情用（避免循环里单条查的 N+1）。 */
    @Query("select a from ArticleEntity a where a.id in :ids")
    List<ArticleEntity> findAllByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * G39：重算指定 URL 的热度 —— 同一 URL 被多少个**不同源**报道过。
     *
     * <p>为什么用 native SQL：这是个 UPDATE ... JOIN (SELECT ... GROUP BY) 的写法，
     * JPQL 不支持 UPDATE 里带 JOIN 子查询。遇到这种场景硬套 JPQL 只会把一句清楚的 SQL
     * 拆成"查出来、在 Java 里算、再逐条 update"三步 —— 既慢又容易写出不一致的中间状态。
     * 让数据库一次算完，是这里唯一正确的选择。
     *
     * <p>为什么按 URL 分组而不是按指纹：指纹里含 sourceId，同 URL 不同源的指纹必然不同，
     * 按指纹分组等于永远数出 1。热度要数的就是"跨源"，分组键必须是不含源信息的那一维。
     *
     * @return 被更新的行数
     */
    @Modifying
    @Query(value = "update article a "
            + "join (select url, count(distinct source_id) c from article "
            + "      where url in (:urls) group by url) t on t.url = a.url "
            + "set a.heat_count = t.c "
            + "where a.url in (:urls)", nativeQuery = true)
    int recalculateHeat(@Param("urls") Collection<String> urls);
}
