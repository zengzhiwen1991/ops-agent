# MERGE INTO 大表积压与机械盘 IO

## 现象
环境总站公共库消费端数据堆积，单分区 LAG 持续上涨；生产环境使用机械硬盘。

## 根因
`MERGE INTO ... ON ...` 的 `ON` 条件无索引时，每条消息触发一次全表扫描。机械盘随机 IOPS 约 100，单条消息可能耗时数百毫秒；单条消息一次 merge 在机械盘上是灾难性的随机 IO。

## 处置
1. 为 `ON` 条件的唯一键建索引（如 `uk_env_record_key(message_key)`）。大表建索引需业务低峰执行。
2. 消费端改为攒批合并：每 100~500 条或 200 ms 触发一次批量 merge。
3. 磁盘换 NVMe SSD：随机读 IOPS 从约 100 提升到十万级，收益远大于加消费节点。

## 双栈语法差异
```
-- 达梦 DM8
MERGE INTO env_record t
USING (SELECT ? AS message_key, ... FROM DUAL) s
ON (t.message_key = s.message_key)
WHEN MATCHED THEN UPDATE SET t.value = s.value
WHEN NOT MATCHED THEN INSERT (...) VALUES (...);

-- MySQL 8.0.19+
INSERT INTO env_record (...) VALUES (?, ?, ?, ?) AS new
ON DUPLICATE KEY UPDATE value = new.value;
```
> MySQL 8.0.19 之前不支持 `AS new` 别名；`VALUES(value)` 自 8.0.20 起被标记废弃。达梦不支持 `ON DUPLICATE KEY UPDATE`，两者不可混用。

## 验收
`MERGE INTO` 单批耗时 P99 ≤ 50 ms、各分区 LAG 在 5 分钟内归零、DB 侧 `lock_wait` 无持续增长。
