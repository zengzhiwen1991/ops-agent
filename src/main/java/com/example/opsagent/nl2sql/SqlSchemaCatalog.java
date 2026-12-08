package com.example.opsagent.nl2sql;

import java.util.Set;

/**
 * 智能问数表结构目录。
 *
 * <p>把允许访问的表结构集中在此，有两个用途：
 * 1) 拼进 System Prompt，让 7B 知道有哪些表和字段可查；
 * 2) 作为 SQL 白名单，生成结果里出现目录外的表直接拒绝执行。</p>
 *
 * <p>不运行时读 INFORMATION_SCHEMA：一是减少一次数据库连接往返，
 * 二是避免把库里其他敏感表的结构喂给模型。新增表时同步改这里即可。</p>
 */
public final class SqlSchemaCatalog {

    /** 只允许查询这 6 张表，与 sql/ops_agent_nl2sql_init.sql 保持一致。 */
    public static final Set<String> ALLOWED_TABLES = Set.of(
            "ops_kafka_topic_metric",
            "ops_disk_usage",
            "ops_service_health",
            "ops_alert_event",
            "ops_db_instance",
            "ops_nl2sql_query_log"
    );

    /** 注入模型的表结构说明；刻意精简到必要字段，控制 7B 的 prompt 长度与生成时间。 */
    public static final String PROMPT_SCHEMA = """
            数据库：MySQL，仅允许 SELECT 查询，禁止任何写操作。
            库表结构如下（字段名必须原样使用，不要臆造字段）：

            1. ops_kafka_topic_metric(topic_name 字符串, partition_count 整数, consumer_group 字符串,
               lag_messages 整数, log_end_offset 整数, committed_offset 整数, collected_at 时间)
               —— Kafka Topic 消费堆积指标。问「哪个 Topic 堆积最高」查此表。

            2. ops_disk_usage(node_name 字符串, mount_point 字符串, total_gb 小数,
               used_gb 小数, used_percent 小数, collected_at 时间)
               —— 节点磁盘使用率。问「磁盘最满的节点」查此表。

            3. ops_service_health(service_name 字符串, instance 字符串, status 字符串,
               cpu_percent 小数, mem_percent 小数, qps 小数, p99_ms 整数, collected_at 时间)
               —— 服务健康指标。问「QPS 最高」「P99 超时」查此表。

            4. ops_alert_event(alert_id 字符串, service_name 字符串, severity 字符串,
               alert_message 字符串, status 字符串, created_at 时间, resolved_at 时间)
               —— 告警事件。status 取值 FIRING/RESOLVED，severity 取值 CRITICAL/WARNING/INFO。

            5. ops_db_instance(instance_name 字符串, host 字符串, port 整数, db_type 字符串,
               connections_used 整数, connections_max 整数, collected_at 时间)
               —— 数据库实例连接数。

            6. ops_nl2sql_query_log(question, generated_sql, row_count, exec_ms, success, created_at)
               —— 问数审计日志，一般不要查。

            输出要求：
            - 只输出一条 MySQL SELECT 语句，不要解释、不要 Markdown 代码块、不要注释、不要分号。
            - 只能使用上面列出的表和字段；聚合时用 AS 起中文或英文别名均可。
            - 遇到「最高/最多/最低/最少/Top N」等排名问题，必须对对应指标 ORDER BY ... DESC/ASC 并写 LIMIT N；
              不要只按 collected_at 过滤后返回全部行。排名问题优先直接对全表排序，不必先过滤最新时间。
            - 只有问题明确说「最新/当前」时才按 collected_at 取最大时间对应的记录，不要跨时间累加。
            - 系统会自动追加 LIMIT 200，你不需要自己写 LIMIT。
            """;

    private SqlSchemaCatalog() {
    }
}
