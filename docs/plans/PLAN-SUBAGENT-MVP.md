# PLAN-SUBAGENT-MVP —— HiMate 子智能体与长任务健壮性

> 日期：2026-12-23 · 状态：P1/P2/P3 已落地（见 §7 验收状态）· 参照：`docs/reviews/2026-12-23-subagent-gap.md`（Pi p2 对照）、`docs/reviews/2026-12-23-dsh-subagent.md`（DeepSeek Harness 对照）
> 目标读者：HiMate 维护者

---

## 0. 结论先行

1. **不做通用 subagent**。只做「并行只读侦察」窄版：`spawnReadonlyAgent(task, cwd)` × N。
2. **子 agent 不落 `messages` 表**，不碰会话锁，不占主回合轮数预算。原文写 `D:\data\files\scout-*.md`，只回 ≤2K 摘要。
3. **死循环防护 HiMate 已有**（`ToolRepetitionGuard` + `BUDGET_EXHAUSTED`），但缺 dsh 的**建议式提醒**层——这是本 plan 最高性价比的增量。
4. **长任务不中断缺的是「idle 自动续行」**（dsh `goal-round-driver`），HiMate 现在靠前端补发「继续当前任务」，进程一挂就断。
5. **DeepSeek 适配 HiMate 基本够用**（langchain4j OpenAI/Anthropic 双协议 + `returnThinking(true)`），但缺 dsh 的**结构化错误分类与请求归因**——这是可借鉴的第二性价比项。

**MVP 估算**：3 个迭代，约 5 天。

---

## 1. 三份调研的横向对照

| 维度 | Pi p2 | dsh | HiMate 现状 | 差距 |
|---|---|---|---|---|
| 委派接口 | 单工具 9 action | 服务 + 2 工具包 | 无 | 需建 |
| 投递语义 | 消息推送 | `delivery: parent\|caller` | 无 | 采用 caller |
| 上下文继承 | `context: inherit` | 独立 `subagent_fork` 工具 | 无 | 不做 |
| 轮数预算 | 有 | goal-round 额度 | `AgentTuningSettings.roundTripsFor` | 已有 |
| 重复检测 | 有 | `repeat-tool-reminder`（建议式） | `ToolRepetitionGuard`（熔断式） | **缺中间层** |
| 超时 | 工具自带 | `timeout-policy`（协作式） | 工具各自 timeout | 缺统一挂载 |
| 后台任务 | 有 | `jobs` 三包（按 owner 隔离 + 完成通知） | A2A 任务 + watchdog | 有近似 |
| idle 续行 | 有 | `goal-round-driver`（预留+准入+竞态防护） | 前端补发「继续」 | **缺** |
| 错误分类 | 粗 | 20+ 稳定 code（`RATE_LIMIT`/`CONTENT_REFUSED`/`EMPTY_RESPONSE`…） | `isTransientStreamError` 二分 | **缺细分类** |
| 请求归因 | 无 | `x-ds-trace-id`/`x-ds-request-id` 落 finish/error | 无 | **缺** |
| DeepSeek 思考 | 有 | `output_config.effort` 四档 + `thinking.type` | `returnThinking(true)` + effort 档位 | 够用 |
| 团队任务板 | 无 | `team` 包（write_scopes + 任务依赖） | `todoWrite` 会话级 | 不做 |

---

## 2. 子 agent 设计（HiMate 窄版）

### 2.1 契约

```
spawnReadonlyAgent(task: string, cwd?: string, profileId?: string) → { scoutId, artifactPath }
```

- **只读工具**：子 agent 工具集 = `grep` / `readFile` / `listDir` / `web_search` / `web_fetch`（只读）。
  不给 `write_file`/`edit_file`/`executeCommand`（HiMate 的 shell 工具名是 `executeCommand`）。
