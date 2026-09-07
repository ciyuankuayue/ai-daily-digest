package com.bupt.aidigest.model;

import java.time.Instant;
import lombok.Data;

/**
 * 类别一：数据、接口与类型契约
 * 所有抓取源（RSS / 公众号 / 博客 / 官网）统一收敛成这个内部模型；
 * 对外源差异由 fetcher 层 Adapter 屏蔽（M1）。
 */
@Data
public class SourceArticle {
    private String id;            // 业务主键 = sourceId + url 的 hash
    private String sourceId;      // 来源标识，如 "ruanyf/weekly"
    private String title;
    private String url;
    private String content;       // 清洗后的正文
    private String author;
    private Instant publishedAt;
    private Instant fetchedAt;
}
