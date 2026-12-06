# 数字员工 v3 平台化计划（PLAN-V3 · v3.1 修订）

> **状态：v3.1 修订（2026-12-04）。** 原计划部分功能已以不同形态落地（见第一节盘点），本版只保留**剩余工作**，设计已按当前代码重新适配。
> 基线：聊天/文档问答/调研/媒体/PPT/多会话 + **已新增**：SQLite 会话收口、StreamHub 多窗口、本机用户记忆、目录式 Skills、mcp.json 分级配置。

---

## 一、现状盘点（原计划 → 实际落地）

| 原计划 | 状态 | 实际形态与代码位置 |
|--------|------|--------------------|
| F0 SQLite 底座 | ✅ 已落地（形态简化） | `db/DbConfig` + `db/SessionMetaStore`：`~/.himate/db/himate.db`，表 sessions/messages/app_config；无 schema_version、无 chat_memory 表（LLM 窗口仍走 `FileChatMemoryStore` JSON） |
| F6 会话历史迁移 | ✅ 已落地（双轨同步） | 前端 localStorage 缓存 + 服务端 SQLite 收口：`GET/PUT /sessions`、`GET/PUT /sessions/{id}/messages`；`StreamHub` 同会话多窗口实时观看（`/chat/stream/join`、`/chat/streams/active`） |
| F4 Skill 安装（后端） | ✅ 已落地（形态不同） | **目录式**而非 DB/前端安装：`skills/SkillRegistry` 扫描 `~/.agents/skills`、`~/.himate/skills`（yml 可覆盖），解析 SKILL.md；`SkillTools.loadSkill` 模型按需读取；技能清单经 `chatRequestTransformer` 注入 system message |
| F3 MCP 动态配置（文件级） | ✅ 已落地（启动期） | `config/McpClients` + `McpConfig`：合并加载 `~/.himate/mcp.json`（用户级）、项目 `.himate/mcp.json`、旧版 yml（同名项目级覆盖），格式对齐 Claude Desktop，仅 HTTP 条目 |
| （计划外）本机用户记忆 | ✅ 已新增 | `~/.himate/USER.md`（画像 8KB 上限）+ `MEMORY.md`（长期记忆 16KB 上限）；缺失时 system prompt 注入访谈指令，齐全时注入内容；`saveUserProfile/saveMemory/rewriteMemory` 三工具（`memory/UserMemoryStore` + `UserMemoryTools`） |
| （计划外）多窗口观看 | ✅ 已新增 | `service/StreamHub`；ChatRequest + `clientUserMessageId`/`clientAssistantId` 去重合并 |
| （计划外）通用配置 KV | ✅ 已新增 | `GET/PUT /api/v1/himate/config/{key}` → app_config 表——**后续所有轻量设置直接复用，不再加表** |
| F1 模型配置 | ⬜ 未动 | AiConfig 三级回退原样；assistant 仍 4 个 volatile 单例（HiMateService:85-89） |
| F2 记忆管理 UI | ⬜ 未动（范围需扩大） | OpenViking 仅 search/save；本机 USER.md/MEMORY.md 无管理入口 |
| F3 剩余：热加载 + UI | ⬜ 未动 | McpClients 为启动期单例 Bean，无 reload |
| F4 剩余：启停 + UI | ⬜ 未动 | SkillRegistry 全量扫描无启停概念，无前端入口 |
| F5 本地命令执行 | ⬜ 未动 | — |
| 设置抽屉 | ⬜ 未动 | `components/` 仅 Chat，无 Settings |

---

## 二、剩余工作设计

### R1 模型配置（D1-D3）

**数据模型**：档案列表存 app_config KV（key `model_profiles`，JSON 数组）——零新表，读写复用现有 `/config/{key}` API。

```
ModelProfile { id, name, protocol: 'openai'|'anthropic'|'hqai',
               baseUrl, apiKey, model, maxTokens }
```

**后端**