- **独立记忆**：子 agent 用独立 `ChatMemory` 实例（`FileChatMemoryStore` 按 sessionId 分目录天然隔离，sessionId = `scout-<uuid>`）。
- **独立模型档案**：默认继承父会话档案，可用 `profileId` 覆盖（支持「侦察用便宜模型」）。
- **不落 messages 表**：子 agent 的对话不写 `SessionMessageStore`，因此不参与三读者一致性（模型历史 / 检查点 / 落库副本）。
- **不碰会话锁**：`tryLockSession` 只保护主会话；子 agent 在独立线程池跑。
- **不占主回合轮数**：`maxToolCallingRoundTrips` 是 assistant 级配置，子 agent 走自己的 assistant 实例，独立预算（默认 40 轮）。

### 2.2 产物与回传

- 子 agent 把完整发现写到 `D:\data\files\scout-<uuid>.md`。
- 工具返回给父模型：`{ scoutId, status, summary(≤2000字符), artifactPath }`。
  - `status`: `done` / `failed` / `timeout` / `aborted`
  - 摘要超 2K 时**首尾保留**（与 HiMate 现有 `truncateToolOutput` 口径一致：错误信息通常在尾部）。
- 父模型看到的是**一次工具结果**，不注入子 agent 的中间过程。

### 2.3 并发与容量

- 并发上限：默认 4 路（`scout.max-concurrent`），单次 spawn 批次最多 8 路。
- 超限的 spawn 立即返回错误，不排队。
- 每路独立超时：默认 180s（`scout.timeout-seconds`），超时 → `status=timeout`，任务仍在后台跑但结果丢弃。

### 2.4 代码落点

```
backend/src/main/java/top/dddpeter/himate/
  agent/scout/ScoutService.java          # 编排：spawn、批次、容量、超时
  agent/scout/ScoutTask.java             # 状态机记录（内存，不落库）
  agent/scout/ScoutToolFactory.java      # 只读工具装配
  tools/ScoutTools.java                  # @Tool 暴露 spawnReadonlyAgent
  service/AssistantRegistry.java         # 新增 Family.SCOUT 家族
```

`AssistantRegistry.Family` 现有 `CHAT/RESEARCH/DOCQA`，新增 `SCOUT`：
- `builtinToolsFor(Family.SCOUT)` 只装只读工具；
- `roundTripsFor("scout")` 默认 40（`AgentTuningSettings` 新增 `agent.tool.scout-round-trips`）；
- scout assistant 用独立 `chatMemoryProvider`，sessionId 前缀 `scout-`。

### 2.5 明确不做

- 子 agent 写文件 / 执行 shell / 嵌套 subagent。
- 前端可见的子 agent 面板（结果以工具卡呈现即可）。
- 子 agent 之间互相通信（dsh 的 `send_message`/`list_agents`）——单用户场景无协同对象。
- 上下文继承（dsh `fork`）——父上下文 20K 注入会让子 agent 成本失控。

---

## 3. 长任务不中断

### 3.1 现状与缺口

HiMate 现状（代码证据）：
- `BUDGET_EXHAUSTED` → SSE 下发 `autoResumeExtras` → 前端补发「继续当前任务：<goal>」（`HiMateService:2482`、`resumeGoalOf:2826`）。
- `OUTPUT_TRUNCATED`（finishReason=LENGTH）→ 同口径自动续跑，仅首段截断才续。
- `REPEAT_LOOP_ABORTED` → 熔断终止，**故意不给** autoResume 载荷（防「拦截→终止→续跑→空转」）。

缺口：**续跑依赖前端在线**。桌面壳关窗口、进程重启、机器睡眠 → 长任务断在原地。

### 3.2 借鉴 dsh `goal-round-driver`

dsh 的四个关键设计（`packages/goal/goal-round-driver/README.zh.md:69-75`）：

