package com.example.opsagent.agent;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.example.opsagent.config.AgentProperties;
import com.example.opsagent.tool.OpsToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Component;

/**
 * 阶段 1：Spring AI Alibaba ReactAgent 编排闭环。
 *
 * <p>三个面试考点直接对应到代码：
 * 1) 防死循环 —— CompileConfig.recursionLimit(maxSteps)，而不是 while(true) 裸循环；
 * 2) 工具注册 —— tools(List&lt;ToolCallback&gt;)，仅注入白名单只读工具；
 * 3) 状态检查点 —— MemorySaver，为后续断点续跑 / 人工介入留出接口。</p>
 *
 * <p>注意 7B 纯 CPU 3.00 tok/s：ReAct 每步至少一次 LLM 推理，3 步已到分钟级。
 * 因此该模式定位为「编排演示」，默认入口是 AgentService 的 simple 模式。</p>
 */
@Component
public class OpsReactAgent {

    private static final Logger log = LoggerFactory.getLogger(OpsReactAgent.class);

    private final ReactAgent agent;
    private final int maxSteps;

    public OpsReactAgent(ChatModel chatModel,
                         OpsToolRegistry toolRegistry,
                         AgentProperties props) {
        this.maxSteps = props.getMaxSteps();
        this.agent = ReactAgent.builder()
                .name("ops_react_agent")
                .description("运维知识库问答助手，可调用只读工具检索知识库与查询 Ollama 状态")
                .model(chatModel)
                .instruction(props.getSystemPrompt())
                .systemPrompt(props.getSystemPrompt())
                .tools(toolRegistry.callbacks())
                .saver(new MemorySaver())
                .compileConfig(CompileConfig.builder()
                        .recursionLimit(props.getMaxSteps())
                        .build())
                .build();
        log.info("ReactAgent 构建完成 name=ops_react_agent, recursionLimit={}, tools={}",
                maxSteps, toolRegistry.callbacks().size());
    }

    /** 执行一轮 ReAct 循环；异常上抛由 AgentService 决定降级。 */
    public AgentRunResult run(String question) {
        long start = System.currentTimeMillis();
        try {
            AssistantMessage message = agent.call(question);
            long elapsed = System.currentTimeMillis() - start;
            String answer = message == null ? "" : message.getText();
            if (answer == null || answer.isBlank()) {
                throw new IllegalStateException("ReAct 循环未产出文本答案（可能触发步数上限或工具格式漂移）");
            }
            log.info("ReactAgent 完成 elapsedMs={}, answerLen={}, maxSteps={}",
                    elapsed, answer.length(), maxSteps);
            return new AgentRunResult(answer, elapsed, maxSteps);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn("ReactAgent 执行失败 elapsedMs={}, reason={}", elapsed, e.getMessage());
            throw new IllegalStateException("ReAct 编排失败（将由 AgentService 降级）: " + e.getMessage(), e);
        }
    }

    public record AgentRunResult(String answer, long elapsedMs, int maxSteps) {
    }
}
