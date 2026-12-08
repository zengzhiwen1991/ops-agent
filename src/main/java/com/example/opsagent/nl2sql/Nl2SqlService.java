package com.example.opsagent.nl2sql;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智能问数核心链路：自然语言 → SQL → 白名单校验 → 只读执行 → 审计落库。
 *
 * <p>安全边界（生产可用性的前提）：
 * - 只接受 SELECT 开头，拒绝多语句、注释与一切写关键字；
 * - FROM/JOIN 引用的表必须在 {@link SqlSchemaCatalog#ALLOWED_TABLES} 白名单内；
 * - 执行时强制包一层 {@code SELECT * FROM (...) LIMIT 200}，模型自己写 LIMIT 9999 也无效；
 * - JDBC queryTimeout=5s，防止慢查询拖垮 Tomcat 线程；
 * - 连接账号应为只读账号；本脚本给的 root 仅适合本机演示。</p>
 */
@Service
public class Nl2SqlService {

    private static final Logger log = LoggerFactory.getLogger(Nl2SqlService.class);
    private static final int MAX_ROWS = 200;
    private static final int QUERY_TIMEOUT_SECONDS = 5;

    private static final Pattern TABLE_REF = Pattern.compile(
            "\\b(?:from|join)\\s+`?([A-Za-z_][A-Za-z0-9_]*)`?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FORBIDDEN = Pattern.compile(
            "\\b(insert|update|delete|drop|alter|create|truncate|grant|revoke|call|set|use|into|"
                    + "outfile|dumpfile|load_file|sleep|benchmark|information_schema|mysql|sys)\\b",
            Pattern.CASE_INSENSITIVE);

    private final ChatClient chatClient;
    private final JdbcTemplate jdbcTemplate;

    public Nl2SqlService(@Qualifier("nl2sqlChatClient") ChatClient chatClient,
                         JdbcTemplate jdbcTemplate) {
        this.chatClient = chatClient;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 单轮问数：不接多轮上下文，避免上一轮 SQL 漂移；每轮都独立生成。 */
    public QueryResult query(String question) {
        long start = System.currentTimeMillis();
        String displaySql = null;
        try {
            // 教学要点：拆三段耗时（LLM 生成 / 安全校验 / JDBC 执行），
            // 让学习者看清本机瓶颈在生成模型而不是数据库。
            log.info("[NL2SQL] 请求进入 question=\"{}\"", brief(question));
            long genStart = System.currentTimeMillis();
            displaySql = generateSql(question);
            long genMs = System.currentTimeMillis() - genStart;

            long validateStart = System.currentTimeMillis();
            String wrappedSql = validateAndWrap(displaySql);
            long validateMs = System.currentTimeMillis() - validateStart;

            long execStart = System.currentTimeMillis();
            List<Map<String, Object>> rows = execute(wrappedSql);
            long execMs = System.currentTimeMillis() - execStart;

            List<String> columns = rows.isEmpty()
                    ? List.of() : new ArrayList<>(rows.get(0).keySet());
            long elapsed = System.currentTimeMillis() - start;
            log.info("[NL2SQL] 完成 rows={}, elapsedMs={} (生成={}, 校验={}, 执行={}), sql=\"{}\"",
                    rows.size(), elapsed, genMs, validateMs, execMs, displaySql);
            audit(question, displaySql, rows.size(), elapsed, true, null);
            return new QueryResult(question, displaySql, columns, rows, rows.size(), elapsed);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn("[NL2SQL] 失败 question=\"{}\", elapsedMs={}, reason={}",
                    brief(question), elapsed, e.getMessage());
            audit(question, displaySql, 0, elapsed, false, e.getMessage());
            throw e;
        }
    }

    /** 调本地模型生成 SQL；System Prompt 只有表结构，绝不拼 RAG 文档。 */
    private String generateSql(String question) {
        String raw = chatClient.prompt()
                .system(SqlSchemaCatalog.PROMPT_SCHEMA)
                .user("问题：" + question + "\n只输出 SQL：")
                .call()
                .content();
        // 教学要点：7B 常输出 ```sql 代码块或注释，clean() 是执行前的必备一步。
        log.debug("[NL2SQL] 模型原始输出 raw=\"{}\"", brief(raw, 300));
        String sql = clean(raw);
        if (sql.isBlank()) {
            throw new IllegalStateException("模型未返回 SQL，请稍后重试或检查 Ollama 18134");
        }
        log.info("[NL2SQL] 生成 SQL=\"{}\"", sql);
        return sql;
    }

    /** 去掉 Markdown 代码块、注释与结尾分号，避免模型"礼貌性"输出干扰执行。 */
    private String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl >= 0) {
                s = s.substring(nl + 1);
            }
            s = s.replaceAll("(?s)```.*$", "").trim();
        }
        s = s.replaceAll("(?s)^/\\*.*?\\*/", "").trim();
        s = s.replaceAll("(?m)^--.*$", "").trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    /** 白名单校验 + 强制行数上限包装；任何不合规直接拒绝，不尝试"修复"模型输出。 */
    private String validateAndWrap(String sql) {
        if (sql.length() > 2000) {
            log.warn("[NL2SQL] 校验拒绝：SQL 过长 length={}", sql.length());
            throw new IllegalArgumentException("生成的 SQL 过长，已拒绝执行");
        }
        String lower = sql.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("select")) {
            log.warn("[NL2SQL] 校验拒绝：非 SELECT 开头 sql=\"{}\"", brief(sql, 300));
            throw new IllegalArgumentException("只允许 SELECT 查询，模型输出：" + sql);
        }
        if (sql.contains(";") || sql.contains("--") || sql.contains("/*")) {
            log.warn("[NL2SQL] 校验拒绝：含多语句或注释 sql=\"{}\"", brief(sql, 300));
            throw new IllegalArgumentException("SQL 含多语句或注释，已拒绝执行");
        }
        Matcher forbidden = FORBIDDEN.matcher(lower);
        if (forbidden.find()) {
            log.warn("[NL2SQL] 校验拒绝：禁止关键字={}, sql=\"{}\"", forbidden.group(), brief(sql, 300));
            throw new IllegalArgumentException("SQL 含禁止关键字：" + forbidden.group());
        }
        Matcher tables = TABLE_REF.matcher(lower);
        while (tables.find()) {
            String table = tables.group(1).toLowerCase(Locale.ROOT);
            if (!SqlSchemaCatalog.ALLOWED_TABLES.contains(table)) {
                log.warn("[NL2SQL] 校验拒绝：表不在白名单 table={}, sql=\"{}\"", table, brief(sql, 300));
                throw new IllegalArgumentException("SQL 引用了不允许的表：" + table);
            }
        }
        // 教学要点：外层再包 LIMIT，模型写多大 LIMIT 都无效，行数上限由服务端强制。
        log.info("[NL2SQL] 校验通过：SELECT 白名单、无多语句/注释、无禁用关键字、表白名单，强制 LIMIT {}", MAX_ROWS);
        return "SELECT * FROM (" + sql + ") AS nl2sql_result LIMIT " + MAX_ROWS;
    }

    /** 只读执行：queryTimeout 与行数双重限制；列标签直接用 SQL 的 AS 别名。 */
    private List<Map<String, Object>> execute(String wrappedSql) {
        return jdbcTemplate.query(con -> {
            PreparedStatement ps = con.prepareStatement(wrappedSql,
                    java.sql.ResultSet.TYPE_FORWARD_ONLY,
                    java.sql.ResultSet.CONCUR_READ_ONLY);
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            return ps;
        }, rs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            while (rs.next() && out.size() < MAX_ROWS) {
                Map<String, Object> row = new LinkedHashMap<>(n);
                for (int i = 1; i <= n; i++) {
                    row.put(md.getColumnLabel(i), rs.getObject(i));
                }
                out.add(row);
            }
            return out;
        });
    }

    /** 审计写入失败不能影响主流程，仅告警，符合"可观测但不阻断"原则。 */
    private void audit(String question, String sql, int rowCount, long execMs,
                       boolean success, String error) {
        try {
            String safeError = error == null ? null : error.substring(0, Math.min(error.length(), 500));
            jdbcTemplate.update(
                    "INSERT INTO ops_nl2sql_query_log "
                            + "(question, generated_sql, row_count, exec_ms, success, error_message, created_at) "
                            + "VALUES (?,?,?,?,?,?,?)",
                    question, sql == null ? "" : sql, rowCount,
                    (int) Math.min(execMs, Integer.MAX_VALUE), success ? 1 : 0,
                    safeError, LocalDateTime.now());
        } catch (Exception e) {
            log.warn("智能问数审计日志写入失败: {}", e.getMessage());
        }
    }

    /** 日志中截断长文本并去掉换行，默认上限 80 字。 */
    private static String brief(String text) {
        return brief(text, 80);
    }

    /** 日志中截断长文本并去掉换行，避免 SQL 多行破坏日志结构。 */
    private static String brief(String text, int max) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }

    /** 返回给前端的结果：sql 是清洗后、未包 LIMIT 的原始语句，便于用户核对。 */
    public record QueryResult(String question, String sql, List<String> columns,
                              List<Map<String, Object>> rows,
                              int rowCount, long elapsedMs) {
    }
}
