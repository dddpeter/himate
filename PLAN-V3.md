# 数字员工 v3 平台化计划（PLAN-V3）

> **状态：规划（2026-12-04），未实施。本版并入 SQLite 存储底座（F0）与会话历史迁移（F6）。**
> 基线：v2 已完成（同步/流式聊天、文档问答、调研、媒体生成、PPT、OpenViking 共享记忆、会话记忆落盘、多会话）。
> 目标：**SQLite 存储底座、会话历史迁移、模型配置、MCP 动态管理、共享记忆管理、Skill 安装、本地命令执行**；同步瘦身 `application.yml`。

---

## 一、代码分析结论（规划依据）

| # | 事实 | 位置 | 对设计的影响 |
|---|------|------|--------------|
| 1 | 模型是启动期单例：三级回退（通用/HQAI/demo）各建 1 个 `ChatModel`/`StreamingChatModel` Bean，HiMateService 缓存 6 个 AiService 单例绑死固定 Bean | `config/AiConfig.java`、`service/HiMateService.java` cached* 字段 | 切模型必须**按档案重建 assistant**，不能只改请求参数 |
| 2 | 流式降级开关 `syncStreamFallback` 由 `hqai.key-id` 是否存在决定 | `HiMateService` 构造器 | 自定义档案后必须**按档案判定**，否则 openai/anthropic 档案被错误降级为分句推送 |
| 3 | MCP 是静态 Bean：两个 server 靠 `@ConditionalOnProperty` 启动期装配，聚合为单例 `McpToolProvider` | `config/McpConfig.java` | 动态添加需改为 **Manager + 委托式 ToolProvider** |
| 4 | OpenViking 客户端只有 `search`/`save`，无 list/delete；会话记忆已落盘且删会话 API 已有 | `memory/OpenVikingClient.java`、`DELETE /sessions/{id}` | 共享记忆管理只需补 **delete 端点**（需实测）+ 代理 API |
| 5 | `ChatRequest` 仅 message/sessionId/filePath/fileType 四字段；`App.tsx` 无设置页 | `model/ChatRequest.java`、`App.tsx` | 三项功能共用 ChatRequest 扩展点；需新建设置抽屉 |
| 6 | AiService 接口 `chat()` 为 `@UserMessage + @MemoryId` 固定签名，@SystemMessage 为编译期常量拼接 | `HiMateAssistant.java`、`StreamingAssistant.java` | Skill 注入加 `@V("skills")` 占位符即可，不污染会话记忆窗口 |
| 7 | 持久化双轨：显示历史在浏览器 localStorage（`chat-demo-sessions`/`chat-demo-msgs-<id>`），LLM 窗口记忆在后端 JSON（`{storage.local-path}/memory/`），两轨互不感知 | `stores/chatStore.ts`、`memory/FileChatMemoryStore.java` | 换浏览器/清缓存即丢历史；SQLite 化后统一收口 |

---

## 二、设计原则

1. **单一事实源 SQLite**：会话/消息、模型档案、MCP server、Skill、杂项设置全部入库 `~/.himate/db/himate.db`；前端 localStorage 只留纯 UI 状态（当前会话 id、当前选中模型）；后端不再新增零散 JSON 落盘。
2. **服务端默认档案兜底**：`modelId` 不传时走现有 `.env` 注入的默认模型（意图分类也固定用它）；后端零配置仍可启动（demo 回退保留）。
3. **yml 只留基础设施与行为参数**：DB 路径、存储路径、SearXNG/SenseNova/OpenViking 端点、温度分档、搜索预算、shell 总闸；用户资产一律不进 yml。
4. **渲染与协议克制**：不改既有 SSE 事件结构（新增交互事件类型除外）；Skill 经 system prompt 注入而非拼接 user 消息。
5. **危险能力默认关闭**：本地命令执行设三重防线（yml 总闸 / 请求级模式 / 黑名单拦截），人工确认（HITL）优先于全自动。
6. **数据可带走**：SQLite 单文件位于用户目录，备份=复制文件，换机器迁移友好。

---

## 三、F0 SQLite 存储底座（D1-D2，全部功能的地基）

### 选型

- `org.xerial:sqlite-jdbc` + Spring `JdbcTemplate`（零 ORM，每表一个薄 DAO）——表少、访问模式简单，不引入 JPA/MyBatis。
- 连接参数：WAL 模式 + `foreign_keys=ON`；单用户本地应用无高并发，WAL 已足够。
- 路径：`${user.home}/.himate/db/himate.db`（yml `himate.db-path` 可覆盖）；启动自动建目录建表；`schema_version` 表管理后续升级。

