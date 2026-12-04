# HiMate v3 平台化计划（PLAN-V3）

> **状态：规划（2026-12-04），未实施。**
> 基线：v2 已完成（同步/流式聊天、文档问答、调研、媒体生成、PPT、OpenViking 共享记忆、会话记忆落盘、多会话）。
> 目标：补齐五大平台化能力——**模型配置、MCP 动态管理、共享记忆管理、Skill 安装、本地命令执行**；同步瘦身 `application.yml`。

---

## 一、代码分析结论（规划依据）

| # | 事实 | 位置 | 对设计的影响 |
|---|------|------|--------------|
| 1 | 模型是启动期单例：三级回退（通用/HQAI/demo）各建 1 个 `ChatModel`/`StreamingChatModel` Bean，HiMateService 缓存 6 个 AiService 单例绑死固定 Bean | `config/AiConfig.java`（chatModel/streamingChatModel）、`service/HiMateService.java` cached* 字段 | 切模型必须**按档案重建 assistant**，不能只改请求参数 |
| 2 | 流式降级开关 `syncStreamFallback` 由 `hqai.key-id` 是否存在决定 | `HiMateService` 构造器 | 自定义档案后必须**按档案判定**，否则 openai/anthropic 档案被错误降级为分句推送 |
| 3 | MCP 是静态 Bean：两个 server 靠 `@ConditionalOnProperty` 启动期装配，聚合为单例 `McpToolProvider` | `config/McpConfig.java` | 动态添加需改为 **Manager + 委托式 ToolProvider** |
| 4 | OpenViking 客户端只有 `search`/`save`，无 list/delete；会话记忆已落盘且删会话 API 已有 | `memory/OpenVikingClient.java`、`DELETE /sessions/{id}` | 共享记忆管理只需补 **delete 端点**（需实测）+ 代理 API |
| 5 | `ChatRequest` 仅 message/sessionId/filePath/fileType 四字段；前端 `lsGet/lsSet` 模式成熟；`App.tsx` 无设置页 | `model/ChatRequest.java`、`stores/chatStore.ts`、`App.tsx` | 三项功能共用 ChatRequest 扩展点；需新建设置抽屉 |
| 6 | AiService 接口 `chat()` 为 `@UserMessage + @MemoryId` 固定签名，@SystemMessage 为编译期常量拼接 | `HiMateAssistant.java`、`StreamingAssistant.java` | Skill 注入加 `@V("skills")` 占位符即可，不污染会话记忆窗口 |

---

## 二、设计原则

1. **用户资产外移**：模型档案（前端 localStorage）、MCP server（后端 `mcp.json` 落盘）、Skill（前端 localStorage）——与项目"无 DB、前端自治"形态一致。
2. **服务端默认档案兜底**：`modelId` 不传时走现有 `.env` 注入的默认模型（意图分类也固定用它）；后端零配置仍可启动（demo 回退保留）。
3. **yml 只留基础设施与行为参数**：存储路径、SearXNG/SenseNova/OpenViking 端点、温度分档、搜索预算；用户资产一律不进 yml。
4. **渲染与协议克制**：不改既有 SSE 事件结构（新增交互事件类型除外）；Skill 经 system prompt 注入而非拼接 user 消息。
5. **危险能力默认关闭**：本地命令执行设三重防线（yml 总闸 / 请求级模式 / 黑名单拦截），人工确认（HITL）优先于全自动。

---

## 三、F1 模型配置（D1-D3）

### 数据模型（前端 localStorage，key `himate-model-profiles`）

```ts
interface ModelProfile {
  id: string            // uid
  name: string          // 显示名，如 "DeepSeek 官方"
  protocol: 'openai' | 'anthropic' | 'hqai'
  baseUrl: string       // 留空用协议默认；hqai 忽略
  apiKey: string
  model: string         // 模型名
  maxTokens?: number    // 仅 anthropic 必填语义，默认 4096
}
```

### 后端

| 组件 | 职责 |
|------|------|
| `model/ModelProfile.java` | 请求侧档案 DTO（与前端字段一一对应） |
| `ChatRequest` + `modelId` | 请求携带档案；`modelId == null` → 服务端默认 Bean（现状不变） |
| `config/ModelFactory.java` | 从 AiConfig 提取 build 逻辑参数化：按 protocol 构建 `ChatModel`/`StreamingChatModel`；hqai 复用 `HqaiHttpClientBuilder`；温度沿用 `temperatureOf("chat")` |
| `service/AssistantRegistry.java` | AiService 缓存，key = `profileId:intent:sync|stream`；档案增删改时按前缀失效；容量上限 32（超限整体清空重建）；`McpToolProvider`/MemoryTools/SearchTool 在构建时注入（与现状一致） |
| `HiMateService` 改造 | `getChatAssistant()` 等 6 处缓存改为查 Registry；`syncStreamFallback` 改为按请求档案计算（hqai/默认→按 env；openai/anthropic→真流式）；`getClassifier()` **固定用服务端默认 chatModel Bean**（省 token、降延迟） |

