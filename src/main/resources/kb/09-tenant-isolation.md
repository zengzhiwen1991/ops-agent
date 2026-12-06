# 多租户隔离与字典项取值

## 权限与字典
- 字典项 `getOptionByDictCode` 返回 map 的键为 `label / value / dependCode / itemCode`，条目值在 `value`，不要误取 `label`。
- 租户管理员用户 ID 惯用 `userMapper.selectUserIdByLoginName(tenant.getTenantcode())` 反查，而非直接读 `administratorid` 字段。

## AI 检索链路的隔离要求
向量检索的 `tenant_id` 必须进入 `metadata`，并在检索时强制过滤；否则 RAG 会成为跨租户数据泄露通道。
```
SELECT id, content, 1 - (embedding <=> '[...]'::vector) AS similarity
FROM kb_chunks
WHERE metadata->>'tenant_id' = 't_001'
ORDER BY embedding <=> '[...]'::vector
LIMIT 5;
```
过滤条件不能只放在应用层，必须下推到检索语句。

## 工程实现
- MyBatis 租户拦截器统一注入租户条件，避免每个 Mapper 手写。
- Nacos 配置按 namespace / dataId 做环境隔离，测试与正式不能共用一份配置靠变量切换。
- 3 节点扩容后，`@Scheduled`、启动初始化、本地缓存都会 ×3，需加分布式锁（ShedLock 或 Redis SETNX）。

## 验证
用两个租户各写入一条语义相近但内容不同的知识，分别检索，确认互不召回对方内容；同时核对审计日志中的租户标识。
