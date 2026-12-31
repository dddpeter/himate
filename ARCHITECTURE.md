# HiMate 架构设计文档

> 版本：v2.1（2026-12-04） · 适用代码：backend `0.4.7`（Spring Boot 3.4.1 / Java 21 / LangChain4j 1.18）
>
> 旧名 CoMate（v1.0，2026-12-03）已随平台化演进更名 HiMate；本文档已按 v3 现状全面修订。
>
> 配套文档：[README.md](./README.md)（使用指南）、[2026-12-04-PLAN-V3.md](./docs/plans/2026-12-04-PLAN-V3.md)（平台化计划与现状盘点）、[2026-12-04-PLAN-PRODUCTION.md](./docs/plans/2026-12-04-PLAN-PRODUCTION.md)、[2026-12-04-PLAN-V2.md](./docs/plans/2026-12-04-PLAN-V2.md)

## 1. 项目定位

HiMate 是一个**单 Agent、多链路**的个人智能体（Personal Agent）聊天系统。一次用户消息经「意图路由」分发到四条链路之一：

| 链路 | 能力 | 关键依赖 |
|---|---|---|
| SIMPLE_CHAT | 多轮流式对话、知识问答 | LLM（必需） |
| RESEARCH | 联网调研，输出带来源的结构化报告 | LLM + 搜索引擎（SearXNG/Tavily 可选）+ WebFetch + MCP（可选） |
| FILE_QA | 上传 PDF/Word/PPT/TXT 后基于文档问答 | LLM（本地解析） |
| MEDIA_GENERATION | 文生图 / TTS / PPT 生成 | SenseNova（可选）/ 本地 POI |

贯穿四条链路的横切能力：**模型档案**（SQLite 存储，前端动态增删改）、**会话记忆**（自动压缩 + JSON 落盘）、**本机用户记忆**（USER.md / MEMORY.md）、**团队共享记忆**（OpenViking，可选）、**Agent Skills**（目录式技能）、**多窗口观看**（StreamHub）、**可观测**（意图遥测 + 决策链 trace）、**深度健康自检**。

### 1.1 技术栈

| 层 | 选型 |
|---|---|
| 后端框架 | Spring Boot 3.4.1（Web MVC + SseEmitter，未用 WebFlux） |
| Agent 框架 | LangChain4j 1.18（AiServices / @Tool / MCP / ChatMemory） |
| LLM 接入 | 三协议：OpenAI 兼容 / Anthropic / HQAI 透传网关（X-API-Key/X-Secret-Key）；模型档案存 SQLite，运行时动态构建 |
| 文档解析 | Apache PDFBox 3.0.3（PDF）、POI 5.3.0（Word/PPT） |
| 前端 | React 18 + TypeScript + Vite 5，状态 zustand 5，SSE 用原生 fetch + ReadableStream |
| 存储 | SQLite（`~/.himate/db/himate.db`：sessions / messages / app_config，WAL）+ 文件系统（上传产物 `/data/files`、会话记忆 JSON、用户记忆 MD） |

## 2. 总体架构

```
React 18 + Vite (5173)                Spring Boot 3.4 (8080)
┌─────────────────────┐   /api 代理   ┌──────────────────────────────────────────┐
│ ChatWindow          │ ───────────▶ │ HiMateController (REST + SSE)            │
│  ├ Sidebar(会话)    │              │   /chat  /chat/stream  /chat/stream/join │
│  ├ MessageList      │ ◀─── SSE ─── │   /sessions  /sessions/{id}/messages     │
│  │  └ ToolTrace     │              │   /model-profiles  /upload               │
│  └ InputArea        │              │   /health/deep  /metrics  /config/{key}  │
│ useSSE(fetch+stream)│              └──────────────┬───────────────────────────┘
│ chatStore(zustand)  │                             ▼
│ 多窗口同步观看        │              ┌──────────────────────────────────────────┐
└─────────────────────┘              │ HiMateService（编排核心）                  │
                                     │  1. 意图分类：规则否决 → LLM 语义 → 关键词兜底 │
                                     │  2. 会话互斥锁 + ThreadLocal 会话绑定       │
                                     │  3. 经 AssistantRegistry 路由 assistant   │
                                     │  4. StreamHub 广播（多窗口接入/重放）        │
                                     └───┬──────────┬──────────┬──────────┬─────┘
                                         ▼          ▼          ▼          ▼
                                       CHAT      RESEARCH    FILE_QA     MEDIA
                                         └─────┬────┴────┬─────┘           │
                                              ▼         ▼                 ▼
                                    ┌────────────┐ ┌──────────┐  ┌─────────────────┐
                                    │ SearXNG    │ │Document  │  │MediaProvider    │
                                    │ SearchEngine│ │Tools     │  │Registry         │
                                    │ +Sanitizer │ │(PDF/Word │  │ ├ SenseNova 图  │
                                    │ +Guarded   │ │/PPT/TXT) │  │ └ LocalPpt POI  │
                                    │ SearchTool │ └──────────┘  └─────────────────┘
                                    └────────────┘
横切：AssistantRegistry(档案×链路×同步/流式) · ModelFactory+ModelProfileCatalog(动态建模) ·
      AutoCompactingChatMemory(自动压缩) · UserMemoryTools(本机记忆) · MemoryTools(OpenViking) ·
      McpClients(mcp.json) · SkillRegistry(Agent Skills) · SessionMetaStore(SQLite 收口) ·
      StreamHub(多窗口) · IntentTelemetry · DependencyHealthChecker · HookRegistry(hooks.json 策略闸)
```

### 2.1 桌面形态（desktop/，Electron 壳 + Java sidecar）

桌面版不改变上图架构：Electron 主进程（`desktop/electron`）只负责窗口/托盘/单实例/sidecar 生命周期，窗口直接加载 Spring 伺服的 `http://127.0.0.1:<port>/`——UI 与 API 同源，壳层 IPC 仅开两个口子（打开外链、另存为），前端与后端代码零改动；数据布局 `~/.himate` 与既有安装共用。**点 X/Alt+F4 不退出**：窗口隐藏到系统托盘、后端继续在后台跑（首次隐藏弹一条系统通知提示），托盘左键单击恢复窗口、右键菜单可显示/退出（退出统一回收 sidecar）。决策记录见 `docs/plans/PLAN-20261229-110347-Electron 外壳迁移计划.md`。**jar+bat 打包链路（scripts/package + build-package.sh）已于 2026-12-05 退役，桌面版为唯一分发形态**；下文 config.bat/start.bat 指既有旧安装的文件，用于共存迁移语境。

> **壳史**：2026-12-29 之前为 Tauri 2（WebKitGTK），因 Linux/Wayland 下高 CPU 迁到 Electron。后经实测证实真因是前端 `.chat-main` 的**全屏 `backdrop-filter`**（每帧对整屏做 16px 高斯模糊，两套引擎都烧 50%+），迁移并未解决该问题；Tauri 壳已于同日**彻底移除**（代码留 git 历史与 `backup/tauri-main-20261229` 分支）。