### 前端

- 设置抽屉骨架（Sidebar 底部齿轮入口，`components/Settings/`）：右侧滑出，Tab = 模型 / 记忆 / MCP / Skill。
- 模型 Tab：档案 CRUD 表单 + 连通性测试按钮（后端 `POST /models/test` 档案→回 "ok"/错误）。
- ChatWindow 顶部模型下拉：「默认」+ 档案列表，选择存 `chatStore`（key `himate-active-model`），请求时带 `modelId`。

### 验收

1. 新建 openai 兼容档案（deepseek）→ 下拉切换 → 流式中文正常、无降级分句。
2. 切回「默认」→ 走 HQAI kimi-k2.6，行为与 v2 一致。
3. anthropic 档案（官方或兼容网关）流式正常。
4. 档案修改后下一请求即生效（Registry 失效生效）。
5. 既有 12 个单测全绿；新增 ModelFactory 协议分派与 Registry 失效单测。

---

## 四、F2 共享记忆管理（D4）

### 后端

| 组件 | 职责 |
|------|------|
| `OpenVikingClient` + `delete(String uri)` | 删除单条共享记忆；失败返回 false 不抛异常（与现有错误策略一致） |
| `MemoryController` | `GET /api/v1/himate/memories?query=&limit=`（转发 search，limit 上限 20）；`DELETE /api/v1/himate/memories?uri=`（uri 走 query param，避免路径编码坑） |

**前置实测（D4 第一件事）**：OpenViking 的删除端点 PLAN-V2 时代未实测（只实测过 search/messages）。实测失败则本功能降级为**只读**：搜索 + 列表 + 查看摘要，删除按钮置灰提示"OpenViking 暂不支持"。

### 前端（记忆 Tab）

- 搜索框 + 结果列表（摘要 / score / uri）；单条删除带确认。
- 顶部固定提示：「共享记忆无用户隔离，所有用户写入对所有人可见」（PLAN-V2 已标注的风险）。
- 会话级记忆不做管理 UI（删会话已有）。

### 验收

1. 搜索关键词返回与 `recallSharedMemory` 工具一致的结果。
2. 删除一条记忆后同关键词检索不再命中。
3. OpenViking 宕机时接口降级为空列表/失败提示，前端不白屏。

---

## 五、F3 MCP 动态管理（D5-D6）

### 落盘格式（`{storage.local-path}/config/mcp.json`）

```json
{ "servers": [ { "name": "search", "url": "http://localhost:3000/mcp",
                 "timeoutSeconds": 60, "enabled": true } ] }
```

### 后端

| 组件 | 职责 |
|------|------|
| `config/McpManager.java` | 持有 `Map<name, McpClient>`；启动加载 mcp.json（无文件→空表）；volatile `McpToolProvider` 随 client 集合变化重建；`add/remove/toggle/listTools` |
| `McpController` | `GET /mcp/servers`（列表+连接状态）；`POST /mcp/servers`（保存并试连，返回 tools 预览）；`DELETE /mcp/servers?name=`；`PUT /mcp/servers/{name}/enabled`；`GET /mcp/servers/{name}/tools` |
| `DelegatingToolProvider` | 替代静态注入：每次调用从 Manager 取当前 provider（tools 变更**即时生效**，无需重建 assistant） |
| 删除 | `McpConfig` 两个 `@ConditionalOnProperty` Bean 与 yml `mcp.servers` 段整体移除；`HiMateService` 注入改为 Manager |

仅支持 StreamableHttp 传输（与现状一致），不做 stdio。

### 前端（MCP Tab）

- server 列表卡片（名称 / url / 启停开关 / 连接状态点 / tools 数）。
- 添加表单（name / url / timeout）→ 保存即试连，展示工具列表预览。
- 删除带确认；启停即时生效提示。

### 验收

1. 运行中添加一个 SSE StreamableHttp server → 无重启，下一轮对话 ToolTrace 可见其工具被调用。
2. 停用后工具不再出现在可调用集合；单 server 宕机不影响其余（failIfOneServerFails=false 语义保留）。
3. 重启后 mcp.json 恢复全部 server。
4. 空表启动正常（等价现"无 client 启用"路径）。

