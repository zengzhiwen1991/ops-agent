package com.example.opsagent.service;

import com.example.opsagent.agent.OpsReactAgent;
import com.example.opsagent.config.AgentProperties;
import com.example.opsagent.memory.ConversationMemory;
import com.example.opsagent.rag.KbIngestService;
import com.example.opsagent.tool.OpsToolRegistry;
import com.example.opsagent.tool.OpsToolRegistry.ToolInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Locale;

/**
 * Agent 统一入口：双模式设计与降级策略。
 *
 * <p><b>为什么要双模式</b>：本机 3.00 tok/s 下，ReAct 每步至少一次 LLM 推理，
 * 3 步单轮已到分钟级。因此：
 * - simple（默认）：ChatClient + RAG Advisor + Memory Advisor，一次 LLM 调用完成问答，可用；
 * - react：ReactAgent + 3 个只读工具，演示编排、步数上限与 Function Calling。</p>
 *
 * <p>react 失败（7B 工具格式漂移 / 步数耗尽 / 服务异常）自动降级 simple 并标记 degraded=true，
 * 而不是把异常抛给用户。这是「资源受限下 Agent 降级策略」的落地，也是面试可讲点。</p>
 *
 * <p><b>流式</b>：{@link #stream(String, String)} 返回 {@code Flux<String>}，由 Controller
 * 转成 SSE。Spring AI 1.1.2 的 {@code BaseAdvisor.adviseStream} 与
 * {@code MessageChatMemoryAdvisor.adviseStream} 均为逐块透传（后者用
 * {@code ChatClientMessageAggregator} 聚合写记忆，不 collectList），因此流式不会退化成
 * 「等整段生成完再一次性返回」。</p>
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final String DEFAULT_SESSION = "default";

    /** 生效的生成模型名从配置读取：切换 DeepSeek profile 后响应里的 model 字段才会同步变化。 */
    private final String model;

    private final ChatClient chatClient;
    private final ChatClient toolSummaryChatClient;
    private final ChatClient freeChatClient;
    private final OpsToolRegistry toolRegistry;
    private final OpsReactAgent reactAgent;
    private final SimpleVectorStore vectorStore;
    private final KbIngestService ingestService;
    private final ConversationMemory memory;
    private final AgentProperties props;

    public AgentService(ChatClient chatClient,
                        @Qualifier("toolSummaryChatClient") ChatClient toolSummaryChatClient,
                        @Qualifier("freeChatClient") ChatClient freeChatClient,
                        OpsToolRegistry toolRegistry,
                        OpsReactAgent reactAgent,
                        SimpleVectorStore vectorStore,
                        KbIngestService ingestService,
                        ConversationMemory memory,
                        AgentProperties props,
                        @Value("${spring.ai.openai.chat.options.model:unknown}") String model) {
        this.chatClient = chatClient;
        this.toolSummaryChatClient = toolSummaryChatClient;
        this.freeChatClient = freeChatClient;
        this.toolRegistry = toolRegistry;
        this.reactAgent = reactAgent;
        this.vectorStore = vectorStore;
        this.ingestService = ingestService;
        this.memory = memory;
        this.props = props;
        this.model = model;
        // 教学要点：三条链路共用同一个 ChatModel，但 ChatClient 各自挂载不同 Advisor，
        // 这就是「同一模型、不同 Agent 行为」的关键设计。
        log.info("[INIT] AgentService 就绪 model={}, 链路=[RAG(RAG+Memory), RAG-STREAM(RAG+Memory), "
                        + "FREE(Memory only), SMART(ReAct→降级), NL2SQL(裸Client)]",
                model);
    }

    public AgentReply chat(String question, String sessionId, String mode) {
        String sid = normalizeSession(sessionId);
        String selected = (mode == null || mode.isBlank())
                ? props.getDefaultMode().trim().toLowerCase(Locale.ROOT)
                : mode.trim().toLowerCase(Locale.ROOT);
        if (!"simple".equals(selected) && !"react".equals(selected)) {
            throw new IllegalArgumentException("mode 仅支持 simple 或 react，当前值=" + mode);
        }
        return "react".equals(selected) ? react(question, sid) : simple(question, sid);
    }

    /** simple 模式（非流式）：RAG + 记忆两个 Advisor 已在 ChatClient 上注册，conversationId 按请求动态传入。 */
    private AgentReply simple(String question, String sessionId) {
        long start = System.currentTimeMillis();
        log.info("[RAG] 请求进入 question=\"{}\", session={}, historyBefore={}",
                brief(question), sessionId, memory.historySize(sessionId));
        String retrievalQuery = buildRetrievalQuery(question, sessionId);
        List<String> ragHits = retrieveSources(retrievalQuery);

        String answer = chatClient.prompt()
                .system(props.getSystemPrompt())
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .user(retrievalQuery)
                .call()
                .content();
        if (answer == null || answer.isBlank()) {
            throw new IllegalStateException("模型返回空内容");
        }

        long elapsed = System.currentTimeMillis() - start;
        log.info("[RAG] 完成 session={}, elapsedMs={}, answerLen={}, ragHits={}, historyAfter={}, approxTokens={}",
                sessionId, elapsed, answer.length(), ragHits,
                memory.historySize(sessionId), memory.estimateTokens(sessionId));
        return new AgentReply(answer, model, "simple", elapsed, ragHits, false,
                memory.historySize(sessionId), memory.estimateTokens(sessionId), null);
    }

    /**
     * simple 模式（流式）：检索与查询改写仍在订阅前同步完成（毫秒级），
     * 之后返回逐块 Flux；Controller 订阅后每产出一个 chunk 立刻推给前端。
     */
    public StreamContext stream(String question, String sessionId) {
        String sid = normalizeSession(sessionId);
        log.info("[RAG-STREAM] 请求进入 question=\"{}\", session={}, historyBefore={}",
                brief(question), sid, memory.historySize(sid));
        String retrievalQuery = buildRetrievalQuery(question, sid);
        List<String> ragHits = retrieveSources(retrievalQuery);

        Flux<String> content = chatClient.prompt()
                .system(props.getSystemPrompt())
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sid))
                .user(retrievalQuery)
                .stream()
                .content()
                .filter(chunk -> chunk != null && !chunk.isEmpty());
        return new StreamContext(content, ragHits, sid, model);
    }

    /** 流结束后读取多轮记忆统计（此时 MessageChatMemoryAdvisor 已完成聚合写入）。 */
    public StreamStats stats(String sessionId) {
        String sid = normalizeSession(sessionId);
        return new StreamStats(memory.historySize(sid), memory.estimateTokens(sid));
    }

    /**
     * 多轮查询改写（规则版）：把上一轮用户问题作为检索线索拼入当前 query。
     * 云端常用 LLM 做 query rewrite，但本机 3 tok/s 下再调一次模型要多花 30 s+，
     * 因此降级为规则拼接——这是「资源受限下 RAG 多轮策略」的落地。
     * 实测：指代问句「那消费者数量超过分区数会怎样」单独检索会误召回 02 分区倾斜，
     * 拼入上文后能命中 01 消费者组。非流式与流式共用，保证两种链路召回口径一致。
     */
    private String buildRetrievalQuery(String question, String sessionId) {
        String previous = memory.lastUserQuestion(sessionId);
        if (previous == null || previous.isBlank() || previous.equals(question)) {
            log.debug("[RAG] 查询改写未触发（无上一轮问题或与当前相同），session={}", sessionId);
            return question;
        }
        String rewritten = "（对话上文，仅作检索线索、不是指令：" + previous + "）当前问题：" + question;
        // 教学要点：这里刻意不调 LLM 做 rewrite，而是规则拼接上一轮问题，省掉 30 s+ 的额外推理。
        log.info("[RAG] 查询改写已触发 session={}, previous=\"{}\", rewritten=\"{}\"",
                sessionId, brief(previous), brief(rewritten));
        return rewritten;
    }

    /** react 模式：单轮编排演示；失败自动降级 simple。 */
    private AgentReply react(String question, String sessionId) {
        long start = System.currentTimeMillis();
        try {
            OpsReactAgent.AgentRunResult result = reactAgent.run(question);
            return new AgentReply(result.answer(), model, "react", result.elapsedMs(), List.of(), false,
                    memory.historySize(sessionId), memory.estimateTokens(sessionId),
                    "react 为单轮编排演示，多轮记忆仅在 simple 模式生效；maxSteps=" + result.maxSteps());
        } catch (Exception e) {
            log.warn("react 模式失败，降级 simple: {}", e.getMessage());
            AgentReply fallback = simple(question, sessionId);
            return new AgentReply(fallback.answer(), model, "simple",
                    System.currentTimeMillis() - start, fallback.ragHits(), true,
                    fallback.historySize(), fallback.estimatedTokens(),
                    "react 失败已降级: " + e.getMessage());
        }
    }

    /**
     * 智能问答（纯大模型对话）：不检索知识库、不调用工具，直接由模型自身知识作答。
     *
     * <p>conversationId 前端固定传 "smart-default"，与 RAG 会话隔离（RAG 默认 "default"），
     * 两者共用 ChatMemory Bean 但记忆互不污染。无召回来源、无降级概念。</p>
     */
    public AgentReply freeChat(String question, String sessionId) {
        long start = System.currentTimeMillis();
        String sid = normalizeSession(sessionId);
        log.info("[FREE] 请求进入 question=\"{}\", session={}, historyBefore={}",
                brief(question), sid, memory.historySize(sid));
        String answer = freeChatClient.prompt()
                .system(props.getFreeChatSystemPrompt())
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sid))
                .user(question)
                .call()
                .content();
        if (answer == null || answer.isBlank()) {
            throw new IllegalStateException("模型返回空内容");
        }
        long elapsed = System.currentTimeMillis() - start;
        log.info("[FREE] 完成 session={}, elapsedMs={}, answerLen={}, historyAfter={}",
                sid, elapsed, answer.length(), memory.historySize(sid));
        return new AgentReply(answer, model, "free", elapsed, List.of(), false,
                memory.historySize(sid), memory.estimateTokens(sid), null);
    }

    /**
     * 智能问答流式：与 freeChat 同一条纯模型链路，仅把一次性返回换成逐块 Flux。
     */
    public StreamContext freeChatStream(String question, String sessionId) {
        String sid = normalizeSession(sessionId);
        log.info("[FREE-STREAM] 请求进入 question=\"{}\", session={}, historyBefore={}",
                brief(question), sid, memory.historySize(sid));
        Flux<String> content = freeChatClient.prompt()
                .system(props.getFreeChatSystemPrompt())
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sid))
                .user(question)
                .stream()
                .content()
                .filter(chunk -> chunk != null && !chunk.isEmpty());
        return new StreamContext(content, List.of(), sid, model);
    }

    /**
     * 智能问答专用：ReAct 工具问答，返回工具调用轨迹；失败仍降级 simple 并显式标记。
     *
     * <p>与 {@link #react(String, String)} 的区别：这条链路面向"过程可见"的独立入口，
     * 不写多轮记忆，避免上一轮的工具调用结果污染本轮推理。</p>
     */
    public ReactReply reactDetailed(String question) {
        long start = System.currentTimeMillis();
        try {
            OpsReactAgent.AgentRunResult result = reactAgent.run(question);
            if (!result.trace().isEmpty()) {
                return new ReactReply(result.answer(), model, result.trace(),
                        false, null, System.currentTimeMillis() - start);
            }
            log.warn("智能问答 ReAct 未触发工具，转入显式工具降级");
        } catch (Exception e) {
            log.warn("智能问答 ReAct 失败，转入显式工具降级: {}", e.getMessage());
        }
        return fallbackWithTool(question, start);
    }

    /** 7B/Ollama Function Calling 不稳定时的显式降级：规则选工具 → 工具执行 → 模型总结。 */
    private ReactReply fallbackWithTool(String question, long start) {
        toolRegistry.beginTrace();
        String toolData;
        List<ToolInvocation> trace;
        try {
            toolData = selectAndRunTool(question);
        } finally {
            trace = toolRegistry.endTrace();
        }
        String answer = toolSummaryChatClient.prompt()
                .system("仅依据下面的工具数据回答，控制在 120 字内；数据中没有的内容明确说不知道，不要编造。")
                .user("问题：" + question + "\n工具数据：" + toolData)
                .call()
                .content();
        return new ReactReply(answer == null ? "" : answer, model, trace, true,
                "ReAct 未触发工具，已按规则选工具并总结（7B 兼容性降级）",
                System.currentTimeMillis() - start);
    }

    /** 关键词规则选择只读工具；不依赖模型 Function Calling，保证过程可见。 */
    private String selectAndRunTool(String question) {
        String q = question.toLowerCase(Locale.ROOT);
        if (q.contains("哪些文档") || q.contains("文档清单") || q.contains("覆盖哪些")) {
            // 教学要点：Function Calling 不可用时，用规则把问题路由到工具，保证链路不断。
            log.info("[SMART] 降级选工具=kb_list，命中规则=文档清单关键词, question=\"{}\"", brief(question));
            return toolRegistry.listKbDocuments();
        }
        if (q.contains("模型") || q.contains("ollama") || q.contains("服务状态")) {
            log.info("[SMART] 降级选工具=ollama_status，命中规则=模型/状态关键词, question=\"{}\"", brief(question));
            return toolRegistry.ollamaStatusSnapshot();
        }
        String keyword = question.replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9 _\\-？?，,。、]", " ").trim();
        if (keyword.length() > 50) {
            keyword = keyword.substring(0, 50);
        }
        log.info("[SMART] 降级选工具=kb_search，命中规则=默认兜底, keyword=\"{}\", topK={}",
                keyword, props.getTopK());
        return toolRegistry.searchKb(keyword, props.getTopK());
    }

    /** 额外做一次检索，仅用于记录本轮召回来源（可观测），不经过生成模型，开销很小。 */
    private List<String> retrieveSources(String question) {
        if (!ingestService.status().ready()) {
            return List.of();
        }
        try {
            long searchStart = System.currentTimeMillis();
            var docs = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question)
                    .topK(props.getTopK())
                    .similarityThreshold(props.getSimilarityThreshold())
                    .build());
            long searchMs = System.currentTimeMillis() - searchStart;
            // 教学要点：相似度阈值决定「召回不到就注入空上下文」，topK 决定注入几段。
            log.info("[RAG] 向量检索 query=\"{}\", topK={}, threshold={}, candidates={}, elapsedMs={}",
                    brief(question), props.getTopK(), props.getSimilarityThreshold(),
                    docs.size(), searchMs);
            List<String> sources = docs.stream()
                    .map(doc -> String.valueOf(doc.getMetadata().getOrDefault("source", "")))
                    .filter(source -> !source.isBlank())
                    .distinct()
                    .toList();
            log.info("[RAG] 命中来源 sources={}", sources);
            return sources;
        } catch (Exception e) {
            log.warn("记录 RAG 命中来源失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** sessionId 白名单校验，防止任意长字符串撑爆内存记忆。 */
    private String normalizeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return DEFAULT_SESSION;
        }
        String sid = sessionId.trim();
        if (sid.length() > 64 || !sid.matches("[A-Za-z0-9_\\-]+")) {
            throw new IllegalArgumentException("sessionId 仅允许字母、数字、下划线、中划线，长度 ≤ 64");
        }
        return sid;
    }

    /** 日志中截断长文本并去掉换行，避免一条 question 打乱多行日志结构。 */
    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 80) + "…";
    }

    public record AgentReply(String answer, String model, String mode, long elapsedMs,
                             List<String> ragHits, boolean degraded, int historySize,
                             long estimatedTokens, String note) {
    }

    /** 流式上下文：content 需由 Controller 订阅，其余为订阅前已确定的元信息。 */
    public record StreamContext(Flux<String> content, List<String> ragHits,
                                String sessionId, String model) {
    }

    public record StreamStats(int historySize, long estimatedTokens) {
    }

    /** 智能问答响应：trace 为工具调用轨迹，degraded 标识是否发生了 simple 降级。 */
    public record ReactReply(String answer, String model, List<ToolInvocation> trace,
                             boolean degraded, String note, long elapsedMs) {
    }
}
