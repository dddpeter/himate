# PLAN：助手能力增强包（抄 Octop 七件）

> 2026-12-07 规划。参考仓库 `D:/code/Octop`（多用户平台，但其单用户助手能力层实现质量高）。
> 本文档覆盖 7 项能力：定时任务、三档对话模式、主动关怀、记忆候选审核、会话级 HITL 档位、知识库 RAG、斜杠命令元数据。
> IM 渠道接入另见 `PLAN-CHANNEL-GATEWAY.md`（定时任务的渠道投递依赖它，两文档有交叉引用）。

## 零、HiMate 侧可复用的既有设施（调研结论）

- **设置档位范式**：`tools/ShellSettings.java` —— app_config KV（`SessionMetaStore` 读写）+ volatile 缓存 + 调用时读当前值（改了即时生效不重建 assistant）。所有新档位照此办理。
- **确认卡协议**：`tools/ShellConfirmService.java`（CountDownLatch + 120s 超时自动拒绝）→ `StreamHub` 发 `confirm_required{confirmId,description,kind}` → `POST /tools/shell/{confirmId}` 回执；审批落盘 `agent_turns.approvals_json`（`AgentTurnStore.appendApproval/settleApproval`，回合 AWAITING_APPROVAL↔RUNNING）。**kind 已是通用机制**，FileTools 危险写入确认已在用。
- **调度家法**：无 Quartz/MQ；全项目统一「单守护线程 `ScheduledExecutor` + SQLite 状态表」（先例：`AssistantRegistry.cleanupScheduler`、`HiMateService.ghostWatchdog`、`AgentTurnReconciler` 重启对账）。定时任务照此办理，不引框架。
- **会话态纪律**：会话级状态一律走会话键表（`ConcurrentHashMap`）或 DB 列，**禁止 ThreadLocal**（langchain4j 第 2+ 轮跑在 HTTP 回调线程上，ThreadLocal 不可见——本项目踩过）。
- **SSE 事件**：`model/SseEvent.java`；新事件优先复用 `notice{type}` 与 `scene{type,data}` 信封，不轻易加顶层类型。
- **工具注册**：`AssistantRegistry` 里 `@Tool` 对象 + `builder.toolProvider(MCP)`；`maxToolCallingRoundTrips` chat 200 / research 300。
- **记忆**：`memory/UserMemoryStore.java` 存 `~/.himate/USER.md`(8KB)/`MEMORY.md`(16KB)，每轮注入 system；压缩检查点 `memory_checkpoints` 表（COMPACT/HARD_TRIM/DEGRADE/COMPACT_FAIL）。

---

## 一、定时任务系统（难度：中，价值最高）

### Octop 参考
`src/octop/infra/cron/`：`db/repos/cron.py`（表结构）、`trigger.py`（spec 解析）、`manager.py`（APScheduler 单例 + boot 重建）、`delivery.py`（text/agent 双型投递）、`tools.py`（六工具 + 防滥用）。

### 设计

**新表 `cron_jobs`**（`db/CronJobStore.java`，仿 `AgentTurnStore` 风格）：

```
id, name(≤80), schedule_spec,        -- cron:<5字段> | interval:<秒> | date:<ISO8601一次性>
session_id,                          -- 绑定 HiMate 会话（任务只能绑创建时的会话）
prompt(≤2000), task_type,            -- TEXT | AGENT
model_id, enabled, last_run_at, last_status(ok/error/missed), last_error, created_at
```

**CronManager**（`cron/CronManager.java`）：单守护线程 ScheduledExecutor；boot 时从表重建全部任务（仿 `AgentTurnReconciler` 的启动对账位）；每次触发计算下次时间重排队。错过策略照抄 Octop：循环任务 misfire 60s 等下一 tick；一次性任务 24h 宽限，错过标 `missed` 并禁用。**坑（Octop 踩过，写进注释）**：cron 数字星期 0-7 歧义、interval≤0 会变热循环必须拒绝、时区一律用本机时区显式传入解析。

**双任务类型**（`cron/CronDelivery.java`）：
- `TEXT`：prompt 直推——写入会话消息副本（`SessionMessageStore`，assistant 角色，标 `source=cron`），前端在线经 SSE notice 收横幅；**不跑 LLM，零 token**。
- `AGENT`：完整跑一轮 chat 链路——复用 `HiMateService.chatStream`（内部会话锁天然串行），强制 `autoResumeSegment=null`；**执行期间会话级 HITL 档位强制视为 ask**（后台无人值守不能卡确认卡：遇 `confirm_required` 直接超时拒绝路径，输出里注明「需要授权的操作被跳过」）；无可见输出视为失败记 `last_error`。一次性任务跑完自动 `enabled=false`。

