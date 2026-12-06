package com.example.opsagent.web;

import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 只读运行配置端点：让前端如实展示当前生效的模型与参数，而不是把模型名写死在页面里。
 *
 * <p>不返回任何密钥：api-key 只读取"是否已配置"的布尔标记，避免把凭证暴露到浏览器。
 * 切换 DeepSeek profile 后，本端点返回值会随之变化，可用于验证切换是否生效。</p>
 */
@RestController
@RequestMapping("/api/runtime")
public class RuntimeConfigController {

    private final Environment env;

    public RuntimeConfigController(Environment env) {
        this.env = env;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> m = new LinkedHashMap<>();
        String topBase = prop("spring.ai.openai.base-url", "");
        String chatBase = prop("spring.ai.openai.chat.base-url", topBase);
        String embeddingBase = prop("spring.ai.openai.embedding.base-url", chatBase);
        String chatModel = prop("spring.ai.openai.chat.options.model", "unknown");

        m.put("provider", providerOf(chatBase));
        m.put("chatBaseUrl", chatBase);
        m.put("chatModel", chatModel);
        m.put("chatCompletionsPath", prop("spring.ai.openai.chat.completions-path", "/v1/chat/completions"));
        m.put("embeddingBaseUrl", embeddingBase);
        m.put("embeddingModel", prop("spring.ai.openai.embedding.options.model", "unknown"));
        m.put("embeddingLocal", isLocal(embeddingBase));
        m.put("apiKeyConfigured", hasText(env.getProperty("spring.ai.openai.api-key"))
                || hasText(env.getProperty("spring.ai.openai.chat.api-key")));
        m.put("defaultMode", prop("ops.agent.default-mode", "simple"));
        m.put("maxSteps", intProp("ops.agent.max-steps", 3));
        m.put("topK", intProp("ops.agent.top-k", 2));
        m.put("similarityThreshold", doubleProp("ops.agent.similarity-threshold", 0.15));
        m.put("maxTokens", intProp("spring.ai.openai.chat.options.max-tokens", 256));
        m.put("memoryMaxMessages", intProp("ops.agent.memory-max-messages", 20));
        m.put("activeProfiles", String.join(",", env.getActiveProfiles()));
        return m;
    }

    private static String providerOf(String baseUrl) {
        String lower = baseUrl.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("deepseek")) {
            return "DeepSeek 云端";
        }
        if (isLocal(baseUrl)) {
            return "Ollama 本地";
        }
        if (lower.contains("dashscope")) {
            return "阿里云百炼";
        }
        return baseUrl.isBlank() ? "未配置" : "OpenAI 兼容服务";
    }

    private static boolean isLocal(String baseUrl) {
        String lower = baseUrl.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("127.0.0.1") || lower.contains("localhost");
    }

    private String prop(String key, String fallback) {
        String value = env.getProperty(key);
        return hasText(value) ? value.trim() : fallback;
    }

    private int intProp(String key, int fallback) {
        String value = env.getProperty(key);
        try {
            return hasText(value) ? Integer.parseInt(value.trim()) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private double doubleProp(String key, double fallback) {
        String value = env.getProperty(key);
        try {
            return hasText(value) ? Double.parseDouble(value.trim()) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
