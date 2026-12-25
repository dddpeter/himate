# PLAN-SUBAGENT-VISUAL — 子代理过程可视化（独立折叠组）

**状态**：已实现（后端编译通过 / 定向测试 77+ 通过 / 前端 tsc 通过）
**日期**：2026-12-25
**前置**：docs/plans/2026-12-25-PLAN-WRITABLE-SUBAGENT.md（可写子代理档位）

## 一、要解决什么

子代理（只读 scout / 可写 worker）在**自己的线程**里跑。此前它对前端是**黑盒**：

- 工具调用只落 `tool_call_stats` 库，**没有任何 SSE 转发**（`McpFirstToolProvider` 那条链只挂主链路工具）；
- 模型轮次输出完全不外传；
- 主会话只是一次阻塞等待：实测只读档 14s、可写档 71s、最坏 500s；
- 子代理内的确认卡走**自动放行**（`WorkerAutoApprove`），用户无从知晓放行了什么。

结果：用户既看不到子代理在干什么，也无法判断「该不该继续等」。

## 二、方案选型

用户拍板：**独立折叠组（体验更清晰）**。

考虑过三种做法：

| 方案 | 优点 | 否决理由 |
|---|---|---|
| 复用主链路 `tool_call`/`tool_result` 事件 | 零新事件类型 | 子代理动辄十几轮，混进主会话时间线会**淹没主会话自己的推理脉络**；且无法与主会话工具区分归属 |
| 新事件类型 + 独立分组 | 归属清晰、可折叠、可单独展开 | 需要前端新增渲染路径（本方案） |
| 只发最终报告 | 改动最小 | 仍是黑盒，只是从「等 500s」变成「等 500s 后看一段文字」，没解决用户诉求 |

**定案**：新增 `subagent` SSE 事件，携带子代理 id；前端按子代理 id 分组，渲染成**默认收起的独立折叠组**。

## 三、后端实现

### 3.1 事件协议

`SseEvent.subagent(workerId, tier, subRound, subKind, extra)`：

```
{workerId, tier, subRound, subKind, text?, toolId?, toolName?, input?, output?, durationMs?, done?, status?}
```

- `subKind=turn` —— 模型某轮输出（`text`），轮次号 `subRound`；
- `subKind=tool` —— 一次工具调用（`toolId` 配对 call/result，`done` 标记结束）；
- `subKind=final` —— 子代理终态（`status`）。

**字段名刻意避开 `round` 与 `kind`**：
- `round` 在本项目已是主链路 agent 轮次字段（`usage`/`round` 事件共用），混用会让前端分不清是谁的轮次；
- `kind` 已被 `SsePayload` 的 confirm 载荷占用。

### 3.2 事件桥（SubagentEventBridge / SubagentEventBridgeFactory）

`service` 包内新建，因为 `StreamHub` 是**包私有类**，`agent.scout` 包拿不到它。工厂暴露的接口不泄露 `StreamHub` 类型。

桥的两个能力：

1. **工具转发**：`ForwardingToolExecutor` 包在工具面最外层，执行前发 tool、执行后发 result。
2. **轮次监听**：`TurnListener`（`ChatModelListener`）挂在子代理模型上，每轮响应发一条 turn。

`ModelFactory` 新增 `chatModelWith(profile, extraListeners)` 重载——不改流式链路，只多一个旁路观察者。

### 3.3 路由

子代理工具的 `memoryId` 就是**主会话 id**，故事件经主会话 `StreamHub` 投递即路由正确，多窗口观看端同步可见。

`HiMateService.hubForSession(sessionId)` 取活动流；无活动流时返回 null → **不转发**（照旧只落库审计），可视化绝不拖累子代理。

### 3.4 包装顺序

可写档工具面（外→内）：`SSE 转发 → Hook 闸 → 幽灵守卫 → 重复调用熔断 → 统计`。

只读档工具面只套 `SSE 转发`（无写操作，也不过主链路的策略闸）。

### 3.5 快照键细分

`StreamHub.sendProcess` 的过程快照是**覆盖式**（同键只留最新一条）。若按 `subKind` 粗分，turn 事件会互相顶掉——子代理十几轮只剩最后一轮。故快照键按「子代理 + 种类 + 轮次号/toolId」细分。

### 3.6 终态事件

`finish(bridge, run)` 在常规收尾**之前**发终态：常规收尾会删记忆窗口，顺序反了用户只看到「运行中」。

## 四、前端实现

- `TurnSegment` 新增 `kind='subagent'`（时间线只放一个占位段，位置=子代理首次出现处）；
- `Message.subagents: Record<string, SubagentRun>` 存明细（turns/tools）；
- store 新增 `upsertSubagent`（按 round / toolId **合并**，不覆盖——子代理事件是增量的）；
- `TurnProcess` 新增 `SubagentBlock`：**默认收起**，收起态显示「档位 · N 轮 · M 次工具调用 · 状态」，展开看工具明细与每轮输出。