**投递接缝**：
1. 会话消息 + `notice{type:"cron_fired"}` SSE（前端开横幅：`cron 名 → 点击跳转会话`）；
2. 桌面系统通知走 Tauri 壳（`tauri_plugin_notification` 已在）：后端加 `POST /runtime/notify`（受 `LocalOnlyFilter` 保护），前端收到 cron_fired 或后端直调壳侧——一期先做 SSE 横幅，二期补壳通知；
3. IM 渠道投递：渠道网关上线后 `delivery_channel` 字段直投飞书（见渠道规划）。

**Agent 工具**（`cron/CronTools.java`，@Tool 六个）：`cronjob_list / get / create / update / delete / run_now`。防滥用照抄 Octop：任务只能绑**当前会话**（memoryId 即 sessionId，工具签名天然拿到）；prompt/name 长度钳制；`task_type` 的 @Tool 描述里写指导语「固定提醒用 TEXT，需分析新数据才用 AGENT」。

**前端**：设置页加「定时任务」分区（列表/启停/删除/手跑）；聊天横幅 `cron_fired`。

### 分期
- P1：表 + Manager + TEXT 型 + 六工具 + SSE 横幅（可独立发版）
- P2：AGENT 型 + 会话消息回写 + 一次性任务语义
- P3：壳通知 + 渠道投递（依赖渠道网关）

---

## 二、Ask / Plan / Craft 三档对话模式（难度：小）

### Octop 参考
`infra/agents/conversation_mode.py`：模式解析优先级（本轮 explicit > 线程粘滞 > 默认 craft）；ask/plan 清空工具面只留只读；plan 批准流=计划写文件 + 「执行计划」话术切回 craft。**它是 turn 前打标 + harness 侧拦截，不是中间件**；与 HITL 正交（mode 收窄能力面，HITL 审批执行）。

### 设计

HiMate 的工具面是装配期固定的（`AssistantRegistry` AiServices 缓存 key=`profileId|family|mode`），所以**模式实现为 assistant 装配维度**：缓存 key 扩为 `profileId|family|chatMode|syncMode`，ask/plan 装只读工具子集（readFile/listDir/grep/WebFetch/GuardedSearch/Memory 读类；**禁** ShellTools/FileTools 写类/MediaTools/CouponTools），craft 全量。同一 profileId 最多 3 个变体，LRU 上限 32 不变。

- **档位存储**：`sessions` 表加 `chat_mode` 列（粘滞值），`ChatRequest` 加 `chatMode` 字段（本轮 explicit，显式后写回粘滞）。
- **plan 批准流（简化版，不抄文件路径方案）**：plan 档 system 注入追加「本轮只输出执行计划（Markdown 清单），不执行任何写操作」；计划文本随 `done` 事件带回，前端计划块上带「执行」按钮 → 点击后以 craft 档发「按你上面的计划执行」新回合（显式消息，落审计）。不搞 Octop 的话术识别覆写——我们有 UI 按钮，不需要猜话术。
- **意图路由的交互**：`IntentClassifier` 在 ask 档跳过 MEDIA_GENERATION/FILE_QA 分流（生图/文件问答都算「动手」）或降级提示切 craft。
- **前端**：InputArea 加档位选择器（默认 craft，记忆粘滞值），档位随 `ChatRequest` 上送。

### 分期
- P1：装配维度扩展 + 档位粘滞 + 选择器（ask/craft 两档先上）
- P2：plan 档计划块 + 执行按钮闭环

---

## 三、主动关怀推送（难度：小）

### Octop 参考
`infra/proactive/`：随机间隔窗 + 关怀时间窗（支持跨午夜）+ 发送闸门（agent 忙 15min 重试 / 对话安静 ≥4h / 自己刚推过不计回归）；picker 按 intensity×情绪×新近度打分 Top3 **按人物去重**；程序化流程不走 ReAct，读 SOUL.md 进 system，30s 超时截 200 字；**LLM/推送失败不写去重记录**（下次可重试）。

### 设计

HiMate 没有结构化 episodes，素材源简化为两路：`memory_checkpoints` 近 N 天摘要 + `SessionMessageStore` 近 N 天用户消息聚类。打分维度保留「新近度 + 去重键」，情绪权重一期不做（没有结构化情绪字段，LLM 打标成本不值）。

