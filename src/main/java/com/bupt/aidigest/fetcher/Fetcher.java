package com.bupt.aidigest.fetcher;

import com.bupt.aidigest.model.SourceArticle;
import java.util.List;

/**
 * 类别一/二：抓取接口契约。
 * 不同源（RSS / API / 网页）实现各自 Adapter，调度层只依赖这个接口，与具体源解耦。
 */
public interface Fetcher {
    String sourceId();
    List<SourceArticle> fetch() throws Exception;
}