- **启动链路**：壳从固定端口 18089 起依次向上探测（18089–18098），首个可用即用——外部集成（A2A 协作 / metric 采集）按 18089 配置，冲突顺延仍落在可预期小范围（`0.0.0.0` wildcard 探测；段内全占则启动失败并弹系统通知，每次顺延留日志）→ 用内置 jlink 运行时拉起 `java -jar himate-app.jar --server.port=<p>`（stdout/stderr → `~/.himate/logs/desktop-sidecar.log`）→ 隐藏窗口先显示本地兜底页（`desktop/dist/index.html`）→ 裸 TCP 探测 `/api/v1/himate/runtime/ready`（120s 超时；sidecar 提前退出则带退出码快速失败）→ 就绪后导航主窗口。绑定范围（仅本机 `127.0.0.1` / 局域网 `0.0.0.0`）由后端「设置 → 运行环境 · 服务监听」管理：存 SQLite `app_config`（键 `server.network.mode`），`NetworkSettings`（`WebServerFactoryCustomizer`）在容器创建期套用、重启生效；回环过滤 `LocalOnlyFilter` 动态跟随该配置（切「仅本机」立即拒绝外部来源，切「局域网」待重启绑定放开后放行）
- **停机语义**：spawn 后 sidecar 即入壳内 state，失败路径与窗口全关/退出统一回收（kill + wait），不留孤儿 JVM；启动前还会按 `--server.port` 扫描并清掉历史残留的孤儿 sidecar。Windows 强杀不走 Spring shutdown hook，SQLite 可崩溃恢复，与「关掉 jar 控制台」同级容忍，优雅停机留阶段 3
- **打包分发**：`.github/workflows/desktop.yml` 三平台矩阵（Windows NSIS setup.exe / macOS DMG / Linux deb），流水线：前端构建 → 产物拷入 jar 静态资源 → fat jar → 全模块 jlink 运行时（**不能带 `--strip-native-commands`**，它会把 bin/java 启动器剥掉，sidecar 起不来）→ `electron-builder --<platform>`；`extraResources` 把 `resources/`（jar + jlink runtime）与 `build/icons/512x512.png` 打进产物，落 `<resourcesPath>/resources/...` 与 `<resourcesPath>/icon.png`；**版本单一真源为 `desktop/package.json`**（安装包命名/探活期望值/「关于」弹窗同源）；v1 不签名，SmartScreen/Gatekeeper 提示属预期
- **实例配置（desktop.env）**：jar 旁可选 `resources/desktop.env`（对位 jar+bat 版 config.bat）——`KEY=VALUE` 注入 sidecar 环境变量（`HIMATE_DB_PATH`→`himate.db.path`、`STORAGE_LOCALPATH`、`HIMATE_MEMORYDIR`、`HIMATE_LOGDIR` 等 relaxed binding），`JAVA_ARGS=` 追加 JVM 参数（置于 -jar 前）；桌面版与 bat 版可共存同一安装目录、共用同一套 `data\`（同一数据库勿双实例同写）
- **本机开发**：Node 18+ 即可，无需 Rust/MSVC；先组装 `desktop/resources/`（jar + jlink 运行时，`bash desktop/build-deb-electron.sh` 会自动做），再 `cd desktop && npm install && npm run electron`（打 `HIMATE_DESKTOP_JAVA` / `HIMATE_DESKTOP_JAR` 指向本机 JDK 与后端 jar）；打包装机 `bash desktop/build-deb-electron.sh --install`，一条龙见 `scripts/quick-deploy.sh`；Windows 本机对应 `bash desktop/build-win-electron.sh --install`（产物 NSIS setup.exe，`--skip-build` 复用已组装的 `desktop/resources` 只重打包）

## 3. 请求处理流程（流式链路为例）

```
POST /chat/stream
  │
  ▼
Controller：创建 SseEmitter(超时 5min)，提交到有界 SSE 线程池(4~32)
  │
  ▼
HiMateService.chatStream
  ├─ ensureSession：无 sessionId 则生成 UUID
  ├─ CURRENT_SESSION_ID.set(sessionId)     ← ThreadLocal，供预算守卫读取
  ├─ tryLockSession：拿不到锁 → 推 error(SESSION_BUSY) + done，直接返回
  │
  ▼ classifyIntent(request)
  ├─ 带 filePath / 文档附件 ────▶ FILE_QA            （附件列表口径：多文档全解析，见下）
  ├─ 命中 RESEARCH_KEYS ───────▶ RESEARCH          （规则，0 token）
  ├─ 命中 IMAGE/SPEECH/PPT_KEYS ▶ MEDIA_GENERATION
  └─ 其余 ─▶ LLM 兜底分类（IntentClassifier，含生图上下文融合，
             输出经 LlmOutputParser 防御式解析，失败降级"短句粘滞"）
  │
  ▼ switch(intent)
  ├─ MEDIA_GENERATION：不走 LLM 流式 → handleMedia（原话描述先经 LLM 润色成完整生图
  │   提示词，LLM 融合/粘滞拼接路径跳过；过程以 tool_call/tool_result 事件透出，
  │   前端思考过程 UI 展示提示词与耗时）→ Registry 路由 → 推 media 事件
  ├─ FILE_QA：DocumentTools 解析(路径穿越校验+5万字截断，过程以 tool_call/tool_result 透出) → 注入模板 → TokenStream
  │   （2026-12-11：文档源认 attachments 列表——多文档逐份解析拼接，不再只认单个 filePath）
  ├─ RESEARCH：AssistantRegistry 取流式 assistant（MCP + GuardedSearchTool + MemoryTools + Skills）
  └─ SIMPLE_CHAT：AssistantRegistry 取流式 assistant（MemoryTools + Skills + UserMemoryTools）
  │
  ▼ streamToken(TokenStream)
  ├─ onPartialResponse → text 事件（StreamHub 同时广播给观看窗口）
  ├─ onPartialThinking → thinking 事件（推理模型原生思考流转发，此前该通道被丢弃）
  ├─ chatRequestTransformer（每轮应用，BiFunction 带 memoryId=sessionId）→ round 事件 + usage(rounds)
  │   AgentRoundTracker 按会话计数 LLM 调用轮数；projectDocs/推理强度也按 memoryId 取值
  │   （流式第 2+ 轮请求构建在 HTTP 客户端回调线程上，ThreadLocal 会话态不可见）
  │   用户插话队列在此逐轮追加到出站请求尾部（/chat/interject 注入，不写记忆、
  │   不受 langchain4j replaceLast 影响；流收尾清理）
  ├─ beforeToolExecution → tool_call 事件（含轮次）；onToolExecuted → tool_result（含耗时）
  │   + progress 事件（搜索/抓取/工具轮数预算已用与上限）
  ├─ onIntermediateResponse → round_stat 事件（每轮 token/耗时小计）
  ├─ onCompleteResponse → usage 事件（token 用量 + rounds 权威轮数 + 总耗时）→ done 事件 → emitter.complete()
  └─ onError → 记日志 + 修复会话记忆（消息参数类错误时）→ error(UPSTREAM_PARAM_ERROR/UPSTREAM_FAIL/BUDGET_EXHAUSTED,
     detail 携带上游原始错误 body)；客户端断开降级为 debug 日志
  │
  finally：unlockSession + roundTracker/effortBySession/插话队列清理 + CURRENT_SESSION_ID.remove()
