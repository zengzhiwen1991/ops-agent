package com.example.opsagent.web;

import com.example.opsagent.nl2sql.Nl2SqlService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 智能问数入口。
 *
 * <p>只用 POST，问题文本不进 URL 与访问日志；与 {@code /api/agent/*} 完全独立，
 * 不经过 RAG Advisor，不需要知识库 ready 状态。</p>
 */
@RestController
@RequestMapping("/api/nl2sql")
public class Nl2SqlController {

    private static final Logger log = LoggerFactory.getLogger(Nl2SqlController.class);

    private final Nl2SqlService service;

    public Nl2SqlController(Nl2SqlService service) {
        this.service = service;
    }

    /** 自然语言提问，返回生成的 SQL、列名、数据行与耗时。 */
    @PostMapping("/query")
    public ResponseEntity<Object> query(@Valid @RequestBody QueryRequest request) {
        long start = System.currentTimeMillis();
        try {
            return ResponseEntity.ok(service.query(request.question()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            log.error("智能问数失败 question={}, elapsedMs={}",
                    request.question(), System.currentTimeMillis() - start, e);
            return ResponseEntity.status(502).body(
                    Map.of("error", "问数失败：" + String.valueOf(e.getMessage())));
        }
    }

    public record QueryRequest(@NotBlank String question) {
    }
}