### 表结构（v1 全量 7 表）

```sql
sessions(id TEXT PRIMARY KEY, title TEXT, created_at INTEGER, updated_at INTEGER);
messages(id TEXT PRIMARY KEY, session_id TEXT REFERENCES sessions(id) ON DELETE CASCADE,
         role TEXT, type TEXT, content TEXT, thinking TEXT,
         tool_calls TEXT,            -- JSON
         file_url TEXT, file_name TEXT, error INTEGER, created_at INTEGER);
chat_memory(session_id TEXT PRIMARY KEY, payload TEXT);   -- langchain4j 序列化窗口，SQLiteChatMemoryStore 专用
model_profiles(id TEXT PRIMARY KEY, name TEXT, protocol TEXT, base_url TEXT,
               api_key TEXT, model TEXT, max_tokens INTEGER, created_at INTEGER);
skills(id TEXT PRIMARY KEY, name TEXT, description TEXT, content TEXT,
       enabled INTEGER, installed_at INTEGER);
mcp_servers(name TEXT PRIMARY KEY, url TEXT, timeout_seconds INTEGER, enabled INTEGER);
settings(key TEXT PRIMARY KEY, value TEXT);               -- enabled_skills、shell_mode 等杂项
shell_history(id INTEGER PRIMARY KEY AUTOINCREMENT, command TEXT, exit_code INTEGER,
              created_at INTEGER);                        -- 环形保留 200 条
```

### 验收

1. 首启自动建库建表，路径符合预期；`.himate/db` 下出现 `-wal` 文件。
2. `schema_version` 升级路径（v1→v2 加列）有单测覆盖。
3. 并发写（聊天落库 + 配置保存）无 `SQLITE_BUSY`。

---

## 四、F6 会话历史迁移（D3-D4）

### 后端

| 组件 | 职责 |
|------|------|
| `SessionsController` | `GET /sessions`（列表）；`GET /sessions/{id}/messages`；`POST /sessions/{id}/messages`（批量追加，聊天完成后写）；`DELETE /sessions/{id}`（已有，改删 DB 行 + chat_memory） |
| `memory/SQLiteChatMemoryStore` | 实现 langchain4j `ChatMemoryStore`，读写 `chat_memory` 表，**替代 FileChatMemoryStore**；20 条窗口语义不变 |
| 旧数据迁移 | 启动检测旧 JSON 记忆文件一次性导入 `chat_memory` 后保留原文件只读；前端 localStorage 导入见下 |

**双表分工**（有意不合表）：`messages` 存显示历史（全量、结构化字段，前端经 API 读写）；`chat_memory` 存 langchain4j 序列化窗口。职责、格式、生命周期均不同，合并收益低、风险高。

### 前端

- `chatStore`：`persistMessages`/`loadMessages`/`touchSession` 改调 API（zustand state 形状不变）；localStorage 仅留 active 会话 id。
- **一次性迁移**：`POST /migrate/local-storage` 接收现有会话+消息（按 session id upsert，幂等）；前端首启检测旧 key 存在→导入→成功后清除旧 key；失败不清旧数据、可重试。

### 验收

1. 新消息实时入库；换浏览器/清 localStorage 后历史仍在。
2. 旧 localStorage 导入后 think 拆分、toolCalls、媒体消息无损。
3. 删会话同时清 `sessions`/`messages`/`chat_memory`。
4. LLM 窗口语义回归：第 21 条消息起最早消息不再进入上下文。

---

## 五、F1 模型配置（D5-D7）

### 数据模型（`model_profiles` 表，存储收口 DB）

```
ModelProfile { id, name, protocol: 'openai'|'anthropic'|'hqai',
               baseUrl, apiKey, model, maxTokens }
```

### 后端

