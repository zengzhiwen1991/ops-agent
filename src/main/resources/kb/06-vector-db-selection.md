# 向量数据库选型：pgvector 与 Milvus

## 产品定位差异
- **pgvector** 是 PostgreSQL 扩展，向量只是 `vector(1024)` 一列，必须 `CREATE TABLE`；优势是可与业务表 JOIN、复用事务与权限体系。
- **Milvus / Qdrant** 是专用向量库，没有「表」，改为创建 Collection，但同样必须预先声明向量维度、距离度量与索引参数。

## 关于「500 万拐点」
该数字不是 pgvector 的能力上限，而是单机内存的经验分水岭：500 万条 1024 维的 HNSW 索引约 30~40 GB，超过内存后走磁盘交换，P99 断崖式上升。影响变量为维度、`ef_search` 参数与可用内存，不能简化为固定阈值。

## 迁移成本取决于抽象层
若一开始就把检索封装为 `VectorStore` 接口，切换后端只是换实现类 + 数据重导，工作量以人日计。真正昂贵的是业务代码里散落 `<=>` 运算符与表名——那是设计问题，不是选型问题。

## 决策要点
1. 千万级以下、需与业务数据强关联、已有 PG 运维体系 → pgvector。
2. 更大规模或纯向量高并发检索 → Milvus；但需评估 etcd / MinIO / Proxy / QueryNode 等组件的运维成本。
3. 维度一经创建不可修改；换模型需全量 re-embedding。
4. 写入与查询必须用同一 Embedding 模型及版本。

> 生产执行 `DROP TABLE` / `drop_collection` 不可逆，变更前必须备份并在预发验证。
