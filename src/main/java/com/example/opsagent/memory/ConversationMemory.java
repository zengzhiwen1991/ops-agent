package com.example.opsagent.memory;

import com.example.opsagent.config.AgentProperties;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 多轮会话记忆封装（阶段 4）。
 *
 * <p>底层用 MessageWindowChatMemory（窗口式，超窗口自动丢弃最旧消息）。
 * 本类额外提供：token 粗估、超预算判定、规则摘要，用于可观测与降级。</p>
 *
 * <p><b>关于「摘要压缩」的取舍</b>：生产常见做法是把旧消息交给 LLM 生成摘要，
 * 但本机 3.00 tok/s 下一次摘要就要 30 s+，会直接击穿单轮延迟预算。
 * 因此这里降级为「窗口 + 规则摘要（拼接最近 N 条要点）」，不额外调用模型。
 * 面试可讲点：资源受限下，记忆压缩策略必须跟着算力预算走，而不是照搬云端方案。</p>
 */
@Component
public class ConversationMemory {

    /** 上下文 token 粗预算；中文按 ~1.5 字符/token 折算。 */
    private static final long TOKEN_BUDGET = 1200L;
    private static final int SUMMARY_KEEP = 3;

    private final ChatMemory chatMemory;
    private final int maxMessages;

    public ConversationMemory(ChatMemory chatMemory, AgentProperties props) {
        this.chatMemory = chatMemory;
        this.maxMessages = props.getMemoryMaxMessages();
    }

    public ChatMemory delegate() {
        return chatMemory;
    }

    public int historySize(String sessionId) {
        return chatMemory.get(sessionId).size();
    }

    public long estimateTokens(String sessionId) {
        long chars = 0L;
        for (Message message : chatMemory.get(sessionId)) {
            String text = message.getText();
            if (text != null) {
                chars += text.length();
            }
        }
        return Math.round(chars / 1.5d);
    }

    public boolean overBudget(String sessionId) {
        return estimateTokens(sessionId) > TOKEN_BUDGET;
    }

    /** 规则摘要：不调用 LLM，仅拼接最近若干条消息的要点，供日志与降级提示使用。 */
    public String summary(String sessionId) {
        List<Message> history = chatMemory.get(sessionId);
        if (history.isEmpty()) {
            return "（无历史对话）";
        }
        int keep = Math.min(SUMMARY_KEEP, history.size());
        StringBuilder sb = new StringBuilder();
        sb.append("历史 ").append(history.size()).append(" 条 / 窗口上限 ").append(maxMessages)
                .append("；最近 ").append(keep).append(" 条要点：");
        for (int i = history.size() - keep; i < history.size(); i++) {
            Message message = history.get(i);
            String text = message.getText() == null ? "" : message.getText();
            if (text.length() > 60) {
                text = text.substring(0, 60) + "…";
            }
            sb.append("[").append(message.getMessageType()).append("] ").append(text).append(" | ");
        }
        return sb.toString();
    }

    public void clear(String sessionId) {
        chatMemory.clear(sessionId);
    }

    /**
     * 返回最近一条用户问题，供多轮查询改写（规则版）使用。
     * 云端常用 LLM 做 query rewrite；本机 3 tok/s 下再调一次模型要多花 30 s+，
     * 因此降级为拼接上一轮问题作为检索线索。
     */
    public String lastUserQuestion(String sessionId) {
        List<Message> history = chatMemory.get(sessionId);
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i) instanceof UserMessage) {
                String text = history.get(i).getText();
                return text == null ? "" : text;
            }
        }
        return null;
    }
}
