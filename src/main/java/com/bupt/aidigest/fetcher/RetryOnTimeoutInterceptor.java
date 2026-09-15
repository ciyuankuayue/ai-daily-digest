package com.bupt.aidigest.fetcher;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * J7：读超时/连接失败的自动重试。
 *
 * <p>为什么单独写而不是依赖 OkHttp 自带的 retryOnConnectionFailure：
 * 那个开关只在"连接建立失败"时重试，**读超时不算**（对方连上了但半天不给数据）。
 * 而我们的场景里读超时才是常客 —— OpenAI 的 feed 是 723KB 全量历史，
 * 实测 readTimeout 设 10s 时首次就 TimeoutException，第二次就好了。
 *
 * <p><b>只对 GET 重试。</b>这是重试的第一原则：**幂等才敢重试**。
 * GET 多次执行结果一致；换成 POST 重试可能会重复创建资源（重复下单、重复发帖）。
 * 本项目抓取全是 GET，将来若加了需要 POST 的接口，这里的判断就是护栏。
 *
 * <p>退避用线性增长（500ms → 1000ms）而不是立即重试：
 * 对方慢的时候通常是暂时的负载高，立刻再打一次等于给它加压。
 * 次数上限 2 次 —— **重试次数必须有上限**，否则一个挂死的源会把线程池慢慢占满。
 */
@Slf4j
public class RetryOnTimeoutInterceptor implements Interceptor {

    private static final int MAX_RETRY = 2;
    private static final long BACKOFF_BASE_MS = 500;

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        if (!"GET".equalsIgnoreCase(request.method())) {
            // 非幂等请求：一次都不重试，直接放行
            return chain.proceed(request);
        }

        IOException last = null;
        for (int attempt = 0; attempt <= MAX_RETRY; attempt++) {
            try {
                return chain.proceed(request);
            } catch (SocketTimeoutException | ConnectException e) {
                last = e;
                if (attempt == MAX_RETRY) {
                    break;
                }
                long waitMs = BACKOFF_BASE_MS * (attempt + 1);
                log.warn("[retry] {} 第 {} 次失败（{}），{} ms 后重试",
                        request.url().host(), attempt + 1, e.getClass().getSimpleName(), waitMs);
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        // 重试次数用尽：把最后一次异常抛出去，由 DigestService 的 exceptionally 兜住，
        // 变成一条带 error 的 FetchResult —— 失败不外溢，但绝不假装成功。
        throw last;
    }
}
