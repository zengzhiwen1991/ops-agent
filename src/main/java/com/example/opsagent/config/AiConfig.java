package com.example.opsagent.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * AI 组件装配：模型接入 / 向量库 / RAG Advisor / 多轮记忆 Advisor。
 *
 * <p>分层要点：ChatModel 与 EmbeddingModel 由 spring-ai-starter-model-openai
 * 依据 application.yml 自动装配，统一指向本机 Ollama 的 OpenAI 兼容端点
 * （/v1/chat/completions 与 /v1/embeddings，均已实测 200）。
 * 业务代码只依赖 ChatClient 与自封装的 AgentService，不感知 Ollama 协议细节，
 * 后续切换 DashScope 或云端模型时无需改动业务代码。</p>
 *
 * <p>注意：Spring AI 1.1.2 已移除 QuestionAnswerAdvisor，
 * RAG 统一走 RetrievalAugmentationAdvisor（模块化 RAG 管线）。</p>
 */
@Configuration
public class AiConfig {

    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    /** 多轮记忆：窗口式，超窗口自动丢弃最旧消息；仓库为内存实现，零额外依赖。 */
    @Bean
    public ChatMemory chatMemory(AgentProperties props) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(props.getMemoryMaxMessages())
                .build();
    }

    /** 向量库：SimpleVectorStore 直接持有 EmbeddingModel，维度由模型响应自动推断（768）。 */
    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) {
        // 不在启动期调用 embeddingModel.dimensions()：该方法会触发一次真实 /v1/embeddings 请求，
        // 使应用启动强依赖 Ollama 在线。维度由首次写入时的响应自动推断（nomic-embed-text 实测 768）。
        log.info("初始化 SimpleVectorStore, embeddingModel={}", embeddingModel.getClass().getSimpleName());
        return SimpleVectorStore.builder(embeddingModel).build();
    }

    /**
     * RAG Advisor：检索 → 上下文增强。
     *
     * <p>allowEmptyContext=true 让无召回时仍走模型并返回「未找到」话术，
     * 而不是直接短路；自定义中文模板避免英文模板干扰 7B 的中文生成。</p>
     */
    @Bean
    public RetrievalAugmentationAdvisor ragAdvisor(SimpleVectorStore vectorStore, AgentProperties props) {
        PromptTemplate contextTemplate = new PromptTemplate("""
                请仅依据下面的上下文回答问题，回答控制在 120 字以内。
                上下文中没有依据时，明确说明「知识库中未找到相关内容」，不要编造命令、端口或配置值。
                ---------------------
                上下文：
                {context}
                ---------------------
                问题：{query}
                回答：
                """);
        PromptTemplate emptyTemplate = new PromptTemplate("""
                知识库中未检索到与问题相关的内容。
                请直接回答「知识库中未找到相关内容」，不要编造。
                问题：{query}
                回答：
                """);

        // 教学要点：Advisor 是 Spring AI 的模块化 RAG 管线——检索器 + 上下文增强器。
        log.info("初始化 RAG Advisor topK={}, similarityThreshold={}, allowEmptyContext=true",
                props.getTopK(), props.getSimilarityThreshold());
        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(vectorStore)
                        .similarityThreshold(props.getSimilarityThreshold())
                        .topK(props.getTopK())
                        .build())
                .queryAugmenter(ContextualQueryAugmenter.builder()
                        .allowEmptyContext(true)
                        .promptTemplate(contextTemplate)
                        .emptyContextPromptTemplate(emptyTemplate)
                        .build())
                .build();
    }

    /** 记忆 Advisor 注册为默认 advisor，conversationId 由每次请求通过 param 动态传入。 */
    @Bean
    public MessageChatMemoryAdvisor memoryAdvisor(ChatMemory chatMemory) {
        return MessageChatMemoryAdvisor.builder(chatMemory).build();
    }

    /**
     * ChatClient 挂两个默认 Advisor：记忆在前、RAG 在后。
     * simple 模式走这里，一次 LLM 调用完成问答；react 模式改用 ReactAgent + 工具，不经过此 Bean 的 Advisor。
     */
    @Bean
    @Primary
    public ChatClient chatClient(ChatModel chatModel,
                                 MessageChatMemoryAdvisor memoryAdvisor,
                                 RetrievalAugmentationAdvisor ragAdvisor) {
        log.info("初始化 ChatClient, ChatModel={}", chatModel.getClass().getSimpleName());
        return ChatClient.builder(chatModel)
                .defaultAdvisors(memoryAdvisor, ragAdvisor)
                .build();
    }

    /**
     * 智能问数专用 ChatClient：不挂任何 Advisor。
     *
     * <p>关键隔离：RAG Advisor 会把 9 篇运维文档拼进 prompt，问数场景只需要表结构，
     * 挂上 RAG 会污染 SQL 生成；Memory Advisor 也会把上一轮问答带进来造成 SQL 漂移。
     * 因此独立建一个裸 ChatClient，通过 @Qualifier 注入，原 RAG 链路完全不受影响。</p>
     */
    @Bean("nl2sqlChatClient")
    public ChatClient nl2sqlChatClient(ChatModel chatModel) {
        log.info("初始化 NL2SQL ChatClient, ChatModel={}", chatModel.getClass().getSimpleName());
        return ChatClient.builder(chatModel).build();
    }

    /** 智能问答降级链路专用：无 Advisor 的裸 ChatClient，只做"工具数据 → 结论"的总结。 */
    @Bean("toolSummaryChatClient")
    public ChatClient toolSummaryChatClient(ChatModel chatModel) {
        return ChatClient.builder(chatModel).build();
    }

    /**
     * 智能问答专用（纯大模型对话）：只挂多轮记忆 Advisor，不挂 RAG、不挂任何工具。
     *
     * <p>与 RAG 链路的隔离：共用同一个 ChatMemory Bean，但靠 conversationId 前缀（smart-）区分，
     * 因此智能问答的多轮记忆不会污染知识库会话。无召回片段、无工具轨迹、无降级概念。</p>
     */
    @Bean("freeChatClient")
    public ChatClient freeChatClient(ChatModel chatModel, MessageChatMemoryAdvisor memoryAdvisor) {
        log.info("初始化 freeChatClient（纯大模型对话，仅记忆 Advisor）");
        return ChatClient.builder(chatModel).defaultAdvisors(memoryAdvisor).build();
    }

    /*@Bean(name = "chatClient2")
    public ChatClient chatClient(OpenAiChatModel model){
        return ChatClient.builder(model).build();
    }*/
}
