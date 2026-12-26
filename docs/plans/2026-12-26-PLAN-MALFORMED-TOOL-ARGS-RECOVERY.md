# PLAN · 畸形工具参数主动恢复（MALFORMED-TOOL-ARGS-RECOVERY）

- 日期：2026-12-26
- 状态：已评审修订（v2）
- 范围：后端（config / llm 两处）+ 定向单测

## 1. 问题

模型（聚合网关 `group/strong-code-cheap`、`agnes-3.0-flash`）偶尔吐出**语法非法**的工具参数 JSON：

```
JsonParseException: Unexpected character ('r' (code 114)): was expecting comma to separate Object entries
  at ... line: 1, column: 792
```

崩点在 langchain4j 内部 `DefaultToolExecutor.prepareArguments → argumentsAsMap`（Jackson `readValue`）。
异常一路穿透到 `HiMateService.onError`，收口为 `UPSTREAM_FAIL`——**整回合报废**，
用户看到「上游模型服务异常，请稍后重试」，而实际模型服务是好的。

日志证据：`~/.himate/logs/himate-error.log`（2026-12-26 08:35:58，sessionId=1798241011323-ccnw6o）。

## 2. 根因（字节码实证，langchain4j 1.18.0）

`DefaultToolExecutor.prepareArguments`：

```
catch (Exception e) {
    if (wrapToolArgumentsExceptions) throw new ToolArgumentsException(unwrap(e));
    throw e;
}
```

`ToolService.executeWithErrorHandling`：

```
catch (Exception e) {
    if (e instanceof ToolArgumentsException)  → argumentsErrorHandler.handle(cause, ctx)   // 参数通道
    else                                     → executionErrorHandler.handle(cause, ctx)   // 执行通道
}
```

- 我们配了 `toolExecutionErrorHandler(UserStopPropagatingErrorHandler)`——**只管执行通道**。
- **参数通道没配**，用框架默认 `DEFAULT_TOOL_ARGUMENTS_ERROR_HANDLER`，其实现（`lambda$static$0`）是**直接重抛**。
- 日志堆栈 `ToolService.lambda$static$0(ToolService.java:76)` 正是这个默认 handler。

`ToolArgumentsException` 是 RuntimeException，穿过 `ToolTimeoutExecutor`（解包 Future 后原样重抛）类型不丢，
框架 `instanceof` 判定成立——与日志完全吻合。

`ToolArgumentNormalizer`（出站响应守卫）只做「形状归一」（围栏剥离 / 双重编码解包），不校验 JSON 语法，所以畸形参数放行到了执行阶段。

## 3. 方案：两层防护

### 第 1 层（根治）：配置 `toolArgumentsErrorHandler`

- 新增 `top.dddpeter.himate.llm.ToolArgumentsRecoveryHandler implements ToolArgumentsErrorHandler`。
- 接入：`AssistantRegistry` 两处 builder（同步 `buildSync` + 流式 `buildStream`）加
  `.toolArgumentsErrorHandler(ToolArgumentsRecoveryHandler.INSTANCE)`，与现有
  `.toolExecutionErrorHandler(...)` 并列。
- 行为：返回 `ToolErrorHandlerResult.text(...)`，框架自动包成 `isError=true` 的工具回执喂回模型：

  > 【工具参数格式错误】工具「X」的参数不是合法 JSON（Jackson 原始报错）。请重新给出完整、合法的 JSON 对象参数；注意字符串值内的引号需转义、字段之间用逗号分隔。不要原样重发。

  模型下一轮自纠，整回合不倒。
- **为什么用框架扩展点而不是装饰器**：异常已被框架捕获并分流，只需决定「回执还是抛穿」；
  不绕过 hook/统计/熔断，不重复解析 JSON，零新增装饰层。
- **用户停止必须穿透**：与 `UserStopPropagatingErrorHandler` 同口径——cause 链含
  `UserStoppedException` 时重抛（防御性：参数阶段理论上不会出停止信号，但 `ToolTimeoutExecutor`
  的线程池被中断时可能出 `CancellationException`，不能被吞成回执）。

### 第 2 层（尽力修复）：ToolArgumentNormalizer 扩语法修复

- 新增 `repairSyntax(String)`：只做**无语义歧义的机械修补**——
  1. 去尾逗号（`{"a":1,}` → `{"a":1}`，对象与数组两种）；
  2. 单引号 → 双引号（仅当串内不含双引号且单引号成对包裹键/值时）；
  3. **不补缺失逗号**（`{"a": 1 "b": 2}` 补在哪有歧义）。
- 接入 `normalizeArguments`：形状归一后，若 `readTree` 失败 → 尝试 `repairSyntax` → 修好后放行。
- 修不好 → 原样放行 → 第 1 层兜住。

### 不做的事（评审否决）

- ~~Guard 装饰器拦在最外层~~：框架已有原生扩展点，装饰器是重复造轮子且绕过 hook/统计。
- ~~扩 `isMessageParamError` 识别 JsonParseException~~：第 1 层生效后异常不再上穿，无触发场景；
  且误判风险（把工具参数错误当消息序列错误触发 `sanitizeSessionMemory`）大于收益。
- ~~自动续跑~~：参数畸形是模型行为问题，自动重发大概率复现，且会连发「继续」气泡。

## 4. 改动范围

| 文件 | 改动 |
|---|---|
| `llm/ToolArgumentsRecoveryHandler.java` | 新增 |
| `service/AssistantRegistry.java` | 两处 builder 加 `.toolArgumentsErrorHandler(...)` |
| `llm/ToolArgumentNormalizer.java` | 新增 `repairSyntax` + 接入 `normalizeArguments` |
| 测试 | `ToolArgumentsRecoveryHandlerTest`（新）、`ToolArgumentNormalizerTest`（补修复用例） |

## 5. 验证

1. `mvn -q compile`（含 Checkstyle）。
2. 定向单测：
   `mvn test -Dtest='ToolArgumentsRecoveryHandlerTest,ToolArgumentNormalizerTest,UserStopPropagatingErrorHandlerTest,AssistantRegistryTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
3. **契约测试**（钉住框架分流口径，防 langchain4j 升级后静默失效）：用真实 `DefaultToolExecutor`
   + 畸形参数，经 `AiServices` 跑一遍，断言模型收到 `isError=true` 回执且循环继续（llmCalls ≥ 2）。
4. 实机：用 `group/strong-code-cheap` 档案重跑原会话场景。

## 6. 风险与取舍

- **修复层不做逗号补全**：宁可让模型重发，不冒语义篡改风险。
- **回执文案含 Jackson 原始报错**：对模型有定位价值（列号）；不含参数原文，无泄露面。
- **`wrapToolArgumentsExceptions` 默认值**：需在契约测试里确认 AiServices 路径下为 true
  （builder 有 `getOrDefault`，默认值未从字节码确认）——若为 false 则异常走执行通道，
  `UserStopPropagatingErrorHandler` 已能转回执，第 1 层变成冗余保险。
