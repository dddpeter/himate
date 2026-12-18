# PLAN-HOOKS-REWRITE · updatedInput 改写本体（hooks v3 增量）

> 2026-12-18 立项。承接 `2026-12-17-PLAN-HOOKS.md` §10/§11：v2.1 已交付「解析+显式告警，不生效」
> （HookCodec.parseUpdatedInput → HookOutput.updatedInput → HookService 审计日志 + SSE notice + /hooks/test 面板回显），
> 本计划补最后一块缺口：**hook 请求的工具入参改写真正生效**。
> 参照：DeepSeek Harness `hook-protocol`（解析但不 honors）；CC issue 30770 与 2.1.300 的校验先例。

## 1. 问题陈述

- rtk 等生态的 hook 处理器（`rtk hook claude`）只输出 `updatedInput`，HiMate 忽略它 → rtk 类工具在 HiMate 里「hook 照跑、命令原样执行」，守卫退化为 deny+重试（多一轮模型交互，烧 token）。
- v2.1 的三处告警让「静默失败」变「可见失败」，但用户仍拿不到改写收益。
- 改写收益量化：deny+重试 = 2 次模型轮次；updatedInput 生效 = 0 次额外轮次，直接省 1 整轮。

## 2. 目标 / 非目标

**目标**：PreToolUse 阶段 hook 返回 `updatedInput`（对象）时，工具按改写后参数执行；deny/ask 路径不变。

**非目标**：
- 不支持顶层 `decision: block/approve` 通道的改写
- 不支持 PostToolUse 改写（CC 也不支持）
- 不做 merge 式部分参数改写——口径照 CC：**replace 整个 input，不 merge**（CC issue 30770 与社区实测一致，hook 须提交完整参数集）
- 不支持 `updatedInput` 出现在 deny/ask 决策中时改写（改写仅在放行路径生效：rank=allow/none 且 updatedInput≠null）

## 2.1 一致性铁律（三读者一致性）

改写生效后，同一工具调用有 3 个读者必须看到同一套参数（v2.1 §10 已列，此处为验收硬门）：

| 读者 | 现状 | 改写后的要求 |
|---|---| notice 去留 |
|---|---|---|
| SSE 工具卡（HiMateService:2299 hub.sendProcess → SseEvent.toolCall(id, name, arguments)） | 推原参 | 推**生效参数**（改写后） |
| AgentTurnStore pending 登记（HiMateService:2305 turnStore.addPendingTool(id, name, arguments)） | 登原参 | 登**生效参数** |
| 模型历史（langchain4j 把 ToolExecutionRequest 原样写回 chat memory） | 框架行为 | **必须与实际执行同参**：langchain4j 的 ToolExecutor 收到的 request 与回写 memory 的是同一对象——只要 executor 层「换参执行」不透传到 memory 回写，模型历史仍是原参 → **不一致，这是改写本体最大设计难点** |

模型历史不一致的后果：下轮模型看到的 tool_use 是原参、tool_result 却是改写参数的结果——模型困惑、重试、参数幻觉。**这是 v2/v2.1 都把改写本体延后的根本原因。**

## 2.2 模型历史一致性方案（本计划的核心决策）

经代码核实，langchain4j（本仓依赖版）`onToolExecuted(toolExecution)` 的 `toolExecution.request()` 是模型侧对象，
executor 返回的 ToolExecutionResult 只含 resultText/isError——**executor 层换参无法回写模型历史**。
真正的改写落点必须在**模型消息进入 chat memory 之前**。三个候选落点：

| 落点 | 位置 | 能否改 memory | 评估 |
|---|---|---|
| A. ToolExecutor 层换参执行 | HookToolExecutor.executeWithContext | ❌ memory 回写原参 | 执行正确、历史错 → 违反铁律，否决作为终态；可作 step1 快速收益 |
| A′. ToolExecutor 层 + onToolExecuted 侧历史修复 | HiMateService:2329 onToolExecuted 回调 | ？ | onToolExecuted 拿到 request（原参）但改不动 memory |
| B. beforeToolExecution 里构造新 ToolExecutionRequest | HiMateService:2295 | ❌ 回调对象非引用传递，改不动 | SSE/turnStore 可用（此回调本就登记 pending/SSE），但 memory 不可改 |
| C. ChatMemory 层拦截：自定义 ChatMemoryStore | HiMateService 构建链路 | ✅ messages() 加取用 | **唯一能改 memory 的落点**；ChatMemoryStore.messages(id) 返回 AiMessage 前，扫描 tool_execution_requests，对照 hook 改写记录替换 arguments——但 hook 在执行时才返回 updatedInput，时序倒挂：memory 写入发生在执行前、hook 返回在执行时 |

