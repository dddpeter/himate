# 数字员工 v2 完善计划（PLAN-V2）
>
> **状态：2026-10-26 已全部实施完成**（B1-B5 全批次：P0 修复、OpenViking 接入、PPT 生成、记忆持久化、多会话、12 个单测、README）。验收记录见 git 提交与目标审计。

> 基线：2026-10-26 已跑通同步/流式聊天、文档问答、SearXNG 调研、SenseNova 画图。
> 目标：修复全部已知缺陷、补齐核心功能至完整级别、接入 OpenViking 共享记忆。

---

## 一、现状与差距

| 功能 | 现状 | 差距 |
|------|------|------|
| 聊天（同步/流式/SSE 工具事件） | ✅ 已验证 | 无 |
| 文档问答（PDF/Word/PPT/TXT） | ✅ | 无 |
| 调研（远程 SearXNG + 3 轮约束） | ✅ | 无 |
| 图片生成（SenseNova） | ✅ | API Key 硬编码在 application.yml |
| TTS | 无 provider，返回降级提示 | 保持降级（无可用凭证），文案优化 |
| PPT 生成 | 无 provider，返回降级提示 | **真实现**：LLM 大纲 + POI 渲染 .pptx（纯本地零外部依赖） |
| 会话记忆 | 内存 20 条窗口，重启丢失 | **持久化**：JSON 落盘 ChatMemoryStore |
| 多会话管理 | 前端单会话（localStorage 存 sessionId） | **多会话 UI**：列表/新建/切换/删除 |
| OpenViking 共享记忆 | ❌ 未接入 | **核心新增**（API 已实测：1933 端口 search/messages） |
| 测试 | ❌ 零测试 | 关键纯逻辑单测 + 上下文装载测试 |
| 安全 | SenseNova key 硬编码 | 环境变量化，默认禁用 |
| 健壮性 | SSE 断连刷 ERROR 日志；upload 无空文件校验 | 降噪 + 校验 |

---

## 二、P0 缺陷修复（安全与健壮性）

### P0-1 凭证默认值全面清理（评审 F-2/F-3/F-6）
- `application.yml`：`SENSENOVA_API_KEY`、`HQAI_KEY_ID`、`HQAI_SECRET_KEY` 默认值全部改空（现状 `APPxxx/xxx` 占位使 `useHqai()` 恒 true，降级链路已失效）
- `SenseNovaImageProvider`：构造时校验 key 为空则不注册能力（capabilities 返回空 Set），`MediaProviderRegistry` 构造时跳过零能力 provider 并打 INFO 日志
- `MediaTools.resolve()` 失败链路：不再返回 `placehold.co` 外部占位图，改为文字提示（评审：无外网时是坏图）
- **密钥轮换**：已泄漏的 SenseNova key 需在控制台作废重签（人工操作，README 标注）
- **验收**：不设任何凭证环境变量启动成功且日志提示未注册；设置后功能正常

### P0-2 SSE 断连日志降噪（评审 F-12：三处落点）
- 新增统一判定 `isClientDisconnect(IOException)`（message 含 `Broken pipe`/`Connection reset`/`connection was aborted`）→ debug 级；其余保持 error
- 应用到三处：Controller SSE_EXECUTOR catch、Service chatStream 外层 catch、streamToken onPartialResponse
- **验收**：curl 中断流式请求，日志无 ERROR 级堆栈

### P0-3 upload 校验（评审 F-13：仅补空文件）
- `file.isEmpty()` → 400 `{"error":"文件为空"}`
- 另：白名单移除 `.doc/.ppt` 老格式（解析器仅支持 OOXML，允许上传必然解析失败；评审新发现）；错误信息引导转存 docx/pptx
- **验收**：上传 0 字节与 .doc 文件均返回 400

### P0-4 全局异常处理
- 新增 `GlobalExceptionHandler`（@RestControllerAdvice）：兜底 500 → 统一 JSON `{error}`；`@RequestBody` 缺失/非法 → 400 `{"error":"..."}`
- **验收**：`POST /chat` 缺 message 字段 → 400 + `{"error":...}` JSON（非堆栈）

---

## 三、P1 OpenViking 共享记忆接入（核心）