| 组件 | 职责 |
|------|------|
| `config/ModelFactory.java` | 从 AiConfig 提取 build 逻辑参数化：按 protocol 构建 `ChatModel`/`StreamingChatModel`；hqai 复用 `HqaiHttpClientBuilder`；温度沿用 `temperatureOf("chat")` |
| `service/AssistantRegistry.java` | 替代 4 个 volatile 单例字段：key = `profileId:intent:sync\|stream:shellOn`；档案/启停变更按前缀失效；容量上限 32 |
| `ChatRequest` + `modelId` | `null` → 服务端默认 Bean（现状不变）；**不传档案内容**（档案在服务端 KV） |
| `HiMateService` 改造 | 构建链保留 `composeTransformers(skillAppendingTransformer(), temperatureTransformer(...))` 现有组合；`syncStreamFallback` 按请求档案计算；`getClassifier()` **固定默认 chatModel Bean**；StreamHub 不受影响（只转发，不关心模型） |
| `POST /models/test` | 档案连通性测试（最小请求），返回 ok/错误 |

**前端**：设置抽屉骨架（Sidebar 齿轮入口，`components/Settings/`，Tab = 模型/记忆/MCP/Skill/本地工具）+ 模型 Tab（CRUD 走 `/config/model_profiles` + 测试按钮）+ ChatWindow 顶部模型下拉（选中 id 存前端 UI 状态）。

**验收**：openai 兼容档案切换流式中文正常无降级；切回默认走 HQAI 与 v2 一致；anthropic 流式正常；改档案下一请求生效、重启档案仍在；既有单测全绿 + Factory/Registry 新单测。

### R2 记忆管理（D4，范围较原 F2 扩大：本机 + 共享两层）

> **状态（2026-12-04）：已落地。** 后端 `MemoryController`（本机两层 GET/PUT + `/memories` 检索/删除代理 + `/memory/shared/config` 配置读写与连通性测试）+ 前端「设置 → 记忆」Tab（共享记忆开关 + 表单 + 回显）。
>
> 共享记忆连接信息存 SQLite `app_config`（键 `shared_memory.openviking`，env 仅作首次默认值），由 `SharedMemorySettings` 持有快照、`OpenVikingClient` 每次调用取当前配置——**改完即生效，无需重启，也不需要重建 assistant 缓存**（`MemoryTools` 取消启动期条件装配，改在调用时判断开关）。保存不做连通验证（可用「测试连接」单独验证）；apiKey 永不回显。OpenViking delete 契约未实测，服务不可用时检索返回空、删除降级只读（永不抛异常）。记忆由 AssistantRegistry 每请求即时读取，管理界面修改后下一轮对话立即生效。

| 层 | 端点 | 内容 |
|----|------|------|
| 本机画像 | `GET/PUT /memory/user-profile` | 读写 `~/.himate/USER.md`（复用 UserMemoryStore 的 8KB 钳制） |
| 本机长期记忆 | `GET/PUT /memory/longterm` | 读写 `~/.himate/MEMORY.md`（16KB 钳制；PUT 走 rewriteMemory 同款合并逻辑防膨胀） |
| 共享记忆 | `GET /memories?query=&limit=`、`DELETE /memories?uri=` | OpenViking 代理；`OpenVikingClient` + `delete(uri)` |

**前置实测（D4 第一件事）**：OpenViking 删除端点未实测过——失败则共享组降级只读，删除置灰。

前端记忆 Tab：两组卡片；本机两组用 Markdown 编辑器（简易 textarea 即可）；共享组搜索框+列表（摘要/score/uri）+删除确认；顶部固定提示「共享记忆无用户隔离」。

**验收**：编辑 USER.md 后模型回答能引用新画像；共享删除后检索不命中；OpenViking 宕机前端不白屏。

### R3 MCP 热加载 + Tab（D5-D6）

