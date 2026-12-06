# ops-agent — 运维知识库 RAG 问答 Agent

基于本机已部署的 **Qwen 2.5 7B（Ollama）** 与 **Spring AI Alibaba 1.1.2.0**，
实操 Agent 开发全流程：模型接入 → ReAct 编排 → 工具调用 → RAG → 多轮记忆 → 可观测与评测。
面向跳槽准备，重点是可讲清原理、可量化验收，而非玩具 Demo。

## 版本基线

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21（`D:\Program Files\Java\jdk-21.0.12`） | Spring Boot 3.5 要求 ≥17 |
| Spring Boot | 3.5.11 | Spring AI 1.1.2 官方支持 3.4.x / 3.5.x |
| Spring AI | 1.1.2 | 通过 `spring-ai-bom` 统一锁版本 |
| Spring AI Alibaba | 1.1.2.0 | 官方标注「当前推荐生产使用」 |
| Ollama | 0.40.19 | 监听 `127.0.0.1:18134` |
| 生成模型 | qwen2.5:7b (Q4_K_M) | 纯 CPU，实测 3.00 tok/s |
| Embedding 模型 | nomic-embed-text (768 维) | RAG 专用，与生成模型相互独立 |
| 向量库 | SimpleVectorStore | Spring AI 内置，零额外部署 |

> 未采用 SAA 2.1.0.0：该版本要求 Spring Boot 4.2.0 + Spring AI 2.1.0，且 `ChatMemory` 被 `Session Memory` 取代，跨主版本差异过大。

## 前置条件

1. Ollama 服务在 `18134` 监听，`qwen2.5:7b` 与 `nomic-embed-text` 均已拉取。
2. JDK 21 与 Maven 3.8+ 可用。

> ⚠️ **本机构建必坑**：`JAVA_HOME` 系统变量指向 `D:\Program Files\Java\jdk1.8.0_341`，
> 导致 `mvn` 运行在 JDK 1.8 上，而 Spring Boot 3.5 要求 JDK 17+。
> **构建前必须临时切换 `JAVA_HOME`**，仅对当前终端会话生效，不改系统变量。

> ⚠️ **base-url 不能带 `/v1`**：Spring AI OpenAI starter 会自行拼接
> `/v1/chat/completions` 与 `/v1/embeddings`。若配置为 `http://127.0.0.1:18134/v1`，
> 实际请求变成 `/v1/v1/embeddings` → **HTTP 404**，启动即失败。正确值见 `application.yml`。

## 构建

```powershell
$env:JAVA_HOME = 'D:\Program Files\Java\jdk-21.0.12'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -version
mvn -s .mvn/settings.xml -B clean verify
```

`.mvn/settings.xml` 是**工程内**镜像配置（阿里云 public），只在 `mvn -s` 时生效，
不修改用户级 `~/.m2/settings.xml`。首次构建需下载全部依赖，耗时视网络而定。

## 运行

```powershell
# 方式一：可执行 jar（推荐，最贴近生产）
$env:JAVA_HOME = 'D:\Program Files\Java\jdk-21.0.12'
& "$env:JAVA_HOME\bin\java.exe" -jar target\ops-agent-0.0.1-SNAPSHOT.jar

# 方式二：Maven 插件
mvn -s .mvn/settings.xml -B spring-boot:run
```

启动后 `ApplicationReadyEvent` 会自动构建知识库（9 篇 → 18 chunk，实测约 7 s）。
若 Ollama 不可用，应用仍可启动，`/api/kb/status` 返回 `ready=false`，不会崩溃——便于排障。

> **服务不是开机自启的常驻进程**：终端窗口关闭 / 会话结束即停止。日常使用推荐双击 `start-local.bat`，
> 切 DeepSeek 用 `start-deepseek.bat`（需先设 `DEEPSEEK_API_KEY`）。两个脚本会自动切到 JDK 21。

## 前端页面