| 设计 | 做法 | HiMate 落地 |
|---|---|---|
| **先预留，后准入** | idle 时预留 `roundsStarted+1`，只有真正进入步骤的 goal 消息才计数 | `AgentTurnStore` 加 `rounds_started` / `rounds_max` 列；续跑提示入队即预留，落库才算数 |
| **竞态防护** | `agent/pre-step` 监听器在步骤进入前校验预留记录与当前 goal 是否一致 | 复用现成 `AgentTurnReconciler`（已在做对账） |
| **持久性检查点** | 排队前 `ctx.sessions.flush()`，失败则停用续行 | 续跑前落库 turn 状态，失败即停 |
| **fail-closed teardown** | 关准入 → 停续行 → 取消在途 → 等停稳 | 应用关闭时停续行（已有的 running turn 收口逻辑上加一条） |

dsh 的三条硬规则，HiMate 直接照抄：
- **取消绝不自动重启**——被取消的 goal 下次 idle 时暂停，不复活。
- **resume/fork 后续行保持停用**，直到用户显式授权。
- **额度耗尽记 blocker**（稳定 code），不静默停。

### 3.3 HiMate 的实现路径（分两阶段）

**阶段 A（低风险，先做）**：把「续跑」从「前端补发」升级为「后端可续」。
- 新增 `TurnAutoResumeService`：监听 `BUDGET_EXHAUSTED` / `OUTPUT_TRUNCATED` 收口事件，在**同一进程内**排一条续跑请求（复用现有 `chatStream` 路径，`autoResumeSegment` 递增）。
- 前端补发逻辑保留，但后端先到先得——用 `AgentTurnStore` 的 `auto_resume_claimed` 标志做互斥。
- 触发条件：应用仍在运行且会话未被用户显式停止。

**阶段 B（跨进程）**：桌面壳常驻时由 shell 触发；但 HiMate 桌面版已经是常驻后台进程（点 X 最小化到托盘，后端继续跑），所以阶段 A 基本就覆盖了「窗口关闭」场景。真正的跨重启恢复需要 turn 状态机 + 「重启后来一次自动续跑」启动钩子——列为 P2。

### 3.4 长任务的第二个缺口：子 agent 后台化

dsh 的 `jobs` 三包（`packages/jobs/README.zh.md:12`）解决的是「长任务不阻塞当前轮次，完成后通知，无需轮询」。

HiMate MVP 不做通用 jobs，但 scout 借这条思路：
- spawn 返回立即，不等结果（否则占用主回合轮数与 token）。
- scout 完成后，把摘要作为**延迟工具结果**注入父会话（HiMate 已有 `interject` 插话机制可复用）。
- 父模型不主动轮询——结果到达才打断。

这正是 dsh 的 `delivery: caller` + 完成通知。

---

## 4. 死循环防护

### 4.1 HiMate 现状（已相当完整）

- `ToolRepetitionGuard`（`config/ToolRepetitionGuard.java`）：同参重复调用计数，**引导文案** → 满 `ABORT_AFTER_BLOCKED` 次抛 `ToolLoopAbortedError`（继承 `Error` 穿透 langchain4j 的 `catch(Exception)`）→ `HiMateService` 按 `REPEAT_LOOP_ABORTED` 收口。
- `maxToolCallingRoundTrips`（默认 200）总量闸。
- 轮数过半 / 4/5 处下发收敛提示（`HiMateService:2692`）。

**已实证的坑**（写进代码注释，勿重犯）：拦截文案对弱模型完全免疫——count 涨到 32 循环不灭，只认硬终止。

### 4.2 缺的：dsh 的建议式提醒中间层

dsh `repeat-tool-reminder` 的设计（`packages/guard/repeat-tool-reminder/README.zh.md:76-90`）：