- `proactive/ProactiveCareService.java`：单守护线程；配置项（app_config，`Settings` 仿 ShellSettings）：`enabled`、时间窗 `care-window=09:00-22:00`、间隔范围 `2~6h` 随机、idle 阈值 4h、busy 重试 15min。
- 生成：system = 人设（`~/.himate/USER.md` 里的画像段）+「≤200 字、自然、不提任务是程序生成」；human = 素材列表；轻量 LLM 30s 超时，超 200 字截断。
- 去重：新表 `care_push_records(id, session_id, source_refs, sent_at)`；生成/投递失败不落记录。
- 投递：同定时任务 TEXT 型的三通道（SSE 横幅 `notice{type:"care"}` → 壳通知 → 渠道）。
- 发送闸门照抄：目标会话正在生成 → 重试；安静 <4h → 跳过本轮。

### 分期
- P1：调度 + 生成 + SSE 横幅/会话投递
- P2：壳通知 + 渠道投递 + 打分维度扩展

---

## 四、记忆候选审核流（难度：中）

### Octop 参考
`api/routers/memory.py`（surface 清单见文件头 docstring）：抽取产生 candidate（pending/needs_review/conflict/promoted/rejected）→ promote 落 atom / reject 带理由、审计 actor 固定 user。注意：**Octop 的 MemoryMaintenanceBanner 是压缩进度条不是待审提醒**——待审提示由记忆页拉 candidates list 实现，调研报告纠正了早期误读。

### 设计

HiMate 记忆是 Markdown 文件（非结构化 atoms），审核流做**简化版**：

- **候选生成**：`UserMemoryTools` 的写类工具（saveUserProfile/rewriteMemory）不再直写文件——写 `memory_candidates` 新表（`id, kind(USER|MEMORY), action(append|replace), content, status(pending|promoted|rejected|expired), reason, created_at, decided_at`）；模型自述 reason 便于用户判断。
- **可选自动晋升**：设置项 `memory.auto-promote=off|on`（默认 off；on 时低风险 append 直写 + 横幅告知可撤销）。
- **审核入口**：REST 扩到 `MemoryController`（`GET /memory/candidates`、`POST /memory/candidates/{id}:promote|:reject`）；promote 执行真实文件写（沿用 UserMemoryStore 的 8KB/16KB 钳制与原子写），reject 存理由。审计列照落。
- **待审提醒**：聊天横幅（复用 InterruptedTurnBanner 骨架）：SSE 不可靠（可能无窗口），改为前端轮询 `GET /memory/candidates?status=pending&count=1`（登录时一次 + 每次发消息后一次，够用）；设置页加「记忆审核」分区。
- **agent 侧反馈**：promote/reject 结果在下一轮注入 task 锚点式提示（「用户已采纳你昨天保存的记忆：…」），让模型学会审核结果。

### 分期
- P1：候选表 + 写路径改道 + REST + 设置页审核 UI
- P2：聊天横幅 + 自动晋升档 + agent 反馈注入

---

## 五、会话级 HITL 三档（难度：小~中）

### Octop 参考
`infra/agents/security/hitl_session.py` + `policy_store.py`：三档 `ask`（默认）/`allow_all`/`allow_tools`+白名单；会话（线程）级粘滞，不改全局策略；白名单上限 64 个；`ask_user_question` 永不 bypass；bypass 实现=包装工具的 HITL when 谓词命中即跳过 interrupt。

### 设计

HiMate 的审批点分散在 ShellTools（off/confirm/auto 全局三档）与 FileTools 危险写入，都经 `ShellConfirmService.request()`。加**会话级覆盖层**：

- **存储**：`sessions` 表加 `hitl_policy` 列（NULL=ask；`{"mode":"allow_tools","tools":[...]}`），`ChatRequest` 可带本轮显式值（写回粘滞）。全局默认档不动（ShellSettings 仍是出厂基线，会话级只做放宽或收紧）。
- **生效**：`ShellConfirmService.request()` 增参 `sessionId`，查会话策略——`allow_all` 直接放行（审计仍落 `approvals_json`，`settled=bypass`）；`allow_tools` 命中白名单放行。白名单按**工具名**（`executeCommand`/`writeFile`…），一期不做命令级正则（ShellGuard 黑名单始终最后生效，bypass 不能越过红线——**这是与 Octop 的差异，必须保**）。
- **永不 bypass 清单**：`ShellGuard` verdict=block 的命令、敏感文件写确认——照抄 Octop「某类操作永不进白名单」思想。
- **前端**：ConfirmBox 同排加档位下拉（本会话：每次问/全放行/白名单放行）；InputArea 工具栏常驻当前档位徽标。

### 分期
- P1：存储 + request 覆盖层 + UI（ask/allow_all 两档）
- P2：allow_tools 白名单编辑器