### 实测 API（dev 模式，http://localhost:1933）
- 语义检索：`POST /api/v1/search/search` `{"query":"...","limit":N}` → `result.memories[]{uri,score,abstract}`
- 记忆写入：`POST /api/v1/sessions/{sessionId}/messages` `{"role":"assistant","content":"..."}` → auto-commit 自动提取长期记忆

### 新增组件
| 类 | 职责 |
|----|------|
| `memory/OpenVikingClient` | RestClient 封装：`search(query, limit)` / `saveMessage(role, content)`；超时 10s；失败返回空/抛受检异常由调用方降级 |
| `memory/MemoryTools` | `@Tool recallSharedMemory(query)`：召回 top5（返回 uri+score+abstract 摘要串）；`@Tool saveSharedMemory(content)`：用户明确要求记住时写入。@Tool 描述中约束 LLM 使用时机 |
| `config/OpenVikingProperties` | `openviking.base-url / enabled / search-limit / session-prefix`，默认 `enabled=false` |

### 挂载点（评审 F-1：前端仅走流式，必须覆盖 4 处）
- **同步**：SIMPLE_CHAT 与 RESEARCH 的 AiService 注册 `MemoryTools`
- **流式**：`chatStream` 的 SIMPLE_CHAT 与 RESEARCH 两处 `builder.tools(memoryTools)`
- 注入用 `ObjectProvider<MemoryTools>`（openviking.enabled=false 时 Bean 不存在）
- 系统 @SystemMessage 补充记忆使用指引；RESEARCH 提示词改写（评审 F-11）：「搜索类工具（searchWeb 等）≤3 次；recallSharedMemory/saveSharedMemory 不计入搜索次数，仅在确有必要时调用」，RESEARCH 的 `maxToolCallingRoundTrips` 10→12
- 顺手优化：流式 RESEARCH 每请求重建 AiService → 改为缓存实例（评审机会点）
- 工具调用自动出现在前端 ToolTrace（已有 beforeToolExecution/onToolExecuted SSE，零前端成本）

### 错误策略（评审 F-14：绝不向工具链抛异常）
- search 失败 → 返回空结果 + WARN 日志；save 失败 → 返回「记忆服务暂不可用」字符串
- RestClient 配 `SimpleClientHttpRequestFactory` 显式连接/读超时（10s）

### 已知风险边界（README 标注，评审 F-15）
- OpenViking dev 模式免鉴权，共享记忆无用户隔离：任何用户写入的信息对所有人可召回
- LLM 自觉调工具存在波动（F-16）；若验收不稳定，备案「预注入式召回」（每轮先 search top-N 注入 system prompt）作为 fallback

### 验收（含流式路径）
- 前置 seeding：先 curl 向 OpenViking 写入「SearXNG 部署在 hqins-PC 10.16.11.90:18080」
- 同步 + **流式（前端 UI 主通路）**各问一次「你还记得 SearXNG 部署在哪吗」→ ToolTrace 可见 recallSharedMemory → 答出 10.16.11.90
- 说「记住：我们团队的演示环境是 chat-demo-ep」→ 随后新会话 search 能召回该内容
- 降级：openviking.base-url 指向错误地址 → 聊天正常、日志 WARN、工具返回空/提示

---

## 四、P2 功能补齐

### P2-1 PPT 真实生成（本地 POI，零外部依赖）
- 新增 `media/provider/LocalPptProvider`：
  1. 调 `chatModel` 生成结构化大纲（title + slides[]{title, bullets[]}，JSON，受控提示词）
  2. POI XSLF 渲染 .pptx（标题页 + 内容页，统一简洁样式）
  3. `FileStorageService` 存储 → 返回 `/files/` URL
- **编排层改造（评审 F-4）**：`handleMedia` ppt 分支 `setFileUrl+setFileName`；流式分支发 `SseEvent.media("ppt", url)`（前端 PptCard 已就绪无需改）
- **流式体验（评审 F-17）**：生成前先推一条 status SSE 事件（「正在生成 PPT...」）
- 失败链路：LLM 大纲解析失败 → 降级返回 Markdown 大纲文本
- **验收**：前端输入「做个 PPT 介绍 LangChain4j」→ 收到 .pptx 下载卡片，文件可打开且含 3+ 页

