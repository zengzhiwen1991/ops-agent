# 公共库消费端从单节点扩到三节点

## 目标
解决单点吞吐瓶颈与单点故障，而非「让空分区存数据」。3 个实例必须使用完全相同的 `group.id`。

## 改造要点
1. 同环境所有实例读同一份 Nacos 配置，`group-id` 逐字符一致；测试与正式环境用不同 namespace/dataId 隔离（如 `A` 与 `A-PROD`）。
2. 每实例 `@KafkaListener(concurrency = "1")`：3 实例 × 1 线程恰好覆盖 3 分区；写成 3 会变成 9 个消费者、6 个空转。
3. 不要定义 `group.instance.id`：静态成员要求组内全局唯一，共享配置写死会导致反复被踢出组、LAG 抖动。
4. 落库幂等：`ON DUPLICATE KEY UPDATE`（MySQL 8.0.19+）或达梦 DM8 的 `MERGE INTO`，唯一键取消息 `message_key`。
5. `enable-auto-commit=false` + `manual_immediate`，处理成功才 ack；失败不 ack，超过阈值转死信队列。

## 上线顺序
- `group-id` 不变：逐个启动，每实例分配稳定后再启下一个。
- `group-id` 变更：3 台同时停机、同时启动。`@KafkaListener` 的 groupId 在容器创建时固定，Nacos 热刷新不会改变已启动实例的消费组。

## 配套检查
从 1 扩到 3 会放大所有非 Kafka 逻辑：`@Scheduled` 定时任务、启动初始化、本地缓存需加分布式锁；DB 连接池总连接数需核对上限。
