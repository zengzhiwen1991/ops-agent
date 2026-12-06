# Kafka 消费者组与分区分配

## 现象
单节点消费 3 分区 topic，观察 LAG 时误判为「另外两个分区空着、没有存储数据分担压力」。

## 原理
分区数据存储在 Kafka Broker 上，消费者只是读取。同一 `group.id` 内，一个分区同一时刻只被组内一个消费者消费；3 个分区最多支撑 3 个消费者并行。单消费者会轮询读取全部 3 个分区，不存在「分区空着」。

## 关键结论
- `group.id` 相同的实例共同分摊分区；`group.id` 不同则各自独立消费全量消息（发布订阅语义）。
- 消费者数超过分区数时，多出的实例空转，并放大 Rebalance 开销。
- 扩容会触发 Rebalance，at-least-once 语义下存在少量重复投递，落库必须幂等。
- Kafka 只保证分区内有序，跨分区无序；同站点时序数据需由 Producer 按 `stationId` 做 key 路由。

## 验证命令
```
kafka-consumer-groups.sh --bootstrap-server <host>:9092 --describe --group <group-id>
```
期望输出 3 行，分区 0/1/2 各对应不同 `CONSUMER-ID`，`LAG` 接近 0。若某分区同时出现在两个实例上，说明配置串线或静态成员冲突。
