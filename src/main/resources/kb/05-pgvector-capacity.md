# pgvector 的内存依赖与磁盘占用

## 结论
向量数据和 HNSW 索引**都持久化在磁盘**；所谓「吃内存」指的是检索性能依赖索引常驻内存，是性能特征而非存储特征。

## 容量账（1024 维 float32）
- 单条向量 1024 × 4 B ≈ 4 KB；500 万条裸向量约 20 GB。
- HNSW 图结构（邻接表、层级指针、向量副本）通常使索引膨胀到 30~40 GB。
- 磁盘永久占用该量级；内存需同等量级才能让索引常驻，避免随机 IO。

## 为什么是内存敏感
HNSW 是多层近邻图，查询过程为指针追逐式随机访问。命中 `shared_buffers` / OS page cache 为纳秒级；未命中触发随机磁盘 IO，SSD 单次约 50~100 μs，累积后 P99 从毫秒级劣化到数十毫秒。

## 排查命令
```
SELECT pg_size_pretty(pg_total_relation_size('kb_chunks'));
SELECT indexrelname, idx_blks_hit, idx_blks_read,
       round(100.0*idx_blks_hit/NULLIF(idx_blks_hit+idx_blks_read,0),2) AS hit_ratio
FROM pg_statio_user_indexes WHERE indexrelname = 'idx_kb_chunks_embedding';
```
`idx_blks_read` 占比持续高于 5% 说明索引未常驻内存，即为量化或迁移信号。

## 延长单机寿命的手段
`halfvec`（半精度，每维 2 字节，pgvector 0.7.0+）可让内存与磁盘同时减半，召回率损失通常 < 1%；分区表可降低单索引体积；`shared_buffers` 建议为物理内存 25%。