**定案（双落点）**：
- **执行换参：ToolExecutor 层（落点 A）**——HookToolExecutor 拿到 updatedInput 后构造新 ToolExecutionRequest（id/name 不变、arguments=改写 JSON），执行 delegate；PostToolUse 审计双存原参+生效参数。
- **历史修复：UserMessage/AiMessage 进入 memory 委托前（落点 C′）**——不改 langchain4j 框架，自己持 hook 改写登记表（`session+tool_use_id → updatedInput JSON`，TTL 清理），在 ChatMemoryStore 委托链上把 AiMessage 里的 tool_execution_requests 按 id 替换 arguments。时序核实点：langchain4j DefaultToolService/ToolService 执行完成后把 AiMessage(含 tool_use) 与 ToolExecutionResultMessage 加入 memory 的确切顺序，在 Phase 0 用最小复现钉死（决定替换发生在「写入前」还是「读取时」）。
- 若 Phase 0 证实「读取时」替换可行（messages() 读取时查登记表替换），**优先读取时替换**——无需拦截写入路径，登记表 TTL 短（如 1h）即可，实现最小。

「读取时替换」伪码：
```
class HookRewriteChatMemoryStore implements ChatMemoryStore {
    Map<sessionId+toolUseId, updatedInputJson> rewrites; // TTL 清理
    List<ChatMessage> getMessages(id) {
        msgs = delegate.getMessages(id);
        for (AiMessage m : msgs) if (m.hasToolExecutionRequests())
            对每个 req：rewrites.get(sessionId+req.id) 命中 → 构造替换后的 AiMessage
        return msgs;
    }
```

HookToolExecutor 执行换参时登记 `session+reqId → updatedInput`；ChatMemoryStore 读取时按登记替换。
PostToolUse 审计：原参 + 生效参数双存（审计 JSON 串，log + hook SSE notice 附带）。

## 2.2.1 校验规则（照 CC 2.1.300 先例）

1. updatedInput 须为 JSON 对象（v2.1 已校验，复用 HookCodec.parseUpdatedInput）
2. **replace 整个 input**：hook 必须给完整参数集，不做字段级 merge
3. 改写放行前校验改写参数与工具 schema 化后一致（ langchain4j AiServiceTool 有 schema 元数据，McpFirstToolProvider 加壳点有 AiServiceTool 引用——校验放这里执行校验；未知键/类型错 → 拒绝改写放行原参 + WARN + notice（不放行改写参数到工具层报错，CC 2.1.300 先例）
4. 只放行 shell 家族工具（executeCommand/executeCommandBackground/checkJob 三个 HiMate 内置工具；MCP 工具暂不放行——MCP server 的参数语义 HiMate 不可知）
5. 攘外必先安内：改写只在该会话 PreToolUse hook 链返回 updatedInput 时触发

## 3. 改动清单（预计 ~350 行，含测试）

