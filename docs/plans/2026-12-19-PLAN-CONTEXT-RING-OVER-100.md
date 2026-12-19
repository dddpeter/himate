# PLAN：上下文占用「超过 100%」修复（口径对齐）

日期：2026-12-19　｜　状态：已执行（usagePayload 兜底窗口 + ContextRing 真实信号，单测/tsc 双绿）

## 背景

昨天（fe6522e）刚修过「上下文占用显示为 0」——锚点改跟终答真实 input+output。今天新问题：占用有时**超过 100%**。

## 根因

环图 `pct` 有 `Math.min(ratio, 1)` 钳制（ContextRing.tsx:52），环本身不会 >100%；超 100% 出现在**数字 label**（如 `200k / 128k`），是分子分母**口径错位**，两条路：

1. **分母拍脑袋（主嫌疑）**：档案未配 contextWindow（探测失败/导入缺失）→ 后端 usagePayload（HiMateService:2783）不下发 `contextWindow` → 前端 ContextRing.tsx:44 用本地常量 `ESTIMATED_WINDOW = 128_000` 当分母。而服务端压缩兜底窗口是 `FALLBACK_CONTEXT_WINDOW = 256_000`（AutoCompactingChatMemory:69）：水位 130K~250K 时压缩未触发（阈值 256K×0.6=153.6K），但前端按 128K 显示 >100%。
2. **锚点跨档案残留**：网关不回终答 usage（tokenUsage null）→ `realContextTokens` 保留旧值；曾用大窗口模型（1M 档案留下 200K 锚点）后切 128K 档案，锚点不清零 → 200K/128K 假超。

## 改动方案（最小改动，两处对齐口径）

### 1. 后端 `HiMateService.usagePayload`（~3 行）

```java
// 2783 附近：
data.put("contextWindow", (p == null || p.getContextWindow() == null || p.getContextWindow() <= 0)
        ? top.dddpeter.himate.memory.AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW
        : p.getContextWindow());
```

档案窗口缺失/非正时下发 `FALLBACK_CONTEXT_WINDOW`（256K），与压缩阈值同源——消掉场景 1。

### 2. 前端 `ContextRing.tsx`（~6 行）

- 删本地 `ESTIMATED_WINDOW` 与 `estimated` 标记（服务端恒有窗口值后不再需要）；`windowTokens` 直接取 `usage.contextWindow`，缺省兜底可保留常量但仅作极端降级（老后端兼容），tip 不再标「估算」或仅在真兜底时标。
- `used > windowTokens` 时：环已钳 100%；tip 追加一行 `真实水位已超档案窗口，等待压缩`（把场景 2 从假故障变真实信号）。

### 3. 测试

- 后端：`usagePayload` 相关单测补断言——无 contextWindow 档案时 payload 恒带 `contextWindow=256_000`；有窗口档案带原值。
- 前端：`npx tsc -b --noEmit` 过；实机看环图。

## 不做（明确出界）

- 切档案清锚点（场景 2 深层修法）：牵扯记忆生命周期，风险大，本 plan 只把它变可见信号。
- 飞书卡 footer（FeishuCardJson 的上下文显示）：走独立 `contextWindow` 可空分支，显示「用量」不带比例，不受本次口径影响，不动。

## 验证

1. `mvn test -Dtest='*UsagePayload*'`（或所属测试类）+ `-DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
2. `cd frontend && npx tsc -b --noEmit`
3. dev 起后端，找一个无 contextWindow 档案的会话发一轮对话，确认 usage 事件带 `contextWindow: 256000`、环图 label 分母为 256k、不再出现 `x / 128k` 超 100%。

## 提交

单个 commit：`fix(memory): 上下文占用分母与服务端压缩兜底窗口对齐，根治占用超 100%`

- 根因：前端估算分母 128K 与服务端兜底窗口 256K 口径错位；水位 130~250K 时压缩未触发但前端显示超限。
- 不选别的：切档案清锚点牵扯记忆生命周期，本修法先把口径对齐、超窗如实可见。
