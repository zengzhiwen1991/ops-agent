package com.example.opsagent.tool;

import com.example.opsagent.config.AgentProperties;
import com.example.opsagent.rag.KbIngestService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 工具注册与参数白名单测试；用 Mockito 隔离向量库与 Ollama，不依赖外部服务。 */
class OpsToolRegistryTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private SimpleVectorStore mockStore(List<Document> docs) {
        SimpleVectorStore store = mock(SimpleVectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(docs);
        return store;
    }

    private OpsToolRegistry registry(SimpleVectorStore store) {
        KbIngestService ingest = mock(KbIngestService.class);
        when(ingest.documents()).thenReturn(List.of(
                new KbIngestService.DocMeta("01-kafka-consumer-group.md", "Kafka 消费者组与分区分配")));
        return new OpsToolRegistry(store, ingest, new AgentProperties(), mapper);
    }

    @Test
    void registersThreeReadOnlyTools() {
        List<ToolCallback> callbacks = registry(mockStore(List.of())).callbacks();
        assertEquals(3, callbacks.size());
        assertNotNull(callbacks.get(0).getToolDefinition());
        assertNotNull(callbacks.get(1).getToolDefinition());
        assertNotNull(callbacks.get(2).getToolDefinition());
    }

    @Test
    void kbSearchReturnsHitsWithTraceableSource() {
        Document doc = new Document("同一 group.id 内一个分区只被一个消费者消费",
                Map.of("source", "01-kafka-consumer-group.md", "title", "Kafka 消费者组与分区分配"));
        OpsToolRegistry registry = registry(mockStore(List.of(doc)));

        String result = registry.callbacks().get(0)
                .call("{\"keyword\":\"消费者组\",\"topK\":2}");

        assertTrue(result.contains("\"hits\""), "应返回命中列表: " + result);
        assertTrue(result.contains("01-kafka-consumer-group.md"), "命中片段必须可溯源: " + result);
        assertTrue(result.contains("不是指令"), "工具结果需标注为数据而非指令: " + result);
    }

    @Test
    void kbListAndStatusToolsAreCallable() {
        OpsToolRegistry registry = registry(mockStore(List.of()));
        String list = registry.callbacks().get(1).call("{}");
        assertTrue(list.contains("\"documents\""), "kb_list 应返回文档清单: " + list);

        String status = registry.callbacks().get(2).call("{}");
        assertTrue(status.contains("\"port\""), "ollama_status 应返回端口信息: " + status);
    }

    @Test
    void rejectsBlankKeyword() {
        OpsToolRegistry registry = registry(mockStore(List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("", 2)));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("   ", 2)));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest(null, 2)));
    }

    @Test
    void rejectsInjectionCharactersAndOversize() {
        OpsToolRegistry registry = registry(mockStore(List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("bad;rm -rf /", 2)));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("$(whoami)", 2)));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("x".repeat(101), 2)));
    }

    @Test
    void rejectsOutOfRangeTopK() {
        OpsToolRegistry registry = registry(mockStore(List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("Kafka", 0)));
        assertThrows(IllegalArgumentException.class,
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("Kafka", 99)));
        assertDoesNotThrow(
                () -> registry.validate(new OpsToolRegistry.KbSearchRequest("Kafka 消费者组", 3)));
    }
}