| # | 文件 | 改动 |
|---|---|---|
| 1 | HookCodec.java | parseUpdatedInput 不变；新增「是否放行改写」判定辅助（rank≤ALLOW 且 updatedInput≠null） |
「是否放行」判定放 HookService/HookToolExecutor，不硬编码进 codec；
| 2 | HookToolExecutor.java | 根据合并决策（rank≤allow 且 updatedInput≠null）构造新 ToolExecutionRequest 执行 + 登记改写（session+reqId → updatedInput）；PostToolUse 审计双存原参+生效参数 |
| 2b | HookService | preToolUseBlock 拆成 preToolUseEvaluate → {rank, reason, updatedInput}（现有 preToolUseBlock 保留为薄包装保兼容）；新增改写登记表（session+toolUseId → updatedInput JSON，ConcurrentHashMap + TTL 1h，超界清理） |
| 3 | 新文件 hooks/HookRewriteRegistry.java（~80 行） | 改写登记表：登记/查询/清理（TTL 1h + 上限 1000 条，超限整体清空，抄 SessionStart 善后口径）；sessionId+toolUseId 复合键 |
| HookRewriteRegistry 也可内聚到 HookService 内部类，Phase 0 后定 | | |
4 | 新文件 config/HookRewriteChatMemoryStore.java（~60 行） | ChatMemoryStore 姊妹层：委托真实 store，messages() 读取时按登记替换 AiMessage 的 tool_execution_requests arguments；未命中登记 → 原样返回
| 5 | HiMateService（构建链路） | ChatMemory 构建（AssistantRegistry:523 等四处 builder.toolProvider 附近构建 memory 的地方）把真实 ChatMemoryStore 包上 HookRewriteChatMemoryStore；注入 HookRewriteRegistry
| 6 | SSE 工具卡 / turnStore pending | beforeToolExecution 回调里查登记表：命中 → 用生效参数推 SSE/登 pending（beforeToolExecution 在 executor 之前跑，此处查询时机成立）
| 7 | SseEvent | toolCall 事件不动；hook 事件 notice 文案更新（改写生效后 notice 文案换成「参数已改写执行」）；updatedInputIgnored 改为 updatedInputApplied
| 8 | HookController /hooks/test | updatedInputIgnored → updatedInputApplied=true + notice 更新
| # | HookCodecTest | 新增：改写放行判定（allow+updatedInput→applied / deny+updatedInput→不 applied）、replace 不 merge、校验拒绝路径
| # | HookToolExecutorTest | 换参执行、登记表联动、PostToolUse 宾馆双存、纯文本通道同语义
| # | HookRewriteChatMemoryStoreTest | 读取时替换命中/未命中、TTL 清理、未配置时直通
| # | HiMateService 层 e2e（手动） | 端到端：hooks.json 挂 rtk hook claude（改写版） → 模型调 executeCommand ls → 工具卡显示 rtk 前缀命令、执行结果为 rtk 输出、下轮模型历史含改写后参数

## 3.1 改动清单修订（2026-# 实施时以此为准）

- HookCodecTest 已覆盖解析层（5 测试在库），Phase 1 只补「放行判定」相关新增
- turnStore.removePendingTool(turnId, req.name())（HiMate收尾：2343）按 name 清 pending——改写不改 name，removePendingTool 不受影响 ✓（核过）
- beforeToolExecution 回调与 executor 层不在同一对象空间，登记表须是共享单例（Spring bean HookRewriteRegistry 注入两处）
| # | SseEvent.toolCall 事件本身不加字段（前端已按 arguments 渲染），生效参数直接作为 arguments 下发

## 3.1 修订记录
| 2026-12-18 立项时核对 | HiMateService:2295 beforeToolExecution 拿到的 request 非引用传递（回调接收，改不动），SSE/turnStore 在此处查登记表取生效参数；turnStore.removePendingTool 按 name 清，改写不改 name 不受影响 |
| 2026-12-18 Phase 0 已钉死 | 读取时替换可行：AiMessage（含 tool_execution_requests）在工具执行**之前**已写入 memory，执行后不再回写该消息，故在 `AutoCompactingChatMemory.messages()` 读取时查 HookRewriteRegistry 按 toolUseId 替换 arguments 即可，无需拦截写入路径；不新增 HookRewriteChatMemoryStore 嫁接层（清单第 4 项作废）。登记表 TTL 1h + 上限 1000 条 |
| 2026-12-18 实施定案 | ①生效条件=总开关开 + 放行路径 + 工具在 REWRITABLE_TOOLS（executeCommand/executeCommandBackground/checkJob）；②SSE 工具卡：生效参数随 `toolResult` 事件带回（SseEvent.toolResult 新增 effectiveInput），不在 beforeToolExecution 查登记表——该回调先于 executor 执行，此刻登记表为空；③turnStore pending 保持原参（存活期短、removePendingTool 按 name 清不受影响）；④纯文本通道 `execute(String,Object)` 同样支持换参（有 sessionId 即登记） |

## 4. 实施步骤

- Phase 0（0.5 人日）钉死时序：最小复现——写一个测试/或隔离 dev 宪例
（隔离 dev 实例照 PLAN-TASK-RAIL 先例，端口 18099 级联 db）
  langchain4j 巫具执行后 AiMessage(tool_use) + ToolExecutionResultMessage 的 memory 写入顺序，确定替换时机（写入前 vs 读时）；结论回写本文档 §2.2
  钉死后决定 HookRewriteChatMemoryStore 拦截写入路径还是读取路径
  钉死后同步修订 §3 改动清单行 4-6（含 Bean 注入点）
