package com.guo.service.chatService.impl;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.guo.common.ChatMessage;
import com.guo.config.AiProperties;
import com.guo.config.ChatSentinelHandler;
import com.guo.service.chatService.ChatService;
import com.guo.untils.AiHttpClient;
import com.guo.untils.ChatMessageBuilder;
import com.guo.untils.LocalMemoryStore;
import com.guo.untils.RedisChatHistoryStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 大模型问答服务实现（多 provider 可切换）
 * <p>
 * 基于 OpenAI 兼容协议，通过 ai.active-provider 切换 siliconflow / qwen，
 * 统一使用 HttpURLConnection 手写 HTTP / SSE 解析，不依赖厂商 SDK。
 *
 * @author gcs
 */
@Slf4j
@Service
public class AiChatServiceImpl implements ChatService {

    @Autowired
    private Semaphore modelSemaphore;

    @Autowired
    private Cache<String, String> chatAnswerCache;

    @Autowired
    private LocalMemoryStore localMemoryStore;

    @Autowired
    private ChatMessageBuilder messageBuilder;

    @Autowired
    private RedisChatHistoryStore redisChatHistoryStore;

    @Autowired
    private AiProperties aiProperties;

    @Autowired
    private AiHttpClient httpClient;

    @Autowired
    private ObjectMapper objectMapper;

    // ==================== 单轮对话（无记忆）====================

    @Override
    public String singleChat(String userMessage) throws Exception {
        AiProperties.ProviderConfig provider = aiProperties.getActiveProviderConfig();
        Map<String, Object> body = buildChatBody(provider, messageBuilder.buildMessages(userMessage), false);
        String url = provider.getBaseUrl() + "/chat/completions";
        String resp = httpClient.postJson(url, provider.getApiKey(), body);
        return extractContent(resp);
    }

    @Override
    @SentinelResource(
            value = "chat_interface",
            blockHandlerClass = ChatSentinelHandler.class,
            blockHandler = "chatBlockHandler",
            fallbackClass = ChatSentinelHandler.class,
            fallback = "chatFallback"
    )
    public String chat(String question) throws Exception {
        return singleChat(question);
    }

    @Override
    public String chatWithCache(String question) throws Exception {
        String cacheKey = question.trim().toLowerCase();

        String cachedAnswer = chatAnswerCache.getIfPresent(cacheKey);
        if (cachedAnswer != null) {
            log.info("缓存命中，问题：{}", question);
            return cachedAnswer;
        }

        String answer = singleChat(question);
        chatAnswerCache.put(cacheKey, answer);
        return answer;
    }

    @Override
    public String chatWithConcurrencyControl(String question) {
        boolean acquired = false;
        try {
            acquired = modelSemaphore.tryAcquire(30, TimeUnit.SECONDS);
            if (!acquired) {
                log.info("模型调用信号量获取失败，问题：{}", question);
                return "当前咨询人数较多，请稍后再试";
            }
            return singleChat(question);
        } catch (Exception e) {
            Thread.currentThread().interrupt();
            log.error("模型调用异常，问题：{}", question, e);
            return "请求中断，请重试";
        } finally {
            if (acquired) {
                modelSemaphore.release();
            }
        }
    }

    // ==================== 流式输出（无记忆）====================

    @Override
    public void streamChat(String question, SseEmitter emitter) {
        Entry entry = null;
        boolean acquired = false;
        try {
            entry = SphU.entry("chat_stream_interface");

            acquired = modelSemaphore.tryAcquire(30, TimeUnit.SECONDS);
            if (!acquired) {
                log.warn("流式接口信号量获取失败，问题：{}", question);
                sendAndComplete(emitter, "当前咨询人数较多，请稍后再试");
                return;
            }

            String cacheKey = question.trim().toLowerCase();
            String cachedAnswer = chatAnswerCache.getIfPresent(cacheKey);
            if (cachedAnswer != null) {
                log.info("流式接口缓存命中，问题：{}", question);
                simulateTyping(emitter, cachedAnswer);
                return;
            }

            AiProperties.ProviderConfig provider = aiProperties.getActiveProviderConfig();
            Map<String, Object> body = buildChatBody(provider, messageBuilder.buildMessages(question), true);
            String fullAnswer = doStreamCall(provider, body, emitter);

            if (fullAnswer.length() > 0) {
                chatAnswerCache.put(cacheKey, fullAnswer);
            }
            emitter.send(SseEmitter.event().name("done").data("[DONE]"));
            emitter.complete();

        } catch (BlockException e) {
            log.warn("流式接口被 Sentinel 限流/熔断，问题：{}", question);
            sendAndComplete(emitter, ChatSentinelHandler.chatBlockHandler(question, e));
        } catch (Exception e) {
            if (entry != null) {
                Tracer.trace(e);
            }
            log.error("流式接口调用异常，问题：{}", question, e);
            sendAndComplete(emitter, ChatSentinelHandler.chatFallback(question));
        } finally {
            if (acquired) {
                modelSemaphore.release();
            }
            if (entry != null) {
                entry.exit();
            }
        }
    }