**启动后打开 `http://localhost:8080/`**（`index.html` 已打包进 jar，同源调用 `/api/*`，零 npm、零 CDN、零跨域配置）。

单文件前端包含：多会话管理（`localStorage`）、simple / react 模式切换、**simple 模式 SSE 逐字输出**、思考计时与中止、
RAG 命中来源 chips、首字延迟 / 耗时 / 记忆条数 / 降级标记、浅深双主题、
`recall@10` 效果验收面板、以及实时展示后端生效参数的「运行配置」面板。

> **流式说明**：`simple` 模式走 `POST /api/agent/stream`（SSE）。`meta` 事件约 0.1 s 到达，界面立刻显示命中的知识库文件；
> 之后 `delta` 逐块把文字追加到气泡（带打字光标），`done` 汇总首字延迟、耗时与记忆条数。
> 事件序列：`meta → delta×N → done | error`；`react` 模式仍走一次性 `/api/agent/chat`。

> ⚠️ **流式不等于首字立刻出现**：本机瓶颈是 prompt 预填充（prefill），实测 ≈27 tok/s，
> RAG 注入约 700 token 需 20–30 s。流式解决的是「生成阶段可见」，prefill 无法靠 SSE 消除。

> 📖 **完整引导手册**：[`docs/03-使用与模型切换手册.md`](docs/03-使用与模型切换手册.md)
> 含界面导览、5 分钟看到效果的步骤、接口速查、**DeepSeek API Key 切换全流程与参数对照表**、常见问题与回滚。

## 双模式设计

| 模式 | 链路 | 定位 |
|---|---|---|
| **simple（默认）** | `ChatClient` + `RetrievalAugmentationAdvisor` + `MessageChatMemoryAdvisor`，**一次 LLM 调用**；`Flux<String>` → `SseEmitter` 流式输出 | 3 tok/s 下真正可用的路径 |
| **react** | `ReactAgent` + 3 个只读工具 + `CompileConfig.recursionLimit=3`；一次性 JSON 返回 | 编排 / 工具调用 / 步数上限演示 |

**为什么默认不是 ReAct**：纯 CPU 3 tok/s，ReAct 每步至少一次推理，3 步已到分钟级。
`react` 失败（7B 工具格式漂移、步数耗尽、服务异常）会**自动降级 simple** 并把响应标为 `degraded=true`，
不把异常抛给用户。这条降级路径已端到端实测通过。

## API

| 方法与路径 | 用途 |
|---|---|
| `GET /` | **前端工作台页面**（静态资源随 jar 打包） |
| `POST /api/agent/chat` | 问答（一次性）。body：`{"question":"...","sessionId":"s1","mode":"simple"}`；react 模式与回归测试走这条 |
| `POST /api/agent/stream` | **SSE 流式问答（simple 专用）**。同样 body；`text/event-stream`，事件 `meta` / `delta` / `done` / `error` |
| `GET /api/kb/status` | 知识库就绪状态、文档数、chunk 数、上次构建耗时 |
| `POST /api/kb/reingest` | 强制重建索引（换 Embedding 模型后必须执行） |
| `GET /api/kb/evaluate` | 运行 20 条问答评测集，返回 `recall@10` 与逐条命中明细 |
| `GET /api/runtime/config` | 当前生效模型与参数（只读，不返回密钥），前端据此展示配置 |
| `GET /actuator/health` | 健康检查 |

```powershell
# 显式 UTF-8，避免 PowerShell 5.1 中文乱码
curl -X POST http://localhost:8080/api/agent/chat `
  -H "Content-Type: application/json; charset=utf-8" `
  -d '{"question":"用一句话说明什么是 Kafka 消费者组","sessionId":"s1"}'

curl http://localhost:8080/api/kb/evaluate
```

## 工程结构