## 五、验证

| 项 | 结果 |
|---|---|
| 后端编译（Checkstyle 0 违规） | 通过 |
| 定向测试 `SubagentEventBridgeTest,WorkerTierTest,WorkerGuardTest,TodoToolsTest,ScoutServiceTest,ScoutToolsTest,AssistantRegistryTest,HiMateServiceTodoTest` | **83/83 通过**（12.95s） |
| `SubagentEventBridgeTest`（新增 6 例） | 通过 |
| 前端 `tsc -b --noEmit` | 通过 |
| 前端 `npm run build` | 通过（24.56s） |
| 隔离实例真实模型 E2E（18099） | **通过**（见 5.1） |

### 5.1 真实模型 E2E（2026-12-25，隔离实例 18099）

环境：DB 副本 `D:\data\files\worker-verify\verify.db`（清空 `auth_credential` 后 setup 密码换 JWT）、
独立存储/记忆/日志目录、飞书 `enabled=false`（config 指向不存在的文件）、端口 18099。

三次派发（会话 `e2e-subagent-visual-001/002/003`，每次让模型用 `Task`（`subagent_type=general-purpose`）
派一个可写子代理）：

| 次 | subagent 事件 | turn 轮次 | tool 事件 | final | 流总时长 |
|---|---|---|---|---|---|
| 001 | 16 | 5（r1..r5） | 9 | done | 32.8s |
| 002 | 21 | 6（r1..r6） | 12 | done | 24.3s |
| 003 | 26 | 7（r1..r7） | 17 | done | 35.3s |

验证点（以 003 为准）：

- 事件**实时**到达：首个 turn 6.3s、末 turn 33.8s、final 33.8s（流总 35.3s）——不是流末一次性吐出；
- `subKind` 三类齐全：turn（模型输出）/ tool（`toolId`、`done=false→true` 两次、`durationMs`、`output`）/ final（`status=done`）；
- `workerId` 全程唯一（`worker-308e4fce-…`）、`tier=worker`、`subRound` 1..7 递增；
- 子代理真实执行：listDir / executeCommand（exitCode 0）/ writeFile / readFile；
- 落盘核验：`subagent-visual-probe.txt` 22 字节，内容 `hello-subagent-visual`；
- 审计：`tool_call_stats` 该会话 11 行（Task + 子代理工具），`session_id` = 主会话 id，`worker-*` 会话 0 行；
- 记忆隔离：`memory/` 目录 0 文件，无 `worker-*` 残留。

### 5.2 E2E 暴露并修掉的两个缺陷

1. **Spring 循环依赖**（启动即失败）：`hiMateService → assistantRegistry → todoTools → scoutService
   → subagentEventBridgeFactory → hiMateService`。`StreamHub` 是 `HiMateService` 的内部 map 不是 bean，
   桥工厂必须持有 `HiMateService`。修法：工厂构造参数加 `@Lazy`（同 `ScoutService` 的
   `@Lazy AssistantRegistry` 先例）。**单测全绿也测不出**——只有真起 Spring 上下文才暴露。
2. **turn 文本 null 变字符串 `"null"`**：`String.valueOf(aiMessage.text())` 在纯工具调用轮次（无正文）
   得 `"null"`，会原样渲染进折叠组。修法：显式判空归一为空串（tool output 同理）。

## 六、未验项

1. 观看端 join 时子代理快照是否正确回放（`/chat/stream/join`）；
2. 超时/取消场景下折叠组是否停在「超时」而非「运行中」；
3. 前端 UI 实机渲染（折叠组展开/收起、轮次展示）——只验了 tsc/build，未起前端点开看。

## 七、教训

- **过程快照是覆盖式的**：按事件种类粗分键会让同类的多条事件互相顶掉，展开后什么也看不到——这类 bug 不报错、不崩，只是「看起来没数据」。
- **字段命名要避让既有语义**：`round`/`kind` 这类通用名在成熟项目里几乎必有占用，新增载荷宁可取 `subRound`/`subKind` 这种带前缀的名字。
- **可视化绝不能影响主功能**：无活动流就不转发、投递失败只 warn、工具异常原样抛出——三处旁路容错缺一不可。
- **新增跨包 @Component 依赖要跑一次真启动**：单测不装配 Spring 上下文，bean 循环依赖测不出来——这次 `mvn package` 后隔离实例启动即 `APPLICATION FAILED TO START`。
- **E2E 要自己按 utf-8 解码 SSE**：requests 对 `text/event-stream` 默认按 latin-1 解，中文会 mojibake 且 `json.loads` 失败（不是服务端问题）。
