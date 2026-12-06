package com.example.opsagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** recall@10 评估逻辑测试；mock 向量库，验证命中判定与比例计算，不依赖真实 Embedding。 */
class RecallEvaluatorTest {

    private static final List<String> ALL_SOURCES = List.of(
            "01-kafka-consumer-group.md",
            "02-kafka-partition-skew.md",
            "03-kafka-three-node-upgrade.md",
            "04-merge-into-and-disk.md",
            "05-pgvector-capacity.md",
            "06-vector-db-selection.md",
            "07-ollama-windows-port.md",
            "08-ollama-cpu-deployment.md",
            "09-tenant-isolation.md");

    private KbIngestService readyIngest() {
        KbIngestService ingest = mock(KbIngestService.class);
        when(ingest.status()).thenReturn(new KbIngestService.KbStatus(true, 9, 24, 10L, null));
        return ingest;
    }

    @Test
    void fullRecallWhenAllSourcesReturned() throws Exception {
        SimpleVectorStore store = mock(SimpleVectorStore.class);
        List<Document> docs = ALL_SOURCES.stream()
                .map(source -> new Document("内容", Map.of("source", source)))
                .toList();
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(docs);

        RecallEvaluator.EvalResult result =
                new RecallEvaluator(store, readyIngest(), new ObjectMapper()).evaluate();

        assertEquals(20, result.total(), "评测集应为 20 条");
        assertEquals(20, result.hit());
        assertEquals(1.0d, result.recallAt10(), 0.001d);
        assertEquals(20, result.details().size());
        assertTrue(result.details().stream().allMatch(RecallEvaluator.CaseResult::hit));
    }

    @Test
    void zeroRecallWhenNothingRetrieved() throws Exception {
        SimpleVectorStore store = mock(SimpleVectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        RecallEvaluator.EvalResult result =
                new RecallEvaluator(store, readyIngest(), new ObjectMapper()).evaluate();

        assertEquals(0, result.hit());
        assertEquals(0.0d, result.recallAt10(), 0.001d);
    }

    @Test
    void partialRecallCountsOnlyMatchingSources() throws Exception {
        SimpleVectorStore store = mock(SimpleVectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("内容", Map.of("source", "01-kafka-consumer-group.md"))));

        RecallEvaluator.EvalResult result =
                new RecallEvaluator(store, readyIngest(), new ObjectMapper()).evaluate();

        assertEquals(3, result.hit(), "01 号文档在评测集中有 3 条问题");
        assertEquals(3.0d / 20.0d, result.recallAt10(), 0.001d);
    }

    @Test
    void rejectsEvaluationWhenKbNotReady() {
        SimpleVectorStore store = mock(SimpleVectorStore.class);
        KbIngestService ingest = mock(KbIngestService.class);
        when(ingest.status()).thenReturn(new KbIngestService.KbStatus(false, 0, 0, -1L, "未构建"));

        RecallEvaluator evaluator = new RecallEvaluator(store, ingest, new ObjectMapper());
        assertThrows(IllegalStateException.class, evaluator::evaluate);
    }
}