```
ops-agent/
├── pom.xml                          BOM 锁版本
├── .mvn/settings.xml                工程内镜像（不改全局配置）
├── start-local.bat                  一键启动（本地 Ollama 模型）
├── start-deepseek.bat               一键启动（DeepSeek 云端 profile）
├── src/main/resources/
│   ├── application.yml              base-url / UTF-8 / max-tokens / max-steps / 阈值
│   ├── application-deepseek.yml     DeepSeek 可选 profile（chat 云端 / embedding 本地）
│   ├── static/index.html            前端工作台（单文件，零外部依赖）
│   ├── kb/*.md                      9 篇运维语料（真实排障结论）
│   └── eval/recall-cases.json       20 条问答评测集
├── src/main/java/com/example/opsagent/
│   ├── OpsAgentApplication.java
│   ├── config/   AgentProperties / AiConfig（ChatClient、VectorStore、2 个 Advisor）
│   ├── agent/    OpsReactAgent（SAA ReactAgent + recursionLimit）
│   ├── tool/     OpsToolRegistry（3 个只读工具 + 参数白名单）
│   ├── rag/      KbIngestService（切分/向量化/落盘）、RecallEvaluator（recall@10）
│   ├── memory/   ConversationMemory（窗口记忆 + token 预算 + 规则摘要）
│   ├── service/  AgentService（双模式 + 降级 + 多轮查询改写 + 流式 Flux）
│   └── web/      AgentController（/chat + /stream SSE）、KbController、RuntimeConfigController
├── src/test/java/...                14 个单元测试
└── docs/                            01 设计文档、02 面试话术、03 使用与模型切换手册
```

## 阶段进度

| 阶段 | 内容 | 状态 |
|---|---|---|
| 0 | 模型接入层：ChatClient 打通 18134 | ✅ 完成并实测 |
| 1 | `ReactAgent` 闭环 + `recursionLimit` + 降级 | ✅ 代码完成；端到端降级已验证，工具调用受 7B 限制未跑通 |
| 2 | 3 个运维只读工具 + 参数校验 + 白名单 | ✅ 完成，6 个单测覆盖 |
| 3 | 切分 → Embedding → SimpleVectorStore → RAG Advisor | ✅ 完成，`recall@10=1.0` |
| 4 | ChatMemory 多轮 + 多轮查询改写 + token 预算 | ✅ 完成，端到端两轮验证 |
| — | 设计文档、面试话术、端到端验收 | ✅ 交付 |
| — | 前端工作台 + 运行配置端点 + DeepSeek 可切换 profile + 使用手册 | ✅ 交付 |
| — | SSE 流式输出 + 检索命中即时反馈 + 首字延迟可观测 | ✅ 交付并端到端实测 |

## 实测验收结果（2026-12-02）

| 指标 | 实测 | 说明 |
|---|---|---|
| `mvn clean verify` | **BUILD SUCCESS**，14 tests / 0 failures | JDK 21 |
| 知识库构建 | 9 篇 → 18 chunk，7.2 s | 启动自动执行 |
| `recall@10` | **1.000**（20/20），877 ms | 20 条自建评测集 |
| 中文 RAG 问答 | 正确，命中片段可溯源 | 第 1 轮 8.5 s（热启动） |
| 多轮记忆 | `historySize` 2 → 4 | 同 `sessionId` 两轮 |
| 多轮查询改写 | 指代问句命中 `01-kafka-consumer-group.md` | 修复前误召回 02 |
| react 降级 | `degraded=true`，41.5 s | 7B Function Calling 未产出文本，自动降级 |
| 冷启动 | 128 s（含外接盘读 4.7 GB） | 与推理延迟分开计量 |
| **SSE 流式** | 43–50 个 `delta`，总墙钟 38.1 s | 逐块推送，拼接答案与 `done.answer` 完全一致，中文无乱码 |
| **首字延迟** | 26.9 s / 26.4 s（两轮） | 由 prefill 决定，非冷加载；旧版需等 25 s 才见任何字 |
| prefill 速率 | ≈27 tok/s | 对照实验：30 token→0.77 s，564 token→20.91 s（`num_predict=1`） |
| 流式多轮记忆 | `historySize` 2 → 4，召回命中 `04-merge-into-and-disk.md` | 指代问句「那具体应该怎么攒批？」回答与语料一致 |
| 流式回归 | `mvn clean verify` 14 tests 全绿；`recall@10=1.000`；`/api/agent/chat` 仍 200 | 非流式链路未被破坏 |

