package com.bupt.aidigest.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * M4-b：LLM 配置。所有"可能变"的东西都外置到 yml，不写死在代码里 —— 换模型、
 * 换厂商、调超时都不用改代码重启。
 *
 * <p>面试落点：默认值给"关"（enabled=false），意味着**没配 key 时系统照样能跑**，
 * 自动走 Mock 实现。这是"外部依赖可插拔"的设计 —— 新同事拉下代码不用先申请 key。
 */
@Data
@Component
@ConfigurationProperties(prefix = "llm")
public class LlmProperties {

    /** 总开关：false（默认）= 用 Mock 实现，不真的花钱调 API */
    private boolean enabled = false;

    /** 接口地址：兼容 OpenAI 格式的各家厂商（OpenAI /  deepseek / 通义 / 本地 ollama 都吃这套） */
    private String baseUrl = "https://api.openai.com/v1";

    /** API Key：从环境变量读更安全，yml 里写 ${LLM_API_KEY:} 占位 */
    private String apiKey = "";

    /** 模型名 */
    private String model = "gpt-4o-mini";

    /** 单次调用超时（秒）—— LLM 是慢接口，必须设，否则一个慢请求能拖死整个线程池 */
    private int timeoutSeconds = 20;

    /** 最大重试次数（不含首次调用）：maxRetries=2 表示最多尝试 3 次 */
    private int maxRetries = 2;

    /** 温度：0 = 每次答案几乎一致（摘要要稳定，给低值）；越高越发散 */
    private double temperature = 0.3;

    /** 一次最多喂多少篇：输入 token 是成本大头，必须截断 */
    private int maxArticles = 30;

    /**
     * AD-50：单条摘要的**输出**上限（token）。0 = 不限制。
     *
     * <p>为什么输入已经限了还要限输出：单条摘要的正确答案就是一句话（40~80 字），
     * 模型一旦跑偏开始"展开讲三点"，输出 token 能是正确答案的十几倍 ——
     * 而它会被 LlmOutputGuard 按超长截断甚至整条拒掉，钱花了、结果还没落库。
     * 限输出是**在生成之前**就把这段浪费掐掉，比事后截断省得多。
     *
     * <p>只作用于 summarizeOne：整份日报该写多长取决于当天内容，不该被写死。
     *
     * <p><b>思考型模型的坑（AD-53）</b>：deepseek-flash 这类模型会先输出 reasoning_content，
     * 而 max_tokens 是**思考和正文合计**的上限。给小了正文会被截成空串（HTTP 200 但没内容）。
     * 所以默认值取 800 而非"一句话该有的 150"，换非思考型模型后可自行调小。
     */
    private int oneMaxTokens = 800;

    /**
     * 流式读取超时（秒）：**两次数据包之间的最大间隔**，不是整通调用的时长。
     *
     * <p>为什么流式要单独一个超时？因为 callTimeout 管的是"从发请求到读完整个响应"，
     * 而流式响应可能持续几分钟（模型一个字一个字吐），用 callTimeout 会把它误杀。
     * 流式真正要防的是"对端卡住不吐了"，所以卡的是**间隔**。
     */
    private int streamReadTimeoutSeconds = 30;
}
