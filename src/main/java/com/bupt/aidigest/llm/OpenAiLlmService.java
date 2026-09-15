package com.bupt.aidigest.llm;

import com.bupt.aidigest.config.LlmProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * M4-b：真实 LLM 实现（llm.enabled=true 时生效）。
 *
 * <p>兼容 OpenAI 的 /chat/completions 协议 —— 现在国内外主流厂商（OpenAI、DeepSeek、
 * 通义、智谱、本地 ollama）都吃这一套，换厂商只改 base-url 和 model，代码不动。
 *
 * <p>面试落点（这一层是 LLM 工程化的核心，比"会调 API"值钱得多）：
 * 1. **OkHttpClient 必须是单例**：它内部维护连接池，每次 new 一个就等于每次重建连接池，
 *    连接不能复用、还容易把端口耗尽。所以这里在构造器里建一次，全程复用。
 * 2. **超时必须设**：LLM 是慢接口（几秒到几十秒）。不设 callTimeout，
 *    一个卡住的请求能占着线程直到天荒地老，线程池被打满就是雪崩。
 * 3. **重试要退避**：失败立刻重试会把对方打得更死。这里 500ms×n 线性退避，
 *    生产上更常见是指数退避 + 抖动（jitter）。
 * 4. **最后一步是降级，不是抛异常**：调用全失败也要返回"能用"的东西（标题列表），
 *    绝不因为外部依赖挂了就让整个日报生成失败 —— 跟 M4-a 的降级是同一个思路。
 * 5. **输入截断**：maxArticles 限制喂进去的条数。成本大头是输入 token，
 *    一天 43 篇只要 1 毛钱，但量级涨上去时先炸的是输入。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "llm.enabled", havingValue = "true")
public class OpenAiLlmService implements LlmService {

    /**
     * System Prompt：给模型的"工作要求说明"，跟代码一样是要维护的资产。
     *
     * <p><b>D10：用户拍板保留「跨条融合」</b>（`/summary` `/stream`）。
     * 融合是这个项目里**幻觉风险最高**的动作 —— 它不像逐条摘要那样有一一对应的原文，
     * 模型在生成一段**全新的、不逐字对应任何一篇**的文字。
     * 所以这份 prompt 的每一条约束都在做同一件事：**把模型能自由发挥的空间压到最小**。
     *
     * <p>四条硬约束各自的针对性（AD-56/AD-59，都是实测出来的，不是凑数）：
     * <ol>
     *   <li><b>每条结论必须标 `[n]`</b>：逼模型把每句话挂到具体条目上。
     *       实测未加此条时，模型会写出"业界普遍认为…""多家厂商都在做…"这类
     *       找不到出处的整句判断 —— 加了编号后这类话明显减少，因为编不出编号。</li>
     *   <li><b>禁止出现输入里没有的数字</b>：数字是幻觉里最容易被当真、也最容易被证伪的一类。
     *       模型最爱补"提升 30%""覆盖 200 万用户"这种看着很实、实际是编的东西。</li>
     *   <li><b>禁止推断因果和影响</b>：归纳可以，推断不行。"A 发布"是事实，
     *       "A 发布意味着 B 要凉了"是模型加的。后者就是 G19 登记的"幻觉风险最高"那类。</li>
     *   <li><b>归类不下的单独列出，不要硬塞</b>：硬塞 = 强行建立不属于原文的主题关联。</li>
     * </ol>
     *
     * <p>反面教材（实测出现过的，都写进禁令了）：
     * "为 Java 后端开发者提供了参考价值"——对任何条目都成立，等于零信息；
     * "这标志着 AI 进入新阶段"——没有任何一条原文说过这话。
     */
    private static final String SYSTEM_PROMPT = """
            你是一名技术情报编辑。下面是一天里抓到的文章清单，每条格式为：
                [编号] 来源：xxx ｜ 标题：xxx ｜ 源站摘要：xxx

            请输出一份中文日报综述，要求：

            一、先给不超过 60 字的今日总览，只说今天这批条目整体上涉及哪些方向。

            二、再按主题归类列出重点条目，每个主题下每条写一句话。

            三、硬性约束（违反任一条，这份输出就是废品）：
            1. **每句话末尾必须标注它依据的条目编号**，形如 `[3]`；一句话用到多条就标多个 `[3][7]`。
               标不出编号的话，说明这句话是你自己加的 —— 那就不要写。
            2. **只能使用输入里已有的信息**。禁止出现输入中没有的数字、比例、日期、人名、产品名。
            3. **禁止推断因果与影响**。可以归纳"谁做了什么"，不许写"这意味着…""预示着…""将改变…"。
            4. **禁止写万能套话**。"值得关注""意义重大""提供了参考价值""标志着进入新阶段"
               这类对任何条目都成立的话，一句都不要出现。
            5. 归类不下的条目单独列一组「其他」，**不要为了凑主题硬把两条扯在一起**。
            6. 源站摘要写「未提供摘要」的条目，只写标题里明说的那点事实，宁可写得短。
               **不要写成"标题为…""该文章题目是…"这类元描述** —— 那等于把标题又抄了一遍，
               读者看它和看标题没有区别。（AD-60：实测 [6] 就退化成了这种写法。）
            7. 不要写客套话、开场白、结尾总结。
            """;