---

## 六、知识库 RAG + 引用上墙（难度：大，独立推进）

### Octop 参考
`infra/knowledge/` 五步：parse（按后缀分发，OCR 可选）→ chunk（固定窗 800/overlap 120，参数护栏越界回默认不报错）→ embed（默认本地 ONNX fastembed；remote 走 OpenAI 兼容 `/embeddings`，批上限 20 条/请求保序）→ retrieve（每 KB 一个 SQLite sidecar 存 float32 BLOB，**无向量索引全表余弦**，注释明示量大会慢；k=8；任何失败静默跳过不阻塞聊天）→ citations（`{kb_id,kb_name,doc_id,filename,path}` 每文档去重；**HTML 注释标记** `<!--octop-kb-citations:[json]-->` 附上下文尾部，前端解析上墙、喂模型前剥掉）。

### 设计

- **存储**：单表 `kb_chunks(kb_id, doc_id, ordinal, text, embedding BLOB, meta_json)` + `kb_docs`，进主 SQLite（不搞 sidecar 文件，简化备份）。检索先全表余弦——单用户规模（<10 万块）Java 双精度点积够快，慢了再进阶。
- **嵌入后端可插拔**（`knowledge/EmbedBackend` 接口）：P1 用 remote OpenAI 兼容 `/embeddings`（模型档案体系里加 embed 类型档案，批 20 条保序）；P2 本地 ONNX（onnxruntime-java + bge-small-zh-v1.5 分词器，模型文件走 `~/.himate/models/`，下载管理仿 Octop `onnx_models.py`）。
- **解析**：后端已有 FILE_QA 文档解析链路可复用；新格式按需补 OCR（一期不做 OCR，标 P3）。
- **检索挂接**：CHAT/RESEARCH 装配加 `KnowledgeSearchTool`（@Tool，检索返回带引用标记的片段）；同时保留「自动检索」可关设置。引用标记协议照抄：上下文尾部附 `<!--himate-kb-citations:[json]-->`，出站前剥除，前端解析渲染成引用条（挂 FileDock 或消息底部引用行）。
- **参数护栏**：chunk_size∈[100,8000]、overlap<size、k∈[1,20]，越界回默认——照抄 Octop 的 `_as_int` 哲学。
- **失败哲学**：检索任何失败静默跳过不阻塞聊天（照抄注释原文）。

### 分期
- P1：建库/传文档/解析分块/embedding(remote)/检索工具/引用上墙
- P2：本地 ONNX 嵌入 + 多库管理 UI
- P3：OCR + 混合检索（关键词+向量）

---

## 七、斜杠命令元数据 API（难度：小）

### Octop 参考
`api/routers/slash.py` + `catalog.py`：元数据结构 `{name, command, aliases, label/description(中英), usage, icon, tone, category, origins, client_action}`；`client_action: none/new_chat/cancel_stream/switch_agent` 为前端本地处理不发 LLM；origins 过滤（im/ui/cli 共用同一 catalog）；文案全走 i18n 键不在代码写字符串。

### 设计

- **后端目录**：`slash/SlashCommandCatalog.java`——静态目录（代码内注册，中文文案直接写，i18n 键位预留字段）；`GET /api/v1/himate/slash/commands?origin=ui` 返回。字段照抄含 `clientAction` 枚举；HITL 审批命令（/approve /reject）的可见性跟会话级 HITL 档位联动（照抄 `tool_execution_may_pause` 思路）。
- **前端改造**：InputArea 的斜杠/模板菜单改为消费该接口；`builtinTemplates.ts` 的模板变 catalog 里 `category=template` 的一种条目（保持 `PromptTemplateStore` 自定义模板兼容——自定义模板合并进目录响应）。
- **收益验证**：加一条新命令（如 `/cron` 打开定时任务面板）全流程只改后端一处。

### 分期
- P1：catalog + 接口 + 前端菜单改造 + 模板融合
- P2：aliases / origins 在 CLI/渠道侧复用

---

## 八、推进顺序建议

```
第一批（小件速赢，可一版发完）：二 三档模式 → 五 HITL 三档 → 七 斜杠命令
第二批：一 定时任务 P1+P2（含 CronTools，与渠道规划的投递接缝预留）
第三批：四 记忆审核 → 三 主动关怀
第四批（独立大件）：六 知识库 RAG
渠道网关与二/三批并行（见 PLAN-CHANNEL-GATEWAY.md）
```

每批遵循仓库惯例：编译 + 全量单测绿才推；安全敏感面（HITL/ShellGuard 交接处）单测 + 威胁模型说明随提交。