| 组件 | 职责 |
|------|------|
| `ModelProfileController` | `GET/POST/PUT/DELETE /model-profiles`；apiKey 明文入 DB（本机用户目录文件，信任级与原 localStorage 相当） |
| `model/ModelProfile.java` | 档案 DTO |
| `ChatRequest` + `modelId` | 引用服务端档案 id；`null` → 服务端默认 Bean（现状不变）；**不再传档案内容** |
| `config/ModelFactory.java` | 从 AiConfig 提取 build 逻辑参数化：按 protocol 构建 `ChatModel`/`StreamingChatModel`；hqai 复用 `HqaiHttpClientBuilder`；温度沿用 `temperatureOf("chat")` |
| `service/AssistantRegistry.java` | AiService 缓存，key = `profileId:intent:sync|stream`；档案增删改按前缀失效；容量上限 32；MCP/Memory/Search 工具构建时注入（与现状一致） |
| `HiMateService` 改造 | 6 处 cached* 改查 Registry；`syncStreamFallback` 按请求档案计算；`getClassifier()` **固定服务端默认 chatModel Bean** |

### 前端

- 设置抽屉骨架（Sidebar 底部齿轮入口，`components/Settings/`）：右侧滑出，Tab = 模型 / 记忆 / MCP / Skill / 本地工具。
- 模型 Tab：档案 CRUD 走 API + 连通性测试按钮（`POST /models/test`）。
- ChatWindow 顶部模型下拉：「默认」+ 档案列表；选中 id 为纯 UI 状态存前端。

### 验收

1. 新建 openai 兼容档案（deepseek）→ 切换 → 流式中文正常、无降级分句。
2. 切回「默认」→ HQAI kimi-k2.6，行为与 v2 一致。
3. anthropic 档案流式正常。
4. 档案修改后下一请求即生效；重启后档案仍在。
5. 既有 12 个单测全绿；新增 ModelFactory 分派与 Registry 失效单测。

---

## 六、F2 共享记忆管理（D8）

### 后端

| 组件 | 职责 |
|------|------|
| `OpenVikingClient` + `delete(String uri)` | 删除单条共享记忆；失败返回 false 不抛异常（与现有错误策略一致） |
| `MemoryController` | `GET /api/v1/himate/memories?query=&limit=`（转发 search，limit 上限 20）；`DELETE /api/v1/himate/memories?uri=`（uri 走 query param，避免路径编码坑） |

**前置实测（D8 第一件事）**：OpenViking 删除端点 PLAN-V2 时代未实测。实测失败则降级**只读**：搜索+列表+摘要查看，删除按钮置灰提示"OpenViking 暂不支持"。

### 前端（记忆 Tab）

- 搜索框 + 结果列表（摘要 / score / uri）；单条删除带确认。
- 顶部固定提示：「共享记忆无用户隔离，所有用户写入对所有人可见」。
- 会话级记忆不做管理 UI（删会话已有）。

### 验收

1. 搜索结果与 `recallSharedMemory` 工具一致。
2. 删除后同关键词检索不再命中。
3. OpenViking 宕机时降级空列表/失败提示，前端不白屏。

---

## 七、F3 MCP 动态管理（D9-D10）

### 存储（`mcp_servers` 表，替代原 mcp.json 方案）

首启无行 = 空表（不再预置 search/database）；`McpManager` 启动从 DB 加载，增删改启停即时写 DB。

### 后端

| 组件 | 职责 |
|------|------|
| `config/McpManager.java` | 持有 `Map<name, McpClient>`；volatile `McpToolProvider` 随 client 集合变化重建；`add/remove/toggle/listTools` |
| `McpController` | `GET /mcp/servers`（列表+连接状态）；`POST /mcp/servers`（保存并试连，返回 tools 预览）；`DELETE /mcp/servers?name=`；`PUT /mcp/servers/{name}/enabled`；`GET /mcp/servers/{name}/tools` |
| `DelegatingToolProvider` | 替代静态注入：每次调用从 Manager 取当前 provider（tools 变更**即时生效**） |
| 删除 | `McpConfig` 两个 `@ConditionalOnProperty` Bean 与 yml `mcp.servers` 段整体移除；`HiMateService` 注入改为 Manager |

仅支持 StreamableHttp 传输（与现状一致），不做 stdio。

### 前端（MCP Tab）

- server 列表卡片（名称 / url / 启停开关 / 连接状态点 / tools 数）。
- 添加表单（name / url / timeout）→ 保存即试连，工具列表预览；删除带确认。

### 验收

1. 运行中添加 server → 无重启，下一轮对话 ToolTrace 可见其工具被调用。
2. 停用后工具不再可调用；单 server 宕机不影响其余。
3. 重启后 server 列表从 DB 恢复。
4. 空表启动正常。

---

## 八、F4 Skill 安装（D11-D12）

### 定义（v1 最小化）

Skill = Markdown 指令包 + 元信息，**不绑定工具**。安装即注入 system prompt，启停即生效。

