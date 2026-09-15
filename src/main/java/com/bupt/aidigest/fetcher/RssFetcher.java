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
    /** G26：单源每次最多取几条。0 = 不限。构造时可给，也可由 withPolicy 覆盖。 */
    private int maxItemsPerRun;

    /** G24：本源时间窗（小时）。0 = 跟随全局 digest.window-hours。 */
    private long windowHours;
    /** G22：源权重，用于 G27「挑哪几条」。 */
    private int weight;

    /**
     * G21：条件请求的校验器缓存（上一次响应带回来的 ETag / Last-Modified）。
     *
     * <p>为什么放在实例字段而不是 Redis：这是**单机进程内**的优化，
     * 丢了的后果只是多下载一次（正确性不受影响）。为了一个可丢的缓存引入一个外部依赖，不划算。
     * 重启后第一次仍是全量下载 —— 这个代价完全可接受。
     */
    private volatile String lastETag;
    private volatile String lastModified;
    /** 本次请求是否命中 304。DigestService 读它来决定 FetchResult 的 notModified 位。 */
    private volatile boolean lastNotModified;
    /** 本次实际下载字节数（304 时为 0）。 */
    private volatile long lastBytes;

    /** G21：HTTP 304。单独定义常量，避免代码里出现"裸的 304"这种需要查文档才懂的数字。 */
    private static final int HTTP_NOT_MODIFIED = 304;

    /** 有些站点（如阮一峰）会拒绝无 UA 的请求，固定带一个浏览器 UA。 */
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36 aidigest/0.1";

    public RssFetcher(String sourceId, String sourceName, String feedUrl, OkHttpClient httpClient) {
        this(sourceId, sourceName, feedUrl, httpClient, 0);
    }

    public RssFetcher(String sourceId, String sourceName, String feedUrl,
                      OkHttpClient httpClient, int maxItemsPerRun) {
        this.sourceId = sourceId;
        this.sourceName = sourceName;
        this.feedUrl = feedUrl;
        this.httpClient = httpClient;
        this.maxItemsPerRun = maxItemsPerRun;
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    /**
     * G26：本源单轮上限。绝大多数源产量本来就小（OpenAI 一天 1 条），不需要配额；
     * 只有 arXiv 这种一天几百条的才需要 —— 否则它会占掉全库 82%，日报被论文淹没。
     */
    @Override
    public int maxItemsPerRun() {
        return maxItemsPerRun;
    }

    /**
     * G24/G22：一次性套用源级策略（配额 / 窗口 / 权重）。
     *
     * <p>为什么是 setter 而不是塞进构造函数：RssFetcher 已经有 5 个构造参数，
     * 再加三个就变成"八个同类型参数谁对谁"的经典事故现场。
     * 这三个都是**可选覆盖**（不配就用默认/全局），setter 形态读起来是"额外设定"，
     * 语义比塞在必填位置里更准确。
     */
    public RssFetcher withPolicy(int quota, long windowHours, int weight) {
        if (quota > 0) {
            this.maxItemsPerRun = quota;
        }
        this.windowHours = windowHours;
        this.weight = weight;
        return this;
    }

    /** G24：0 表示跟随全局，所以这里不做兜底替换 —— 兜底由 DigestService 统一做。 */
    @Override
    public long windowHours() {
        return windowHours;
    }

    @Override
    public int weight() {
        return weight;
    }

    /** G21：供 DigestService 读取本次请求的状态（是否 304、下了多少字节）。 */
    public boolean lastNotModified() {
        return lastNotModified;
    }

    public long lastBytes() {
        return lastBytes;
    }

    public String sourceName() {
        return sourceName;
    }

    @Override
    public String displayName() {
        return sourceName;
    }

    /**
     * G21：带条件请求头的抓取。
     *
     * <p>为什么必须有这一层：多数 RSS 源返回的是**全量历史**而不是"最近 N 条"。
     * 实测 OpenAI 的 feed 有 723KB / 1192 条，而每天真正新的只有个位数 ——
     * 也就是说 99.3% 的下载和解析是白干的。TLDR 的 feed 也有 116 条里 81 条超时窗。
     * 一天两次、一年七百次，纯属浪费自己和目标站点的带宽。
     *
     * <p>做法：把上次响应里的 ETag / Last-Modified 存下来，下次带上
     * If-None-Match / If-Modified-Since。源站没更新就回 304，一个字节都不传。
     * 这是 HTTP 协议本身就有的能力，不需要源站配合改造 —— **能用协议解决的，别自己发明**。
     *
     * <p>失败会怎样：条件请求是一层**纯收益优化**。源站不支持（不返回 ETag）
     * 时两个头都不会带上，行为退化为原来的全量下载，正确性一点不受影响。
     */
    @Override
    public List<SourceArticle> fetch() throws Exception {
        Request.Builder rb = new Request.Builder().url(feedUrl).header("User-Agent", UA);
        if (lastETag != null) {
            rb.header("If-None-Match", lastETag);
        }
        if (lastModified != null) {
            rb.header("If-Modified-Since", lastModified);
        }

        // try-with-resources：Response 是底层连接，用完必须关，否则连接池被占满（面试点：资源释放）
        try (Response response = httpClient.newCall(rb.build()).execute()) {
            // 校验器无论 200 还是 304 都可能带回来，先存再判断状态码
            String etag = response.header("ETag");
            if (etag != null && !etag.isBlank()) {
                lastETag = etag;
            }
            String lm = response.header("Last-Modified");
            if (lm != null && !lm.isBlank()) {
                lastModified = lm;
            }

            // 304 必须在 isSuccessful() 之前判断：304 不在 2xx 区间，
            // 走下面的分支会被当成"HTTP 304 错误"抛异常 —— 那样条件请求反倒变成了故障源。
            if (response.code() == HTTP_NOT_MODIFIED) {
                lastNotModified = true;
                lastBytes = 0;
                log.info("[{}] 304 Not Modified —— 源站内容未变，跳过 {} 条全量下载与解析",
                        sourceId, "全量");
                return List.of();
            }

            lastNotModified = false;
            if (!response.isSuccessful() || response.body() == null) {
                throw new IllegalStateException(
                        "HTTP " + response.code() + " from " + feedUrl);
            }
            String body = response.body().string();
            lastBytes = body.getBytes(StandardCharsets.UTF_8).length;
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
        // 有 DOCTYPE 的 XML 会有 XXE 风险；RSS 源不需要外部实体，直接禁用（面试点：安全）。
        // 注意顺序：setFeature 必须在 newDocumentBuilder() **之前**调用，
        // factory 一旦产出了 builder 再设属性就不生效 —— 原来的写法防护是空的。
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        DocumentBuilder builder = factory.newDocumentBuilder();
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
        // G28：空结果必须能区分「源站真的没内容」和「我把它解析没了」。
        // 这两种完全不同的事在接口上都表现为 count == 0 —— 不区分的话，
        // 一个静默失效的源会伪装成「今天没新闻」，你永远发现不了。
        int rawEntries = countOccurrences(body, "<item") + countOccurrences(body, "<entry");
        if (rawEntries == 0 && articles.isEmpty()) {
            log.warn("[{}] feed 返回空（{} 字节，body 里没有任何 item/entry）。"
                            + "可能源站今天真没内容（如 arXiv 周末不发布），也可能地址已失效 —— 需人工确认一次",
                    sourceId, body.length());
        } else if (articles.isEmpty()) {
            log.error("[{}] feed 里有 {} 个原始条目，但全部解析失败 —— 这是解析 bug，不是源的问题",
                    sourceId, rawEntries);
        } else if (articles.size() < rawEntries) {
            log.warn("[{}] 原始 {} 条，成功解析 {} 条（{} 条被丢弃，多数是缺标题或链接）",
                    sourceId, rawEntries, articles.size(), rawEntries - articles.size());
        }
        log.info("[{}] fetched {}/{} articles", sourceId, articles.size(), rawEntries);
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

        String canonicalUrl = normalizeUrl(url);  // G25：先归一化，再算指纹
        SourceArticle a = new SourceArticle();
        a.setSourceId(sourceId);
        a.setTitle(title.trim());
        a.setUrl(canonicalUrl);
        a.setContent(summary);                   // M3 清洗前先放摘要
        a.setId(hash(sourceId + "|" + canonicalUrl));  // 业务主键 = sourceId + url 的指纹
        a.setPublishedAt(parseTime(published));
        a.setFetchedAt(Instant.now());
        return a;
    }

    /**
     * G25：URL 归一化 —— 把同一篇文章的不同 URL 收敛成同一个。
     *
     * <p>为什么必须做：指纹是 <code>hash(sourceId|url)</code>，url 变一点指纹就完全不一样，
     * 去重直接失效。实测库里 8.7% 的 URL 带 utm_* 追踪参数 —— 同一篇文章从邮件点出来
     * 带 utm_source=mail、从推特点出来带 utm_source=twitter，指纹两样，被当成两篇新文章。
     *
     * <p>处理（保守，宁可少删也别错删）：
     * 1. 去掉 http(s):// 后面的 www. 前缀；
     * 2. 去掉 utm_* / from / ref / spm 等追踪参数（这些参数不改变内容，只标记来源）；
     * 3. 去掉末尾的 /；
     * 4. 参数按字典序重排 —— ?a=1&b=2 与 ?b=2&a=1 是同一个页面。
     *
     * <p>注意：只删"确认是追踪用"的参数，不删 id、p、category 这类会影响内容的参数。
     * 归一化做过了头会把不同文章合成一篇，那是不可逆的误杀。
     */
    private String normalizeUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        String s = raw.trim();
        int q = s.indexOf('?');
        String base = q < 0 ? s : s.substring(0, q);
        String query = q < 0 ? "" : s.substring(q + 1);
        // 去掉锚点
        int hashIdx = query.indexOf('#');
        if (hashIdx >= 0) {
            query = query.substring(0, hashIdx);
        }
        // 去 www. 前缀
        base = base.replaceFirst("(?i)^(https?://)www\\.", "$1");
        // 去末尾斜杠（保留根路径的单个 /：https://a.com/ 不再精简）
        if (base.length() > 10 && base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        // 过滤追踪参数，剩下的按字典序排序
        String sortedQuery = java.util.Arrays.stream(query.split("&"))
                .filter(p -> !p.isBlank())
                .filter(p -> {
                    int eq = p.indexOf('=');
                    String name = (eq < 0 ? p : p.substring(0, eq)).toLowerCase();
                    return !TRACKING_PARAMS.contains(name);
                })
                .sorted()
                .reduce((a, b) -> a + "&" + b)
                .orElse("");
        return sortedQuery.isEmpty() ? base : base + "?" + sortedQuery;
    }

    /**
     * 确认属于"追踪/来源标记"的参数名。只放**不会影响页面内容**的。
     * 别往这里塞 id、p、cid —— 那些会改变文章，删掉就是误杀。
     */
    private static final java.util.Set<String> TRACKING_PARAMS = java.util.Set.of(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
            "from", "ref", "referrer", "spm", "share_token", "share_source",
            "fbclid", "gclid", "mc_cid", "mc_eid", "_hsenc", "yclid");

    /** 数字符串里子串出现几次。用于 G28 的可观测性：原始条目数 vs 成功解析数。 */
    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    /** 取子元素文本。getElementsByTagNameNS("*", tag) 按标签名匹配、忽略命名空间。 */
    private String textOf(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagNameNS("*", tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }

    /**
     * 取链接。三种写法都要认（面试点：差异全在这一个方法里消化，上层无感）：
     * Atom = &lt;link href="..."/&gt;（在属性里）；
     * RSS 2.0 = &lt;link&gt;https://...&lt;/link&gt;（是文本）；
     * 少数源（如 TLDR AI）压根不写 &lt;link&gt;，只在 &lt;guid&gt; 里放真实 URL。
     *
     * <p>G23：第三种情况曾经让 TLDR 静默丢掉 100% 的条目 —— HTTP 200、无异常、返回 0 条。
     * 这比报错危险得多：报错会被 catch 记进日志，静默返回空则毫无信号。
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
        NodeList guids = entry.getElementsByTagNameNS("*", "guid");
        for (int i = 0; i < guids.getLength(); i++) {
            String text = guids.item(i).getTextContent();
            if (text != null && text.trim().startsWith("http")) {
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