> **状态（2026-12-04）：已落地；2026-12-05 补齐批量导入与删除。** `McpServerLoader`（配置合并层，可单测）→ `McpManager`（持有快照，`reload()` 建新客户端后原子替换再关闭旧的）→ `DelegatingMcpToolProvider`（稳定 bean，每次 provideTools 取当前 provider，**已缓存的 assistant 也即时用上新工具**）。端点 `GET /mcp`、`POST /mcp/reload`；前端「设置 → MCP」Tab 展示 server/连接状态/工具清单。
>
> **粘贴批量导入/删除（2026-12-05）**：`McpConfigStore` 解析 Claude Desktop 风格片段（`mcpServers` / 裸映射 / 单 server 对象），stdio 与非法名称/URL 逐条跳过并给原因；`POST /mcp/import` 支持 `dryRun` 预览与 `target=user|project`，写入走临时文件原子替换并保留其他字段；`DELETE /mcp/servers/{name}?target=` 按来源删除；`ServerStatus` 增加 `source` 供界面定位来源。前端导入面板含预览、覆盖开关、警告与逐条动作，application.yml 来源禁用删除按钮。**启停（2026-12-05）**：`PUT /mcp/servers/{name}/enabled` 写回目标层级 enabled 后重载，返回 `serverConnected/toolCount/connectError`；界面每个 server 有启停开关与四态指示（可用/已连接无工具/不可用/已禁用），启用后连不上直接红点并展示原因；application.yml 来源不可启停。

文件已是配置事实源（user/project/yml 三级合并已落地），本项只补**运行时生效**与**可视化**，不做编辑器（文件由用户维护，Tab 提示路径）。

**后端**

| 组件 | 职责 |
|------|------|
| `config/McpManager.java` | 包裹现有 McpClients 重建逻辑：`reload()` 重读三级 mcp.json → 重建 client 集合 → 重建 volatile `McpToolProvider`；连接失败条目跳过（failIfOneServerFails=false 语义保留） |
| `DelegatingToolProvider` | 替代静态注入的单例 provider：每次调用从 Manager 取当前 provider（重载**即时生效**，无需重建 assistant） |
| `McpController` | `GET /mcp/servers`（名称/url/enabled/状态）；`GET /mcp/servers/{name}/tools`（预览）；`POST /mcp/reload` |
| 清理 | `HiMateService` 注入改为 DelegatingToolProvider；yml `mcp.servers` 段标 deprecated（下版删除，本版仍兼容读取） |

**前端 MCP Tab**：server 列表卡片（状态点 / tools 数）+ 「重载配置」按钮 + 配置文件路径提示（`~/.himate/mcp.json` / 项目 `.himate/mcp.json`）。

**验收**：改 mcp.json 加 server → Tab 重载 → 无重启下一轮 ToolTrace 可见新工具；坏条目跳过不影响其余；空配置启动正常。

### R4 技能启停 + Tab（D7-D8）

> **状态（2026-12-04）：已落地。** 禁用名单存 SQLite `app_config`（键 `skills.disabled`）；`SkillRegistry` 提供 `active()/setEnabled()/rescan()`，`promptSection()` 与 `loadBody()` 均按启停过滤（清单是每请求实时生成，改完立即生效）。`SkillTools` 去掉启动期条件装配，禁用技能返回明确提示。端点 `GET /skills`、`PUT /skills/{name}`、`POST /skills/rescan`；前端「设置 → Skill」Tab 逐项开关 + 重新扫描。

目录式安装与 loadSkill 按需加载已落地，本项补**启停控制**与**可视化**。
>
> **上传安装与调用流程优化（2026-12-05）**：`SkillInstaller` 支持 `.zip`（含包装目录/多级 references）与单个 `SKILL.md`，安装到 `~/.himate/skills/<name>`（`skills.install-dir` 可覆盖），拒绝 zip 路径穿越、限制 20MB/64MB/1000 条、同名需 `overwrite=true`；`POST /skills/install` 装完即重扫。`SkillRegistry` 名称匹配忽略大小写与空白、新增 `dirOf/resources/readResource`（只读文本、≤512KB、路径越界拒绝）；`SkillTools` 新增 `readSkillResource` 按需读取附带文件，清单描述截断到 160 字符避免 prompt 膨胀。前端 Skill Tab 增加上传入口与覆盖开关。

**后端**

| 组件 | 职责 |
|------|------|
| 启停存储 | app_config KV key `disabled_skills`（JSON 数组，经现有 `/config/{key}` API）——零后端新端点 |
| `SkillRegistry` 扩展 | 注入 disabled 集合：`listSkills()` 过滤禁用项；`skillAppendingTransformer` 只注入启用技能清单（禁用技能模型不可见、loadSkill 拒绝） |
| `SkillController` | `GET /skills`（扫描列表含禁用状态）、`PUT /skills/{name}/enabled`、`POST /skills/rescan`（重扫目录，新增技能免重启） |

