# CoMate 架构设计文档

> 版本：v1.0（2026-12-03） · 适用代码：backend `0.0.1-SNAPSHOT`（Spring Boot 3.4.1 / Java 21 / LangChain4j 1.18）
>
> 配套文档：[README.md](./README.md)（使用指南）、[PLAN-PRODUCTION.md](./PLAN-PRODUCTION.md)（生产级改造规划）、[PLAN-V2.md](./PLAN-V2.md)、[PLAN.md](./PLAN.md)

## 1. 项目定位

CoMate 是一个**单 Agent、多链路**的个人智能体（Personal Agent）聊天系统。一次用户消息经「意图路由」分发到四条链路之一：

| 链路 | 能力 | 关键依赖 |
|---|---|---|
| SIMPLE_CHAT | 多轮流式对话、知识问答 | LLM（必需） |
| RESEARCH | 联网调研，输出带来源的结构化报告 | LLM + SearXNG（可选）+ MCP（可选） |
| FILE_QA | 上传 PDF/Word/PPT/TXT 后基于文档问答 | LLM（本地解析） |
| MEDIA_GENERATION | 文生图 / TTS / PPT 生成 | SenseNova（可选）/ 本地 POI |

贯穿四条链路的横切能力：**会话记忆**（本地 JSON 落盘）、**团队共享记忆**（OpenViking，可选）、**可观测**（意图遥测 + 决策链 trace）、**深度健康自检**。

### 1.1 技术栈

| 层 | 选型 |
|---|---|
| 后端框架 | Spring Boot 3.4.1（Web MVC + SseEmitter，未用 WebFlux） |
| Agent 框架 | LangChain4j 1.18（AiServices / @Tool / MCP / ChatMemory） |
| LLM 接入 | HQAI 透传网关（OpenAI 兼容），模型 kimi-k2.6；无凭证时回退公共 demo 端点 |
| 文档解析 | Apache PDFBox 3.0.3（PDF）、POI 5.3.0（Word/PPT） |
| 前端 | React 18 + TypeScript + Vite 5，状态 zustand 5，SSE 用原生 fetch + ReadableStream |
| 存储 | 文件系统（上传产物 `/data/files`，会话记忆 `memory/*.json`），无数据库 |

## 2. 总体架构

```
React 18 + Vite (5173)                Spring Boot 3.4 (8080)
┌─────────────────────┐   /api 代理   ┌──────────────────────────────────────────┐
│ ChatWindow          │ ───────────▶ │ DigitalEmployeeController (REST + SSE)   │
│  ├ Sidebar(会话)    │              │   /chat  /chat/stream  /upload           │
│  ├ MessageList      │ ◀─── SSE ─── │   /health/deep  /metrics  /sessions/{id} │
│  │  └ ToolTrace     │              └──────────────┬───────────────────────────┘
│  └ InputArea        │                             ▼
│ useSSE(fetch+stream)│              ┌──────────────────────────────────────────┐
│ chatStore(zustand)  │              │ DigitalEmployeeService（编排核心）          │
│  localStorage 落盘  │              │  1. 意图分类：规则命中 → LLM 兜底 → 降级      │
└─────────────────────┘              │  2. 会话互斥锁 + ThreadLocal 会话绑定        │
                                     │  3. 按意图路由到缓存的 AiService 实例        │
                                     └───┬──────────┬──────────┬──────────┬─────┘
                                         ▼          ▼          ▼          ▼
                                    SIMPLE_CHAT  RESEARCH   FILE_QA   MEDIA
                                         │          │          │          │
                                         └─────┬────┴────┬─────┘          │
                                              ▼         ▼                ▼
                                    ┌────────────┐ ┌──────────┐  ┌─────────────────┐
                                    │ SearXNG    │ │Document  │  │MediaProvider    │
                                    │ SearchEngine│ │Tools     │  │Registry         │
                                    │ +Sanitizer │ │(PDF/Word │  │ ├ SenseNova 图  │
                                    │ +Guarded   │ │/PPT/TXT) │  │ └ LocalPpt POI  │
                                    │ SearchTool │ └──────────┘  └─────────────────┘
                                    └────────────┘
                                    横切：MemoryTools(OpenViking) · McpToolProvider ·
                                          FileChatMemoryStore(JSON 落盘) · IntentTelemetry ·
                                          DependencyHealthChecker
```