```
Skill { id, name, description, content, enabled, installedAt }   -- skills 表
```

### 后端

- `SkillController`：`GET/POST/DELETE /skills`、`PUT /skills/{id}/enabled`；启用集存 `settings` 表（key `enabled_skills`）。
- **ChatRequest 不再加 skills 字段**：后端构建请求时从 DB 读启用集拼接注入段——比"前端传内容"更简，天然多端一致。
- `HiMateAssistant.chat` / `StreamingAssistant.chat` 签名加 `@V("skills") String skills`，@SystemMessage 追加 `\n{{skills}}` 段；无 skill 传空串。
- **不拼进 user 消息**：避免污染窗口记忆。需单测验证 MessageWindowChatMemory 对 system message 是更新而非追加。

### 前端（Skill Tab）

- 列表卡片（名称 / 描述 / 启用开关 / 删除）；删除带确认。
- 导入：粘贴 Markdown 或上传 `.md`（前端本地读文件后 POST 内容，无额外文件传输）。

### 验收

1. 安装「以表格风格回答」并启用 → 新回复遵循指令；停用即恢复。
2. 启用 skill 后窗口内 system message 不重复（单测断言）。
3. 无 skill 请求的提示词与 v2 逐字节一致。
4. 启停即时生效，重启后状态从 DB 恢复。

---

## 九、F5 本地命令执行（D13-D14）

### 前置事实

- 后端为本地进程，`ProcessBuilder` 无 TTY：交互式命令（vim、`sudo` 密码）天然不可用，工具描述向 LLM 声明此边界。
- SSE 单向：confirm 模式采用「SSE 通知 + REST 确认」双通道，仅新增 `confirm_request` 事件类型。

### 工具定义

`tools/ShellTools.java`（`@Tool`）：`executeCommand(command, timeoutSeconds)` → `{exitCode, stdout, stderr, durationMs, truncated}`；stdout/stderr 各截断 8KB；非 0 退出码原样返回。

### 安全模型（三层，缺一不可）

| 层 | 机制 |
|----|------|
| 1 总闸 | yml `agent.shell.allowed`（**默认 false**）：false 时工具不注册，请求级声明无效 |
| 2 模式 | 前端设置三档：off（默认）/ confirm（每次执行前端确认）/ auto（黑名单+超时自动执行）；`ChatRequest` + `shell: {enabled, mode}` 请求级声明 |
| 3 拦截 | 黑名单正则（`rm -rf`、`mkfs`、`dd`、`shutdown`/`reboot`、fork 炸弹、`| sh`/`| bash` 管道执行、`chmod -R 777 /` 等；yml 可追加）；命中即拒绝并返回原因 |

其他硬约束：超时服务端钳制上限 120s；工作目录固定 `storage.local-path`；执行历史写 `shell_history` 表（环形保留 200 条），`GET /tools/shell/history` 查询。

### confirm 交互流（HITL）

1. LLM 发起工具调用 → 黑名单通过后**不执行**，生成 confirmId，推 SSE `confirm_request {confirmId, command}`。
2. 前端弹确认框（允许 / 拒绝）→ `POST /api/v1/himate/tools/shell/confirm` `{confirmId, approved}`。
3. 后端 latch 等待（120s 超时自动拒绝）→ 执行或拒绝，结果按现有 `toolResult` 事件回传（ToolTrace 复用，前端仅新增确认弹窗）。

### 注册链路

- `ObjectProvider<ShellTools>`，未启用时 Bean 不存在；AssistantRegistry cache key 前缀纳入 shell 启用状态。
- 启用时后端自动在 F4 的动态注入位附加能力声明（「可执行本地命令，须先说明目的，禁止破坏性操作」），前端无感。

### 前端（本地工具 Tab）

- yml 总闸状态只读提示；模式三选一；执行历史列表（命令 / 退出码 / 时间）。

### 验收

1. 总闸关闭：工具列表无 executeCommand，请求级声明无效。
2. confirm 模式：`ls -la` 触发弹窗，允许后 ToolTrace 显示 stdout；拒绝则 LLM 收到"用户拒绝执行"并能改道。
3. auto 模式：`rm -rf /` 类命令被拦截并返回原因。
4. 超时：`sleep 200` 在 120s 钳制下被杀，返回 timeout 标记。
5. 单测：黑名单正则、截断、超时、confirmId 过期拒绝、历史环形清理。