### P2-2 会话记忆持久化（后端）
- 新增 `memory/FileChatMemoryStore`（实现 LangChain4j `ChatMemoryStore`）：JSON 落盘 `{storage.local-path}/memory/{sessionId}.json`（复用配置，评审 F-10），序列化用 LangChain4j 内置 `ChatMessageSerializer/Deserializer`
- `memoryFor` 改用持久化 store；保留 20 条窗口语义
- **验收**：对话 → 重启后端 → 同 sessionId 继续对话能记住上文

### P2-3 多会话管理（前端）
- `chatStore`：会话数组持久化 localStorage（id/title/lastMessage/createdAt），`newSession/switchSession/deleteSession`；每会话仅存最近 100 条防 5MB 触顶（评审）
- `Sidebar`：会话列表区（可折叠）+ 新建按钮；切换时加载对应历史消息（消息体按 sessionId 分键存 localStorage）
- 删会话同步清理后端：新增 `DELETE /api/v1/digital-employee/sessions/{id}`（删记忆 JSON 文件，评审 F-5）
- **验收**：建两个会话各自对话 → 刷新页面历史完整 → 切换上下文正确 → 删除后前后端数据均消失

### P2-4 媒体降级文案统一（含 TTS，评审 F-7 修正现状描述）
- TTS/图片等无 provider 或失败时，统一返回文字提示（不返回外部占位图 URL、不报错）
- **验收**：输入「把这段话转成语音」→ 收到明确文字提示，不出现音频组件/坏图

---

## 五、P3 质量保障与文档

### P3-1 单元测试（JUnit5 + MockWebServer，评审 F-8/F-13）
- pom 新增 `com.squareup.okhttp3:mockwebserver`（test scope）
| 测试类 | 覆盖 |
|--------|------|
| `IntentClassifierTest` | 意图规则边界（file 优先/关键词/默认；先提取 classifyIntent 为可测草元） |
| `MediaProviderRegistryTest` | 无 provider 降级、priority 路由、空 key provider 跳过 |
| `SearXNGSearchEngineTest` | 结果映射/过滤（MockWebServer） |
| `OpenVikingClientTest` | search/save 请求构造与响应解析、超时降级（MockWebServer） |
| `LocalPptProviderTest` | 大纲 JSON 解析、非法 JSON 降级 |
| `SseEventTest` | 事件序列化 UTF-8 |

### P3-2 上下文装载测试（评审 F-9）
- `DigitalEmployeeApplicationTests.contextLoads`：无任何凭证环境变量 + `storage.local-path` 指向 `@TempDir`，启动成功（验证降级链路）
- 注：`mvn test` 须用 JDK 21（JDK 25 Lombok 不兼容）

### P3-3 文档
- 重写 `README.md`：架构图、功能清单、启动方式（含 OpenViking/SearXNG/HQAI/SenseNova 环境变量表）、共享记忆无隔离风险边界、泄漏 key 轮换提醒
- `AGENT_INSTRUCTIONS.md` 标记废弃指向 README（历史文档不删）
- **验收**：按 README 从零启动可复现

---

## 六、实施顺序与里程碑

| 批次 | 内容 | 验证 |
|------|------|------|
| B1 | P0 全部（含 HQAI 占位凭证清理、.doc/.ppt 白名单移除，评审 F-2/F-18） | 无凭证启动 + 异常请求 + 中断流式 |
| B2 | P1 OpenViking（含流式挂载 + 提示词改写） | 同步与流式双路径端到端（真实 OpenViking） |
| B3 | P2-1 PPT（含编排层）+ P2-2 记忆持久化 + DELETE 会话接口 | .pptx 可打开 + 重启续聊 |
| B4 | P2-3 多会话前端 + P2-4 降级文案 | UI 手动验证 + 刷新持久化 |
| B5 | P3 测试与文档 | `mvn test`（JDK 21）全绿 + README 演练 |

## 七、非目标（明确不做）

- TTS 真实接入（无可用凭证；SenseNova TTS 为异步任务流，复杂度不值）
- 用户认证/多用户隔离、Redis、RAG 向量库（PLAN.md 扩展点，另行立项）
- MCP search/database server 的启用（配置保留）
- 流式 RESEARCH 的 SSE 工具事件（已实现，不重做）
