package com.guo.untils;

import com.guo.common.ChatMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 通用对话消息构建工具（厂商无关）
 * <p>
 * 只生成标准的 ChatMessage（role + content），不依赖任何厂商 SDK，
 * 请求体组装由调用方（AiChatServiceImpl）结合 provider 配置完成。
 *
 * @author gcs
 */
@Component
public class ChatMessageBuilder {

    /** 系统人设（裁剪时永远保留第一条 system 消息） */
    public static final String SYSTEM_PROMPT = "你是专业的Java开发助手，回答精准简洁，只讲技术干货。";

    public static final String ROLE_SYSTEM = "system";
    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    /**
     * 构建系统人设消息
     */
    public ChatMessage buildSystemMsg() {
        return new ChatMessage(ROLE_SYSTEM, SYSTEM_PROMPT);
    }

    /**
     * 构建用户消息
     */
    public ChatMessage buildUserMsg(String text) {
        return new ChatMessage(ROLE_USER, text);
    }

    /**
     * 构建 AI 回复消息（用于回写历史）
     */
    public ChatMessage buildAssistantMsg(String text) {
        return new ChatMessage(ROLE_ASSISTANT, text);
    }

    /**
     * 构建单轮对话消息（system + user）
     */
    public List<ChatMessage> buildMessages(String userMessage) {
        return Arrays.asList(buildSystemMsg(), buildUserMsg(userMessage));
    }

    /**
     * 构建带记忆的完整消息列表
     * <p>
     * 从历史消息列表中提取 system 消息 + 历史对话 + 当前用户问题，
     * 确保 system 人设始终在第一条。
     *
     * @param userMessage 当前用户问题
     * @param history     历史消息列表（可能包含 system）
     */
    public List<ChatMessage> buildMemoryMessages(String userMessage, List<ChatMessage> history) {
        List<ChatMessage> messages = new ArrayList<>();
        // 1. 从历史中找 system 消息放第一条
        boolean hasSystem = false;
        for (ChatMessage msg : history) {
            if (ROLE_SYSTEM.equals(msg.getRole())) {
                messages.add(msg);
                hasSystem = true;
                break;
            }
        }
        // 兜底：历史里没有 system 就新建一个
        if (!hasSystem) {
            messages.add(buildSystemMsg());
        }
        // 2. 追加历史中的 user/assistant 消息（不含 system，因为已经加了）
        for (ChatMessage msg : history) {
            if (!ROLE_SYSTEM.equals(msg.getRole())) {
                messages.add(msg);
            }
        }
        // 3. 追加当前用户问题
        messages.add(buildUserMsg(userMessage));
        return messages;
    }
}