    /**
     * AD-49：单条摘要**必须**有独立 prompt，不能复用上面的日报 prompt。
     *
     * <p>为什么：接口 {@link LlmService#summarizeOne} 的 default 实现是 {@code summarize(List.of(title))}，
     * 也就是拿"给我一份日报综述"的 system prompt 去问一条文章。Mock 引擎下看不出问题（它只拼标题），
     * 一旦接真实模型就会露馅 —— 模型会很听话地输出"今日总览：本文…"，
     * 甚至补上"根据您提供的内容"这类套话，然后被 LlmOutputGuard 整批拒掉。
     * 表现是"LLM 接上了但一条都没改写"，而且日志里全是 guard 告警，很容易误判成模型不行。
     *
     * <p>prompt 里每一条禁令都对应 LlmOutputGuard 的一条判据（AD-50）：
     * 与其等输出被拦下再丢弃（白花钱），不如在 prompt 里就说清楚不要怎么写。
     */
    private static final String ONE_SYSTEM_PROMPT = """
            你是技术情报编辑。请为下面这一篇文章写一句中文摘要。

            硬性要求：
            1. 只输出一句话，40~80 字，句号结尾，不要任何前缀、序号、引号、markdown 符号；
            2. 说清"谁做了什么"，能看出对开发者的价值就一句话点出；
            3. 只能使用标题和源站摘要里已有的信息，禁止推测、禁止补充标题里没有的细节；
            4. 禁止复述或改写标题原文 —— 直接把标题再说一遍等于没写；
            5. 禁止以"这篇文章""本文""根据""作为一个""很抱歉"等词开头，
               也禁止出现任何关于你自身或关于本次请求的说明；
            6. 不要写"值得关注""意义重大"这类空评价，要给具体信息；
            7. 严禁写"为 Java 后端开发者提供了参考/借鉴/思路"这类万能套话 ——
               它对任何一条新闻都成立，等于什么都没说。跟开发确实相关就写具体相关在哪，
               看不出相关就只写事实。

            关于第 2 条的补充（AD-53，实测加的）：本日报的选题不全是后端技术，
            **不要为了满足"有什么用"去硬套 Java 后端**。跟开发无关就只写事实，
            不要编造关联性。强行套只会让模型在思考阶段反复纠结"这篇跟 Java 没关系怎么办"，
            白白烧掉几百个思考 token，最后还可能因为超预算把正文截成空。
            （第 7 条单独拎出来，是因为 9-13 实测时这段禁令写在补充段落里被模型忽略了。）
            """;

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient http;
    private final ObjectMapper objectMapper;
    private final LlmProperties props;

    public OpenAiLlmService(ObjectMapper objectMapper, LlmProperties props) {
        this.objectMapper = objectMapper;
        this.props = props;
        // 单例客户端：connectTimeout 管建连，readTimeout 管"两次数据包之间"，callTimeout 管整通调用。
        //
        // ⚠ AD-55：readTimeout **必须显式设**，不能只设 callTimeout。
        // OkHttp 的默认 readTimeout 是 10 秒，思考型模型（deepseek-flash 会先输出 reasoning）
        // 经常 10 秒还吐不出第一个字 —— 于是 10 秒的读超时**先于** 20 秒的 callTimeout 触发，
        // 表现为"我明明配了 20 秒超时，结果 10 秒就失败了"，非常难查。
        // 三个超时管的是三件事，一个都不能靠默认值。
        this.http = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(props.getTimeoutSeconds(), TimeUnit.SECONDS)
                .callTimeout(props.getTimeoutSeconds(), TimeUnit.SECONDS)
                .build();
    }