```

**多窗口观看**：流事件经 `StreamHub` 广播——后开窗口走 `/chat/stream/join` 接入实时流（先重放已生成正文保证画面连续），`/chat/streams/active` 列出活跃流供自动接入；观看端复用发起端的消息 id，多窗口合并天然去重。

**流式降级链**：未配置真实凭证时，公共 demo 端点的流式响应不支持中文（返回 `?`），系统自动降级为「同步调用 + 按句切分推送（40ms 间隔）」，保证 demo 场景可用；配置真实凭证后恢复逐 token 流式。

**消息序列容错（llm/ 包）**：严格网关（智谱 GLM 等）会拒绝畸形 messages 序列（1214「messages 参数非法」），典型诱因是工具链中途失败残留的不配对 tool_calls 与流式上游缺失 tool_call id。四层防线：
① `MessageSanitizer` 出站净化——null id 补齐、孤儿 tool 结果丢弃、未回应 tool_calls 补"被中断"合成结果、空白文本占位（幂等）；② `SelfHealingChatModel`/`SelfHealingStreamingChatModel` 装饰器（ModelFactory 为正式档案统一包上）——净化后仍被参数类错误拒绝时原样重试一次，再降级最小序列（SystemMessage + 最后一条 UserMessage）兜底；③ `AutoCompactingChatMemory` 在 add 时就地补齐缺 id、恢复历史与 LLM 失败后可 `sanitize()` 修复存量脏序列（防会话变砖）；④ 前端错误气泡对可重试错误码渲染「重试」按钮（重发上一条纯文本用户消息），detail 折叠展示原始错误。

## 4. 后端模块设计

代码根：`backend/src/main/java/top/dddpeter/himate/`

### 4.1 controller — 接口层

`HiMateController`（REST + SSE 主入口，`/api/v1/himate`）与 `ModelProfileController`（模型档案管理）。

- **有界线程池**：SSE 处理走独立 `ThreadPoolExecutor`（core 4 / max 32 / queue 64 / CallerRunsPolicy），防止长连接耗尽容器线程或 OOM。
- **SSE 编码**：`produces = text/event-stream;charset=UTF-8` 显式声明；`SseEvent` 统一用 fastjson2 序列化载荷后交 String converter 以 UTF-8 写出（Spring SSE 通道默认只注册 String converter，直接塞 Map 会触发异常路径导致中文变 `?`）。
- **错误协议化**：error 事件带类型化 code（SESSION_BUSY / FILE_PARSE / IMAGE_INVALID / UPSTREAM_PARAM_ERROR / UPSTREAM_FAIL / BUDGET_EXHAUSTED / TODOS_PENDING / USER_STOPPED / INTERNAL；BUDGET_EXHAUSTED=工具轮数预算耗尽，载荷带 rounds/roundsMax/autoResume/resumeGoal（任务链目标，前端自动续跑发「继续当前任务：<goal>」），进度已保留，前端按 code 区分提示与重试按钮；TODOS_PENDING=完成闸门拦截收尾，载荷带 autoResume 时为正常流转（续跑文案由服务端拼好放在 resumeMessage，带未完成项明细），不带时为停手提示；USER_STOPPED=用户停止后工具边界自杀收尾，前端静默重试路径感知）与可缺省的 detail（上游原始错误 body），前端按 code 区分提示与重试按钮。
- **上游瞬态重试**：流式模型装饰器（`llm/SelfHealingStreamingChatModel`）在尚未向下游输出时遇限流 / 服务出错 / 断连，按 `llm/LlmTransientRetry` 原地重试——等待 0.5 秒起逐次加倍、封顶 `agent.llm.backoff-max-ms`，带一成抖动，最多 `agent.llm.transient-retries` 次；耗尽才透传给外层续跑链路。每次重试向前端发 `notice{type:llm_retry}`，顶栏与消息流顶部显示「上游限流，N 秒后自动重试」。不读 `Retry-After`（非 2xx 响应头在 HTTP 客户端封装层拿不到），也不提供无上限重试。
- **真停止语义**：停止按钮置 `StopSignalRegistry` 停止信号，全部 @Tool 方法入口与长任务循环内经 `StopCheck.throwIfStopped` 检查，命中即抛 `UserStoppedException` 杀死 agent 循环——回合标 INTERRUPTED、锁即刻释放、上下文已落记忆（继续经断点续跑继承 task_goal）。前端撞锁（SESSION_BUSY/watching）走静默重试（1.5s×5，无横幅无排队态），不再有 90 秒排队与提示条。
- **端点清单**：`/chat`、`/chat/stream`、`/chat/stream/join`、`/chat/stream/cancel`、`/chat/streams/active`、`/sessions`（GET/PUT）、`/sessions/{id}`（DELETE/PUT）、`/sessions/{id}/messages`（GET/PUT）、`/config/{key}`（GET/PUT）、`/upload`、`/health`、`/health/deep`、`/metrics`；模型档案：`/model-profiles`（GET/POST）、`/model-profiles/{id}`（DELETE）、`/model-profiles/test`（连通性测试）、`/model-catalog/discover`（端点发现）；记忆管理（`MemoryController`）：`/memory/user-profile`、`/memory/longterm`（GET/PUT，8KB/16KB 钳制，保存后下一轮对话即时生效）、`/memories`（GET 检索代理 / DELETE 失败降级只读）；提示词模板（`PromptTemplateController`）：`/prompt-templates`（GET/PUT，只存用户增量，内置模板在前端，落 `~/.himate/prompt-templates.json`）；内嵌终端（`TerminalController`）：`/terminal/status`（GET，总闸状态）、`/terminal/enabled`（PUT，即时生效）；另有免认证存活探测（`HealthController`）：`GET /api/health`（AuthFilter 白名单，仅回显 status=UP，供外部监控/探活脚本；深度自检 `/health/deep` 仍需 token）。
- **内嵌终端（PLAN-TERMINAL）**：pty4j 伪终端 + 同源 WebSocket `/api/v1/himate/terminal/ws`（`TerminalWebSocketHandler`/`TerminalWebSocketConfig`），壳不开任何 Tauri IPC，远程页面无法触达原生能力。协议：上行 `auth{token,sessionId?}`/`input{data}`/`resize{cols,rows}`，下行 `auth{ok,error?}`/`data{data}`/`exit{code}`。浏览器 WS API 无法带 Authorization header，AuthFilter 仅豁免该路径的 header 校验，鉴权由 handler 首条消息强制补位：未鉴权 5 秒即断（POLICY_VIOLATION）、失败 NOT_ACCEPTABLE 即关；总闸默认关（`terminal.enabled`，设置 → 本地工具），并发会话上限 8，下行发送缓冲 512KB。PTY 由 `TerminalSession.spawn` 拉起（shell：auto=win pwsh 探测→powershell / unix `$SHELL`→bash；cwd 会话归属项目目录优先；TERM=xterm-256color/COLORTERM=truecolor；UTF-8 跨包截断重组），WS 断开或面板关闭即销毁 PTY，不留孤儿 shell。前端 xterm.js（canvas 渲染）底部多标签面板：顶栏图标点击开面板/新建标签（上限 8 对齐后端 MAX_SESSIONS），标签条可单独关闭（杀对应 PTY），面板收起保持全部会话，X/关面板结束全部；标签为内存态不持久化（PTY 不跨刷新存活），面板开关持久化 localStorage `himate.terminal.open`（默认关），Ctrl+` 切换面板。

### 4.2 service — 编排核心

| 类 | 职责 |
|---|---|
| `HiMateService` | 意图路由、会话互斥、StreamHub 装配、媒体粘滞上下文、SQLite 同步收口 |
| `AssistantRegistry` | AiService 实例注册表：按「模型档案 × 链路家族 × 同步/流式」构建并缓存 assistant |
| `ModelProfileCatalog` | 读取 SQLite 模型档案与默认档案指针（app_config），提供档案清单 |
| `ModelFactory`（config） | 按档案动态构建 ChatModel / StreamingChatModel（openai/anthropic/hqai 三协议） |
| `ContextWindowResolver` | 解析各模型上下文窗口（档案字段缺失时按模型名内置表兜底） |
| `StreamHub` | 会话流广播器：多窗口接入、正文重放、断连订阅者自动移除 |
| `IntentClassifier` | LLM 兜底分类器（无记忆无工具单轮调用），image 意图顺带产出融合上下文的完整生图描述 |
| `LlmOutputParser` | 防御式 JSON 解析（见 5.2） |
| `IntentTelemetry` | 意图分布 / 兜底率 / 解析失败率 / 分类延迟，进程内 LongAdder 聚合 |

**编排层关键机制：**

1. **AssistantRegistry 档案化缓存**：缓存 key 为 `profileId × family(CHAT/RESEARCH/DOCQA) × 同步/流式`，懒加载、上限 32 条。`profileId="default"` 时使用启动期 Bean（行为与档案化之前一致）；其余档案经 `ModelFactory` 动态构建。档案增删改时按 profileId 前缀失效，下次请求懒重建。research 家族挂载 `McpToolProvider`（轮数预算可配 `agent.tool.research-round-trips`，默认 200）+ `GuardedSearchTool` + `MemoryTools`；chat 家族挂 `MemoryTools` + `UserMemoryTools` + MCP 工具，缩小工具面降低误调用；技能清单经 `chatRequestTransformer` 注入 system message，温度按链路家族覆盖（research 0.2 / docqa 0.2 / chat 0.5 / 分类 0.0，界面可改），压缩保护当前回合（最后一条 UserMessage 起不进摘要区，摘要注入进行中任务）。**项目上下文**：会话归属带工作目录的项目时，项目主目录下的 AGENTS.md / CLAUDE.md / GEMINI.md / .cursorrules / .windsurfrules / .github/copilot-instructions.md / README.md 经 `ProjectDocsReader` 每请求实时读取并注入 system message（单文件 ≤8K 字符、整段 ≤20K、内容相同去重、>2MB 与非 UTF-8 跳过；transformer 只改请求副本，注入不落库不累积）。
2. **会话互斥**：`ConcurrentHashMap<String, ReentrantLock>` 按 sessionId tryLock，同会话并发请求立即返回 SESSION_BUSY，finally 必释放。防止并发写坏聊天记忆与粘滞状态。
3. **会话上下文传递**：`ThreadLocal<String> CURRENT_SESSION_ID` 把当前会话绑定到工具层（预算守卫按会话计数），请求结束必清理。
4. **图片粘滞窗口**：成功生图后 5 分钟内，无聊天信号词的短句（≤20 字）延续生图意图；LLM 分类产出的完整 prompt 存入 `pendingImagePrompts`，`handleMedia` 消费后移除。优先级：LLM 融合描述 > 粘滞拼接 > 原始消息。
5. **会话存储双轨**：前端 localStorage 缓存 + 服务端 SQLite 收口（`SessionMetaStore`）。`GET/PUT /sessions`、`GET/PUT /sessions/{id}/messages` 双向同步；`deleteSession` 级联清理内存缓存、落盘记忆、粘滞状态、预算计数与 SQLite 行。

### 4.3 tools — 工具层（LLM 可调用面）