- Phase 1（1 人日）执行换参：HookToolExecutor 换参执行 + HookRewriteRegistry 登记 + 校验规则 3（schema 校验在 McpFirstToolProvider 加壳点接入）
  PreToolUse 评估拆分：preToolUseBlock → preToolUseEvaluate 返回 {rank, reason, updatedInput}
  PostToolUse 审计双存（原参+生效参数）
- Phase 2（1 人日）历史修复：HookRewriteChatMemoryStore + AssistantRegistry 四处 builder 构建链接入（AssistantRegistry:523/532/553/565 四处 McpFirstToolProvider 构建，对应 memory 构建点在同方法内）
  SSE 工具卡/turnStore pending 查登记表取生效参数
  SseEvent/HookController 字段更新
- Phase 3（0.5 人有日）端到端验证 + 文档收尾：hooks.json 挂 rtk hook claude 真跑，验证：执行用改写参数、工具卡显示改写参数、模型历史含改写参数（验证法：下一轮模型行为/或 debug 日志验证 memory 内容）
- 交付前：`cd backend && mvn -q compile` + `mvn test -Dtest='HookCodecTest,HookToolExecutorTest,HookRewriteChatMemoryStoreTest'` + `bash backend/devtest.sh`

验证计划
- 单测：§3 改动清单所列三类测试类
- e2e：隔离 dev 实例（18099）挂 rtk hook claude，三读者一致性逐项核对（工具卡/turnStore/模型历史）
- 回归：不配 rtk 类 hook 时行为与 v2.1 完全一致（零开销直通、告警不变）

## 5. 风险与回滚

| 部险 | 缓解 |
|---|---|
| langchain4j 版本升级改变 memory 写入时序 | Phase 0 结论写死在 §2.2，升级 langchain4 pom 升级时重跑 Phase 0 最小复现 |
| 登记表泄漏（执行了改写但 memory 读取永远不来读） | TTL 1h + 上限 条目上限 1000 条超限清空（抄 SessionStart 善后口径） |
| 改写参数不合法导致工具报错 | 校验规则 3：放行前 schema 校验，拒绝时放行原参 + WARN + notice，绝不让坏参数进工具层 |
| 允许清单外的工具被改写 | 校验规则 4：非 shell 家族拒绝改写放原参 |
| 回滚 | 特性开关 `himate.hooks.rewrite-enabled`（默认 true，配置可关）；关闭后走 v2.1 行为（解析+告警不生效）；回滚只需改配置 |

**默认关闭 or 默认开启？** 最终定为**默认开启（default true）**（2026-12-18 决策）：改写收益对所有部署形态通用（新装/升级/开发态），默认值抬到 yml，用户仍可用 `HIMATE_HOOKS_REWRITE_ENABLED=false` 覆盖回滚，无需改代码。开关落点：`application.yml` 的 `himate.hooks.rewrite-enabled`（hooks.json 是 CC 兼容格式，不加 HiMate 私有字段）。
开关落点：application.yml `himate.hooks.rewrite-enabled`（默认 true）+ hooks.json 不引入新字段
（hooks.json 是 CC 兼容格式，不加 HiMate 私有字段）

## 特性开关
- `himate.hooks.rewrite-enabled`（application.yml，默认 true）：总开关。false=解析+告警（v2.1 行为）；true=改写生效。回滚方式：环境变量 `HIMATE_HOOKS_REWRITE_ENABLED=false`（桌面版写 `desktop.env`，改完重启生效）。
- 开关关闭时：HookToolExecutor 不换参、登记表不登记、ChatMemoryStore 嫁接层直通——零开销直通。
- 开关语义：改写是「信任面」——hooks.json 是用户自写信任文件（mcp.json 同级），改写会改变工具入参语义；默认开启（2026-12-18 决策），关闭只需 `HIMATE_HOOKS_REWRITE_ENABLED=false`。
- 开关 @Value 注入 HookToolExecutor/HookRewriteRegistry/ChatMemoryStore 嫁接层，false 时三处全部直通。

## 6. 不做（边界重申）

- PostToolUse 攏写、顶层 decision 通道、merge 式部分改写、MCP 巤具改写、deny/ask 冪路径的改写
- deny/ask 载荷里的 updatedInput：v2.1 已解析+告警，v3 仍「记录不生效」
 deny/ask 轻路径的 updatedInput 仍只记录