## 3. 请求处理流程（流式链路为例）

```
POST /chat/stream
  │
  ▼
Controller：创建 SseEmitter(超时 5min)，提交到有界 SSE 线程池(4~32)
  │
  ▼
DigitalEmployeeService.chatStream
  ├─ ensureSession：无 sessionId 则生成 UUID
  ├─ CURRENT_SESSION_ID.set(sessionId)     ← ThreadLocal，供预算守卫读取
  ├─ tryLockSession：拿不到锁 → 推 error(SESSION_BUSY) + done，直接返回
  │
  ▼ classifyIntent(request)
  ├─ 带 filePath ──────────────▶ FILE_QA
  ├─ 命中 RESEARCH_KEYS ───────▶ RESEARCH          （规则，0 token）
  ├─ 命中 IMAGE/SPEECH/PPT_KEYS ▶ MEDIA_GENERATION
  └─ 其余 ─▶ LLM 兜底分类（IntentClassifier，含生图上下文融合，
             输出经 LlmOutputParser 防御式解析，失败降级"短句粘滞"）
  │
  ▼ switch(intent)
  ├─ MEDIA_GENERATION：不走 LLM 流式 → handleMedia → Registry 路由 → 推 media 事件
  ├─ FILE_QA：DocumentTools 解析(路径穿越校验+5万字截断) → 注入模板 → TokenStream
  ├─ RESEARCH：缓存流式 assistant（MCP + GuardedSearchTool + MemoryTools）
  └─ SIMPLE_CHAT：缓存流式 assistant（仅 MemoryTools）
  │
  ▼ streamToken(TokenStream)
  ├─ onPartialResponse → text 事件
  ├─ beforeToolExecution → tool_call 事件；onToolExecuted → tool_result 事件
  ├─ onCompleteResponse → done 事件 → emitter.complete()
  └─ onError → error(UPSTREAM_FAIL) 事件；客户端断开降级为 debug 日志
  │
  finally：unlockSession + CURRENT_SESSION_ID.remove()
```

**流式降级链**：未配置 HQAI 凭证时，公共 demo 端点的流式响应不支持中文（返回 `?`），系统自动降级为「同步调用 + 按句切分推送（40ms 间隔）」，保证 demo 场景可用；配置真实凭证后恢复逐 token 流式。

## 4. 后端模块设计

代码根：`backend/src/main/java/com/example/digitalemployee/`

### 4.1 controller — 接口层

`DigitalEmployeeController`：REST + SSE 单一入口。

- **有界线程池**：SSE 处理走独立 `ThreadPoolExecutor`（core 4 / max 32 / queue 64 / CallerRunsPolicy），防止长连接耗尽容器线程或 OOM。
- **SSE 编码**：`produces = text/event-stream;charset=UTF-8` 显式声明；`SseEvent` 统一用 fastjson2 序列化载荷后交 String converter 以 UTF-8 写出（Spring SSE 通道默认只注册 String converter，直接塞 Map 会触发异常路径导致中文变 `?`）。
- **错误协议化**：error 事件带类型化 code（SESSION_BUSY / FILE_PARSE / UPSTREAM_FAIL / INTERNAL），前端按 code 区分展示。

### 4.2 service — 编排核心

