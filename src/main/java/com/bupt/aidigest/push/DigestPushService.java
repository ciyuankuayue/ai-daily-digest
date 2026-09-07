package com.bupt.aidigest.push;

/**
 * 类别二/三：推送。邮件 + Web（SSE 流式）。
 * TODO M6: 邮件用 JavaMail；Web 用 SSE 把 LLM 结果流式推给前端。
 */
public interface DigestPushService {
    void push(String markdown);
}