- 无 sessionId 的工具调用（纯文本通道 memoryId 非 String）不登记不替换（保守：无法定位会话），execut e(String,Object) 通道保持 v2.1 行为

## 流式逐字边牧栏（速记，非正文）
笔记：enforce 模式 rtk hook claude 為 deny+updatedInput？— RTK_ENFORCE=1 时对不可改写命令无输出 exit 0，
对可改写命令返回 updatedInput（实测）。所以 rtk guard 脊柱根上的 ENFORCE 变量线。
笔记：rtk hook check exit 0/1 已实测（可改写/不可改）。
笔记：deny+updatedInput 组合在 CC 语义里是「拦截并建议改写」——HiMate 放行判定 rank≤ALLOW 才生效改写，deny 跽不生效改写
（v2.1 已告警）。若用户想要「deny+改写参数一并执行改写后命令」？CC 语义 deny 就是拒绝，不执行。
笔记：EC 待定：executor 层换参后，ToolExecutionResult 与改写参数的执行结果一致（没问题，delegate 收到新 request 对象，结果天然一致）——没问题。

---

## 附录：现状代码锚点（2026-12-18 核实）

| 锚点 | 位置 | 说明 |
|---|---| document |
| updatedInput 解析 | HookCodec.parseUpdatedInput | v2.1 已实现，本计划复用 |
| PreToolUse 评估 | HookService.preToolUseBlock（hooks/HookService.java:132 注释「PreToolUse（HookToolExecutor 良调用）」） | 按返回 String null=放行, 非null=deny 文本 |
签名需拆为返回 {rank, reason, API updatedInput} 的 evaluate 形态 | 按返回 String（null=放行，非null=deny 文本）
| 执行链 | McpFirstToolProvider:122/232 HookToolExecutor.over() | 改写执行落点 |
| SSE/turnStore 挄点 | HiMateService:2295-2308 beforeToolExecution | 查登记表取生效参数 |
| memory 构建点 | AssistantRegistry:516-565（四处 builder 链） | ChatMemoryStore 嫁接层接入点 |
| /hooks/test | HookController:108-114 | updatedInputIgnored → updatedInputApplied |
| 开关注入点 | HookToolExecutor/HookRewriteRegistry/ChatMemoryStore 嫁接层 @Value | application.yml himate.hooks.rewrite-enabled |
| 改写判定 | 「rank≤ALLOW 且 updatedInput≠null」 | deny/ask 路径不生效改写，仅记录 |
| 纯文本通道 execute(String,Object) | HookToolExecutor:45-55 | 保持 v2. execute(String,Object) 通道保持 v2.1 行为 |
| Schema 校验 | McpToolGuard 校验参数校验参照；校验放 McpFirstToolProvider 加壳点（AiServiceTool 有 schema 元数据） | 满足 CC 2.1.300 先例（未知键/类型错拒绝改写放原参） |
| 测试基线 | HookCodecTest 5 个 updatedInput 测试在库 | Phase 1 补放行判定测试 |
| 测试基线 | HookToolExecutorTest 在库（deny/ask/allow/装饰顺序）在库 | Phase 1 扩展 |
| 测试提交前 | `bash backend/devtest.sh`（按 git diff 推导受影响测试） | 交付前全推 |
| rtk 生态 | rtk 1.4.0 rtk hook claude 输出 updatedInput（实测）；RTK_ENFORCE=1 对不可改写命令无输出 exit 0 | e2e 附件用 |

## 附录 B：v2.1 交付对照（已做 vs 本计划）

| v2.1 已交付 | 本计划（v3）交付 |
|---|---|
| HookCodec.parseUpdatedInput（解析+带外/事件名门控/非对象丢弃） | 复用，仅新增「放行判定」 |
| HookOutput.updatedInput 字段 + merge 取首个非空 | 夕复用 |
| HookService 审计日志 + SSE notice「未生效」 | notice 文案更新 + updatedInputApplied |
| /hooks/test updatedInputHi
| /hooks/test 回 updatedInputIgnored | → updatedInput 附录 B 不重复 |
| 5 个 HookCodecTest 解析层测试 | 放行判定 + 换参执行 + memory 替换 + e2e |
| 特性开关 | himate.hooks.rewrite-enabled（默认 true） |