| 类 | 职责 |
|---|---|
| `DigitalEmployeeService` | 意图路由、会话互斥、AiService 生命周期、媒体粘滞上下文、记忆 TTL 清理 |
| `DigitalEmployeeAssistant` / `StreamingAssistant` | 同步 / 流式 AiService 接口；五段式提示词（角色/背景/工具指引/硬性限制/输出格式），稳定段常量化复用 |
| `IntentClassifier` | LLM 兜底分类器（无记忆无工具单轮调用），image 意图顺带产出融合上下文的完整生图描述 |
| `LlmOutputParser` | 防御式 JSON 解析（见 5.2） |
| `IntentTelemetry` | 意图分布 / 兜底率 / 解析失败率 / 分类延迟，进程内 LongAdder 聚合 |

**编排层关键机制：**

1. **AiService 实例缓存**：同步 chat/research/docqa + 流式 chat/research 共 5 个实例，懒加载 + 双检锁缓存，避免每请求重建。research 实例挂载 `McpToolProvider`（`maxToolCallingRoundTrips=12`）+ `GuardedSearchTool` + `MemoryTools`，并经 `chatRequestTransformer` 按链路覆盖温度（research 0.2 / docqa 0.2，chatModel Bean 自带 chat 档 0.5）；chat 实例只挂 `MemoryTools`，缩小工具面以降低误调用。
2. **会话互斥**：`ConcurrentHashMap<String, ReentrantLock>` 按 sessionId tryLock，同会话并发请求立即返回 SESSION_BUSY，finally 必释放。防止并发写坏聊天记忆与粘滞状态。
3. **会话上下文传递**：`ThreadLocal<String> CURRENT_SESSION_ID` 把当前会话绑定到工具层（预算守卫按会话计数），请求结束必清理。
4. **图片粘滞窗口**：成功生图后 5 分钟内，无聊天信号词的短句（≤20 字）延续生图意图；LLM 分类产出的完整 prompt 存入 `pendingImagePrompts`，`handleMedia` 消费后移除。优先级：LLM 融合描述 > 粘滞拼接 > 原始消息。
5. **记忆生命周期**：`MessageWindowChatMemory(maxMessages=20)` + `FileChatMemoryStore` 落盘；30 分钟未访问的会话记忆由守护线程每 10 分钟清理；`deleteSession` 级联清理内存缓存、落盘文件、粘滞状态、预算计数。

### 4.3 tools — 工具层（LLM 可调用面）

| 工具 | 设计要点 |
|---|---|
| `DocumentTools` | PDF/Word/PPT/TXT 解析；路径经 `FileStorageService.resolve` 统一解析并**校验不得逃逸存储根目录**（防路径穿越）；单文档截断 5 万字符防爆上下文 |
| `GuardedSearchTool` | SearXNG 的显式门面：`@P(name="query")` 显式参数名（langchain4j 1.18 的 `WebSearchTool` 参数名反射回退为 `arg0`，部分模型传参对不上）；会话 ID 经 `@ToolMemoryId` 由框架注入（不依赖 ThreadLocal，流式异步线程下依然可靠）；内置**会话级搜索硬预算**（默认 8 次），超预算返回降级提示强制 LLM 收敛，而非依赖提示词软约束 |
| `SearchBudgetGuard` | 预算守卫的 ToolExecutor 装饰器形态（按 memoryId 计数），与门面方案二选一 |
| `MediaTools` | 薄壳：稳定 `@Tool` 签名，实际生成委托 `MediaProviderRegistry`；新增厂商不动编排层 |
| `MemoryTools` | OpenViking 共享记忆 recall/save；`@ConditionalOnProperty(openviking.enabled)`；失败绝不抛异常，返回可读降级文案 |

### 4.4 search — 搜索治理

- `SearXNGSearchEngine`：实现 LangChain4j `WebSearchEngine`，桥接 SearXNG `/search?format=json`（官方无 SearXNG 模块）。治理内建于引擎：URL 去重（host+path）、snippet 截断、查询缓存。
- `SearchResultsSanitizer`：面向 WebSearchTool 渲染后纯文本的兜底治理（URL 去重 + 1200 字符截断 + 5 分钟 TTL 查询缓存，上限 64 条）。解析不出结构时原样截断，保证任何输入都有安全出口。