| 工具 | 设计要点 |
|---|---|
| `DocumentTools` | PDF/Word/PPT/TXT 解析；路径经 `FileStorageService.resolve` 统一解析并**校验不得逃逸存储根目录**（防路径穿越）；单文档截断 5 万字符防爆上下文 |
| `GuardedSearchTool` | SearXNG 的显式门面：`@P(name="query")` 显式参数名（langchain4j 1.18 的 `WebSearchTool` 参数名反射回退为 `arg0`，部分模型传参对不上）；会话 ID 经 `@ToolMemoryId` 由框架注入（不依赖 ThreadLocal，流式异步线程下依然可靠）；内置**会话级搜索硬预算**（默认 8 次），超预算返回降级提示强制 LLM 收敛，而非依赖提示词软约束 |
| `SearchBudgetGuard` | 预算守卫的 ToolExecutor 装饰器形态（按 memoryId 计数），与门面方案二选一 |
| `ShellTools` | 本地命令执行：三层安全门（总闸 `tools.shell.enabled` SQLite / 运行模式 off·auto / `ShellGuard` 危险判定）；工作目录锁死在允许目录内；超时强杀（含子孙进程）；stdout/stderr 各 8KB 截断；环形历史入库；会话只读档（ask/plan）拦截。**危险判定分档（2026-12-26，PLAN-SHELL-GUARD-SEVERITY）**：`ShellGuard` 按破坏范围判 FATAL / GUARDED——FATAL（根/整盘/家目录/系统目录级不可逆破坏）硬拒无放行通道，GUARDED（关机/账户变更/注册表等）经 `ShellConfirmService` 登记确认、流式链路经 SSE `confirm_required` 推卡到发起会话窗口，用户批准即执行（审计留痕）、拒绝/超时（默认 60s）即拒；无会话上下文（同步重载等内部调用）保留硬拒；可写子代理内 GUARDED 直接拒绝回报主会话（主会话阻塞在 Task 上看不到卡）。判定流水线：剥 ssh 远端载荷 → fork 炸弹/自定义规则（整条命令）→ 引号感知分段 → 段内归一化（环境变量赋值/提权前缀 sudo·doas·su·runas/包装器 cmd·powershell·sh）→ 删除族/chmod/find 走 `ShellPathAnchor` 路径锚点判级 → 命令级规则表按平台选组（通用/Unix/Windows）→ 解析不清的段退回旧 30 条规则地板（只弹卡或放行，构造上不比旧版更松）。`fatal-patterns` 自定义硬拒规则（FATAL 分支的无害验证探针 `(?i)himate-fatal-probe`）、`fatal-hard-block=false` 调试逃生阀。确认卡 2026-12-09 改为聊天输入框上方浮卡（coworker ask-user 同款位置）：多条待确认时胶囊行切换、挂起期间输入框禁用、回执即消失；服务端待确认列表为唯一权威事实源（SSE 即时入队 + 3 秒对账轮询）。**Windows shell 选择（`ShellLocator`）**：`tools.shell.shell`（yml 首启默认 + SQLite，设置 → 本地工具可切，下一轮生效）= auto（按优先级探测：PATH 上的 bash——排除 System32 的 WSL 启动器 → PowerShell（PATH 或系统默认路径，argv 强制 `-NoProfile -NonInteractive` 且输出 UTF-8 修中文乱码）→ cmd 兜底）/ 关键字直选（不可用时沿链降级）/ 自定义可执行文件路径（按 `-c` 语法调用）；解析结果按配置值键控缓存，切换配置自动重探；执行摘要新增 `shell:` 行展示实际使用的 shell；非 Windows 恒用 `sh -c`。判定按命令文本匹配与 shell 种类无关，安全语义不变 |
| `MediaTools` | 薄壳：稳定 `@Tool` 签名，实际生成委托 `MediaProviderRegistry`；新增厂商不动编排层 |
| `MemoryTools` | OpenViking 共享记忆 recall/save；`@ConditionalOnProperty(openviking.enabled)`；失败绝不抛异常，返回可读降级文案 |
| `UserMemoryTools` | 本机用户记忆读写（见 4.6），模型可跨会话记住用户画像与长期事实 |
| `SkillTools` | Agent Skills 按需读取：模型经 `loadSkill` 读取技能正文，避免全部塞进上下文 |
| `FileTools` | 内置文件操作：`readFile`（带行号、可分段、二进制拒绝、单文件 ≤8MB、单次输出 ≤2 万字符）/ `listDir`（跳过 .git、node_modules 等）/ `grep`（正则，只扫 ≤2MB 文本文件、深度 ≤12、最多 200 条命中、**10 秒匹配总时限**——正则引擎每读一个字符经 `DeadlineCharSequence` 查截止时间，灾难性回溯跑不完就收手）/ `writeFile` / `editFile`（`old_text` 必须唯一匹配，行尾宽容，单文件 ≤8MB）。**LangChain4j 没有自带文件工具，这是自建的**，签名照 `@Tool` + `@P(name=)` 显式参数名，会话 ID 经 `@ToolMemoryId` 注入。权限：路径解析真实路径后必须落在本地命令的允许目录内；新建文件按最近已存在祖先的真实路径校验；**悬空符号链接（目标不存在）直接拒绝**——写入会跟随链接把文件建到链接指向处，不能像读类那样退回未解析路径；总闸关闭即全部拒绝。**先读后写**：覆盖或修改已有文件前，本会话必须读过它（6 小时内，按会话记）。**只有敏感文件写入才确认**（`.env*`、凭证/密钥/证书、`npmrc`/`netrc`/`gitconfig` 等、构建清单、可执行脚本，新建同样算），确认通知器**按会话持有**（`Map<sessionId, ConfirmNotifier>`，各会话的流可并发，全局单字段会互相覆盖/误摘），走 `ShellConfirmService` 的回执队列，`HiMateService` 经 SSE `confirm_required` 推给发起会话的窗口；其余写入直接执行 |
| `WebFetchTools`（web 包） | 网页抓取：HTTP 直抓（script/style 清洗 + flexmark 转 Markdown）→ 正文不足 200 字符或非文本类型时降级 Jina Reader（`r.jina.ai`，独立开关）；**SSRF 防护**（`UrlGuard`：仅 http/https、拒 userinfo、DNS 解析全部 IP 须公网，**重定向逐跳重校验**——手动跟随防 302 绕过）；GBK 乱码探测（`CharsetDetector`）；会话级抓取硬预算（默认 12 次，`@ToolMemoryId` 计数）；15 分钟 URL 缓存；挂 CHAT/RESEARCH，总闸运行时可切（SQLite） |
| `GitTools` | 内置 Git 工程能力，六个工具：读类 `gitStatus`（porcelain v2，未跟踪文件一律 `--untracked-files=all`，避免整目录被折叠成 `src/` 让模型看不见具体文件）/ `gitDiff`（scope=staged/unstaged/all，超 400 行自动降级为文件级统计）/ `gitLog`；写类 `gitStage` / `gitCommit` / `gitPush`。直接调 `git` 可执行文件（不经 shell，免转义与注入面），仓库用 `rev-parse --show-toplevel` 定位、路径必须落在本地命令的允许目录内。**`gitCommit` 双通道**：传 paths 时用**隔离索引**（`GIT_INDEX_FILE` 临时索引 + `read-tree HEAD` + add 指定路径 + commit），全程不碰用户真实暂存区；提交后按「快照 blob ≠ 提交前 HEAD blob」三态还原（用户自己 stage 的写回快照逐字节保住，没 stage 的同步到提交后 HEAD blob，HEAD 里没有的移除）——`git reset -- paths` 会丢掉别人 staged 的版本，故不用。不传 paths 才提交整个真实暂存区，空暂存区明确拒绝。敏感文件（`.env*` 等）与二进制拒绝提交；`--force`/`--hard`/`--amend` 不进参数面。**commit/push 均免确认**（2026-12-25 定案，与 Git 面板「按钮即确认闸」同口径；本地提交可 revert、推送可回退，靠提示词纪律约束；首次推送自动 `-u`，独立超时 300 秒——走代理时 120 秒不够），`gitStage` 只动本地索引故免确认。`gitStage`/`gitCommit` 按 toplevel 加 `ReentrantLock` 防并发索引污染，`gitPush` 不持锁。总闸跟随 `ShellSettings.enabled()`（与 `FileTools.gate()` 同款，不新增配置项）。git 失败原因**不匹配本地化文案**（git 按 locale 输出「不是 Git 仓库」），改为判 `rev-parse` 退出码 |

### 4.4 search — 搜索治理