## 关键约束

- **base-url（默认本地）固定 `http://127.0.0.1:18134`（不带 `/v1`）**；`11434` 落在 Windows TCP 排除段 `11428–11527`，绑定必失败。切 DeepSeek 时见 `docs/03`。
- **性能**：纯 CPU 生成 `3.00 tok/s`、prefill `≈27 tok/s`、冷启动约 115 s（外接 exFAT 盘）。`max-steps=3`、`max-tokens=256`、System Prompt ≤300 字。**首字延迟 ≈20–30 s 来自 RAG 上下文预填充**，热启动两轮实测一致；`spring.mvc.async.request-timeout=300000` 必须保留，否则 Tomcat 默认 30 s 会掐断 SSE。
- **维度一致**：`nomic-embed-text` 为 768 维；换模型需全量 re-embedding。
- **相似度阈值 0.15**：nomic-embed-text 对中文短句打分偏低，0.30 会误杀多轮指代问句。
- **外接盘风险**：模型在 E 盘（aigo S7 移动 SSD），拔盘或休眠会导致 `/api/tags` 500；建议后续迁至 D 盘 NTFS。

## 已知限制（诚实清单）

1. `react` 模式端到端**未跑通完整工具调用**：7B Function Calling 格式漂移导致循环未产出文本答案，已由降级策略兜住。工具本身在单测中验证可用。
2. `react` 模式不挂 `ChatMemory`（走 `ChatModel` 而非 `ChatClient`），多轮记忆仅在 `simple` 模式生效——为控制 prompt 长度刻意为之。
3. 摘要压缩降级为「窗口 + 规则摘要」，不调用 LLM；生产可换 LLM 摘要，但本机 3 tok/s 下一次摘要需 30 s+。
4. `SimpleVectorStore` 为单进程内存实现，重启后重建；生产需切 pgvector / Milvus。
5. **流式已实现，但首字延迟未消除**：`simple` 走 SSE 逐字输出，`meta` 约 0.1 s 到达即显示命中来源；但模型产出第一个 token 前仍需 20–30 s 预填充，这是 CPU 推理的物理限制。想把首字压到约 10 s 需减少注入上下文（`top-k` 2→1、`chunk-size` 400→200）或换更小模型，代价是召回信息变少、需重跑 `recall@10`。多智能体与可视化 Studio 未做，属 1.1.2.0 进阶能力。
6. **DeepSeek profile 未在真实 API Key 下端到端验证**：配置依据官方文档与 Spring AI 1.1.2 metadata 落地并编译通过，但本机无可用 Key；填入 Key 后需用 `/api/runtime/config` 与一次真实提问确认。
7. 前端会话存浏览器 `localStorage`，后端的 `ChatMemory` 是进程内内存实现，重启后端即清空多轮记忆。

## 风险与回滚

> ⚠️ **风险等级：中**。新增工程目录、下载 Maven 依赖、拉取 Embedding 模型；
> 不修改系统环境变量、不改动现有 `deploy-qwen7b.ps1`、不改 Ollama 服务配置。

**回滚**：删除 `ops-agent/` 目录即可完全回退；如需清理依赖缓存，删除 `~/.m2/repository` 中本次新增目录；
镜像配置随工程目录一并移除，不影响全局 Maven 设置。

## 官方文档

[Spring AI Alibaba 版本说明](https://java2ai.com/docs/versions) ·
[ReactAgent 快速开始](https://java2ai.com/docs/quick-start) ·
[Spring AI 参考文档](https://docs.spring.io/spring-ai/reference/) ·
[Ollama API](https://github.com/ollama/ollama/blob/main/docs/api.md)
"# ops-agent" 
