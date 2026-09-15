package com.bupt.aidigest.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * G03：日报实体 —— 系统里终于有「今天」这个概念了。
 *
 * <p>为什么必须有这张表：之前抓完就往 article 里一塞，「哪几条是今天的日报」只存在于
 * 内存里（而且只在抓取那一刻存在，进程一重启就没了）。LLM 调用前必须知道「今天加工哪些条目」，
 * 这个集合就是日报实体 —— 所以它是 LLM 的**前置输入**，不是 LLM 的产物。
 * 这一步不做，接 LLM 就会被阻塞。
 *
 * <p>为什么独立成表而不是在 article 上加 digest_date 字段（D8 的直接推论）：
 * <ul>
 *   <li>article 是**索引条**（标题+摘要+URL+时间），D8 定的是**永久保留**；</li>
 *   <li>日报成品是加工产物，D8 定的是**半年后可过期**。</li>
 * </ul>
 * **生命周期不同的东西必须放不同的表。** 混在一张表里，将来删日报就会连索引条一起删掉，
 * 而那些条目是删了再也抓不回来的（源站早已把旧 feed 清了）。
 *
 * <p>uk_digest_date 唯一索引：一天只能有一份日报。重复触发 generate 是幂等的，
 * 不会生成两份——**幂等性交给数据库保证，不靠代码自觉。**
 */
@Data
@Entity
@Table(name = "daily_digest",
        uniqueConstraints = @UniqueConstraint(name = "uk_digest_date", columnNames = "digest_date"))
public class DailyDigestEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "digest_date", nullable = false)
    private LocalDate digestDate;

    /** READY（有内容）/ EMPTY（今天没抓到东西）/ FAILED（生成过程抛异常） */
    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "item_count", nullable = false)
    private int itemCount;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** FAILED 时记录原因。留它是为了「静默失败」不发生 —— 失败了必须留痕。 */
    @Column(name = "error_msg", length = 500)
    private String errorMsg;
}