- `SearXNGSearchEngine`：实现 LangChain4j `WebSearchEngine`，桥接 SearXNG `/search?format=json`（官方无 SearXNG 模块）。治理内建于引擎：URL 去重（host+path）、snippet 截断、查询缓存。
- `RoutingSearchEngine`：双引擎路由——按 `WebSearchSettings`（SQLite `app_config`，设置 → 联网）当前选择委托 SearXNG 或 Tavily（官方 `langchain4j-web-search-engine-tavily`），切换下一次搜索即生效；Tavily 引擎**惰性构建**（key 变更自动重建，改 key 无需重启）；选 tavily 未配 key 自动回退 SearXNG；两引擎均不可用返回空结果不影响启动。
- `SearchResultsSanitizer`：面向 WebSearchTool 渲染后纯文本的兜底治理（URL 去重 + 1200 字符截断 + 5 分钟 TTL 查询缓存，上限 64 条）。解析不出结构时原样截断，保证任何输入都有安全出口。

### 4.5 media — 媒体生成（可插拔 Provider，多实例）

```
MediaTools ──▶ MediaProviderRegistry ──▶ MediaProvider 实现
                索引两路：media_providers 表（工厂按 type 逐行构建，界面可增删改查）
                + 本地静态 Bean（local-ppt）；reload() volatile 整表替换，请求线程无锁读。
                generate()：default-provider（app_config，即时生效）→ priority → 注册顺序
                → 生成 →（图片可选）MediaStorageService 下载本地化
```

- `SenseNovaImageProvider`（PLAN-MEDIA-UI R1 工厂产物）：SenseNova 文生图，b64/URL 双模式，
  产物本地化解决签名 URL 过期；尺寸从自然语言解析。同一厂商可配多实例（不同账号/Key），
  「设置 → 媒体」管理：启停/优先级/默认/在线测试，保存即时生效；首启由
  `MediaEnvMigrator` 把 yml/env 配置迁入表（media_env_migrated 标记，之后 DB 唯一事实源）。
- `LocalPptProvider`：LLM 生成大纲（防御式解析 + 数量钳制）→ Apache POI 渲染 .pptx，全程本地无外部依赖。
- 新增厂商 = 一个 `MediaProviderFactory` + `MediaProvider` 实现（type 下拉预留 dall-e/wanx），
  注册表自动路由，前端无需改编排层。

### 4.6 memory — 记忆体系（三层）

| 层 | 实现 | 作用域 |
|---|---|---|
| 会话记忆 | `AutoCompactingChatMemory`（全文估算 token 超阈值同步摘要压缩 + 检查点归档可回溯，见 5.6）+ 400 条硬上限兜底（条数线 320 触发摘要，工具密集型会话在 1M 窗口下 token 线不可达） + `FileChatMemoryStore` JSON 落盘（进程内读缓存）+ SQLite `memory_checkpoints` 原文归档 | 单会话多轮上下文 |
| 本机用户记忆 | `UserMemoryStore`：`~/.himate/USER.md`（用户画像）与 `~/.himate/MEMORY.md`（跨会话长期记忆），设大小上限防膨胀，追加超限时提示模型精简合并；`UserMemoryTools` 工具暴露；管理界面经 `MemoryController` 读写 | 单机跨会话 |
| 共享记忆 | `OpenVikingClient`（语义检索 `POST /api/v1/search/search`、写入 `POST /api/v1/sessions/{sid}/messages`）+ `MemoryTools` 工具暴露 | 跨会话团队知识 |

OpenViking 客户端错误策略：任何失败不抛异常——search 返回空列表、save 返回 false，由调用方降级，绝不污染工具链。

**会话记忆生命周期**：记忆窗口与 assistant 由 `AssistantRegistry` 统一持有；30 分钟未访问的缓存条目由调度线程清理（`MEMORY_TTL_MINUTES=30`），落盘文件保留。压缩在记忆对象的 `add()` 内同步触发（估算超阈值即执行，会话级单飞），原文归档进 SQLite 检查点表，会话删除时级联清理。缺 id 的工具调用/结果在 add 时就地补齐（否则按 id 的压缩配对会静默失效），恢复历史与 LLM 失败后经 `sanitize()`（`llm/MessageSanitizer`）修复畸形序列，见第 3 节「消息序列容错」。

### 4.7 db — SQLite 存储底座

- `DbConfig`：库文件默认 `~/.himate/db/himate.db`（`himate.db.path` 可覆盖，支持 `~` 前缀），`CREATE TABLE IF NOT EXISTS` 幂等建表，开启 WAL + busy_timeout 支撑多线程读写。
- 表：`sessions`（会话元数据）、`messages`（消息历史）、`app_config`（KV 配置：默认档案指针等）。
- `SessionMetaStore`：会话/消息/配置的唯一收口，供会话同步端点与模型档案目录使用。
- `ProjectStore` + `projects` 表（会话分组 + 工作目录 + 环境变量）：`trusted` 列是**仓库信任门**（默认 1=信任）。未信任时 `ProjectDocsReader` 跳过约定文件（README 除外）、项目记忆与教训三类注入，只注 README 降权 + 提示行；开关经 `PUT /projects/{id}/trusted`，每请求实时读，**下一条消息起生效**。

### 4.8 skills — Agent Skills（目录式）

- `SkillRegistry` 扫描 `skills.dirs`（默认 `~/.agents/skills,~/.himate/skills`），每个技能一个子目录、解析 `SKILL.md` frontmatter（name/description）；名称匹配忽略大小写与空白。
- 技能**清单**（名称 + 截断到 160 字符的描述）经 `chatRequestTransformer` 注入 system message；模型按需经 `SkillTools.loadSkill` 读取正文，技能提到的 references/scripts 用 `readSkillResource` 按需读取（只读文本、≤512KB、路径越界拒绝，`.env` / `*.pem` / `*.key` 等密钥类文件一律不读——第三方技能包自带时其内容会原样进入模型输入），避免全量塞进上下文。
- `SkillInstaller`：`.zip`（支持包装目录与多级 references）或单个 `SKILL.md` → `skills.install-dir`（默认 `~/.himate/skills`）；拒绝 zip 路径穿越、20MB/64MB/1000 条目限额，同名需 `overwrite=true`，装完自动 `rescan()`。

### 4.9 config + hqai — 配置与网关接入

- **模型接入三协议**：`llm.provider=openai/anthropic`（通用模式，`llm.api-key/model/base-url`）；HQAI 网关（`hqai.key-id/secret-key`，X-API-Key/X-Secret-Key 自定义头，非 Bearer）。启动时把 env 凭证一次性迁移进 SQLite（`app_config: default_profile_id` → `model_profiles`）；DB 已有默认档案时 env 变更不再生效，管理界面增删改即时生效。
- **`AiConfig` + `HqaiHttpClient`（关键决策）**：LangChain4j 的 `OpenAiChatModel` 会在 baseUrl 后无条件追加 `/chat/completions`（字节码硬编码），而 HQAI 透传端点路径固定为 `/api/v1/ai/chat/passthrough`、不吃这个后缀。解法：实现 LangChain4j `HttpClientBuilder`，自定义 `HqaiHttpClient` 在 HTTP 层**整体重写 URL** 到透传地址并注入自定义头，无需本地代理转发。底层零额外依赖（JDK HttpClient + LangChain4j 自带 SSE 解析器）。
- **`McpServerLoader` + `McpManager`**：合并加载用户级/项目级 `mcp.json` 与旧版 `application.yml mcp.servers.*`（同名后者覆盖），`reload()` 建新客户端后原子替换再关闭旧的，`McpFirstToolProvider`（内置工具与 MCP 工具单通道合并，同名时 MCP 版本优先、内置版本遮蔽——**内置保护名单除外**：名单内（当前仅搜索 webSearch，带会话级预算守卫与无引擎降级指引）同名时内置版本胜出、MCP 版本剔除，且不会触发 langchain4j 重名冲突异常；全部工具统一再包 `ToolRepetitionGuard`——同会话内工具名+参数完全相同的调用连续超 2 次即熔断拦截并下发「换工具/写脚本/收尾作答」指引，治模型原地重放死循环）让已缓存 assistant 即时用上新工具；`StreamableHttpMcpTransport`（协议 2025-11-25），`failIfOneServerFails=false`——单个 server 故障不影响其余工具。`McpConfigStore` 负责粘贴片段解析（stdio 逐条跳过）与临时文件原子写回，支持 `dryRun` 预览和按来源删除。
- **`hooks` 包（HookRegistry/HookRunner/HookService/HookToolExecutor）**：Claude Code 兼容 hook 策略闸。两级 `hooks.json` 合并加载（用户级 `~/.himate` + 项目级 `.himate/`，事件名大小写/下划线归一，非 command 类型与不受支持事件跳过并告警），5 事件子进程执行（stdin 喂官方 schema payload，默认 60s 超时强杀，stdout/stderr 双流并行读防管道死锁）；多 hook 串行执行决策合并 deny>ask>allow：PreToolUse deny 以 isError 喂回模型（带换路指引）、ask 复用 shell 确认卡（回执走 `/tools/shell/{confirmId}`）；UserPromptSubmit deny/ask 本轮不进模型，allow 的 additionalContext 追加消息尾（SessionStart 首回合一次性注入）；Stop 为 notify-only 审计（不改变回合收尾行为，`continue:false` 仅记录）。`HookToolExecutor` 套在工具链最外层（先于统计/熔断/观察），被拦截调用不进内层；PreToolUse 放行且 hook 返回 `updatedInput` 时，`himate.hooks.rewrite-enabled`（默认关闭）开启后仅对内置 shell 家族工具按改写后参数执行（replace 整个 input），生效参数登记 `HookRewriteRegistry`（TTL 1h/上限 1000），模型历史（`AutoCompactingChatMemory.messages()` 读取时替换）与 SSE 工具卡（`toolResult` 事件带回）三读者一致，PostToolUse 审计双存原参与生效参数；关闭时维持解析+告警不生效；配置损坏降级 0 hook + lastError，不阻断启动；hook 执行轨迹经 `SseEvent.hook` 透出前端思考过程区。
- **`DependencyHealthChecker`**：四类依赖独立探活（2s 超时，单项失败不影响其它项）；LLM 只做配置级检查（真实补全耗 token 交给运行时）。整体判定：全 UP=UP；LLM 可用但有 DOWN=DEGRADED；LLM 不可用=DOWN。
- 其余：`CorsConfig`（跨域）、`WebMvcConfig`（`/files/**` 静态映射上传产物）、`GlobalExceptionHandler`（统一错误响应）、`SearchConfig`（SearXNG Bean 条件装配 + `RoutingSearchEngine`/`WebSearchTool` 无条件装配——SearXNG 关闭时仍可切 Tavily）、`MediaProperties`（媒体配置类型化绑定）。

