package com.bupt.aidigest.fetcher;

import com.bupt.aidigest.model.SourceArticle;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * M1：一个真实的 RSS/Atom 抓取器。
 *
 * <p>面试落点：
 * 1. 为什么所有源都收敛成 SourceArticle —— 上层（去重/LLM/存储）只认一个模型，加新源不改上层代码；
 * 2. 为什么自己用 DOM 解析而不引 Rome 这类 RSS 库 —— 少一层黑盒，讲得清也少一个依赖（面试官问 XML 解析能接住）；
 * 3. OkHttpClient 由外部注入而不是 new —— 连接池全局复用，抓 100 个源不各开各的连接；
 * 4. 单条解析失败只跳过该条，不炸掉整个源 —— 异常隔离，一个坏条目不影响整批。
 *
 * <p>注意：本类不是 @Component，而是由 FetcherConfig 用 @Bean 手动注册多个实例
 * （每个源一个实例）。这样"加一个源 = 配置里加一行"，不需要为每个源写一个新类。
 */
@Slf4j
public class RssFetcher implements Fetcher {

    private final String sourceId;
    private final String sourceName;
    private final String feedUrl;
    private final OkHttpClient httpClient;

    /** 有些站点（如阮一峰）会拒绝无 UA 的请求，固定带一个浏览器 UA。 */
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36 aidigest/0.1";

    public RssFetcher(String sourceId, String sourceName, String feedUrl, OkHttpClient httpClient) {
        this.sourceId = sourceId;
        this.sourceName = sourceName;
        this.feedUrl = feedUrl;
        this.httpClient = httpClient;
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    public String sourceName() {
        return sourceName;
    }

    @Override
    public List<SourceArticle> fetch() throws Exception {
        Request request =
                new Request.Builder().url(feedUrl).header("User-Agent", UA).build();

        // try-with-resources：Response 是底层连接，用完必须关，否则连接池被占满（面试点：资源释放）
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IllegalStateException(
                        "HTTP " + response.code() + " from " + feedUrl);
            }
            String body = response.body().string();
            return parseFeed(body);
        }
    }

    /**
     * 用 JDK 自带 DOM 解析 feed XML。Atom 有默认命名空间，必须 namespaceAware=true。
     *
     * <p>格式差异（面试点：这就是"契约统一出口、实现各自消化差异"的真实代价）：
     * Atom 的条目叫 &lt;entry&gt;、摘要叫 summary、时间是 ISO；
     * RSS 2.0 的条目叫 &lt;item&gt;、摘要叫 description、时间是 RFC 1123。
     */
    private List<SourceArticle> parseFeed(String body) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        // 有 DOCTYPE 的 XML 会有 XXE 风险；RSS 源不需要外部实体，直接禁用（面试点：安全）
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = builder.parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));

        NodeList entries = doc.getElementsByTagNameNS("*", "entry"); // Atom：每条新闻叫 <entry>
        if (entries.getLength() == 0) {
            entries = doc.getElementsByTagNameNS("*", "item");       // RSS 2.0：叫 <item>
        }
        List<SourceArticle> articles = new ArrayList<>();
        for (int i = 0; i < entries.getLength(); i++) {
            Element entry = (Element) entries.item(i);
            try {
                SourceArticle a = parseEntry(entry);
                if (a != null) {
                    articles.add(a);
                }
            } catch (Exception e) {
                // 单条解析失败：跳过，不影响整批（异常隔离）
                log.warn("[{}] skip one bad entry: {}", sourceId, e.getMessage());
            }
        }
        log.info("[{}] fetched {} articles", sourceId, articles.size());
        return articles;
    }

    private SourceArticle parseEntry(Element entry) {
        String title = textOf(entry, "title");
        String url = linkOf(entry);
        if (title == null || url == null || title.isBlank()) {
            return null; // 没有标题或链接的条目没有价值，丢弃
        }
        // 时间字段：Atom 叫 updated，RSS 2.0 叫 pubDate
        String published = textOf(entry, "updated");
        if (published == null) {
            published = textOf(entry, "pubDate");
        }
        // 摘要字段：Atom 叫 summary，RSS 2.0 叫 description（少数源用 content）
        String summary = textOf(entry, "summary");
        if (summary == null) {
            summary = textOf(entry, "description");
        }
        if (summary == null) {
            summary = textOf(entry, "content");
        }

        SourceArticle a = new SourceArticle();
        a.setSourceId(sourceId);
        a.setTitle(title.trim());
        a.setUrl(url);
        a.setContent(summary);                   // M3 清洗前先放摘要
        a.setId(hash(sourceId + "|" + url));     // 业务主键 = sourceId + url 的指纹
        a.setPublishedAt(parseTime(published));
        a.setFetchedAt(Instant.now());
        return a;
    }

    /** 取子元素文本。getElementsByTagNameNS("*", tag) 按标签名匹配、忽略命名空间。 */
    private String textOf(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagNameNS("*", tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }

    /**
     * 取链接。两种写法都要认（面试点：差异全在这一个方法里消化，上层无感）：
     * Atom = &lt;link href="..."/&gt;（在属性里）；RSS 2.0 = &lt;link&gt;https://...&lt;/link&gt;（是文本）。
     */
    private String linkOf(Element entry) {
        NodeList links = entry.getElementsByTagNameNS("*", "link");
        for (int i = 0; i < links.getLength(); i++) {
            Element link = (Element) links.item(i);
            String href = link.getAttribute("href");
            if (href != null && !href.isBlank()) {
                return href.trim();
            }
            String text = link.getTextContent();
            if (text != null && !text.isBlank()) {
                return text.trim();
            }
        }
        return null;
    }

    /**
     * 时间统一转成 Instant。两种常见写法都要认：
     * Atom = ISO 带时区（2026-09-07T07:23:01Z）；RSS 2.0 = RFC 1123（Mon, 07 Sep 2026 16:52:48 GMT）。
     */
    private Instant parseTime(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (DateTimeParseException ignored) {
            // 不是 ISO，再按 RSS 2.0 的格式试一次
        }
        try {
            return Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(s));
        } catch (DateTimeParseException e) {
            return null; // 解析不了就留空，不阻塞整批
        }
    }

    /** M3 去重会用到这个指纹；这里先用 MD5 摘要成定长 id。 */
    private String hash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(
                    input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }
}