| dsh 机制 | HiMate 落地 |
|---|---|
| 阈值分级提醒 `[3, 5, 8]`，首个简短、后续详细（带工具名+规范化参数） | `ToolRepetitionGuard` 增加分级提醒：第 3 次发简版「先看上次结果」，第 5 次发详版（工具名 + 参数预览 500 字符） |
| **规范化精确匹配**：深排序键 + `JSON.stringify` | 已有（见 guard 现有实现），确认口径一致 |
| **仅建议不否决** | 保持；最终仍由 `ABORT_AFTER_BLOCKED` 硬终止兜底 |
| **被拒绝的调用也计数** | 确认现实现是否覆盖「被 `PreToolUse` hook 拒绝的调用」——**这是待验证点** |
| `restartCountAfter`（等待类调用重置计数，不自计） | HiMate 无等待类工具，但 `executeCommand` 成功执行后不应重置计数 |
| `exclude`：记录类工具不计数也不重置 | HiMate：`todoWrite` / `saveMemory` 应 exclude——它们是进度记录，穿插其间不该掩盖循环 |
| 精确匹配绕不过近似变体（改个路径就绕过） | dsh 承认此限制并选择不做模糊匹配；HiMate 同 |
| **按 agent 隔离**：父与子 agent 不共享链 | HiMate scout 天然隔离（独立 assistant） |
| 压缩不重置链 | 保持 |

**为什么这是最高性价比的增量**：HiMate 现在只有「引导（可能被无视）→ 硬熔断」两级，中间缺了 dsh 的「分级提醒」。加一级能把「52 次同参调用」这类事故提前拦在第 3 次。

### 4.3 缺的：超时统一挂载

dsh `timeout-policy`（`packages/guard/timeout-policy/README.zh.md:60-69`）：
- 工具在 `ToolDefinition` 上声明 `timeoutMs`，包装层在 `tools/execute` 统一套截止时间；
- 超时映射为结构化结果：`isError: true` + `Error: tool call timed out after <ms>ms` + `code: TOOL_TIMEOUT`；
- **协作式**：只发 `exec.signal`，工具不理会就一直等——不假装能硬停。

HiMate 落地：
- 给长耗时工具（`web_fetch`、`web_search`、`executeCommand`）加统一超时声明；
- 超时结果用结构化 code，让模型能区分「超时」与「工具内部报错」。

### 4.4 四层防护总表

```
第 1 层  轮数预算      maxToolCallingRoundTrips（总量闸）        已有
第 2 层  分级提醒      第3次简版 / 第5次详版（建议式）          ★新增
第 3 层  硬熔断        ToolRepetitionGuard → REPEAT_LOOP_ABORTED  已有
第 4 层  超时          工具级 timeoutMs → TOOL_TIMEOUT          ★新增
```

层级分工：第 2 层减少第 3 层的触发频率；第 3 层是最后防线（弱模型不可信）；第 4 层防「单次调用挂死」拖垮整回合。

---

## 5. DeepSeek 模型适配：可借鉴什么

### 5.1 HiMate 现状（够用）

- `ModelFactory` 支持 OpenAI 兼容 + Anthropic 双协议（`:109`/`:130`/`:182`/`:362`），四处都 `.returnThinking(true)`。
- 档案有 `thinking_enabled` + `reasoning_effort`（`DbConfig.java:273-274`），档位 `none/minimal/low/medium/high`。
- `SelfHealingStreamingChatModel` 处理 thinking 流与空响应判定（有 thinking 无正文也算空，`onPartialThinking` 已转发）。
- DeepSeek 在 provider presets 里有（`api.deepseek.com`）。

**结论：模型适配层不需要重写。** dsh 的 `llm-deepseek` 是自建传输层（因为它要控 Files API / 思考签名 / 缓存计量），HiMate 用 langchain4j 已覆盖等价能力。

### 5.2 真正值得借鉴的三件事

#### (a) 结构化错误分类（最高价值）

dsh 的稳定 code（`packages/llm/llm-deepseek/README.zh.md:127`）：

```
AUTH(401/403) / QUOTA / RATE_LIMIT / CONTEXT_WINDOW_EXCEEDED
INVALID_REQUEST / SERVER / HTTP_<status>
TRANSPORT / ABORTED / TIMEOUT / STREAM_CLOSED / MALFORMED_RESPONSE
INVALID_TOOL_ARGUMENTS / EMPTY_RESPONSE / CONTENT_REFUSED
MISSING_CREDENTIAL / INVALID_CREDENTIAL
```