## 5. 关键设计决策

### 5.1 意图路由：语义判定为主，规则只做否决/兜底

2026-12-12 起（与 PPT 2026-12-11 改造同构）：**图片/语音/调研/领券全部交语义分类器判定**，关键词不再直判生图/生成语音——旧规则命中即执行的误伤面太大（「用 matplotlib 绘制折线图」「docker image 怎么清理」「怎么换头像」「分析一下这段代码」都会直接烧图或误入联网调研链路）。规则层只保留两类：①**否决**——结构图（线框图/架构图/Mermaid/SVG/折线图柱状图等统计图表）交 chat 代码绘制、本地文件操作交 chat、否定语境拒生成；②**兜底**——分类器调用/解析失败时，用关键词 + 否定 + 长文护栏兜底出媒体子类型，避免明确的「画一张猫」落成纯文字回复。降级链：LLM 输出解析失败 → 关键词兜底 → 短句粘滞（≤20 字、无聊天信号词、5 分钟窗口内）→ 默认 SIMPLE_CHAT。任何路径都有确定出口，且全链路记录 trace 与遥测。

### 5.2 防御式解析：LLM JSON 输出的多级回退

`LlmOutputParser.parseLlmJson` 四级回退：① 直接解析 → ② 剥 markdown 围栏 → ③ 正则抽取第一个括号平衡的 `{}` 块 → ④ 尾逗号/中文引号规范化后重试。全部失败返回 null 由调用方走降级路径。所有 LLM 结构化输出（意图分类、PPT 大纲）统一走此通道，字段级再做 `validString` 长度钳制（如生图 prompt ≤500 字，防超长打爆媒体 API）。

### 5.3 循环硬终止：预算守卫内建于工具

Agent 循环失控（无限搜索/无限抓取）靠**工具层硬约束**而非系统提示词：`GuardedSearchTool` 按会话计数，超 `agent.research.max-searches`（默认 8）后不再执行真实搜索，返回"【系统提示】请立即基于已获取信息收敛输出"；`WebFetchTools` 同模式限 `agent.web.fetch.max-fetches`（默认 12 次/会话）。配合工具轮数预算（`agent.tool.chat-round-trips`=100 / `research-round-trips`=200，运行环境界面可改 1-999，耗尽发 BUDGET_EXHAUSTED 结束本轮、默认不自动续跑——对齐 pi「停止=完成」，由用户点「继续」决定是否再烧一段）双保险。

### 5.4 会话互斥 + 有界资源

同会话 tryLock 互斥（防并发写坏记忆）；SSE 线程池有界（防长连接 OOM）；SseEmitter 5 分钟超时覆盖长调研；意图分类 LLM 调用计遥测延迟。

### 5.4b 多端会话并发模型（PLAN-MULTI-CLIENT-SESSION）

同一会话可被多个浏览器实例同时打开：每个请求带 `X-Client-Id` 头（浏览器实例 uuid，axios interceptor 全局注入 + SSE 两处手写 fetch 手动补头）。发起流的那一端记为 **owner**（`StreamHub.ownerId`，`/chat/streams/active` 透出）；owner 直发消息与插话，跨浏览器观看端（ownerId 不一致）输入被拦截进**可靠发件箱**（≤5 条，localStorage 旁挂持久化），流收尾后由 3s 轮询自动串行发出并渲染「排队中」气泡。插话收口：观看端插话返回 NOT_OWNER，单流插话队列上限 16 条（TOO_MANY），受理后经 `interjected` 事件广播所有订阅端。刹车（停止）与危险操作拍板全员可用（安全操作不挑人）。同浏览器多标签 zustand 共享 store，视为 owner 分身。

**会话连线窗口数（在场心跳，2026-12-10）**：顶栏显示当前会话连线的窗口数目（人形图标+数字，含本窗口）。数据源=窗口在场表 `HiMateService.sessionPresence`（sessionId → clientId → lastSeenMs）：前端随 3s 轮询调 `GET /chat/presence`（调用即登记/续期本窗口在场并返回 TTL 内活跃窗口数），TTL 15s（3s 心跳 × 5 次容错）惰性收割，窗口关闭/断网约 15s 内掉线；`deleteSession` 级联清理。口径为桌面端 Web 窗口（每窗口/标签独立 clientId，sessionStorage 持久），渠道观察者无 clientId 不计数；网络抖动时前端保留旧值不闪显，端点不可达时徽章不渲染（fail-safe）。

### 5.5 温度分档

按链路配置采样温度（`agent.profiles.*.temperature`）：chat 0.5 / research 0.2 / docqa 0.2 / classify 0.0（贪心，保证分类可复现）。环境变量可覆盖（`LLM_TEMP_*`）。

### 5.6 会话记忆：增量折叠替代硬丢窗口

`AutoCompactingChatMemory` 按顺序保留全部消息，**压缩水位只吃模型返回的真实用量**：每轮 HTTP 调用完成后，编排层把该轮 input+output token（cache 不加——OpenAI 口径 cached 是 input 子集）经 `updateRealUsage` 注入为「真实用量锚点」。锚点超有效阈值（`contextWindow×0.6`，未配窗口回退 `agent.memory.compact-threshold-tokens` 默认 24000）或消息条数超线（0.8×硬上限 400 = 320 条）时，在下一次模型调用前**同步**折叠：范围 = [上一次折叠块之后， 保留区)，只摘要增量原文，新块（AiMessage，头部标记折叠序号与覆盖字符量）追加到块序列尾部，旧块不重压；尾部保留最近 8 条原文（边界避开孤儿 tool result；窗口恒含当前回合 UserMessage，Anthropic 协议必需）。本地一律不做 token 估算（token ≠ 字符，估算必然失准）——`ChatMessageText.tokenEstimate` 只剩展示兜底，消息体量排序与字符预算走 `textLength` 字符口径；无锚（0=未知）不触发 token 线，靠条数线与 overflow 链路兜底。对比 `MessageWindowChatMemory` 按条数硬丢（失忆），丢内容前先浓缩；对比旧整块重打机制，块终身只压一次、单次摘要输入恒小——旧机制「摘要输入含上轮摘要→输入单调膨胀→166 条×5 块 120s 全超时」的事故数学从结构上不再成立（算法吸收自 billion-context 增量折叠）。

