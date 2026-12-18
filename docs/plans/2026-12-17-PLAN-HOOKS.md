# HiMate Hook 机制支持（Claude Code 兼容层）· 修订版计划 v2

> 2026-12-17 定稿。v1 口头方案 + 参照 DeepSeek Harness（`/docs/myworks/deepseek-harness/packages/hooks/`）实测实现修订。
> v1→v2 变更：① updatedInput 从「v1 支持」降级为「解析+告警不生效」；② 补多 hook 合并语义（deny>ask>allow、sticky stop）；③ 故障面全降级硬规则；④ 多 hook 改串行执行；⑤ Stop block-续跑延后 v3 且必须带连续拦截上限；⑥ 超时默认 60s（折中值）；⑦ 顶层 decision 两通道严格校验。

## 1. 目标

HiMate 支持 Claude Code 风格 hook 机制（rtk 1.4.0 / Codex 同构生态），用户可把现成 `hooks.json` 直接复用：

- 事件：SessionStart / UserPromptSubmit / PreToolUse / PostToolUse / Stop（5 个，dsh 支持面同款）
- 配置：`~/.himate/hooks.json`（用户级）+ `.himate/hooks.json`（项目级）
- 决策能力：block（exit 2 / deny）、ask（确认卡）、allow、additionalContext 注入、continue:false 记录不执行
- v2 明确砍掉：updatedInput 参数改写、http/mcp_tool/prompt/agent handler、CC 其余 23 个事件、systemMessage 面上展示（log-only）

## 2. 调研依据

