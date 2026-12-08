-- ============================================================
-- OpsAgent 智能问数 · 数据库初始化脚本
-- 目标库   : ops_agent
-- 目标端口 : 23306（本机 MySQL）
-- 执行方式 : mysql -h 127.0.0.1 -P 23306 -u root -p < sql/ops_agent_nl2sql_init.sql
-- 字符集   : utf8mb4 / utf8mb4_unicode_ci（兼容 MySQL 5.7 与 8.0）
-- 幂等性   : 全部 CREATE TABLE IF NOT EXISTS + INSERT IGNORE，重复执行不会产生重复数据
-- 回滚     : DROP DATABASE ops_agent;  （⚠️ 会删除本脚本创建的全部表与数据，执行前确认）
-- 安全说明 : 本脚本不含数据库密码，口令请在 mysql 交互提示中输入；
--            应用侧连接串后续应通过环境变量注入，不要写死在 application.yml。
-- ============================================================

CREATE DATABASE IF NOT EXISTS `ops_agent`
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_unicode_ci;

USE `ops_agent`;

-- ------------------------------------------------------------
-- 1. Kafka Topic 消费堆积指标
--    典型问法：「哪个 Topic 消费堆积最高？」「order-topic 有几个分区？」
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ops_kafka_topic_metric` (
  `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `topic_name`      VARCHAR(128) NOT NULL COMMENT 'Topic 名称',
  `partition_count` INT          NOT NULL COMMENT '分区数',
  `consumer_group`  VARCHAR(128) NOT NULL COMMENT '消费组',
  `lag_messages`    BIGINT       NOT NULL COMMENT '堆积消息数',
  `log_end_offset`  BIGINT       NOT NULL COMMENT '日志末端位点',
  `committed_offset` BIGINT      NOT NULL COMMENT '已提交位点',
  `collected_at`    DATETIME     NOT NULL COMMENT '采集时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_topic_group_collected` (`topic_name`, `consumer_group`, `collected_at`),
  KEY `idx_lag_messages` (`lag_messages`),
  KEY `idx_collected_at` (`collected_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Kafka Topic 消费堆积指标';

INSERT IGNORE INTO `ops_kafka_topic_metric`
  (`topic_name`, `partition_count`, `consumer_group`, `lag_messages`, `log_end_offset`, `committed_offset`, `collected_at`)
VALUES
  ('order-created',        12, 'order-consumer',   152340, 98123400, 97971060, '2026-12-08 19:00:00'),
  ('order-created',        12, 'order-consumer',   168920, 98201600, 98032680, '2026-12-08 19:05:00'),
  ('order-created',        12, 'order-consumer',   131470, 98274900, 98143430, '2026-12-08 19:10:00'),
  ('payment-notify',        8, 'pay-consumer',       89210, 45200110, 45110900, '2026-12-08 19:00:00'),
  ('payment-notify',        8, 'pay-consumer',       95670, 45267330, 45171660, '2026-12-08 19:05:00'),
  ('payment-notify',        8, 'pay-consumer',       74330, 45321880, 45247550, '2026-12-08 19:10:00'),
  ('user-behavior-log',    24, 'dw-consumer',       20340, 127890000, 127869660, '2026-12-08 19:00:00'),
  ('user-behavior-log',    24, 'dw-consumer',       18760, 128012000, 127993240, '2026-12-08 19:05:00'),
  ('user-behavior-log',    24, 'dw-consumer',       15980, 128134500, 128118520, '2026-12-08 19:10:00'),
  ('inventory-sync',        6, 'stock-consumer',     12050, 33890000, 33877950, '2026-12-08 19:00:00'),
  ('inventory-sync',        6, 'stock-consumer',     13780, 33945000, 33931220, '2026-12-08 19:05:00'),
  ('inventory-sync',        6, 'stock-consumer',      9340, 34001000, 33991660, '2026-12-08 19:10:00');

-- ------------------------------------------------------------
-- 2. 节点磁盘使用率
--    典型问法：「磁盘使用率最高的节点是哪个？」「/data 盘还剩多少 G？」
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ops_disk_usage` (
  `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `node_name`    VARCHAR(64)  NOT NULL COMMENT '节点名',
  `mount_point`  VARCHAR(64)  NOT NULL COMMENT '挂载点',
  `total_gb`     DECIMAL(10,2) NOT NULL COMMENT '总容量(GB)',
  `used_gb`      DECIMAL(10,2) NOT NULL COMMENT '已用容量(GB)',
  `used_percent` DECIMAL(5,2) NOT NULL COMMENT '使用率(%)',
  `collected_at` DATETIME     NOT NULL COMMENT '采集时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_node_mount_collected` (`node_name`, `mount_point`, `collected_at`),
  KEY `idx_used_percent` (`used_percent`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='节点磁盘使用率';

INSERT IGNORE INTO `ops_disk_usage`
  (`node_name`, `mount_point`, `total_gb`, `used_gb`, `used_percent`, `collected_at`)
VALUES
  ('ops-node-01', '/data',  500.00, 432.50, 86.50, '2026-12-08 19:00:00'),
  ('ops-node-02', '/data',  500.00, 318.20, 63.64, '2026-12-08 19:00:00'),
  ('ops-node-03', '/data',  500.00, 471.80, 94.36, '2026-12-08 19:00:00'),
  ('ops-node-01', '/var/log', 100.00,  41.30, 41.30, '2026-12-08 19:00:00'),
  ('ops-node-02', '/var/log', 100.00,  57.60, 57.60, '2026-12-08 19:00:00'),
  ('ops-node-03', '/var/log', 100.00,  88.90, 88.90, '2026-12-08 19:00:00'),
  ('ops-node-01', '/data',  500.00, 434.10, 86.82, '2026-12-08 19:05:00'),
  ('ops-node-02', '/data',  500.00, 319.05, 63.81, '2026-12-08 19:05:00'),
  ('ops-node-03', '/data',  500.00, 476.20, 95.24, '2026-12-08 19:05:00');

-- ------------------------------------------------------------
-- 3. 服务健康指标
--    典型问法：「QPS 最高的服务是哪个？」「哪些实例 P99 超过 500ms？」
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ops_service_health` (
  `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `service_name` VARCHAR(64)  NOT NULL COMMENT '服务名',
  `instance`     VARCHAR(128) NOT NULL COMMENT '实例地址',
  `status`       VARCHAR(16)  NOT NULL COMMENT '状态 UP/DEGRADED/DOWN',
  `cpu_percent`  DECIMAL(5,2) NULL COMMENT 'CPU 使用率(%)',
  `mem_percent`  DECIMAL(5,2) NULL COMMENT '内存使用率(%)',
  `qps`          DECIMAL(10,2) NULL COMMENT '每秒请求数',
  `p99_ms`       INT          NULL COMMENT 'P99 延迟(ms)',
  `collected_at` DATETIME     NOT NULL COMMENT '采集时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_service_instance_collected` (`service_name`, `instance`, `collected_at`),
  KEY `idx_status` (`status`),
  KEY `idx_p99_ms` (`p99_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='服务健康指标';

INSERT IGNORE INTO `ops_service_health`
  (`service_name`, `instance`, `status`, `cpu_percent`, `mem_percent`, `qps`, `p99_ms`, `collected_at`)
VALUES
  ('order-service',   '10.0.1.11:8080', 'UP',        45.20, 61.30, 1280.50,  180, '2026-12-08 19:00:00'),
  ('order-service',   '10.0.1.12:8080', 'UP',        48.60, 63.10, 1315.20,  195, '2026-12-08 19:00:00'),
  ('payment-service', '10.0.2.11:8080', 'DEGRADED',  78.40, 82.70,  640.80,  620, '2026-12-08 19:00:00'),
  ('payment-service', '10.0.2.12:8080', 'UP',        55.10, 70.20,  612.30,  310, '2026-12-08 19:00:00'),
  ('user-service',    '10.0.3.11:8080', 'UP',        32.80, 48.90, 2210.60,   95, '2026-12-08 19:00:00'),
  ('inventory-service','10.0.4.11:8080','DOWN',       NULL,  NULL,   NULL,  NULL, '2026-12-08 19:00:00'),
  ('order-service',   '10.0.1.11:8080', 'UP',        46.10, 61.80, 1302.70,  188, '2026-12-08 19:05:00'),
  ('payment-service', '10.0.2.11:8080', 'DEGRADED',  81.30, 84.10,  655.40,  705, '2026-12-08 19:05:00'),
  ('inventory-service','10.0.4.11:8080','DOWN',       NULL,  NULL,   NULL,  NULL, '2026-12-08 19:05:00');

-- ------------------------------------------------------------
-- 4. 告警事件
--    典型问法：「还有多少条未恢复的告警？」「严重告警有哪些？」
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ops_alert_event` (
  `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `alert_id`      VARCHAR(64)  NOT NULL COMMENT '告警编号',
  `service_name`  VARCHAR(64)  NOT NULL COMMENT '服务名',
  `severity`      VARCHAR(16)  NOT NULL COMMENT '级别 CRITICAL/WARNING/INFO',
  `alert_message` VARCHAR(255) NOT NULL COMMENT '告警内容',
  `status`        VARCHAR(16)  NOT NULL COMMENT '状态 FIRING/RESOLVED',
  `created_at`    DATETIME     NOT NULL COMMENT '触发时间',
  `resolved_at`   DATETIME     NULL COMMENT '恢复时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_alert_id` (`alert_id`),
  KEY `idx_severity_status` (`severity`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='告警事件';

INSERT IGNORE INTO `ops_alert_event`
  (`alert_id`, `service_name`, `severity`, `alert_message`, `status`, `created_at`, `resolved_at`)
VALUES
  ('ALT-20261208-001', 'payment-service',  'CRITICAL', 'P99 延迟超过 500ms',        'FIRING',   '2026-12-08 18:42:10', NULL),
  ('ALT-20261208-002', 'inventory-service','CRITICAL', '服务不可用，健康检查失败',  'FIRING',   '2026-12-08 18:55:32', NULL),
  ('ALT-20261208-003', 'ops-node-03',      'WARNING',  '/data 磁盘使用率超过 90%',  'FIRING',   '2026-12-08 19:01:05', NULL),
  ('ALT-20261208-004', 'order-service',    'WARNING',  'Kafka 消费堆积超过 10 万',  'RESOLVED', '2026-12-08 18:20:00', '2026-12-08 18:47:15'),
  ('ALT-20261208-005', 'user-service',     'INFO',     '实例滚动发布完成',          'RESOLVED', '2026-12-08 17:30:00', '2026-12-08 17:35:22');

-- ------------------------------------------------------------
-- 5. 数据库实例连接数
--    典型问法：「哪个数据库实例连接数最紧张？」
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ops_db_instance` (
  `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `instance_name`   VARCHAR(64)  NOT NULL COMMENT '实例名',
  `host`            VARCHAR(128) NOT NULL COMMENT '主机地址',
  `port`            INT          NOT NULL COMMENT '端口',
  `db_type`         VARCHAR(32)  NOT NULL COMMENT '类型 MySQL/DM8',
  `connections_used` INT         NOT NULL COMMENT '当前连接数',
  `connections_max`  INT         NOT NULL COMMENT '最大连接数',
  `collected_at`    DATETIME     NOT NULL COMMENT '采集时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_instance_collected` (`instance_name`, `collected_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='数据库实例连接数';

INSERT IGNORE INTO `ops_db_instance`
  (`instance_name`, `host`, `port`, `db_type`, `connections_used`, `connections_max`, `collected_at`)
VALUES
  ('mysql-order',   '127.0.0.1', 3306,  'MySQL', 186, 300, '2026-12-08 19:00:00'),
  ('mysql-order',   '127.0.0.1', 3306,  'MySQL', 192, 300, '2026-12-08 19:05:00'),
  ('dm8-report',    '127.0.0.1', 5236,  'DM8',   142, 200, '2026-12-08 19:00:00'),
  ('dm8-report',    '127.0.0.1', 5236,  'DM8',   150, 200, '2026-12-08 19:05:00'),
  ('mysql-opsagent','127.0.0.1', 23306, 'MySQL',  12, 100, '2026-12-08 19:00:00');

-- ------------------------------------------------------------
-- 6. 智能问数审计日志（后端生成 SQL 与执行情况落库，便于追溯）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ops_nl2sql_query_log` (
  `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `question`      TEXT         NOT NULL COMMENT '用户原始问题',
  `generated_sql` TEXT         NOT NULL COMMENT '模型生成的 SQL',
  `row_count`     INT          NOT NULL DEFAULT 0 COMMENT '返回行数',
  `exec_ms`       INT          NOT NULL DEFAULT 0 COMMENT '执行耗时(ms)',
  `success`       TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否成功 1/0',
  `error_message` VARCHAR(512) NULL COMMENT '失败原因',
  `created_at`    DATETIME     NOT NULL COMMENT '记录时间',
  PRIMARY KEY (`id`),
  KEY `idx_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='智能问数审计日志';

-- ------------------------------------------------------------
-- 初始化完成校验
-- ------------------------------------------------------------
SELECT
  (SELECT COUNT(*) FROM `ops_kafka_topic_metric`) AS kafka_rows,
  (SELECT COUNT(*) FROM `ops_disk_usage`)         AS disk_rows,
  (SELECT COUNT(*) FROM `ops_service_health`)     AS service_rows,
  (SELECT COUNT(*) FROM `ops_alert_event`)        AS alert_rows,
  (SELECT COUNT(*) FROM `ops_db_instance`)        AS db_rows,
  (SELECT COUNT(*) FROM `ops_nl2sql_query_log`)   AS audit_rows;