    // ==================== 基础版：本地内存会话记忆（单机）====================

    @Override
    public void streamChatWithLocalMemory(String question, String sessionId, SseEmitter emitter) {
        Entry entry = null;
        boolean acquired = false;
        try {
            entry = SphU.entry("chat_stream_interface");

            acquired = modelSemaphore.tryAcquire(30, TimeUnit.SECONDS);
            if (!acquired) {
                log.warn("本地记忆接口信号量获取失败，session: {}", sessionId);
                sendAndComplete(emitter, "当前咨询人数较多，请稍后再试");
                return;
            }

            // 从本地内存获取历史消息
            List<ChatMessage> history = localMemoryStore.getHistory(sessionId);

            // 如果是全新的会话，写入 system 人设
            if (history.isEmpty()) {
                history.add(messageBuilder.buildSystemMsg());
            }

            AiProperties.ProviderConfig provider = aiProperties.getActiveProviderConfig();
            Map<String, Object> body = buildChatBody(provider, messageBuilder.buildMemoryMessages(question, history), true);
            String fullAnswer = doStreamCall(provider, body, emitter);

            // 将本轮问答追加到历史
            localMemoryStore.append(sessionId,
                    messageBuilder.buildUserMsg(question),
                    messageBuilder.buildAssistantMsg(fullAnswer));

            emitter.send(SseEmitter.event().name("done").data("[DONE]"));
            emitter.complete();
            log.info("本地记忆会话 {} 完成，当前消息数：{}", sessionId, history.size());

        } catch (BlockException e) {
            log.warn("本地记忆接口被 Sentinel 限流/熔断，session: {}", sessionId);
            sendAndComplete(emitter, ChatSentinelHandler.chatBlockHandler(question, e));
        } catch (Exception e) {
            if (entry != null) {
                Tracer.trace(e);
            }
            log.error("本地记忆接口异常，session: {}", sessionId, e);
            sendAndComplete(emitter, ChatSentinelHandler.chatFallback(question));
        } finally {
            if (acquired) {
                modelSemaphore.release();
            }
            if (entry != null) {
                entry.exit();
            }
        }
    }

    // ==================== 进阶版：Redis 分布式会话记忆 ====================

