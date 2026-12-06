package com.example.opsagent.memory;

import com.example.opsagent.config.AgentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.*;

/** 多轮记忆窗口与 token 预算测试；纯内存实现，不依赖 Ollama。 */
class ConversationMemoryTest {

    private ConversationMemory newMemory(int maxMessages) {
        AgentProperties props = new AgentProperties();
        props.setMemoryMaxMessages(maxMessages);
        ChatMemory chatMemory = MessageWindowChatMemory.builder()
                .maxMessages(maxMessages)
                .build();
        return new ConversationMemory(chatMemory, props);
    }

    @Test
    void windowEvictsOldestMessages() {
        ConversationMemory memory = newMemory(4);
        for (int i = 0; i < 6; i++) {
            memory.delegate().add("s1", new UserMessage("问题" + i));
            memory.delegate().add("s1", new AssistantMessage("回答" + i));
        }
        assertEquals(4, memory.historySize("s1"), "窗口应淘汰最旧消息，只保留 maxMessages 条");
        assertTrue(memory.estimateTokens("s1") > 0);
        assertTrue(memory.summary("s1").contains("历史 4 条"));
        assertTrue(memory.summary("s1").contains("窗口上限 4"));
    }

    @Test
    void sessionIsolationAndClear() {
        ConversationMemory memory = newMemory(4);
        memory.delegate().add("s1", new UserMessage("你好"));
        memory.delegate().add("s2", new UserMessage("另一会话"));
        assertEquals(1, memory.historySize("s1"));
        assertEquals(1, memory.historySize("s2"));
        assertEquals(0, memory.historySize("s3"));

        memory.clear("s1");
        assertEquals(0, memory.historySize("s1"));
        assertEquals(1, memory.historySize("s2"), "清理一个会话不能影响其他会话");
    }

    @Test
    void lastUserQuestionReturnsMostRecentUserMessage() {
        ConversationMemory memory = newMemory(20);
        assertNull(memory.lastUserQuestion("s1"));
        memory.delegate().add("s1", new UserMessage("第一个问题"));
        memory.delegate().add("s1", new AssistantMessage("第一个回答"));
        memory.delegate().add("s1", new UserMessage("第二个问题"));
        memory.delegate().add("s1", new AssistantMessage("第二个回答"));
        assertEquals("第二个问题", memory.lastUserQuestion("s1"), "多轮查询改写应取最近一条用户问题");
    }

    @Test
    void emptyHistorySummaryAndOverBudget() {
        ConversationMemory memory = newMemory(20);
        assertEquals(0, memory.historySize("s1"));
        assertEquals("（无历史对话）", memory.summary("s1"));
        assertFalse(memory.overBudget("s1"));

        memory.delegate().add("s1", new UserMessage("内容".repeat(1000)));
        assertTrue(memory.overBudget("s1"), "超长历史应触发 token 预算告警");
    }
}
