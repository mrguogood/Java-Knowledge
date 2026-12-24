package com.guo.service.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guo.config.AiProperties;
import com.guo.untils.AiHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 文本向量化服务（OpenAI 兼容 embedding 接口）
 * <p>
 * 通过 ai.embedding-provider 指定向量提供商，
 * 输出维度必须与 Milvus 集合维度严格一致。
 *
 * @author gcs
 */
@Service
public class EmbeddingService {

    @Autowired
    private AiProperties aiProperties;

    @Autowired
    private AiHttpClient httpClient;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * 向量化单个文本
     *
     * @param text 文本内容
     * @return 该文本的向量
     */
    public List<Float> embed(String text) {
        return embedBatch(Collections.singletonList(text)).get(0);
    }

    /**
     * 批量向量化文本
     * <p>
     * 单次请求批次上限 20，超过需分批调用后合并。
     *
     * @param texts 文本列表
     * @return 对应向量列表，顺序与入参一致
     */
    public List<List<Float>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Collections.emptyList();
        }
        final int batchSize = 20;
        List<List<Float>> allVectors = new ArrayList<>();
        for (int i = 0; i < texts.size(); i += batchSize) {
            List<String> subTexts = texts.subList(i, Math.min(i + batchSize, texts.size()));
            allVectors.addAll(embedBatchInternal(subTexts));
        }
        return allVectors;
    }

    private List<List<Float>> embedBatchInternal(List<String> texts) {
        try {
            AiProperties.ProviderConfig provider = aiProperties.getEmbeddingProviderConfig();
            Map<String, Object> body = new HashMap<>();
            body.put("model", provider.getEmbedding().getModel());
            body.put("input", texts);
            String url = provider.getBaseUrl() + "/embeddings";
            String resp = httpClient.postJson(url, provider.getApiKey(), body);
            return parseEmbeddings(resp);
        } catch (Exception e) {
            throw new IllegalStateException("文本向量化失败", e);
        }
    }

    private List<List<Float>> parseEmbeddings(String resp) throws Exception {
        JsonNode root = objectMapper.readTree(resp);
        JsonNode data = root.path("data");
        List<List<Float>> vectors = new ArrayList<>();
        if (data.isArray()) {
            for (JsonNode item : data) {
                JsonNode embedding = item.path("embedding");
                List<Float> floats = new ArrayList<>();
                if (embedding.isArray()) {
                    for (JsonNode v : embedding) {
                        floats.add((float) v.asDouble());
                    }
                }
                vectors.add(floats);
            }
        }
        return vectors;
    }
}