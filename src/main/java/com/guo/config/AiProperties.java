package com.guo.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 大模型多 provider 配置绑定
 * <p>
 * 对应 application.yml 中的 ai.* 配置，支持硅基流动(siliconflow)、
 * 阿里云百炼(qwen) 等多个 OpenAI 兼容协议的提供商切换。
 * 聊天与向量分别通过 active-provider / embedding-provider 指定。
 *
 * @author gcs
 */
@Data
@Component
@ConfigurationProperties(prefix = "ai")
public class AiProperties {

    /** 当前激活的聊天 provider（对应 providers 的 key） */
    private String activeProvider;

    /** 当前激活的向量 provider（对应 providers 的 key） */
    private String embeddingProvider;

    /** 多厂商配置：key 为 provider 名称（如 siliconflow / qwen） */
    private Map<String, ProviderConfig> providers;

    /**
     * 获取当前激活的聊天 provider 配置
     */
    public ProviderConfig getActiveProviderConfig() {
        return getProvider(activeProvider);
    }

    /**
     * 获取当前激活的向量 provider 配置
     */
    public ProviderConfig getEmbeddingProviderConfig() {
        return getProvider(embeddingProvider);
    }

    /**
     * 按名称获取 provider 配置
     */
    public ProviderConfig getProvider(String name) {
        if (providers == null || providers.isEmpty()) {
            throw new IllegalStateException("未配置 ai.providers，请检查 application.yml");
        }
        ProviderConfig config = providers.get(name);
        if (config == null) {
            throw new IllegalStateException("未找到 provider 配置: " + name);
        }
        return config;
    }

    /**
     * 单个 provider 的完整配置
     */
    @Data
    public static class ProviderConfig {
        /** OpenAI 兼容协议根地址（不含 /chat/completions 等后缀） */
        private String baseUrl;
        /** API Key */
        private String apiKey;
        /** 聊天模型配置 */
        private Chat chat;
        /** 向量模型配置 */
        private Embedding embedding;
    }

    /**
     * 聊天模型参数
     */
    @Data
    public static class Chat {
        private String model;
        private Float temperature = 0.7f;
        private Integer maxTokens = 1024;
    }

    /**
     * 向量模型参数
     */
    @Data
    public static class Embedding {
        private String model;
        private Integer dimension = 1024;
    }
}