package com.example.opsagent.web;

import com.example.opsagent.rag.KbIngestService;
import com.example.opsagent.service.AgentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 阶段 0-4 统一对话入口。
 *
 * <p>接口只用 POST，问题文本不进入 URL 与访问日志。
 * 请求可指定 mode=simple|react 与 sessionId（多轮记忆键）。</p>
 *
 * <p><b>两条链路</b>：
 * - {@code POST /api/agent/stream}：simple 模式专用，SSE 逐 token 输出（meta → delta* → done/error）；
 * - {@code POST /api/agent/chat}：一次性返回完整 JSON，react 模式与命令行/回归测试走这条。</p>
 *
 * <p>SSE 的 data 统一是 JSON 字符串，且把非 ASCII 字符转成「反斜杠 u + 四位十六进制」的
 * Unicode 转义，使 wire 上纯 ASCII —— 规避 Servlet 容器 StringHttpMessageConverter
 * 默认 ISO-8859-1 导致的中文乱码（PowerShell 5.1 那次中文乱码是同类问题）。
 * 前端 JSON.parse 会自动还原中文。</p>
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    /** 冷启动读外接盘约 115 s + 生成约 90 s，SSE 超时给足 5 分钟。 */
    private static final long SSE_TIMEOUT_MS = 300_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentService agentService;
    private final KbIngestService ingestService;

    public AgentController(AgentService agentService, KbIngestService ingestService) {
        this.agentService = agentService;
        this.ingestService = ingestService;
    }

    @PostMapping("/chat")
    public ResponseEntity<Object> chat(@Valid @RequestBody ChatRequest request) {
        long start = System.currentTimeMillis();
        try {
            if (!ingestService.status().ready()) {
                return ResponseEntity.status(503).body(ErrorResponse.of(
                        "知识库尚未就绪，请先调用 POST /api/kb/reingest 或检查 Ollama 18134", start));
            }
            AgentService.AgentReply reply = agentService.chat(
                    request.question(), request.sessionId(), request.mode());
            return ResponseEntity.ok(reply);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage(), start));
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.error("调用本地模型失败 question={}, elapsedMs={}", request.question(), elapsed, e);
            return ResponseEntity.status(502).body(ErrorResponse.of(
                    "本地模型服务不可用，请检查 Ollama 18134 端口与模型驻留状态", start));
        }
    }

    /**
     * 智能问答：ReAct 工具编排专用入口。
     *
     * <p>与 {@code /chat?mode=react} 的区别：本接口额外返回工具调用轨迹与降级标记，
     * 供前端展示"过程可见"的 Agent 执行过程；失败时后端已降级 simple 并标记 degraded。</p>
     */
    @PostMapping("/react")
    public ResponseEntity<Object> react(@Valid @RequestBody ChatRequest request) {
        long start = System.currentTimeMillis();
        try {
            return ResponseEntity.ok(agentService.reactDetailed(request.question()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(
                    ErrorResponse.of(String.valueOf(e.getMessage()), start));
        } catch (Exception e) {
            log.error("智能问答失败 question={}, elapsedMs={}",
                    request.question(), System.currentTimeMillis() - start, e);
            return ResponseEntity.status(502).body(
                    ErrorResponse.of("智能问答失败，请检查 Ollama 18134", start));
        }
    }

    /**
     * 智能问答：纯大模型多轮对话，不检索知识库、不调用工具。
     * 一次性返回 JSON，供不支持流式的场景与回归测试使用。
     */
    @PostMapping("/free-chat")
    public ResponseEntity<Object> freeChat(@Valid @RequestBody ChatRequest request) {
        long start = System.currentTimeMillis();
        try {
            return ResponseEntity.ok(agentService.freeChat(request.question(), request.sessionId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage(), start));
        } catch (Exception e) {
            log.error("智能问答失败 question={}, elapsedMs={}",
                    request.question(), System.currentTimeMillis() - start, e);
            return ResponseEntity.status(502).body(ErrorResponse.of(
                    "智能问答失败，请检查 Ollama 18134 端口与模型驻留状态", start));
        }
    }

    /**
     * 智能问答流式：纯大模型对话，SSE 逐块输出。
     * 事件顺序：meta（模型）→ delta×N（逐块文本）→ done（汇总）或 error。
     * 与 RAG 的 /stream 独立：不检查知识库就绪状态（本链路不依赖知识库）。
     */
    @PostMapping(value = "/free-chat-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter freeChatStream(@Valid @RequestBody ChatRequest request) {
        long start = System.currentTimeMillis();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        try {
            AgentService.StreamContext ctx = agentService.freeChatStream(request.question(), request.sessionId());
            sendEvent(emitter, "meta", Map.of("model", ctx.model(), "mode", "free", "sessionId", ctx.sessionId()));

            StringBuilder answer = new StringBuilder();
            AtomicLong firstTokenMs = new AtomicLong(-1L);
            AtomicInteger chunkCount = new AtomicInteger();
            AtomicReference<Disposable> subscription = new AtomicReference<>();

            Disposable disposable = ctx.content().subscribe(
                    chunk -> {
                        if (firstTokenMs.compareAndSet(-1L, System.currentTimeMillis() - start)) {
                            log.info("freeChat 首字到达 session={}, firstTokenMs={}", ctx.sessionId(), firstTokenMs.get());
                        }
                        chunkCount.incrementAndGet();
                        answer.append(chunk);
                        if (!sendEvent(emitter, "delta", Map.of("text", chunk))) {
                            Disposable d = subscription.get();
                            if (d != null) { d.dispose(); }
                        }
                    },
                    error -> {
                        log.error("freeChat 生成失败 session={}, elapsedMs={}",
                                ctx.sessionId(), System.currentTimeMillis() - start, error);
                        sendEvent(emitter, "error", Map.of("error",
                                "模型生成失败：" + String.valueOf(error.getMessage())));
                        emitter.complete();
                    },
                    () -> {
                        AgentService.StreamStats stats = agentService.stats(ctx.sessionId());
                        Map<String, Object> done = new LinkedHashMap<>();
                        done.put("answer", answer.toString());
                        done.put("model", ctx.model());
                        done.put("mode", "free");
                        done.put("degraded", false);
                        done.put("elapsedMs", System.currentTimeMillis() - start);
                        done.put("firstTokenMs", Math.max(0L, firstTokenMs.get()));
                        done.put("chunkCount", chunkCount.get());
                        done.put("historySize", stats.historySize());
                        done.put("estimatedTokens", stats.estimatedTokens());
                        sendEvent(emitter, "done", done);
                        emitter.complete();
                        log.info("freeChat 完成 session={}, elapsedMs={}, chunks={}, answerLen={}",
                                ctx.sessionId(), done.get("elapsedMs"), chunkCount.get(), answer.length());
                    });
            subscription.set(disposable);
            emitter.onCompletion(disposable::dispose);
            emitter.onTimeout(() -> {
                log.warn("freeChat SSE 超时，取消订阅 session={}", ctx.sessionId());
                disposable.dispose();
                emitter.complete();
            });
        } catch (IllegalArgumentException e) {
            sendEvent(emitter, "error", Map.of("error", e.getMessage()));
            emitter.complete();
        } catch (Exception e) {
            log.error("freeChat SSE 初始化失败 question={}", request.question(), e);
            sendEvent(emitter, "error", Map.of("error", "流式初始化失败：" + String.valueOf(e.getMessage())));
            emitter.complete();
        }
        return emitter;
    }

    /**
     * 流式问答：真正解决「3 tok/s 下等 25 s 才看到第一个字」的体验问题。
     * 事件顺序：meta（模型/召回来源）→ delta×N（逐块文本）→ done（汇总）或 error。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@Valid @RequestBody ChatRequest request) {
        long start = System.currentTimeMillis();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);

        if (!ingestService.status().ready()) {
            sendEvent(emitter, "error", Map.of("error",
                    "知识库尚未就绪，请先调用 POST /api/kb/reingest 或检查 Ollama 18134"));
            emitter.complete();
            return emitter;
        }
        if (request.mode() != null && !request.mode().isBlank()
                && !"simple".equalsIgnoreCase(request.mode().trim())) {
            sendEvent(emitter, "error", Map.of("error",
                    "流式端点仅支持 mode=simple；react 编排请用 /api/agent/chat"));
            emitter.complete();
            return emitter;
        }

        try {
            AgentService.StreamContext ctx = agentService.stream(request.question(), request.sessionId());
            sendEvent(emitter, "meta", Map.of(
                    "model", ctx.model(), "mode", "stream",
                    "ragHits", ctx.ragHits(), "sessionId", ctx.sessionId()));

            StringBuilder answer = new StringBuilder();
            AtomicLong firstTokenMs = new AtomicLong(-1L);
            AtomicInteger chunkCount = new AtomicInteger();
            AtomicReference<Disposable> subscription = new AtomicReference<>();

            Disposable disposable = ctx.content().subscribe(
                    chunk -> {
                        if (firstTokenMs.compareAndSet(-1L, System.currentTimeMillis() - start)) {
                            log.info("SSE 首字到达 session={}, firstTokenMs={}", ctx.sessionId(), firstTokenMs.get());
                        }
                        chunkCount.incrementAndGet();
                        answer.append(chunk);
                        if (!sendEvent(emitter, "delta", Map.of("text", chunk))) {
                            // 前端点了「中止」或连接断开：立即取消上游订阅，别让 CPU 空转生成
                            log.info("SSE 连接已关闭，取消上游生成 session={}", ctx.sessionId());
                            Disposable d = subscription.get();
                            if (d != null) { d.dispose(); }
                        }
                    },
                    error -> {
                        log.error("SSE 生成失败 session={}, elapsedMs={}",
                                ctx.sessionId(), System.currentTimeMillis() - start, error);
                        sendEvent(emitter, "error", Map.of("error",
                                "模型生成失败：" + String.valueOf(error.getMessage())));
                        emitter.complete();
                    },
                    () -> {
                        AgentService.StreamStats stats = agentService.stats(ctx.sessionId());
                        Map<String, Object> done = new LinkedHashMap<>();
                        done.put("answer", answer.toString());
                        done.put("model", ctx.model());
                        done.put("mode", "stream");
                        done.put("ragHits", ctx.ragHits());
                        done.put("degraded", false);
                        done.put("elapsedMs", System.currentTimeMillis() - start);
                        done.put("firstTokenMs", Math.max(0L, firstTokenMs.get()));
                        done.put("chunkCount", chunkCount.get());
                        done.put("historySize", stats.historySize());
                        done.put("estimatedTokens", stats.estimatedTokens());
                        sendEvent(emitter, "done", done);
                        emitter.complete();
                        log.info("SSE 完成 session={}, elapsedMs={}, firstTokenMs={}, chunks={}, answerLen={}",
                                ctx.sessionId(), done.get("elapsedMs"), done.get("firstTokenMs"),
                                chunkCount.get(), answer.length());
                    });
            subscription.set(disposable);
            emitter.onCompletion(disposable::dispose);
            emitter.onTimeout(() -> {
                log.warn("SSE 超时，取消订阅 session={}", ctx.sessionId());
                disposable.dispose();
                emitter.complete();
            });
        } catch (IllegalArgumentException e) {
            sendEvent(emitter, "error", Map.of("error", e.getMessage()));
            emitter.complete();
        } catch (Exception e) {
            log.error("SSE 初始化失败 question={}", request.question(), e);
            sendEvent(emitter, "error", Map.of("error", "流式初始化失败：" + String.valueOf(e.getMessage())));
            emitter.complete();
        }
        return emitter;
    }

    /** 写单个 SSE 事件；非 ASCII 转 Unicode 转义保证 wire 纯 ASCII。返回 false 表示连接已断。 */
    private boolean sendEvent(SseEmitter emitter, String name, Object payload) {
        try {
            String json = MAPPER.writeValueAsString(payload);
            StringBuilder ascii = new StringBuilder(json.length() + 32);
            for (int i = 0; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c > 127) {
                    ascii.append('\\').append('u').append(String.format("%04x", (int) c));
                } else {
                    ascii.append(c);
                }
            }
            emitter.send(SseEmitter.event().name(name).data(ascii.toString()));
            return true;
        } catch (IOException e) {
            log.warn("SSE 事件写入失败（连接可能已关闭）event={}, 原因={}", name, e.getMessage());
            return false;
        } catch (Exception e) {
            log.warn("SSE 事件序列化失败 event={}, 原因={}", name, e.getMessage());
            return false;
        }
    }

    public record ChatRequest(@NotBlank String question, String sessionId, String mode) {
    }

    public record ErrorResponse(String error, long elapsedMs) {
        public static ErrorResponse of(String error, long start) {
            return new ErrorResponse(error, System.currentTimeMillis() - start);
        }
    }
}