**占位降级（驱逐的第二道闸）**：锚点越过 `contextWindow×0.85` 时，把当前回合之前的工具结果按体量（字符数）降序整批替换为占位提示（消息槽保留、AiMessage↔结果配对不破，原文归档 DEGRADE 检查点）。纯本地操作、不依赖摘要成败——摘要持续失败退避期间由它扛住水位，打破「窗口膨胀→摘要输入更大→更必超时」的死亡螺旋；占位文本本身即 tombstone（模型知道内容被归档、知道用 recallHistory 找回）。兜底硬裁（条数 400）保护全部 UserMessage——任务意图永不静默整删。压缩摘要恒用会话主模型（流式优先，超时采部分摘要），无独立摘要模型。压缩参数支持 **per-model 覆盖**（pi 的 getCompactionSettings 口径）：app_config 键 `agent.memory.compaction-overrides` 存 JSON（按档案 id 覆盖 compactThresholdTokens/degradeCeilingTokens/keepRecentTokens），改配置下回合生效；锚点缺失或漂移由 provider 400 兜底——`isContextOverflow` 识别超窗类错误 → `markContextOverflow` 置强制压缩信号（绕过退避与冷却）→ 下一请求先折叠再发模型（压缩一次 + 重试一次，再超限只报错不续跑）。折叠/降级/清空成功后锚点清零（旧锚不再描述压缩后的上下文），等下一轮真实上报再武装；同步链路锚点经 `UsageAnchorListener`（CURRENT_SESSION_ID 路由）注入，流式链路在 onIntermediateResponse 按 per-round 小计注入。

**任务目标锚定**：`agent_turns.task_goal` 列存任务链目标——续跑类回合（autoResumeSegment>0 或「继续/继续当前任务」前缀）继承 30 分钟内最近终态回合的目标（链式回溯到原始任务），新任务回合以本次消息为目标。活跃回合的目标每轮随出站请求注入 system（记忆窗口里的一切驱逐都动不到它），压缩摘要输入同源注入；BUDGET_EXHAUSTED 载荷带 resumeGoal，前端自动续跑发「继续当前任务：<目标>」。

**自动规划执行**（`chat/WorkStageService`，PLAN-AUTO-PLAN-EXECUTE）：会话有一个随**任务链**走的工作阶段 `auto` / `plan` / `execute`（存 app_config `chat.stage.<sessionId>`），与由人切换的对话模式正交。自由执行档下，新任务消息经零 LLM 的规则判定（`PlanFirstHeuristic`：明说要计划、多项编号列表、多个文件路径、带体量动作词的长需求等）命中即进入 `plan`——文件 / shell / 可写子代理三处写门按阶段拦截写操作，模型只读调研后经 `submitPlan` 提交计划：校验形态 →（可选）用户确认卡 → 长计划存档 `docs/plans` → 计划末尾的 `- [ ]` 清单落成任务清单 → 进入 `execute`，同一回合接着执行。规划阶段跨回合保持（模型可以提问），回合结束没提问且没交计划视为放弃。`execute` 阶段收尾时过**完成闸门**：清单仍有未完成项（未完成、未删除、内容不以 `[受阻]` 开头）就发 `TODOS_PENDING` 并续跑一段（消息带未完成项明细）；同一任务链最多续 `agent.plan.gate-max-continuations` 段、清单摘要连续两段不变即停手并记 `resume_blocker`；清单全部完成才回到 `auto`。闸门自带开关、不依赖 `agent.tool.auto-resume`，用户叫停后不触发。

**检查点归档**：每次折叠（含硬裁剪/占位降级）把被移出窗口的原始消息整段写入 SQLite `memory_checkpoints` 表（原文 JSON，`MemoryCheckpointStore`；kind=COMPACT 折叠 / HARD_TRIM 条数裁剪 / DEGRADE 占位降级 / COMPACT_FAIL 失败诊断）；折叠块头部注明检查点编号。模型可经 `HistoryRecallTools.recallHistory` 工具按关键词回到检查点检索原文（含工具输出，命中排序 + 输出上限；从最新检查点往前扫，单次扫描上限 200 万字符，够了就停——模型可反复调用，不能每次都全量扫库）；接口层有 `GET /sessions/{id}/checkpoints[/{seq}]` 供界面后续展示。归档失败则放弃本次折叠（宁可不折叠也不丢原文）；摘要调用有 **240 秒单块时限**（折叠在 `add()` 内同步执行、挡着下一次模型请求，模型迟迟不回时超时按失败处理，不能让整轮聊天无限等；分块并行，墙钟 ≈ 最慢单块），流式摘要超时但已回流 ≥200 字时采用部分摘要，失败退避 60 秒起指数翻倍（封顶 30 分钟），失败原因落 COMPACT_FAIL 检查点，窗口保持完整。超长增量分块摘要（每块 ≤3 万字符，最多首块+最近 9 块，中间块只归档），不再静默丢弃最旧部分。

并发语义：压缩在 `add()` 内同步执行、每会话单飞（AtomicBoolean 去重）；压缩期间新增消息写回时重算边界不丢失；工具调用序列（AiMessage + toolRequests）不跨压缩边界切开。上下文整理进度经 SSE `notice`（compacting / compacted / compaction_failed / degraded 占位降级 / budget_half·budget_low 轮数水位）推给前端顶栏提示；usage 事件携带 `contextTokens`（记忆窗口当前估算体量），前端上下文环按它计算占用——`inputTokens` 是一轮内多次模型调用的累计值，不能当占用率用。长期事实另由 UserMemoryTools / OpenViking 链路承接，三层互补。

### 5.7 SSE 的工程细节

前端不用 `EventSource`（不支持 POST body），用 fetch + ReadableStream 手工按 SSE 协议逐行解析；客户端防重入 + 每会话独立 AbortController 可取消。服务端事件载荷统一 fastjson2 序列化 + UTF-8 media type 双保险，规避 Spring SSE 通道中文乱码的已知坑。多窗口场景由 StreamHub 广播 + 接入重放解决。

### 5.8 模型档案化与动态构建

模型配置入库（SQLite `model_providers` 表，一行一模型档案）；提供商实体存 `llm_providers` 表（协议/端点/凭证收归提供商，存量档案启动期按凭证指纹自动归组迁移），档案经 `provider_id` 挂靠，读时 LEFT JOIN 回填凭证（COALESCE 旧列兜底）。运行时全部经 DB 档案构建模型：`ModelProfileCatalog` 提供档案清单（含提供商名/色），`ModelProviderStore` 负责提供商 CRUD 与指纹 find-or-create，`ModelFactory` 按协议（openai/anthropic/hqai）构建 ChatModel/StreamingChatModel，`AssistantRegistry` 缓存 assistant（默认档案走启动 Bean，其余动态构建）。前端「设置 → 模型」按提供商分组展示与增删改即时生效，支持连通性测试与端点发现（`/model-catalog/discover`，导入自动归组到同一提供商）。上下文窗口缺失时 `ContextWindowResolver` 按模型名内置表兜底。usage SSE 事件携带 `provider`/`providerColor`（聊天气泡徽章）。

## 6. 前端架构

```
src/
├── App.tsx                → ChatWindow 单页入口
├── components/Chat/
│   ├── ChatWindow.tsx     → 组装：Sidebar + MessageList + InputArea + 设置抽屉
│   ├── Sidebar.tsx        → 会话列表（切换/新建/删除，localStorage + 服务端 SQLite 双轨）
│   ├── MessageList/Item   → 消息渲染（react-markdown + GFM + 代码高亮、头像、思考过程折叠）
│   ├── ModelPicker.tsx    → 模型选择器（按提供商分组读取 /model-profiles，支持端点导入向导）
│   ├── SettingsMemoryTab  → 记忆 Tab（USER.md/MEMORY.md 编辑 + 共享记忆检索删除）
│   ├── ToolTrace.tsx      → tool_call/tool_result 决策链可视化
│   ├── FileDock.tsx       → 右侧面板（dock）：文件 / Git / 话题三视图切换，文件多标签 keep-alive
│   ├── TopicTimeline.tsx  → 话题轨迹（主题时间轴 + 记忆压缩记录；drawer 独立抽屉 / dock 嵌右栏）
│   ├── InputArea.tsx      → 输入 + 文件上传 + 快捷动作 chip 行
│   └ Lightbox.tsx         → 图片预览
├── components/Scenes/
│   └ SceneCenterDrawer.tsx → 场景中心抽屉（注册表驱动导航；open-scenes 事件打开）
├── scenes/                → 场景化功能框架（PLAN-MEITUAN-COUPON）
│   ├── registry.ts        → 场景注册表（id/Card/Panel；新场景=一文件夹+一行注册）
│   ├── SceneCard.tsx      → 消息内场景卡分发器（MessageItem 挂载；未知场景兜底卡）
│   ├── scenes.scss        → 场景卡视觉规范（票据卡/状态徽章/CTA，全走现有令牌）
│   └ coupon/              → 美团领券场景（CouponCard 七变体 + CouponPanel 状态/记录/开关）
├── hooks/useSSE.ts        → fetch+ReadableStream SSE 解析、AbortController、防重入、join 观看
├── stores/chatStore.ts    → zustand：消息/会话状态；localStorage 持久化（隐私模式降级内存态）
├── stores/promptTemplateStore.ts → zustand：提示词模板用户增量（全量 PUT 保存，保存中禁写防并发覆盖）
├── templates/builtinTemplates.ts → 内置提示词模板注册表（26 编码工作流 + 5 HiMate 特色，mergeTemplates 合并用户增量）
├── api/client.ts          → axios 实例（baseURL /api/v1/himate），统一错误提取拦截器
└── types/index.ts         → Message / ToolCall / ChatRequest / SsePayload / ModelProfile 类型契约
```