### 4.5 media — 媒体生成（可插拔 Provider）

```
MediaTools ──▶ MediaProviderRegistry ──▶ MediaProvider 实现
                启动时收集全部 Provider Bean，按能力(MediaCapability)分组索引，
                组内按 priority 升序；零能力 provider（凭证未配置）跳过注册。
                generate()：选 provider → 生成 →（图片可选）MediaStorageService 下载本地化
```

- `SenseNovaImageProvider`：SenseNova 文生图，b64/URL 双模式，产物本地化解决签名 URL 过期；尺寸从自然语言解析（4K/1:1/16:9/9:16 → 官方常量）。
- `LocalPptProvider`：LLM 生成大纲（防御式解析 + 数量钳制）→ Apache POI 渲染 .pptx，全程本地无外部依赖。
- 新增厂商 = 配置块（`media.providers.<name>`）+ 一个 `MediaProvider` 实现，注册表自动路由。

### 4.6 memory — 记忆体系（双层）

| 层 | 实现 | 作用域 |
|---|---|---|
| 会话记忆 | `MessageWindowChatMemory(20 条)` + `FileChatMemoryStore`（JSON 落盘 `{storage}/memory/{sessionId}.json`，带进程内读缓存） | 单会话多轮上下文 |
| 共享记忆 | `OpenVikingClient`（仅封装两条实测契约：语义检索 `POST /api/v1/search/search`、写入 `POST /api/v1/sessions/{sid}/messages`）+ `MemoryTools` 工具暴露 | 跨会话团队知识 |

OpenViking 客户端错误策略：任何失败不抛异常——search 返回空列表、save 返回 false，由调用方降级，绝不污染工具链。

### 4.7 config + hqai — 配置与网关接入

- **`AiConfig` + `HqaiHttpClient`（关键决策）**：LangChain4j 的 `OpenAiChatModel` 会在 baseUrl 后无条件追加 `/chat/completions`（字节码硬编码），而 HQAI 透传端点路径固定为 `/api/v1/ai/chat/passthrough`、不吃这个后缀。解法：实现 LangChain4j `HttpClientBuilder`，自定义 `HqaiHttpClient` 在 HTTP 层**整体重写 URL** 到透传地址，并注入 `X-API-Key`/`X-Secret-Key` 自定义头（非 Bearer），无需本地代理转发。底层零额外依赖（JDK HttpClient + LangChain4j 自带 SSE 解析器）。
- **`McpConfig`**：`StreamableHttpMcpTransport`（协议 2025-11-25），按 server 条件化建 Bean，`McpToolProvider` 聚合且 `failIfOneServerFails=false`——单个 server 故障不影响其余工具。
- **`DependencyHealthChecker`**：四类依赖独立探活（2s 超时，单项失败不影响其它项）；LLM 只做配置级检查（真实补全耗 token 交给运行时）；MCP 连接成功但工具清单为空即报异常（fail-fast）。整体判定：全 UP=UP；LLM 可用但有 DOWN=DEGRADED；LLM 不可用=DOWN。
- 其余：`CorsConfig`（跨域）、`WebMvcConfig`（`/files/**` 静态映射上传产物）、`GlobalExceptionHandler`（统一错误响应）、`SearchConfig`（SearXNG Bean，条件装配）、`MediaProperties`（媒体配置类型化绑定）。

## 5. 关键设计决策

### 5.1 意图路由：规则优先，LLM 兜底，三级降级

规则命中零成本、零延迟、行为可预期，覆盖绝大多数显式表达（带文件 / 调研词 / 媒体词）；自然语言与延续性表达（"换个颜色""再来一张"）交给 LLM 分类并融合生图上下文。降级链：LLM 输出解析失败 → 短句粘滞判定（≤20 字、无聊天信号词、5 分钟窗口内）→ 默认 SIMPLE_CHAT。任何路径都有确定出口，且全链路记录 trace 与遥测。

