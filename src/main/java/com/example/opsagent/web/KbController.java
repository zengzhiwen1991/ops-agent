package com.example.opsagent.web;

import com.example.opsagent.rag.KbIngestService;
import com.example.opsagent.rag.RecallEvaluator;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 知识库运维接口：状态查询、强制重建、recall@10 评估。 */
@RestController
@RequestMapping("/api/kb")
public class KbController {

    private final KbIngestService ingestService;
    private final RecallEvaluator recallEvaluator;

    public KbController(KbIngestService ingestService, RecallEvaluator recallEvaluator) {
        this.ingestService = ingestService;
        this.recallEvaluator = recallEvaluator;
    }

    /** 查看知识库是否就绪、文档数、切分块数、上次构建耗时。 */
    @GetMapping("/status")
    public KbIngestService.KbStatus status() {
        return ingestService.status();
    }

    /** 强制重建索引（语料更新或换 Embedding 模型后必须执行，且需全量 re-embedding）。 */
    @PostMapping("/reingest")
    public KbIngestService.IngestResult reingest() {
        return ingestService.ingest(true);
    }

    /** 运行 20 条问答评测集，返回 recall@10 与逐条命中明细。 */
    @GetMapping("/evaluate")
    public ResponseEntity<Object> evaluate() {
        try {
            return ResponseEntity.ok(recallEvaluator.evaluate());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(503).body(Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }
}
