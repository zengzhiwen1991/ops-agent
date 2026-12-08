package com.example.opsagent.rag;

import com.example.opsagent.config.AgentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库入库服务：读取 kb/*.md → 切分 → Embedding → SimpleVectorStore → JSON 落盘。
 *
 * <p>设计要点：
 * 1) 逐文档切分并显式回填 metadata（source/title/tenant_id），保证召回片段可溯源；
 * 2) tenant_id 写入 metadata，为后续下推过滤留出接口，避免 RAG 成为跨租户泄露通道；
 * 3) 重建前先 delete 旧 id，保证可重复执行且不产生重复向量；
 * 4) 构建失败不阻断应用启动，仅标记 ready=false，接口返回明确错误——外接盘掉线时尤其重要。</p>
 */
@Service
public class KbIngestService {

    private static final Logger log = LoggerFactory.getLogger(KbIngestService.class);

    private final SimpleVectorStore vectorStore;
    private final AgentProperties props;
    private final ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
    private final Object lock = new Object();

    private volatile boolean ready;
    private volatile int documentCount;
    private volatile int chunkCount;
    private volatile long lastIngestMs = -1;
    private volatile String lastError;
    private final List<String> ingestedIds = new ArrayList<>();
    private final List<DocMeta> documents = new ArrayList<>();

    public KbIngestService(SimpleVectorStore vectorStore, AgentProperties props) {
        this.vectorStore = vectorStore;
        this.props = props;
    }

    /** 应用就绪后同步构建；耗时取决于 Embedding 调用，日志单独计量。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        ingest(false);
    }

    /** force=false 时若已就绪则跳过；force=true 用于 POST /api/kb/reingest 强制重建。 */
    public IngestResult ingest(boolean force) {
        synchronized (lock) {
            long start = System.currentTimeMillis();
            try {
                if (ready && !force) {
                    return new IngestResult(true, true, documentCount, chunkCount, 0L, "知识库已就绪，跳过重建");
                }

                Resource[] resources = resolver.getResources(props.getKbLocation());
                if (resources.length == 0) {
                    throw new IllegalStateException("未找到知识库语料: " + props.getKbLocation());
                }

                if (!ingestedIds.isEmpty()) {
                    vectorStore.delete(new ArrayList<>(ingestedIds));
                    ingestedIds.clear();
                }
                documents.clear();

                TokenTextSplitter splitter = TokenTextSplitter.builder()
                        .withChunkSize(props.getChunkSize())
                        .withMinChunkSizeChars(props.getMinChunkSizeChars())
                        .withMinChunkLengthToEmbed(props.getMinChunkLengthToEmbed())
                        .withMaxNumChunks(props.getMaxNumChunks())
                        .build();

                List<Document> chunks = new ArrayList<>();
                for (Resource resource : resources) {
                    String text;
                    try (InputStream in = resource.getInputStream()) {
                        text = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
                    }
                    String source = resource.getFilename();
                    if (source == null || source.isBlank()) {
                        source = "kb-" + chunks.size() + ".md";
                    }
                    String title = extractTitle(text);
                    documents.add(new DocMeta(source, title));

                    Map<String, Object> base = new HashMap<>();
                    base.put("source", source);
                    base.put("title", title);
                    base.put("tenant_id", props.getTenantId());

                    Document sourceDoc = new Document(text, base);
                    int before = chunks.size();
                    for (Document part : splitter.apply(List.of(sourceDoc))) {
                        Map<String, Object> metadata = new HashMap<>(base);
                        metadata.put("chunk_index", chunks.size());
                        chunks.add(new Document(part.getText(), metadata));
                    }
                    // 教学要点：chunkSize 决定每块 token 数，直接影响 RAG 召回粒度。
                    log.debug("[KB] 文档切分 source={}, title={}, chars={}, chunks={}",
                            source, title, text.length(), chunks.size() - before);
                }

                // 触发批量 Embedding 并写入向量库
                vectorStore.add(chunks);
                for (Document chunk : chunks) {
                    ingestedIds.add(chunk.getId());
                }

                File storeFile = new File(props.getStorePath());
                File parent = storeFile.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                vectorStore.save(storeFile);

                documentCount = resources.length;
                chunkCount = chunks.size();
                lastError = null;
                ready = true;
                lastIngestMs = System.currentTimeMillis() - start;
                log.info("知识库构建完成 docs={}, chunks={}, elapsedMs={}, store={}",
                        documentCount, chunkCount, lastIngestMs, storeFile.getAbsolutePath());
                return new IngestResult(true, false, documentCount, chunkCount, lastIngestMs, "构建完成");
            } catch (Exception e) {
                ready = false;
                lastError = e.getMessage();
                lastIngestMs = System.currentTimeMillis() - start;
                log.error("知识库构建失败 elapsedMs={}，常见原因：Ollama 18134 未就绪或 E 盘掉线", lastIngestMs, e);
                return new IngestResult(false, false, documentCount, chunkCount, lastIngestMs,
                        "构建失败: " + e.getMessage());
            }
        }
    }

    private static String extractTitle(String text) {
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("# ")) {
                return trimmed.substring(2).trim();
            }
        }
        return "(无标题)";
    }

    public KbStatus status() {
        return new KbStatus(ready, documentCount, chunkCount, lastIngestMs, lastError);
    }

    /** 返回已入库文档的来源与标题，供 kb_list 工具只读暴露。 */
    public List<DocMeta> documents() {
        return List.copyOf(documents);
    }

    public record DocMeta(String source, String title) {
    }

    public record IngestResult(boolean success, boolean skipped, int documentCount,
                               int chunkCount, long elapsedMs, String message) {
    }

    public record KbStatus(boolean ready, int documentCount, int chunkCount,
                           long lastIngestMs, String lastError) {
    }
}