**前端 Skill Tab**：卡片列表（名称 / 描述 / 来源目录 / 启用开关）+ 「重扫目录」按钮 + 安装引导文案（「将含 SKILL.md 的技能目录放入 `~/.himate/skills` 后点重扫」）。

**验收**：禁用后清单不注入、loadSkill 拒绝并提示；重扫后新技能免重启可用；重启后禁用状态从 DB 恢复；无技能时行为与现状逐字节一致。

### R5 本地命令执行（D9-D10）

> **状态（2026-12-04）：已落地，并按实际使用反馈加强。** 三层安全门：①总闸（yml `agent.shell.allowed` 作首次默认，改由 `ShellSettings` 存 SQLite，**管理界面开关即时生效**；工具始终注册、调用时判断，已缓存 assistant 无需重建）②运行模式 off/confirm/auto（SQLite，运行时可切）③`ShellGuard` 黑名单（12 条内置 + yml 可追加）。目录约束：`executeCommand(command, timeoutSeconds, cwd)` 的 cwd 必须落在允许目录内（超集匹配、`..` 与符号链接归一化），默认允许 `~/.himate` 与用户目录，可在「设置 → 本地工具」增删（须已存在）；约束的是工作目录，不是文件系统沙箱。硬约束：超时钳制 120s 且到点连子孙进程强杀、stdout/stderr 各截断 8KB、历史写 `shell_history`（环形 200）。confirm 交互：工具线程阻塞等待，前端轮询待确认列表放行/拒绝，超时自动拒绝。端点 `GET /tools/shell`、`PUT /tools/shell/enabled`、`PUT /tools/shell/dirs`、`PUT /tools/shell/mode`、`POST /tools/shell/{confirmId}`、`GET /tools/shell/history`。
>
> 与 v3.0 存档差异：确认走管理界面轮询而非 SSE `confirm_request`（不侵入流式管线，避免工具线程与会话流的耦合）。

设计不变（详见 v3.0 存档），要点：`ShellTools.executeCommand(command, timeoutSeconds)` 返回 `{exitCode, stdout, stderr, durationMs, truncated}`（各截断 8KB）。

**三层安全门**：yml `agent.shell.allowed` 总闸（默认 false）→ 请求级三档 off/confirm/auto（`ChatRequest` + `shell:{enabled,mode}`）→ 黑名单正则（`rm -rf`/`mkfs`/`dd`/`shutdown`/fork 炸弹/`\| sh` 管道执行等，yml 可追加）。硬约束：超时钳制 120s、工作目录锁死 `storage.local-path`、历史写 SQLite（DbConfig 加 `shell_history` 表，环形 200 条）。

**confirm 交互流**：黑名单通过后不执行，推 SSE `confirm_request {confirmId, command}` → 前端弹窗 → `POST /tools/shell/confirm` → latch 等待 120s 超时自动拒绝 → 结果走现有 `toolResult` 事件（ToolTrace 复用）。

**注册链路**：`ObjectProvider<ShellTools>`；AssistantRegistry key 的 `shellOn` 位失效重建；启用时在技能注入位附加能力声明（前端无感）。

**验收**：总闸关→工具不可见；confirm 档 `ls -la` 弹窗放行后 ToolTrace 见 stdout、拒绝后模型改道；auto 档 `rm -rf /` 被拦截；`sleep 200` 120s 被杀；单测覆盖黑名单/截断/超时/confirmId 过期/环形清理。

> **明确不做（2026-12-04 决定）**：管理界面的「手动执行面板」（自己敲命令直接跑、看完整输出）。
> 命令执行只保留「模型发起 + 安全门」这一条路径，避免多出一条绕过模型审计的入口；
> 界面只做总闸开关、运行模式、允许目录、待确认回执与执行历史。

---

### 横切① 日志系统（2026-12-04 追加，已落地）

- `logback-spring.xml`：控制台 + `himate.log`（全量）+ `himate-error.log`（仅 ERROR）；
  按天 + 单文件 20MB 滚动，主日志保留 14 天/500MB，错误日志 30 天/200MB。
- 目录：默认 `~/.himate/logs`；`HIMATE_LOG_DIR` / `himate.log.dir` 可覆盖；
  也可在「设置 → 运行环境」切换（存 SQLite，即时生效，无需重启）。