---

## 六、F4 Skill 安装（D7-D8）

### 定义（v1 最小化）

Skill = 一段 Markdown 指令包 + 元信息，**不绑定工具**。安装即注入 system prompt，启停即生效。

```ts
interface SkillRecord {   // localStorage，key `himate-skills`
  id: string; name: string; description: string
  content: string         // Markdown 指令正文
  enabled: boolean; installedAt: number
}
```

### 后端

- `ChatRequest` + `List<String> skills`（前端直接传启用 skill 的 content 数组，后端零存储）。
- `HiMateAssistant.chat` / `StreamingAssistant.chat` 签名加 `@V("skills") String skills`，@SystemMessage 追加 `\n{{skills}}` 段；无 skill 时传空串。
- **不拼进 user 消息**：避免污染已落盘的会话记忆窗口。需单测验证：MessageWindowChatMemory 对 system message 是更新而非追加，切换 skill 集合后窗口内仅一份最新 system prompt。

### 前端（Skill Tab）

- 列表卡片（名称 / 描述 / 启用开关 / 删除）；删除带确认。
- 导入：粘贴 Markdown 或上传 `.md` 文件（纯前端读取，无后端参与）。
- 启用集存 `himate-active-skills`，每次请求携带 content。

### 验收

1. 安装「以表格风格回答」skill 并启用 → 新回复遵循其指令；停用即恢复。
2. 启用 skill 后会话记忆窗口内 system message 不重复（单测断言）。
3. 无 skill 请求的提示词与 v2 逐字节一致（回归保障）。
4. `.md` 上传导入在浏览器本地完成，F12 网络面板无额外请求。

---

## 七、F5 本地命令执行（D10-D12）

### 前置事实

- 后端为本地进程，`ProcessBuilder` 无 TTY：交互式命令（vim、`sudo` 密码输入）天然不可用，工具描述中向 LLM 声明此边界。
- SSE 单向：confirm 模式采用「SSE 通知 + REST 确认」双通道，仅新增 `confirm_request` 事件类型，不改动既有事件。

### 工具定义

`tools/ShellTools.java`（`@Tool`）：`executeCommand(command, timeoutSeconds)` → 结构化结果 `{exitCode, stdout, stderr, durationMs, truncated}`；stdout/stderr 各截断 8KB；非 0 退出码原样返回（由 LLM 自行判断与调整）。

### 安全模型（三层，缺一不可）

| 层 | 机制 |
|----|------|
| 1 总闸 | yml `agent.shell.allowed`（**默认 false**）：false 时工具不注册，请求级声明无效 |
| 2 模式 | 前端设置三档：off（默认）/ confirm（每次执行前端确认）/ auto（黑名单+超时自动执行）；`ChatRequest` + `shell: {enabled, mode}` 请求级声明 |
| 3 拦截 | 黑名单正则（`rm -rf`、`mkfs`、`dd`、`shutdown`/`reboot`、fork 炸弹、`| sh`/`| bash` 管道执行、`chmod -R 777 /` 等；yml 可追加）；命中即拒绝并返回原因，LLM 不执行 |

其他硬约束：超时服务端钳制上限 120s；工作目录固定 `storage.local-path`（不提供任意 cwd）；执行历史内存环形 50 条，`GET /tools/shell/history` 查询。

### confirm 交互流（HITL）

1. LLM 发起工具调用 → 黑名单通过后**不执行**，生成 confirmId，推 SSE `confirm_request {confirmId, command}`。
2. 前端弹确认框（允许 / 拒绝）→ `POST /api/v1/himate/tools/shell/confirm` `{confirmId, approved}`。
3. 后端 latch 等待（120s 超时自动拒绝）→ 执行或拒绝，结果按现有 `toolResult` 事件回传（ToolTrace 组件复用，前端仅新增确认弹窗）。

### 注册链路

- 与 MemoryTools 同模式：`ObjectProvider<ShellTools>`，未启用时 Bean 不存在。
- AssistantRegistry cache key 前缀纳入 shell 启用状态（工具集变更需重建 assistant）。
- 启用时后端自动在 F4 的动态注入位附加能力声明（「可执行本地命令，须先说明目的，禁止破坏性操作」），前端无感。

### 前端（设置抽屉第 5 个 Tab「本地工具」）

- yml 总闸状态只读提示；模式三选一；执行历史列表（命令 / 退出码 / 时间）。