### 5.2 防御式解析：LLM JSON 输出的多级回退

`LlmOutputParser.parseLlmJson` 四级回退：① 直接解析 → ② 剥 markdown 围栏 → ③ 正则抽取第一个括号平衡的 `{}` 块 → ④ 尾逗号/中文引号规范化后重试。全部失败返回 null 由调用方走降级路径。所有 LLM 结构化输出（意图分类、PPT 大纲）统一走此通道，字段级再做 `validString` 长度钳制（如生图 prompt ≤500 字，防超长打爆媒体 API）。

### 5.3 循环硬终止：预算守卫内建于工具

Agent 循环失控（无限搜索）靠**工具层硬约束**而非系统提示词：`GuardedSearchTool` 按会话计数，超 `agent.research.max-searches`（默认 8）后不再执行真实搜索，返回"【系统提示】请立即基于已获取信息收敛输出"。配合 `maxToolCallingRoundTrips=12` 双保险。

### 5.4 会话互斥 + 有界资源

同会话 tryLock 互斥（防并发写坏记忆）；SSE 线程池有界（防长连接 OOM）；SseEmitter 5 分钟超时覆盖长调研；意图分类 LLM 调用计遥测延迟。

### 5.5 温度分档

按链路配置采样温度：chat 0.5 / research 0.2 / docqa 0.2 / classify 0.0（贪心，保证分类可复现）。`hqai.profiles.*` 配置化，环境变量可覆盖。

### 5.6 双层记忆的取舍

会话记忆落 JSON 文件而非数据库：单机 demo 规模下读写简单、随会话删除原子清理；共享记忆走 OpenViking 服务而非本地向量库：团队级复用、语义召回质量交给专门系统。窗口裁剪语义由 `MessageWindowChatMemory` 保证，落盘即最终状态。

### 5.7 SSE 的工程细节

前端不用 `EventSource`（不支持 POST body），用 fetch + ReadableStream 手工按 SSE 协议逐行解析；客户端防重入（上一条流未结束忽略新提交）+ AbortController 可取消。服务端事件载荷统一 fastjson2 序列化 + UTF-8 media type 双保险，规避 Spring SSE 通道中文乱码的已知坑。

## 6. 前端架构

```
src/
├── App.tsx                → ChatWindow 单页入口
├── components/Chat/
│   ├── ChatWindow.tsx     → 组装：Sidebar + MessageList + InputArea
│   ├── Sidebar.tsx        → 会话列表（切换/新建/删除，删除同步调服务端清记忆）
│   ├── MessageList/Item   → 消息渲染（react-markdown + GFM + 代码高亮）
│   ├── ToolTrace.tsx      → tool_call/tool_result 决策链可视化
│   ├── InputArea.tsx      → 输入 + 文件上传
│   └ Lightbox.tsx         → 图片预览
├── hooks/useSSE.ts        → fetch+ReadableStream SSE 解析、AbortController、防重入
├── stores/chatStore.ts    → zustand：消息/会话状态；localStorage 持久化（隐私模式降级内存态）
├── api/client.ts          → axios 实例（/api/v1/comate），统一错误提取拦截器
└── types/index.ts         → Message / ToolCall / ChatRequest / SsePayload 类型契约
```

状态流：`InputArea → useSSE.streamChat → store(addMessage 占位) → SSE 事件逐条更新（appendToMessage / addToolCall / updateToolCall / media）→ done 关流`。会话元数据与消息分别按 `chat-demo-sessions` / `chat-demo-msgs-{id}` 键落 localStorage，刷新即恢复。

## 7. 外部依赖与降级矩阵

