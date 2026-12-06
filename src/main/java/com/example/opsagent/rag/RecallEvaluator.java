package com.example.opsagent.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 召回质量评估：用 20 条「问题 → 期望来源文档」的自建评测集计算 recall@10。
 *
 * <p>为什么单独做评测集：Agent 能不能跑是 Demo，召回准不准才是可交付的证据。
 * 评估只调用 Embedding 与向量检索，不经过 7B 生成，因此几秒内可完成，
 * 适合作为每次改动后的回归门禁（面试高频追问「怎么证明 RAG 有效」）。</p>
 *
 * <p>判定口径：topK=10 且不过滤相似度（similarityThresholdAll），
 * 只要命中片段的 metadata.source 等于期望文件即算命中；
 * 用「来源文档」而非「具体片段」做标签，可容忍切分粒度差异。</p>
 */
@Service
public class RecallEvaluator {

    private static final Logger log = LoggerFactory.getLogger(RecallEvaluator.class);
    private static final String CASES_PATH = "classpath:eval/recall-cases.json";
    private static final int TOP_K = 10;

    private final SimpleVectorStore vectorStore;
    private final KbIngestService ingestService;
    private final ObjectMapper objectMapper;
    private final ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

    public RecallEvaluator(SimpleVectorStore vectorStore,
                           KbIngestService ingestService,
                           ObjectMapper objectMapper) {
        this.vectorStore = vectorStore;
        this.ingestService = ingestService;
        this.objectMapper = objectMapper;
    }

    public EvalResult evaluate() throws IOException {
        if (!ingestService.status().ready()) {
            throw new IllegalStateException("知识库尚未就绪，请先调用 POST /api/kb/reingest");
        }
        long start = System.currentTimeMillis();

        Resource resource = resolver.getResource(CASES_PATH);
        List<EvalCase> cases;
        try (InputStream in = resource.getInputStream()) {
            cases = objectMapper.readValue(in, new TypeReference<List<EvalCase>>() {
            });
        }

        int hit = 0;
        List<CaseResult> details = new ArrayList<>(cases.size());
        for (EvalCase evalCase : cases) {
            List<Document> docs = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(evalCase.question())
                    .topK(TOP_K)
                    .similarityThresholdAll()
                    .build());

            List<String> sources = docs.stream()
                    .map(d -> String.valueOf(d.getMetadata().getOrDefault("source", "")))
                    .distinct()
                    .toList();
            boolean found = sources.contains(evalCase.expectedSource());
            if (found) {
                hit++;
            }
            details.add(new CaseResult(evalCase.question(), evalCase.expectedSource(), found, sources));
        }

        double recall = cases.isEmpty() ? 0.0d : (double) hit / cases.size();
        long elapsed = System.currentTimeMillis() - start;
        log.info("recall@{} 评估完成 total={}, hit={}, recall={}, elapsedMs={}",
                TOP_K, cases.size(), hit, String.format("%.3f", recall), elapsed);
        return new EvalResult(cases.size(), hit, recall, elapsed, details);
    }

    /** 评测集中的一条问答对；expectedSource 为 kb/ 下的文件名。 */
    public record EvalCase(String question, String expectedSource) {
    }

    public record CaseResult(String question, String expectedSource,
                             boolean hit, List<String> topSources) {
    }

    public record EvalResult(int total, int hit, double recallAt10,
                             long elapsedMs, List<CaseResult> details) {
    }
}