HiMate 现在只有 `isTransientStreamError(err)` 二分（超时/断连/5xx 算瞬态，其余算参数错）。改成分类码后：
- `RATE_LIMIT` → 退避重试（HiMate 现在直接归入瞬态，行为差不多，但没法精确退避）
- `CONTEXT_WINDOW_EXCEEDED` → 触发压缩（现在可能误判）
- `CONTENT_REFUSED` → **明确不重试**（dsh：默认重试策略结束本次尝试，Web 撤回已流式显示的回复，模型历史不含这段回复）——HiMate 现在没这个语义
- `EMPTY_RESPONSE` → 可重试（dsh 默认重试）
- `INVALID_TOOL_ARGUMENTS` → 不重试（dsh：默认重试策略会重试它——注意 dsh 自己都标为可重试）

落地：`LlmCallLogListener` 已在做错误分类落库（`:164-165` 记录 error），扩分类即可，不动主链路。

#### (b) 请求归因标识（trace id / request id）

dsh 读 `x-ds-trace-id` 与 `x-ds-request-id`（依次回退 `request-id` / `x-request-id` / `x-deepseek-request-id`），把二者记在 `finish` 与 `LlmError.failure` 上（`:129`）。

HiMate 现在没有——用户反馈「昨天那次卡了」无法定位到具体请求。
落地：`SelfHealingStreamingChatModel` 读响应头 → 塞进 `llm_call_stats` 新列 `trace_id` / `request_id` → 遥测页可查。

#### (c) DeepSeek 特有的两条语义

1. **启用 thinking 时 DeepSeek 接受但忽略 `temperature`**（`:111`）——HiMate 应在档案 UI 提示，而不是让用户以为调了温度有用。
2. **`reasoningEffort` 只接受 `off/low/high/max` 四档**（`:111`），HiMate 档案用 `none/minimal/low/medium/high` 五档——映射时 `none→off`、`minimal→low`、`medium→high`、`high→max`，并把不支持的档位在**网络 I/O 前**失败（dsh 用 `UNSUPPORTED_REASONING_EFFORT`）。

另外 dsh 提到 DeepSeek 官方端点是 **Anthropic Messages 兼容**（`https://api.deepseek.com/anthropic`）——HiMate 的 Anthropic 协议路径可直接指过去，这是一条现成的接入方式。

### 5.3 不借鉴的

- Files API 图片上传（HiMate 走 inline base64，且 AGENTS.md 明令图片字节不走文本通道）
- 思考签名回传（langchain4j 内部处理）
- `tool_update: addition-only` 动态工具集（HiMate 工具集固定）
- 缓存命中计量映射（HiMate 有 `cached_tokens` 字段但不做视觉计价换算）

---

## 6. 落地顺序

| # | 项 | 改动面 | 预估 | 价值 |
|---|---|---|---|---|
| P0-1 | `ToolRepetitionGuard` 分级提醒（第3/第5次） | 单文件 + 测试 | 0.5 天 | ★★★ |
| P0-2 | scout 窄版（spawn 只读子 agent） | 新包 5 文件 + Family.SCOUT | 2 天 | ★★★ |
| P1-1 | DeepSeek 错误分类扩码 + 落库 | `LlmCallLogListener` + 错误映射 | 0.5 天 | ★★ |
| P1-2 | trace_id / request_id 归因落库 | `SelfHealingStreamingChatModel` + DbConfig 列 | 0.5 天 | ★★ |
| P1-3 | 工具级 timeoutMs + TOOL_TIMEOUT 码 | 工具定义 + 包装层 | 0.5 天 | ★★ |
| P2-1 | 后端自动续跑（不依赖前端） | 新服务 + AgentTurnStore 列 | 1 天 | ★★★ |
| P2-2 | `reasoning_effort` 四档映射 + 温度提示 | 档案校验 | 0.25 天 | ★ |
| P3-1 | 跨重启恢复续跑 | turn 状态机 + 启动钩子 | 1 天 | ★★ |