    @Override
    public String summarize(List<String> articles) throws Exception {
        if (articles == null || articles.isEmpty()) {
            return "（今日无新文章）";
        }
        List<String> picked = articles.stream().limit(props.getMaxArticles()).toList();

        int maxAttempts = props.getMaxRetries() + 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return chat(SYSTEM_PROMPT, String.join("\n", picked), 0, attempt);
            } catch (Exception e) {
                log.warn("[llm] attempt {}/{} failed: {}", attempt, maxAttempts, e.getMessage());
                if (attempt == maxAttempts) {
                    break;
                }
                // 退避：第 1 次失败等 500ms，第 2 次等 1000ms
                Thread.sleep(500L * attempt);
            }
        }
        // 全失败 → 降级：给原标题列表，服务不中断
        log.error("[llm] all {} attempts failed, DEGRADE to raw titles", maxAttempts);
        return degrade(picked);
    }

    /**
     * AD-49：单条摘要的真实实现。
     *
     * <p>跟 summarize 的关键差别在**失败语义**：
     * summarize 全失败可以降级成标题列表（那至少是一份能看的日报），
     * 但这里降级成什么都是错的 —— 把标题复述一遍当摘要存进 ai_summary，
     * 等于拿一条零信息量的内容顶着「机器改写」的标记去骗读者。
     * 所以这里**直接抛异常**，让 DailyDigestEnricher 的单条 catch 接住，
     * ai_summary 保持 NULL，前端自动回退源站摘要。
     *
     * <p>宁可这条没摘要，也不要一条假摘要 —— 和 LlmOutputGuard 是同一个立场。
     */
    @Override
    public String summarizeOne(String title, String sourceSummary) throws Exception {
        StringBuilder user = new StringBuilder();
        user.append("标题：").append(title == null ? "" : title);
        boolean hasSummary = sourceSummary != null && !sourceSummary.isBlank();
        if (hasSummary) {
            user.append("\n源站摘要：").append(sourceSummary.length() > 500
                    ? sourceSummary.substring(0, 500) : sourceSummary);
        } else {
            // 源站没给摘要时明确告知，避免模型自己脑补一段"看起来很像摘要"的内容
            user.append("\n源站摘要：（无，请只依据标题，不确定的地方不要写）");
        }

        int maxAttempts = props.getMaxRetries() + 1;
        int maxTokens = props.getOneMaxTokens();
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return chat(ONE_SYSTEM_PROMPT, user.toString(), maxTokens, attempt);
            } catch (OutputTruncatedException e) {
                // AD-53：思考型模型的专属坑 —— 见 OutputTruncatedException 的注释。
                // 处理方式不是判失败，而是**放宽上限再试**：正文被截成空说明额度给小了，
                // 重试时改成不限输出（maxTokens=0），让模型把话说完。
                log.warn("[llm] 输出被 max_tokens={} 截断（思考型模型，正文被思考挤没了），改为不限输出重试",
                        maxTokens);
                maxTokens = 0;
                last = e;
            } catch (Exception e) {
                log.warn("[llm] summarizeOne attempt {}/{} failed: {}", attempt, maxAttempts, e.getMessage());
                last = e;
                if (attempt == maxAttempts) {
                    throw e;
                }
                Thread.sleep(500L * attempt);
            }
        }
        throw (last != null) ? (Exception) last : new IllegalStateException("unreachable");
    }

    /**
     * AD-53：正文被 {@code max_tokens} 截断 —— 思考型模型独有的失败模式。
     *
     * <p>现象（2026-09-13 真机实测，deepseek-flash）：
     * 返回 HTTP 200，但 {@code choices[0].message.content} 是**空串**，
     * 同时 {@code finish_reason = "length"}，并且多出一个 {@code reasoning_content} 字段 ——
     * 模型把 150 个 token 全用在「思考」上了，轮到写正文时额度已经用完。
     *
     * <p>为什么必须单独识别它：它和普通失败的处理方式**相反** ——
     * 普通失败重试多少次都一样（网络/鉴权），而这个是「额度给少了」，
     * 重试时把额度放开就能成功。混成 IOException 会导致 3 次重试全打水漂，
     * 而且日志里只看到 "empty content"，非常难定位。
     */
    private static class OutputTruncatedException extends IOException {
        OutputTruncatedException(String msg) {
            super(msg);
        }
    }

    /**
     * M6-SSE：真实流式调用。请求体加一个 `stream: true`，响应就不再是"一整坨 JSON"，
     * 而是**一行一条**的事件流，长这样：
     *
     * <pre>
     * data: {"choices":[{"delta":{"content":"今"}}]}
     *
     * data: {"choices":[{"delta":{"content":"日"}}]}
     *
     * data: [DONE]
     * </pre>
     *
     * <p>三个必须知道的细节（面试就靠这三个跟"只会调 API"的人拉开差距）：
     * 1. 取内容的字段是 **delta**（增量），不是同步调用里的 message —— 每次只给这一小段新增的文本。
     * 2. 结束标志是 `data: [DONE]`，看到它就收工，**不是**等流关闭。
     * 3. **超时必须换**：`callTimeout` 管的是"从发请求到读完整个响应"，流式可能吐几分钟，
     *    用它会被误杀。这里改用 `readTimeout` 卡**两次数据包的间隔**。
     *    派生 client 用 `http.newBuilder()` —— 它**共享同一个连接池和线程池**，
     *    跟直接 new 一个 OkHttpClient（重建连接池）完全是两回事。
     */
    @Override
    public void streamSummarize(List<String> articles, Consumer<String> onToken) throws Exception {
        if (articles == null || articles.isEmpty()) {
            onToken.accept("（今日无新文章）");
            return;
        }
        List<String> picked = articles.stream().limit(props.getMaxArticles()).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", props.getModel());
        body.put("temperature", props.getTemperature());
        body.put("stream", true);
        body.put("messages", List.of(
                Map.of("role", "system", "content", SYSTEM_PROMPT),
                Map.of("role", "user", "content", String.join("\n", picked))));
        String json = objectMapper.writeValueAsString(body);

        Request request = new Request.Builder()
                .url(props.getBaseUrl() + "/chat/completions")
                .header("Authorization", "Bearer " + props.getApiKey())
                .post(RequestBody.create(json, JSON))
                .build();

        OkHttpClient streamClient = http.newBuilder()
                .readTimeout(props.getStreamReadTimeoutSeconds(), TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build();

        int chunks = 0;
        try (Response response = streamClient.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("HTTP " + response.code());
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body().byteStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    JsonNode root = objectMapper.readTree(data);
                    String delta = root.path("choices").path(0).path("delta").path("content").asText(null);
                    if (delta != null && !delta.isEmpty()) {
                        onToken.accept(delta);
                        chunks++;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[llm] stream failed after {} chunks: {}", chunks, e.getMessage());
            throw e;
        }
        log.info("[llm] stream done, {} chunks", chunks);
    }

    /**
     * 一次完整的非流式对话。system/user 由调用方给，模型、温度、超时统一从这里走 ——
     * 保证 summarize 和 summarizeOne 用的是同一套超时与重试策略，不会一处改一处漏。
     *
     * @param maxTokens 输出上限；0 = 不限制（不传该字段）。
     *                  为什么单条摘要要限、整份日报不限：单条的正确答案就是一句话，
     *                  限输出既是省钱也是防模型跑偏成长文；整份日报的长度本来就不可预测。
     */
    private String chat(String system, String user, int maxTokens, int attempt) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", props.getModel());
        body.put("temperature", props.getTemperature());
        if (maxTokens > 0) {
            body.put("max_tokens", maxTokens);
        }
        body.put("stream", false);
        body.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));
        String json = objectMapper.writeValueAsString(body);

        Request request = new Request.Builder()
                .url(props.getBaseUrl() + "/chat/completions")
                .header("Authorization", "Bearer " + props.getApiKey())
                .post(RequestBody.create(json, JSON))
                .build();

        long start = System.currentTimeMillis();
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String errBody = response.body() != null ? response.body().string() : "";
                throw new IOException("HTTP " + response.code() + " " + errBody);
            }
            String respBody = response.body() == null ? "" : response.body().string();
            JsonNode root = objectMapper.readTree(respBody);
            // 响应结构：choices[0].message.content
            String content = root.path("choices").path(0).path("message").path("content").asText(null);
            if (content == null || content.isBlank()) {
                // AD-53：先判断是不是「思考型模型把额度用光」这种可恢复的截断。
                // finish_reason=length = 输出到达上限被硬截断；reasoning_content 非空 = 这是思考型模型。
                // 两个条件同时成立，基本可以确定是 max_tokens 给小了，而不是模型拒答。
                String finishReason = root.path("choices").path(0).path("finish_reason").asText("");
                boolean truncated = "length".equals(finishReason)
                        && !root.path("choices").path(0).path("message").path("reasoning_content").isMissingNode();
                if (truncated) {
                    throw new OutputTruncatedException("finish_reason=length，正文被 max_tokens 截断为空白"
                            + "（reasoning 用了 " + root.path("usage").path("completion_tokens").asInt() + " tokens）");
                }
                // 只留前 300 字符：思考型模型的响应体里塞着整段 reasoning_content，
                // 全打进日志一行能有几 KB，排查时被噪声淹没（9-13 实测一次 18 条刷了 20 多行）
                throw new IOException("empty content in response: "
                        + (respBody.length() > 300 ? respBody.substring(0, 300) + "…" : respBody));
            }
            log.info("[llm] ok on attempt {}, {} ms, {} chars",
                    attempt, System.currentTimeMillis() - start, content.length());
            return content.trim();
        }
    }

    /** 降级产物：不是报错，是"便宜但能用"的答案 —— LLM 挂了，日报照样出。 */
    private String degrade(List<String> picked) {
        StringBuilder sb = new StringBuilder();
        sb.append("【LLM 不可用，以下为原始标题】共 ").append(picked.size()).append(" 篇：\n");
        for (int i = 0; i < picked.size(); i++) {
            sb.append(i + 1).append(". ").append(picked.get(i)).append('\n');
        }
        return sb.toString();
    }
}
