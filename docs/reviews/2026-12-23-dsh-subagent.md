# DeepSeek Harness 的 subagent 做法

> 日期：2026-12-23 · 性质：调研（只读）· 源：`D:\code\deepseek-harness\packages\subagent\`（9 包）+ `packages\team\`（2 包）+ `docs/subsystems/subagent.zh.md`

## 一、总体架构：委派 seam + 可插拔后端

dsh 把 subagent 拆成**一个服务接口 + 多个后端**，而不是一个工具：

```
ctx.subagents (SubagentRuntime)         ← 统一入口：startActivation / sendMessage / interrupt / listDescendants
    ├── spawn-in-process                 ← 全新上下文的进程内子级（continuable）
    ├── fork-in-process                  ← 继承父级已完成历史的进程内子级（continuable）
    ├── acp / codex / claude-code / dsh-sdk   ← 进程外子级（一次性执行，不可续聊）
tool-subagent                            ← 向模型公开「委派」
tool-subagent-control                    ← send_message / interrupt_agent / wait_agent / list_agents
```

**关键设计**：`SubagentProvider` 接口（subagent.zh.md:334-372）只有 `name / capabilities / inheritsParentContext / continuable? / start?`。本地后端声明 `continuable: true`，服务接管身份预留、历史 fork、冷恢复、释放；外部后端只实现 `start()` 返回一个 `SubagentRun` 句柄。

## 二、与 Pi 对照

| 维度 | Pi p2 | dsh |
|---|---|---|
| 核心抽象 | 单个 `subagent` 工具 9 action | 服务接口 + 2 个工具包（委派 / 控制） |
| 工具数 | 1 | 6：`subagent` `subagent_fork` `send_message` `interrupt_agent` `wait_agent` `list_agents` |
| 上下文继承 | `context: "inherit"` 可选 | 独立后端 `fork`（显式工具 `subagent_fork`） |
| 外部后端 | 无 | ACP / Codex / Claude Code / 另一 dsh 实例 |
| 结果投递 | 消息推送 | `delivery: 'parent' \| 'caller'`——caller 模式只返回结果不注入父上下文 |
| 名称 | `name` + Session id | 根固定 `lead`，后代斜杠路径 `reviewer/checker` |
| 容量 | 无显式上限 | `SubagentCapacity { running, limit }` 共享名额池 |
| 等待 | 「不要轮询」 | `wait_agent(timeout_ms)` 显式收件箱等待 |
| 共享任务板 | 无 | `team` 包：`team_task_create/list/get/update` + `write_scopes` |
| 终态语义 | `failure: {reason, detail}` | `SubagentResult { output, diagnostic?, stopReason }`，stopReason 5 值可扩展 |

## 三、dsh 独有的三个设计（Pi 没有）

### 1. `delivery: 'parent' | 'caller'`
- `parent`：子级完成 → 作为消息注入父模型上下文
- `caller`：只返回结果给调用方，不污染父上下文

这是**「并行只读侦察」场景的正解**——HiMate 之前设想的「返回摘要 ≤2K 回父上下文」就是 caller 模式。

### 2. `wait_agent` 显式等待
Pi 的策略是「答案会推给你，不要轮询」。dsh 反过来给模型一个 `wait_agent(timeout_ms 10s~1h)`，等自己收件箱的下一条输入。两者各有道理：Pi 适合后台长任务，dsh 适合「起 3 个子级 → 等齐 → 汇总」的同步编排。

### 3. Team 共享任务板
`team_task_*` 四工具 + `write_scopes`（相对工作区的文件前缀，**仅提示不加锁**）+ 任务依赖。策略明说：「提示词策略只负责协调，不负责 confinement」。

## 四、对 HiMate 的启示（修正之前的差距表）

| 之前的判断 | dsh 的证据 | 修正 |
|---|---|---|
| 最小版 = spawn + status + answer | dsh 把「委派」和「控制」拆成两个包 | HiMate 也应拆：`subagent` 工具只管 spawn，控制走独立工具 |
| 返回摘要 ≤2K 回父上下文 | `delivery: 'caller'` 是一等概念 | 直接采用 caller 语义作为默认，parent 模式后置 |
| `send` 是第二优先级 | dsh 的 `send_message` 是独立工具，且子级身份上下文强制要求「完成时 send_message 回报」 | 维持第二优先级，但设计时就留接口 |
| 不做 Team | Team 是独立包，默认关闭 | 确认不做，但 `write_scopes` 的「仅提示」思路可借鉴 |
| 不做外部后端 | dsh 用 ACP 接 Codex/Claude Code | HiMate 已有 A2A，是同类能力，不重复造 |

## 五、dsh 的子级身份注入（值得抄的文案）

每个子级 system 里有一段固定身份（tool-subagent-control README:134-142）：

```
You are a subagent delegated by agent "lead".
Your name is "reviewer".
The root agent of your collaboration tree is "lead".

To message other agents, use send_message({ agent: "<agent-name>", message: "..." }).
When you finish, use send_message to send a self-contained result to the agent that delegated you.
Message any agent as soon as a finding changes what it should do next; sending a message does not end your turn.
Use list_agents({}) to find your collaborator agents and their names.
```

**成本**：长度与树规模无关，是持久记录的运行时上下文，位于继承历史之后，不破坏 KV cache 前缀。

## 六、结论

dsh 的 subagent 比 Pi 更工程化：**接口与后端分离、投递策略显式、终态语义可扩展、容量有上限**。但它服务的是「多 agent 协作写代码」场景（Team 任务板、write_scopes、Codex/Claude Code 外部后端），HiMate 单用户桌面版用不到这些。

**HiMate 该抄的三件事**：
1. `delivery: 'caller'` 语义——并行侦察不污染父上下文
2. 委派工具与控制工具分离——spawn 一个工具，send/list/wait 另一组
3. 子级身份注入文案——让子级知道自己是被谁委派的、完成后该向谁回报

**不该抄的**：Team 任务板、外部后端、fork 继承历史、容量名额池（单用户触发不到）。

## 七、未验证项

- `subagent-spawn-in-process` 的实际隔离边界（未读源码，只读了契约）
- `wait_agent` 与 HiMate SESSION_BUSY 排队机制的交互（未分析）
- dsh 子级是否共享父级的工具白名单（README 说「工具注册、注入服务、权限继承」由 `inheritsParentContext` 之外的因素决定，未深究）
