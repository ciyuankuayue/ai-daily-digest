package com.bupt.aidigest.llm;

import java.util.List;

/**
 * 类别六：核心 AI 特性与集成。
 * TODO M4: 调 LLM API 把文章列表浓缩为日报；带 Prompt 模板、重试、降级。
 */
public interface LlmService {
    String summarize(List<String> articles) throws Exception;
}