**建议先做 P0-1**（半天见效，改一个文件），再做 P0-2（subagent 主体）。P2-1 是长任务健壮性的关键，但依赖 P0-1 的分级提醒先跑两周看数据。

---

## 7. 验收标准

**P0-1**
- 单测：同参工具调用 3 次 → 收到简版提醒；5 次 → 收到详版（含工具名与参数预览）；`todoWrite` 穿插不重置计数；`exclude` 内工具不计数。
- 现状行为不回退：`ABORT_AFTER_BLOCKED` 熔断路径仍生效（`REPEAT_LOOP_ABORTED` 收口不变）。

**P0-2**
- 单测：spawn 返回 scoutId + artifactPath；子 agent 工具集不含写工具（断言 schema）；并发超限报错；超时返回 `status=timeout`；子 agent 不写 `messages` 表（断言表行数不变）。
- 集成：主会话发起 3 路侦察，回合结束后三份 artifact 落 `D:\data\files\`，主上下文只进 3 条 ≤2K 摘要。

**P1-1**
- 单测：`RATE_LIMIT` / `CONTENT_REFUSED` / `EMPTY_RESPONSE` 三态映射正确；`CONTENT_REFUSED` 不触发重试。

**P1-2**
- 集成：一次真实调用后 `llm_call_stats` 有 trace_id / request_id（或明确为 null 并记录原因）。

**P2-1**
- 集成：制造 `BUDGET_EXHAUSTED` → 关闭前端 → 后端自动续跑一轮 → turn 表 `rounds_started` 递增。

---

## 7. 验收状态（2026-12-23 真机 0.3.32 实证）

| 项 | 状态 | 提交 | 验证 |
|---|---|---|---|
| P1-1 归因头跨线程传递 | ✅ 代码完成 | `aa94fb1` | 定向单测 4/4（`StopCapableHttpClientAttributionTest` + `LlmResponseHeadersTest`）；探针实证 SSE onEvent/onComplete 与 onOpen 不同线程，onOpen 只存实例字段、首个事件/终态回调发布 |
| P1-2 trace_id/request_id 落库 | ✅ 代码完成，**效果依赖上游** | 同上 | 见下方归因头实测 |
| P2-1 续跑 blocker 落库 | ✅ 完成 | `5563de9` | `agent_turns.resume_blocker` 幂等补列；`AgentTurnStoreTest` 21/21；真机列已建，尚无撞顶/叫停触发（0 行非空属未演练非缺陷） |
| P2-2 工具共享有界池 | ✅ 完成 | `28f7ea2` | `ToolTimeoutExecutorTest` 5/5；真机 `jcmd Thread.print` 见 12 个 `tool-timeout-N` 守护线程，单池无膨胀 |
| P2-3 scout 记忆清理 | ✅ 完成 | `ac4c97a` | `ScoutServiceTest` 7/7；真机 `find` 无 `scout-*.json` 遗留 |
| P3-1 移除零引用 `retryable` | ✅ 完成 | `0c7e847` | 重试判定单一事实源 = `MessageSanitizer.isTransientError` |
| P3-2 guard 提醒不污染 JSON | ✅ 完成 | `8f315ca` | `ToolRepetitionGuardTest` 含「json结果不附提醒」用例 |
| 提示词工具绑定声明 | ✅ 完成 | `5f7385b` | `PromptToolBindingTest` 5/5 |
| 循环依赖（启动失败根因） | ✅ 完成 | `b2650ac` | ScoutService↔AssistantRegistry 环，`@Lazy` 字段注入打断；真机 0.3.32 `/api/health` UP |

### 归因头（trace_id）实测结论（2026-12-23 真机）

- **提取链路已实证可用**：Agnes（`api.agnes-ai.cn`）真机调用 3 条，`trace_id`/`request_id` 均落库成功（二者同值，上游同时回两个头）。
- **magpie 网关（127.0.0.1:3425）不回任何归因头**：直连 curl 探针响应头仅 `Content-Type` / `X-Magpie-Model` / `X-Magpie-Provider` / `Date` 四项；全时段 7919 条调用 trace_id 全空。当前默认档案 `group/strong-code-cheap` 走 magpie，故真机 trace_id 恒空——**是上游源头无值，不是代码缺陷**。
- 其余 provider（shusheng 1129 / nr 458 / 智谱 36 / 书生端砚 28）全时段 trace_id 也全空。
- **口径**：trace_id 有无取决于上游网关是否回 `trace-id`/`x-trace-id`/`x-ds-trace-id`（request 侧同理 7 个候选键）；换用会回头的上游（如 Agnes、DeepSeek 官方）即自动生效，无需改代码。
- `LlmResponseHeaders` 无日志语句，排查时 grep 日志不会有提取记录——判定走 `llm_call_stats` 表按 provider 分组统计。

### 未验证项

- ~~网关并发限流~~ **已实测（2026-12-23 真机 4 路并发探针）**：4 路 scout 同时打 magpie 同档案，6 跳 LLM 调用全部 success、零 429/超时，单跳 2.4-3.6s 与空闲基线持平，scout 总耗时 5-7s——无限流征兆。口径：轻任务短输出场景；4 路大 token 长输出余量未测。
- P2-1 blocker 写入的端到端演练（需真实触发撞顶/叫停）。
- §8 风险表中 hook 拒绝计数、scout 与档案级锁交互等仍待验证。

---

## 8. 风险与未验证项

| 项 | 说明 |
|---|---|
| 网关并发限流 | 4 路 scout 同时打同一网关是否被限流——**已实测（2026-12-23 探针）**：6 跳全 success、零 429，单跳耗时与基线持平，见 §7 未验证项 |
| scout 子 agent 的上下文成本 | 子 agent 独立 system 注入 20K 项目上下文 × 4 路 = 80K token/批——**需限制 scout 的上下文注入**（建议只注入 cwd 下的 AGENTS.md，不注入全量项目记忆） |
| `ToolRepetitionGuard` 是否统计「被拒绝的调用」 | 代码未逐行核（dsh 明确统计，HiMate 可能有缺口）——**待验证** |
| scout 与 `tryLockSession` 的交互 | scout 不走主会话，但若子 agent 用同一 profile 会不会撞档案级锁——**未验证** |
| 分级提醒的 token 成本 | 每次提醒是追加进历史的文本，循环 52 次场景会追加多条——需用阈值差（3/5/8 而非 3/4/5）控制 |
| 后端自动续跑与前端续跑的竞态 | 两端同时续跑会双倍消耗——必须靠 `auto_resume_claimed` 原子标志互斥，**不能靠前端约定** |

---

## 9. 参考

- `docs/reviews/2026-12-23-subagent-gap.md`——HiMate 与 Pi p2 的差距表
- `docs/reviews/2026-12-23-dsh-subagent.md`——dsh subagent 架构与「该抄三件事」
- `D:\code\pi\apps\p2\plugins\subagents\tools.ts`（769 行，Pi 工具定义 385-514）
- `D:\code\deepseek-harness\packages\goal\goal-round-driver\README.zh.md`（139 行，续行驱动）
- `D:\code\deepseek-harness\packages\guard\repeat-tool-reminder\README.zh.md`（189 行，重复提醒）
- `D:\code\deepseek-harness\packages\guard\timeout-policy\README.zh.md`（134 行，超时）
- `D:\code\deepseek-harness\packages\llm\llm-deepseek\README.zh.md`（228 行，DeepSeek 适配）
- `D:\code\deepseek-harness\packages\jobs\README.zh.md`（后台任务）
- `D:\code\deepseek-harness\packages\subagent\tool-subagent-control\README.zh.md`（215 行，子级控制面）