| 来源 | 关键事实 |
|---|---|
| Claude Code hooks 官方参考 | 事件×matcher×handler 结构；stdin JSON / stdout JSON 决策 / exit 2 阻断 |
| Codemie hooks.md（完整 schema） | 顶层 decision 仅 approve/block；permissionDecision 仅 allow/deny/ask；两通道不互认 |
| DeepSeek Harness `packages/hooks/` | 协议库+双方言桥架构；codec/merge 精确语义；永不 throw；串行执行；hook/* log-only 审计事件 |
| HiMate 代码实测 | 接入点见 §4；ToolRepetitionGuard 死循环先例；ShellConfirmService 确认卡先例 |

## 3. 架构（照 dsh 三包拆分，HiMate 单体对应物）

```
backend/src/main/java/top/dddpeter/himate/hooks/
├── HookProtocol.java        # HookOutput（方言中立结果）+ MatcherGroup/CommandHook 配置模型 + 合并语义常量
├── HookCodec.java           # 解码：exit code / stdout JSON / stderr → HookOutput（两通道严格校验 + hookEventName 门控）
├── HookMatcher.java         # 匹配器：'' | '*' | literal-交替（CC 语义）→ java.util.regex
├── HookRunner.java          # 执行：子进程（超时强杀、进程组取消）；spawn 失败→无 exitCode 结果，永不 throw
├── HookRegistry.java        # 配置加载/合并（用户级+项目级 hooks.json）+ 热重载快照原子替换（抄 McpManager 模式）
├── HookEvent.java           # 5 个事件的 payload 组装（CC schema 字段名）
├── HookToolExecutor.java    # ToolExecutor 装饰器：PreToolUse/PostToolUse 决策执行
└── HookService.java         # 编排：UserPromptSubmit/SessionStart/Stop 挂点 + ask→确认卡 + SSE hook 事件
```

## 4. 事件→HiMate 接入点映射（已核实代码位置）

| 事件 | 挂点 | 决策执行 |
|---|---|---|
| PreToolUse / PostToolUse | `McpFirstToolProvider.provideTools` 已有的 executor 包装链最外层 → 新增 `HookToolExecutor` | deny→isError 结果文本（带换路指引）；ask→`ShellConfirmService`（kind="hook"）；allow→放行 |
| UserPromptSubmit | `HiMateService.doChatStream` 意图分类前 + `chat()` 同步入口前 | deny→SSE error `PROMPT_BLOCKED`；additionalContext 拼接进消息 |
| SessionStart | `streamToken` 开头 + 同步链路首回合，进程内 sessionId 去重 | additionalContext → system 上下文段（会话内缓存） |
| Stop | `streamToken` 的 `onCompleteResponse`/`onError`；同步 `chat()` 返回前 | v2 notify-only（审计+可选 SSE notice）；block-续跑延后 v3，实现时必须带连续拦截计数上限（参照 ToolRepetitionGuard ABORT_COUNT 先例） |

**装饰链顺序（外→内）**：HookToolExecutor → LessonObservationRecorder → ToolRepetitionGuard → ToolCallStatsExecutor → 真实工具。用户策略闸在最外层，早于熔断与统计。

**工具名口径**：HiMate 运行时工具名是 Java 方法名（camelCase：`executeCommand`/`editFile`/`todoWrite`——todo_write 事件名 bug 教训），matcher 示例与文档按 camelCase 写；snake_case 兼容仅 log-warn 提示。

## 4.1 事件 payload（CC schema，字段名一字不改）

```json
{
  "session_id": "...", "transcript_path": "", "cwd": "...",
  "hook_event_name": "PreToolUse",
  "tool_name": "executeCommand", "tool_input": {...}, "tool_use_id": "..."
}
```

- `transcript_path` 恒空串（dsh 同款：持久层无 artifact 路径可暴露）
- `cwd` = 会话工作目录（项目会话=项目目录）
- 环境变量：`CLAUDE_PROJECT_DIR`（=cwd）+ `HIMATE_SESSION_ID`；`${CLAUDE_PROJECT_DIR}` 命令串替换在配置解析时完成
- PreToolUse/PostToolUse matcher subject = 工具名；SessionStart = source；UserPromptSubmit/Stop 不匹配
- stdin 尾换行：保留（CC 口径）

## 5. 决策语义（HookCodec/HookProtocol，照 dsh codec.ts/merge.ts）

**解码（每 hook）**：
- exit 2 → `block`，stderr 为 reason
- exit 0 且 stdout 以 `{` 开头才试 JSON；坏 JSON 当纯文本（宽容）
- 顶层 `decision` 只认 `approve`/`block`；`hookSpecificOutput.permissionDecision` 只认 `allow`/`deny`/`ask`（带外伪造一律忽略，两通道不互认）
- `hookSpecificOutput.hookEventName` 与当前事件不符 → 丢弃该块事件级字段（判别名保留记录）
- 其他 exit（1/超时/spawn 失败/信号死亡）→ 非阻断告警（exitCode 缺失=spawn 失败）

**合并（多 hook 串行结果折叠）**：
- 优先级 `deny(3) > ask(2) > allow(1) > none(0)`，block 折叠为 deny、approve 折叠为 allow
- reason 仅保留胜出 rank 的（`\n\n` 连接）
- 首个 `continue:false` 置 sticky stop（记录，v2 无 run 级效果）
- additionalContext / systemMessage 按序累积

**故障面全降级（硬规则，永不 throw 进 loop）**：
- 坏正则 = 不匹配；executor 拒绝/超时 = 无 exitCode 的非阻断结果
- 配置读/解析失败 = 注册 0 hook + WARN 日志，agent 照常启动（抄 dsh「agent 仍启动」口径）
- hooks.json 属本机用户信任文件（与 mcp.json 同级信任面）

## 6. 执行步骤

### Phase 1 — 协议核心（1 人日）
1. `hooks/` 包 8 个类（§3）+ `HookController`（GET 配置回读 / POST reload / POST test 单事件干跑，仿 McpController）
2. 单测 4 个：`HookCodecTest`（exit 2/坏 JSON/两通道/带外 decision/hookEventName 门控）、`HookMatcherTest`（''/* /literal-交替/regex/坏正则）、`HookRunnerTest`（超时强杀/spawn 失败不 throw/串行）、`HookToolExecutorTest`（deny/ask 阻塞/allow 放行/装饰顺序）
3. `McpFirstToolProvider` 接线：包装链最外层套 `HookToolExecutor`（无配置时直通）
4. `mvn -q compile` + 定向单测 + `bash backend/devtest.sh`

### Phase 2 — 入口/收尾挂点 + 管理界面（1 人日）
5. `HiMateService` 三处接线（doChatStream/chat 返回前/streamToken 收尾回调）+ `SseEvent.hook` 事件（执行轨迹透出）
6. 前端 SettingsDrawer Hooks 面板（启停开关/粘贴导入/测试运行，抄 MCP 管理页交互）；PROMPT_BLOCKED 错误卡
7. SessionStart 上下文注入 + 进程内去重
8. `SseEvent.java` javadoc 事件清单补 `hook` 事件；README 能力表 + ARCHITECTURE 对应段落

### Phase 3 — 生态验证（0.5 人日）
9. 隔离 dev 实例端到端（端口 18099 独立 db，照 PLAN-TASK-RAIL 先例）：`rm -rf` 拦截 hook → 模型收到 isError+指引；PostToolUse 审计 hook → 日志+hook 事件
10. rtk 1.4.0 / Claude Code 社区真实 hook 脚本导入实测
11. stop-hook-active 防无限续跑守卫（若 v3 启用 Stop block，先做这个）

## 7. 验证计划

- 单测覆盖 §6.2 全部语义（退出码三分/两通道/合并折叠/串行/超时/门控）
- 端到端：PreToolUse deny 拦截 `rm -rf`、PostToolUse 审计落日志、UserPromptSubmit additionalContext 注入、SessionStart 上下文、ask 确认卡全流程
- 交付前收尾：tsc/build（前端改动）+ devtest.sh 全推导受影响测试
- 声明「已完成」前必须真实跑过验证命令并看到输出（AGENTS.md 收尾自证红线）

## 8. 涉及文件清单

**新增**：`backend/.../hooks/`（8 类）、`controller/HookController.java`、`test/.../hooks/`（4 测试类）、`SseEvent.hook`、前端 Hooks 面板组件
**修改**：`config/McpFirstToolProvider.java`、`service/HiMateService.java`（3 处接线）、`model/SseEvent.java`（javadoc）、`README.md`、`ARCHITECTURE.md`

## 9. 风险与对策

| 风险 | 对策 |
|---|---|
| 每工具调用起子进程延迟 | 默认 60s + per-hook `timeoutSec` 覆盖；无配置零开销（直通）；串行执行但 CC 同款 hook 数量少（每点典型 1-3 条） |
| deny 与熔断叠加致弱模型死循环 | deny 文案带换路指引（ToolRepetitionGuard 口径） |
| Stop hook 无限续跑 | v2 notify-only 根治；v3 做续跑必须先做连续拦截上限 |
| Windows pwsh 剥引号坑 | 复用 ShellLocator/ShellTools 执行链，不裸拼命令 |
| HiMateService 196KB 接线膨胀 | 每处接线独立小方法（照 emitTodoEvent 先例） |
| hook 脚本注入恶意命令 | hooks.json 是用户自写信任文件（mcp.json 同级信任面）；不透传凭证环境变量；stderr/stdout 截断（500 字） |
| hooks.json 损坏致 agent 拒启动 | 解析失败=注册 0 hook+WARN，agent 照常启动 |

## 10. v2.1 增量：updatedInput 解析 + 告警（2026-12-18 定稿）

**问题**：v2 计划承诺「updatedInput 解析+告警不生效」，但实现里 hooks 包 8 类 grep `updated` 零命中——既没解析也没告警，等于**静默丢弃**。CC 用户迁配置过来会看到 hook 照跑、参数没改，无声失败比明确不支持更坑。

**本增量做**：解析 + 显式告警（三处落地），不做改写本体。

| 落点 | 行为 |
|---|---|
| `HookCodec.decode` | 解析 `hookSpecificOutput.updatedInput`（须为对象），存入 `HookOutput.updatedInput`（原始 JSON 串）；顶层同名字段属带外伪造忽略；`hookEventName` 不符时随整个事件级字段一起丢弃；该字段坏格式只丢该字段、不影响 rank/reason/context |
| `HookCodec` 日志 | 解析到即 `log.warn`（事件名 + 键名），明示「本版本不支持改写」 |
| `HookService.runEvent` | 审计日志 + `SseEvent.hook` 的 notice 字段（「hook 请求改写工具参数，本版本未生效」） |
| `HookController /hooks/test` | 干跑结果回 `updatedInputIgnored=true` + `updatedInput` 原文，设置 → Hooks 面板可见 |

**本增量不做**（改写本体，见 §11 与下方前置条件）：

- 不改工具入参：唯一能拿到 `ToolExecutionRequest` 的落点是 ToolExecutor 层，但它跑在 `onBeforeToolExecution` **之后**——SSE 工具卡（`HiMateService:2299`）与 AgentTurnStore pending 登记（`HiMateService:2305`）已用原参数推送/落库
- 不改模型历史（模型自己的 tool_use block 仍是原参，下轮模型看到的还是它自己发的那版）

**改写本体的前置条件**（真要做时按序，缺一条就别做）：

1. 落点定死 ToolExecutor 层（ChatModel 层拿不到 sessionId 与 hook 上下文）
2. 口径照 CC 主流实测：**replace 整个 input，不 merge**（CC issue 30770 与社区实测一致——hook 须提交完整参数集）
3. 未知键/类型错 → 拒绝改写 + 告警，不放行到工具报错（CC 2.1.300 才加了这层校验）
4. 只放行 shell 家族工具
5. 审计 sidecar 同存原参与生效参数
6. 三读者一致性：SSE 工具卡 / AgentTurnStore pending / 模型历史必须与实际执行同参

**参照**：dsh `hook-protocol` 同款口径（解析但 honors 不做，bridge 记日志+告警）——见其 `codec.ts` `updatedInput` 分支与 `pre-tool-input-rewrite` Agent Note。

## 11. 明确不做（v2 边界）

- updatedInput 参数改写（dsh 也只 log+warn，一致性设计难题延期）
- http/mcp_tool/prompt/agent handler（只跑 command 形态）
- CC 其余 23 个事件（Notification/PreCompact/TaskCreated 等）
- run 级 halt（`continue:false` 只记录）
- `systemMessage` 用户面展示（log-only）
- 并行执行 hook（串行，审计对相邻）