### 验收

1. 总闸关闭：模型工具列表无 executeCommand，请求级声明无效。
2. confirm 模式：`ls -la` 触发弹窗，允许后 ToolTrace 显示 stdout；拒绝则 LLM 收到"用户拒绝执行"并能改道。
3. auto 模式：`rm -rf /` 类命令被拦截并返回原因。
4. 超时：`sleep 200` 在 120s 钳制下被杀，返回 timeout 标记。
5. 单测：黑名单正则、截断、超时、confirmId 过期拒绝。

---

## 八、application.yml 瘦身

| 段 | 处置 |
|----|------|
| `mcp.servers.*` | **整段删除**（含 `MCP_SEARCH_URL`/`MCP_DATABASE_URL` env），迁移到 mcp.json；首启不预置 search/database |
| `llm.*` + `hqai.llm.*` | **弱化为"服务端默认档案"**：语义不变、注释标明兜底用途；`.env` 注入链路保持原样不动 |
| `hqai.profiles.*` 温度分档、`agent.research.max-searches` | **保留**——服务端行为参数，非用户资产 |
| `agent.shell.*`（allowed/黑名单追加/超时上限） | **新增**——危险能力总闸与行为参数，属服务端安全边界，不放前端 |
| `searxng` / `sensenova` / `openviking` / `storage.*` | **保留**——启动期基础设施 |

配套：`DependencyHealthChecker` 对 LLM 探活兼容"默认档案不可用"状态（报"未配置，等待前端档案"而非 DOWN）；README 增补 mcp.json/模型档案说明。

---

## 九、排期（工作日，依赖：D3 设置抽屉是各 Tab 的公共底座，F5 依赖 D2 的 AssistantRegistry）

| 日 | 内容 | 产出 |
|----|------|------|
| D1-D2 | F1 后端：ModelFactory + AssistantRegistry + ChatRequest.modelId + 流式开关按档案化 + 单测 | 不重启切模型 |
| D3 | 设置抽屉骨架 + 模型 Tab + 聊天页模型下拉 | F1 可用 |
| D4 | F2：OpenViking delete 实测（不可用则降级只读）+ MemoryController + 记忆 Tab | 记忆可搜可删 |
| D5-D6 | F3：McpManager + 落盘 + CRUD API + DelegatingToolProvider + yml mcp 段删除 + MCP Tab | MCP 热插拔 |
| D7-D8 | F4：@SystemMessage 注入改造 + 前端 Tab + 本地导入 + 记忆窗口单测 | Skill 可装可启停 |
| D9 | 回归：既有 12 单测 + 流式/工具/文件/媒体链路集成验证 | 验收 |
| D10 | F5 后端：ShellTools + 三层安全模型 + 黑名单/截断/超时单测 | 命令可执行 |
| D11 | F5 confirm 交互流（SSE confirm_request + confirm API + 弹窗）+ 本地工具 Tab | HITL 可用 |
| D12 | 回归扩展：F5 集成验证 + README/ARCHITECTURE 更新（含安全边界声明） | 全量验收 |

可并行点：F3 与 F4 后端互不依赖；F5 后端只依赖 F1 的 Registry，D2 后即可与 F2/F3 并行；F2 若 OpenViking delete 实测失败，D4 只剩前端只读 Tab，空出的时间提前 F3。

---

## 十、风险与边界

1. **apiKey 存浏览器 localStorage**：单用户本地应用可接受；不做多用户/鉴权，引入则需后端档案托管（明确不在本期范围）。
2. **OpenViking delete 未实测**：D4 前置实测决定 F2 形态（可删 or 只读）。
3. **langchain4j system message 与 ChatMemory 交互**：F4 的关键单测点，若实测发现 system message 每次追加，则改为"构建 assistant 时静态注入启用 skill"（代价：skill 切换需按 skillHash 失效 Registry——AssistantRegistry 已支持前缀失效，可平替）。
4. **MCP listTools 与协议版本**：预览工具列表依赖 `DefaultMcpClient.listTools()`（协议 2025-11-25 已在用），个别 server 列表为空时 UI 显示"无工具"不阻断保存。
5. **demo 回退与自定义档案并存**：未配置任何凭证 + 未建档案时保持 v2 demo 行为不变。
6. **本地命令无沙箱**：ShellTools 以后端进程同权限运行，等价于把本机 shell 交给 LLM；三层防线（总闸/confirm/黑名单）是纵深防御而非隔离，强隔离需容器化或独立低权限执行账户（明确不在本期范围）。