- `LogDirEnvironmentPostProcessor` 在日志初始化前把目录换算成绝对路径
  （logback 自己不会展开 `~`）；`LogbackRelocator` 运行期重定向滚动 appender，
  失败自动回滚到原路径，避免「没日志」。

### 横切② 运行环境 Tab（2026-12-04 追加，已落地）

`GET /runtime` 汇总：应用（版本/端口/运行时长/PID）、Java（版本/厂商/VM/堆/编码/JAVA_HOME/临时目录）、
系统（OS/架构/用户目录/工作目录）、路径（SQLite 库、记忆目录与两个 md、上传目录、本地命令默认目录与允许目录、
日志目录与文件清单、技能目录、mcp.json 路径）。只读展示，唯一可改的是日志目录。

---

## 三、application.yml 处置（更新）

| 段 | 处置 |
|----|------|
| `mcp.servers.*` | **标 deprecated 注释**（已被三级 mcp.json 取代，本版仍兼容读取），下版删除 |
| `llm.*` + `hqai.llm.*` | **弱化为"服务端默认档案"**（R1 兜底 + 意图分类专用）；`.env` 注入链路不动 |
| `skills.dirs` | **保留**（R4 扫描范围） |
| `hqai.profiles.*`、`agent.research.max-searches`、`searxng/sensenova/openviking/storage.*` | **保留**——基础设施与行为参数 |
| `agent.shell.*` | **新增**——危险能力总闸与安全边界 |

配套：`DependencyHealthChecker` LLM 探活兼容"默认档案不可用"（报"未配置，等待前端档案"）；README/ARCHITECTURE 补 SQLite/mcp.json/skills 目录说明。

---

## 四、排期（D1-D11；设置抽屉随 D3 落地，各 Tab 依次挂载）

| 日 | 内容 | 产出 |
|----|------|------|
| D1-D2 | R1 后端：ModelFactory + AssistantRegistry + ChatRequest.modelId + KV 档案 + 流式开关按档案化 + 单测 | 不重启切模型 |
| D3 | 设置抽屉骨架 + 模型 Tab + 聊天页模型下拉 | R1 可用 |
| D4 | ✅ R2：本机记忆 GET/PUT + OpenViking delete 实测（失败降级只读）+ 记忆 Tab | 记忆可视可管 |
| D5-D6 | ✅ R3：McpServerLoader + McpManager.reload + DelegatingMcpToolProvider + MCP Tab | MCP 免重启生效 |
| D7-D8 | ✅ R4：disabled_skills + SkillRegistry 过滤 + SkillController + Tab | 技能可启停可重扫 |
| D9 | ✅ R5 后端：ShellTools + 三层安全门 + 单测 | 命令可执行 |
| D10 | ✅ R5 confirm 交互流（界面轮询）+ 本地工具 Tab | HITL 可用 |
| D11 | 回归：既有单测 + 流式/工具/文件/媒体/多窗口链路验证 + 文档更新 | 全量验收 |

可并行点：R3/R4 后端互不依赖；R5 仅依赖 R1 的 Registry（D2 后可插队）；R4 的启停 KV 部分零后端开发。

---

## 五、风险与边界

1. **apiKey 明文入 app_config**：本机 SQLite 文件，信任级与原 localStorage 相当；加密存储不在本期。
2. **OpenViking delete 未实测**：D4 前置实测决定共享记忆组形态。
3. **DelegatingToolProvider 与缓存 assistant**：现有 assistant 缓存持 provider 引用，热重载必须经委托层；评审时重点核对 RESEARCH 链路两处（同步+流式）。
4. **MCP listTools**：个别 server 列表为空时 UI 显示"无工具"不阻断；仅 StreamableHttp（现状不变）。
5. **本地命令无沙箱**：与后端同权限，三层门是纵深防御而非隔离；日常建议 confirm 档。强隔离需容器化，不在本期。
6. **SQLite 并发写**：单用户本地应用，WAL 足够；多实例需换 PostgreSQL（边界）。
7. **skills 与 shell 能力声明叠加**：R5 启用时注入段与技能清单同走 transformer 注入位，注意总长度（system prompt 膨胀会挤占窗口）——实现时对注入段设上限（如 4KB）。
