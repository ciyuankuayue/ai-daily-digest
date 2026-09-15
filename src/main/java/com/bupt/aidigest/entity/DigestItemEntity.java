package com.bupt.aidigest.entity;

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
 * G03：日报条目关联表 —— 哪几条文章被编进了哪份日报、排第几。
 *
 * <p>为什么是关联表而不是在 article 上加字段：这张表的生命周期跟着**日报**走，
 * 日报删了它就没意义了；article 的生命周期是永久。同样的 D8 理由。
 *
 * <p>这张表还承担两个职责：
 * <ol>
 *   <li><b>「未编排」的判定依据</b>：一条 article 在 digest_item 里没有记录 = 还没进过任何日报。
 *       生成日报时查的就是这个集合 —— 所以「日报里放什么」不需要额外的状态字段。</li>
 *   <li><b>区分 summary 与 ai_summary</b>（第 6 阶字段题最重要的一条）：
 *       article.summary 是**源站给的**，ai_summary 是**LLM 改写的**。
 *       放在这张表、且允许为 NULL，意味着「未加工」是一个显式状态 ——
 *       页面可以据此标注「机器改写」而不是让用户把 LLM 的话当成原文节选。
 *       混在一个字段里，可核实这个护城河就在 UI 层失效了。</li>
 * </ol>
 *
 * <p>uk_digest_article (digest_id, article_id)：同一篇文章不可能在同一份日报里出现两次。
 * idx_digest_rank：按 rank_no 顺序取一期日报的全部条目，直接吃索引有序性。
 */
@Data
@Entity
@Table(name = "digest_item",
        uniqueConstraints = @UniqueConstraint(name = "uk_digest_article",
                columnNames = {"digest_id", "article_id"}))
public class DigestItemEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "digest_id", nullable = false)
    private Long digestId;

    @Column(name = "article_id", nullable = false)
    private Long articleId;

    /** 日报内排序，1 起。由「便宜排序」（当前=按发布时间倒序）决定。 */
    @Column(name = "rank_no", nullable = false)
    private int rankNo;

    /** LLM 生产的摘要。NULL = 尚未加工，页面展示时回退用源站 summary。 */
    @Column(name = "ai_summary", length = 1000)
    private String aiSummary;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