---

## 十、application.yml 瘦身

| 段 | 处置 |
|----|------|
| `mcp.servers.*` | **整段删除**（含 env），server 列表入 `mcp_servers` 表 |
| `llm.*` + `hqai.llm.*` | **弱化为"服务端默认档案"**：语义不变、注释标明兜底用途；`.env` 注入链路保持原样 |
| `hqai.profiles.*`、`agent.research.max-searches` | **保留**——服务端行为参数 |
| `agent.shell.*`（allowed / 黑名单追加 / 超时上限） | **新增**——危险能力总闸与安全边界，不放前端 |
| `searxng` / `sensenova` / `openviking` / `storage.*` | **保留**——启动期基础设施 |
| `himate.db-path` | **新增**——默认 `${user.home}/.himate/db` |

配套：`DependencyHealthChecker` 对 LLM 探活兼容"默认档案不可用"状态（报"未配置，等待前端档案"而非 DOWN）；README/ARCHITECTURE 增补 SQLite 数据位置与备份方式说明。

---

## 十一、排期（工作日；F0 是地基先于一切，D7 设置抽屉落地后各 Tab 依次挂载）

| 日 | 内容 | 产出 |
|----|------|------|
| D1-D2 | F0：sqlite-jdbc 依赖 + 建库建表 + 7 表 DAO + schema_version + 单测 | 存储底座 |
| D3-D4 | F6：Sessions API + SQLiteChatMemoryStore（替代 FileChatMemoryStore）+ chatStore 改 API + localStorage/旧 JSON 迁移 | 历史入库 |
| D5-D6 | F1 后端：ModelFactory + AssistantRegistry + profiles CRUD + ChatRequest.modelId + 流式开关按档案化 + 单测 | 不重启切模型 |
| D7 | 设置抽屉骨架 + 模型 Tab + 聊天页模型下拉 | F1 可用 |
| D8 | F2：OpenViking delete 实测（失败降级只读）+ MemoryController + 记忆 Tab | 记忆可搜可删 |
| D9-D10 | F3：McpManager + mcp_servers 表 + CRUD API + DelegatingToolProvider + yml mcp 段删除 + MCP Tab | MCP 热插拔 |
| D11-D12 | F4：skills 表 + @SystemMessage 注入改造 + 前端 Tab + 本地导入 + 记忆窗口单测 | Skill 可装可启停 |
| D13 | F5 后端：ShellTools + 三层安全模型 + 黑名单/截断/超时单测 | 命令可执行 |
| D14 | F5 confirm 交互流 + 本地工具 Tab | HITL 可用 |
| D15 | 回归：既有 12 单测 + 流式/工具/文件/媒体链路集成验证 + README/ARCHITECTURE 更新 | 全量验收 |

可并行点：F1 后端与 F6 前端改造无耦合，D3 后可并行；F2/F3/F4 互不依赖；F5 仅依赖 F1 的 Registry（D6 后可插队）；F2 若 delete 实测失败只做只读 Tab，空出时间提前 F3。

---

## 十二、风险与边界

1. **apiKey 明文入 DB**：本机用户目录文件，信任级与原 localStorage 相当；加密存储明确不在本期。
2. **OpenViking delete 未实测**：D8 前置实测决定 F2 形态（可删 or 只读）。
3. **langchain4j system message 与 ChatMemory 交互**：F4 关键单测点；若实测为每次追加，则改为构建 assistant 时静态注入启用 skill（代价：skill 切换按 enabledSkills hash 失效 Registry，已支持）。
4. **MCP listTools**：依赖 `DefaultMcpClient.listTools()`（协议 2025-11-25 已在用）；个别 server 列表为空时 UI 显示"无工具"不阻断保存。
5. **demo 回退与自定义档案并存**：未配置任何凭证 + 未建档案时保持 v2 demo 行为不变。
6. **本地命令无沙箱**：ShellTools 与后端进程同权限，等价于把本机 shell 交给 LLM；三层防线是纵深防御而非隔离，强隔离需容器化或独立低权限账户（不在本期）。日常建议保持 confirm 档。
7. **SQLite 并发写**：单用户本地应用无高并发，WAL 已缓解；未来多实例部署需换 PostgreSQL（明确边界）。
8. **迁移安全**：localStorage 导入幂等、失败不清旧数据可重试；旧 JSON 记忆文件导入 `chat_memory` 后保留只读，确认无误后由用户手动删除。