样式体系：SCSS（sass 预处理器，devDependency）——27 个 `.scss` 全局引入（非 CSS Modules），全局主题令牌在 `src/index.scss`（10 套主题的 CSS 变量），组件样式只引用令牌不硬编码颜色；SCSS 编译期拦截语法错（此前纯 CSS 时代解析容错会吞掉写坏的样式块）。

状态流：`InputArea → useSSE.streamChat → store(addMessage 占位) → SSE 事件逐条更新（appendToMessage / addToolCall / updateToolCall / media / scene）→ done 关流`。会话与消息双轨持久化：localStorage 即时恢复 + 服务端 SQLite 收口；另一窗口观看同会话流时经 `/chat/stream/join` 自动接入。

### 6.1 场景化框架（场景信封协议）

personal agent 的场景化功能（首个：美团领券）走统一协议，前端不感知具体场景逻辑：

```
工具返回 JSON 信封 {"copy":"话术","scene":{"type":"coupon.claimed","data":{...}}}
  │ LLM 只念 copy（技能 Critical Rule #1 话术即全部输出）
  ▼
HiMateService.onToolExecuted 通用检测信封（与工具名解耦）→ SseEvent.scene 经 StreamHub 广播
  ▼
useSSE case 'scene' → message.scene（随消息 JSON 持久化：localStorage + 服务端 blob，刷新/换窗/观看端都可重渲染）
  ▼
MessageItem → SceneCard 按 type 前缀查 scenes/registry.ts 分发渲染（未知场景兜底卡）
场景中心（SceneCenterDrawer，右侧抽屉）：注册表导航 + 场景 Panel（状态/记录/开关，直连 /coupon/* REST）
```

扩展新场景 = 后端一个工具返回信封 + 前端 `scenes/<name>/` 一个文件夹 + registry 一行注册；核心渲染链路与场景中心零改动。

## 7. 外部依赖与降级矩阵

| 依赖 | 启用条件 | 不可用时行为 |
|---|---|---|
| LLM 凭证 | 模型档案（DB）或 env（LLM_* → HQAI_*） | 回退公共 demo 端点；流式降级为同步+分句推送 |
| SearXNG | `searxng.enabled`（默认 true，但 Bean 装配需可达） | RESEARCH 链路仅靠 MCP/LLM 自身知识；健康自检标 DEGRADED |
| MCP Server | `~/.himate/mcp.json` + `mcp.servers.*` | `failIfOneServerFails=false`，其余工具照常；健康自检分项 DOWN |
| SenseNova | `SENSENOVA_API_KEY` | 图片生成返回失败文案（不抛 500） |
| OpenViking | `openviking.enabled=true` | MemoryTools 不注册；recall/save 永不抛异常 |
| Skills 目录 | `skills.dirs` 存在可读 | 技能清单为空，聊天链路不受影响 |

设计原则：**可选依赖缺席不阻断启动，功能按链路降级为可读文案；核心链路（LLM 对话）始终可用**。

## 8. 可观测性

- **意图遥测**（`/metrics`）：各意图命中分布（区分规则/LLM 来源）、LLM 兜底次数、解析失败次数、调用失败次数、分类平均耗时。进程内 LongAdder 聚合，无外部监控依赖。
- **决策链 trace**：意图判定（intent + reason + sessionId）与媒体生成（descLen/success/providerErr）结构化 INFO 日志，单条可追溯一次路由决策。
- **深度健康**（`/health/deep`）：LLM/SearXNG/OpenViking/MCP 分项 UP/DOWN/DISABLED + detail，聚合判定 UP/DEGRADED/DOWN。
- **客户端断开识别**：broken pipe / connection reset 及中文变体归为 debug，避免断连刷错误日志。

## 9. 安全设计

- **路径穿越防护**：上传文件路径统一经 `FileStorageService.resolve` 解析，校验绝对路径不逃逸存储根目录。
- **上传白名单**：仅 .pdf/.docx/.pptx/.txt；multipart 上限 100MB。
- **凭证管理**：env 凭证启动时迁入 SQLite 后由管理界面管理；`.env` 不入库（`.env.example` 提供模板）；HQAI 双凭证本体仍由 env 持有，档案仅引用。
- **文件工具边界**：`FileTools` 不经 shell（内容原样落盘），路径按真实路径限定在允许目录内；覆盖/修改前须先读，敏感文件写入需用户回执确认（超时视同拒绝，并明确告知模型不得换方式绕过）。这是对「personal agent」定位的取舍——普通文件读写不打扰用户，风险集中在敏感文件那一个口子上。
- **Prompt 注入面控制**：文档解析文本截断 5 万字符；LLM 结构化输出全部经防御式解析 + 字段长度钳制；研究链路工具面收敛（仅搜索 + 记忆 + MCP）；技能清单仅注入元信息，正文按需读取。

## 10. 测试策略

`backend/src/test` 共 **128 用例 / 22 测试类**（`mvn test` 全绿），按风险点分布：

| 类别 | 测试 | 覆盖 |
|---|---|---|
| 解析与守卫 | `LlmOutputParserTest` / `SearchBudgetGuardTest` / `SearchResultsSanitizerTest` | 围栏剥离/平衡块抽取/规范化/长度钳制；预算计数与超限降级；URL 去重/截断/缓存 |
| 记忆 | `AutoCompactingChatMemoryTest` / `UserMemoryStoreTest` / `UserMemoryToolsTest` / `MemoryToolsTest` / `OpenVikingClientTest` | 压缩边界与并发语义、USER.md/MEMORY.md 上限、OpenViking 契约与降级（失败不抛异常） |
| 模型档案 | `ModelFactoryTest` / `ModelProfileCatalogTest` / `AssistantRegistryTest` | 三协议建模、档案目录读写、assistant 缓存与失效 |
| 存储 | `SessionMetaStoreTest` | SQLite 会话/消息/配置 CRUD |
| 扩展 | `SkillRegistryTest` / `McpConfigTest` | SKILL.md 解析注册、mcp.json 合并加载 |
| 媒体 | `LocalPptProviderTest` / `SenseNovaImageProviderTest` | PPT 生成容错（大纲解析失败钳制）、请求组装/双模式/失败降级 |
| 意图 | `IntentEvalTest` | 意图分类评测集（易混淆样本："图神经网络是什么"→chat 等） |

构建约束：**必须 JDK 21**（JDK 25 下 Lombok 注解处理器静默失效，表现为大量"找不到符号"）。

## 11. 已知限制与演进方向

1. **单机存储**：SQLite + 本地文件无横向扩展能力；规模化需引入对象存储 + 集中式记忆库。
2. **无用户/租户隔离**：无鉴权体系；OpenViking 共享记忆全员可见；接入鉴权后需按用户隔离命名空间。
3. **遥测为进程内存量**：重启即失零；接 Micrometer/Prometheus 后可持久化。
4. **PLAN-V3 剩余工作**：MCP 热加载 + 管理界面（当前仅启动期加载）、记忆管理 UI、技能启停与前端 Tab、本地命令执行（三层安全门设计已定，未实现）。
5. **记忆遗忘/升格定时任务、MQE 多查询检索**：待 OpenViking 侧 API 支持后接入。
6. **Reflection 评审员循环**：成本较高，仅在质量敏感离线场景考虑。
7. **多 Agent 拆分**：当前单 Agent 四链路规模可控，暂不拆分；链路数继续增长时可按 RESEARCH / MEDIA 拆独立 Agent。