| 依赖 | 启用条件 | 不可用时行为 |
|---|---|---|
| HQAI 网关 | 必需（凭证注入） | 回退公共 demo 端点；流式降级为同步+分句推送 |
| SearXNG | `searxng.enabled`（默认 true，但 Bean 装配需可达） | RESEARCH 链路仅靠 MCP/LLM 自身知识；健康自检标 DEGRADED |
| MCP Server | `mcp.servers.*.enabled` | `failIfOneServerFails=false`，其余工具照常；健康自检分项 DOWN |
| SenseNova | `SENSENOVA_API_KEY` | 图片生成返回失败文案（不抛 500） |
| OpenViking | `openviking.enabled=true` | MemoryTools 不注册；recall/save 永不抛异常 |

设计原则：**可选依赖缺席不阻断启动，功能按链路降级为可读文案；核心链路（LLM 对话）始终可用**。

## 8. 可观测性

- **意图遥测**（`/metrics`）：各意图命中分布（区分规则/LLM 来源）、LLM 兜底次数、解析失败次数、调用失败次数、分类平均耗时。进程内 LongAdder 聚合，无外部监控依赖。
- **决策链 trace**：意图判定（intent + reason + sessionId）与媒体生成（descLen/success/providerErr）结构化 INFO 日志，单条可追溯一次路由决策。
- **深度健康**（`/health/deep`）：LLM/SearXNG/OpenViking/MCP 分项 UP/DOWN/DISABLED + detail，聚合判定 UP/DEGRADED/DOWN。
- **客户端断开识别**：broken pipe / connection reset 及中文变体归为 debug，避免断连刷错误日志。

## 9. 安全设计

- **路径穿越防护**：上传文件路径统一经 `FileStorageService.resolve` 解析，校验绝对路径不逃逸存储根目录。
- **上传白名单**：仅 .pdf/.docx/.pptx/.txt；multipart 上限 100MB。
- **凭证管理**：全部走环境变量（`.env` 不入库，`.env.example` 提供模板）；HQAI 用自定义头而非 Bearer，占位 apiKey 不泄露真实值。
- **Prompt 注入面控制**：文档解析文本截断 5 万字符；LLM 结构化输出全部经防御式解析 + 字段长度钳制；研究链路工具面收敛（仅搜索 + 记忆 + MCP）。

## 10. 测试策略

`backend/src/test` 共 30 用例（`mvn test` 全绿），按生产级关注点分布：

| 测试 | 覆盖 |
|---|---|
| `LlmOutputParserTest` | 围栏剥离 / 平衡块抽取 / 尾逗号与中文引号规范化 / 长度钳制 |
| `SearchBudgetGuardTest` | 预算计数、超限降级提示、会话清理 |
| `SearchResultsSanitizerTest` | URL 去重 / 截断 / 缓存 / 结构异常安全出口 |
| `LocalPptProviderTest` | PPT 生成与容错（大纲解析失败钳制） |
| `SenseNovaImageProviderTest` | 请求组装 / 双模式响应 / 失败降级 |
| `OpenVikingClientTest` / `MemoryToolsTest` | 契约解析 / 降级语义（失败不抛异常） |
| `IntentEvalTest` | 意图分类评测集（易混淆样本："图神经网络是什么"→chat 等） |

构建约束：**必须 JDK 21**（JDK 25 下 Lombok 注解处理器静默失效，表现为大量"找不到符号"）。

## 11. 已知限制与演进方向

1. **单机存储**：记忆与产物落本地文件，无横向扩展能力；规模化需引入对象存储 + 集中式记忆库。
2. **无用户/租户隔离**：OpenViking 共享记忆全员可见；鉴权体系接入后需按用户隔离命名空间。
3. **遥测为进程内存量**：重启即失零；接 Micrometer/Prometheus 后可持久化。
4. **记忆遗忘/升格定时任务、MQE 多查询检索**：待 OpenViking 侧 API 支持后接入。
5. **Reflection 评审员循环**：成本较高，仅在质量敏感离线场景考虑。
6. **多 Agent 拆分**：当前单 Agent 四链路规模可控，暂不拆分；链路数继续增长时可按 RESEARCH / MEDIA 拆独立 Agent。