    @Override
    public void streamChatWithRedisMemory(String question, String sessionId, SseEmitter emitter) {
        if (!redisChatHistoryStore.isAvailable()) {
            log.warn("Redis 未配置，降级为本地记忆，session: {}", sessionId);
            streamChatWithLocalMemory(question, sessionId, emitter);
            return;
        }

        Entry entry = null;
        boolean acquired = false;
        try {
            entry = SphU.entry("chat_stream_interface");

            acquired = modelSemaphore.tryAcquire(30, TimeUnit.SECONDS);
            if (!acquired) {
                log.warn("Redis 记忆接口信号量获取失败，session: {}", sessionId);
                sendAndComplete(emitter, "当前咨询人数较多，请稍后再试");
                return;
            }

            // 从 Redis 获取历史消息（system 拼在最前）
            List<ChatMessage> history = redisChatHistoryStore.getHistory(sessionId);

            // 如果是全新的会话，写入 system 人设
            boolean isNew = history.isEmpty();
            if (isNew) {
                ChatMessage systemMsg = messageBuilder.buildSystemMsg();
                history.add(systemMsg);
                redisChatHistoryStore.initSession(sessionId, systemMsg);
            }

            AiProperties.ProviderConfig provider = aiProperties.getActiveProviderConfig();
            Map<String, Object> body = buildChatBody(provider, messageBuilder.buildMemoryMessages(question, history), true);
            String fullAnswer = doStreamCall(provider, body, emitter);

            // 将本轮 user + assistant 追加到 Redis
            redisChatHistoryStore.append(sessionId,
                    messageBuilder.buildUserMsg(question),
                    messageBuilder.buildAssistantMsg(fullAnswer));

            emitter.send(SseEmitter.event().name("done").data("[DONE]"));
            emitter.complete();
            log.info("Redis 记忆会话 {} 完成", sessionId);

        } catch (BlockException e) {
            log.warn("Redis 记忆接口被 Sentinel 限流/熔断，session: {}", sessionId);
            sendAndComplete(emitter, ChatSentinelHandler.chatBlockHandler(question, e));
        } catch (Exception e) {
            if (entry != null) {
                Tracer.trace(e);
            }
            log.error("Redis 记忆接口异常，session: {}", sessionId, e);
            sendAndComplete(emitter, ChatSentinelHandler.chatFallback(question));
        } finally {
            if (acquired) {
                modelSemaphore.release();
            }
            if (entry != null) {
                entry.exit();
            }
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 构建 OpenAI 兼容的 chat/completions 请求体
     */
    private Map<String, Object> buildChatBody(AiProperties.ProviderConfig provider, List<ChatMessage> messages, boolean stream) {
        Map<String, Object> body = new HashMap<>();
        body.put("model", provider.getChat().getModel());
        body.put("temperature", provider.getChat().getTemperature());
        body.put("max_tokens", provider.getChat().getMaxTokens());
        body.put("stream", stream);

        List<Map<String, String>> msgList = new ArrayList<>();
        for (ChatMessage m : messages) {
            Map<String, String> item = new HashMap<>();
            item.put("role", m.getRole());
            item.put("content", m.getContent());
            msgList.add(item);
        }
        body.put("messages", msgList);
        return body;
    }

    /**
     * 执行流式调用（HttpURLConnection 手写 SSE 解析），返回完整回答
     */
    private String doStreamCall(AiProperties.ProviderConfig provider, Map<String, Object> body, SseEmitter emitter) throws Exception {
        String url = provider.getBaseUrl() + "/chat/completions";
        StringBuilder fullAnswer = new StringBuilder();
        httpClient.streamJson(url, provider.getApiKey(), body, data -> {
            String chunk = extractStreamContent(data);
            if (chunk.isEmpty()) {
                return;
            }
            fullAnswer.append(chunk);
            emitter.send(SseEmitter.event().name("message").data(chunk.replace("\n", "__NL__")));
        });
        return fullAnswer.toString();
    }

    /**
     * 从非流式响应中提取 assistant 文本
     */
    private String extractContent(String respJson) throws Exception {
        JsonNode root = objectMapper.readTree(respJson);
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.size() == 0) {
            return "";
        }
        JsonNode content = choices.get(0).path("message").path("content");
        return content.isNull() ? "" : content.asText();
    }

    /**
     * 从流式 chunk 中提取 delta 文本（某些 chunk 只有 finish_reason，需空值保护）
     */
    private String extractStreamContent(String data) throws Exception {
        JsonNode root = objectMapper.readTree(data);
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.size() == 0) {
            return "";
        }
        JsonNode delta = choices.get(0).path("delta").path("content");
        return delta.isNull() ? "" : delta.asText();
    }

    /**
     * 缓存命中时模拟打字机效果逐字推送
     */
    private void simulateTyping(SseEmitter emitter, String text) throws Exception {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                emitter.send(SseEmitter.event().name("message").data("__NL__"));
            } else {
                emitter.send(SseEmitter.event().name("message").data(String.valueOf(c)));
            }
            if (i % 3 == 0) {
                try { Thread.sleep(12); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private void sendAndComplete(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("message").data(message));
            emitter.send(SseEmitter.event().name("done").data("[DONE]"));
            emitter.complete();
        } catch (Exception ignored) {
        }
    }
}