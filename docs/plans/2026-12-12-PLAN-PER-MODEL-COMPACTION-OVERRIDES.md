# PLAN: per-model 压缩覆盖 + 摘要模型三级链简化

> 状态：**已实施**（2026-12-12，commit 84ded8a / ebbec61 / 61cbb56 + 本文档） · 日期：2026-12-12 · 参考实现：pi（D:\code\pi，compaction.md / agent-session.ts）
> 关联事故：2026-12-12 上下文爆窗（contextWindow 探测失败 → 降级线无穷大 → 634K/120 万 token 爆窗，commit 760e27b 已修兜底）

## 背景与动机

HiMate 压缩阈值目前只有一条全局链：`contextWindow × 0.6`（探测失败走 `FALLBACK_CONTEXT_WINDOW=40K` 兜底）。Pi 的做法是 **per-model 压缩覆盖**——`getCompactionSettings(model)` 允许按模型单独配 `reserveTokens`、`keepRecentTokens` 等参数（settings/models.json 中按 `provider/model-id` 索引），大窗口模型配大预算、小窗口模型配小预算。

同时现有「折叠摘要模型」三级链（DB app_config > Spring env > 跟随会话主模型）实际从未被使用——压缩是纯归纳任务，跟随会话主模型足够，独立配置只增加设置页心智负担。决定删除，简化为 Pi 式「摘要恒跟随主模型」。

## 已确认决策（2026-12-12）

1. **per-model 覆盖载体：app_config 单键 JSON**（不做 DB 迁移，Pi 同款思路，设置页 UI 后续批次补）
2. **三级摘要链：删除**，摘要恒跟随会话主模型；`setSummaryProfile` 相关代码与测试一并清理，设置页「折叠摘要模型」下拉移除

## 设计

### 1. per-model 压缩覆盖（app_config JSON）

**配置键**：`agent.memory.compaction-overrides`

**JSON 结构**（键为模型档案 id，与 `profileIdBySession` 对齐；未知档案 id 回退全局默认）：

```json
{
  "agnes-3.0-flash": {
    "compactThresholdTokens": 60000,
    "degradeCeilingTokens": 85000,
    "keepRecentTokens": 12000,
    "foldGateTokens": 20000
  },
  "glm-4.7": {
    "compactThresholdTokens": 24000
  }
}
```

**字段语义**（全部可选，缺省 = 现有全局推导值）：

| 字段 | 覆盖目标 | 现有推导 |
|---|---|---|
| `compactThresholdTokens` | 压缩触发线 | `contextWindow × 0.6`，无窗口走 `FALLBACK_CONTEXT_WINDOW × 0.6` |
| `degradeCeilingTokens` | 占位降级触发线 | `contextWindow × 0.85`，无窗口走兜底比例 |
| `keepRecentTokens` | 保留区 token 预算 | 常量 `KEEP_RECENT_TOKENS = 12_000` |
| `foldGateTokens` | 折叠增长门 | `min(FOLD_GATE_AUTO_TOKENS, 阈值 × 0.5)`，配置值优先（现状保留） |

**解析时机**：`AutoCompactingChatMemory.refreshWindowCache()`（5s TTL 缓存内先查会话当前档案 id → 查覆盖 JSON → 命中则覆盖 cachedThreshold/cachedCeiling/cachedWindow 推导值；`keepRecentTokens` 需新增 volatile 字段供 `tokenBudgetStart` 读取）。

**注入方式**：`AssistantRegistry` 构造 memory 时注入 `Supplier<CompactionOverrides>`（仿 `setSummaryProfile` 的 supplier 模式，每次 refreshWindowCache 时从 `sessionMetaStore.getConfig` 现读，改配置下回合生效、无需重启）。JSON 解析用 Jackson，解析失败 log.warn 后按无覆盖处理，不阻断压缩。

### 2. 三级摘要链删除

**删除范围**：

| 位置 | 内容 |
|---|---|
| `AssistantRegistry` L176-180 | `summaryProfileId` 字段、`SUMMARY_PROFILE_DB_KEY` 常量、env 读取（L249） |
| `AssistantRegistry` L1000-1018 | `memory.setSummaryProfile(...)` 注入块 |
| `AutoCompactingChatMemory` L290-298 | `summaryProfileIdSupplier`、`summaryProfileResolver`、`setSummaryProfile()` |
| `AutoCompactingChatMemory` L1142-1150 | 摘要调用前的档案覆盖分支（直接用会话主模型 ref） |
| `AutoCompactingChatMemoryTest` L807/L831 | `setSummaryProfile` 相关两个用例 |
| `SettingsMemoryTab.tsx` | `SUMMARY_PROFILE_KEY`、`summaryProfileId/summaryProfiles` state、加载/保存逻辑、L343-354 下拉 UI |
| `application.yml` | `agent.memory.summary-profile-id` 示例项（如有） |

**兼容处理**：DB 里已写入的 `agent.memory.summary-profile-id` 键不清理（遗留无害，读取方已删）；文档 ARCHITECTURE.md 记忆压缩段落同步删掉「摘要专用轻量档案」描述。

### 3. 与并行改动的边界（⚠ 实施前必查 git status）

另一会话正在进行 **pi 式 overflow 兜底**（`markContextOverflow`：provider 400 → 置信号 → 下次 add 强制按 token 线折叠），改动点在 `compactIfNeeded` 触发链路与 `FOLD_PROMPT` 结构化提示词。与本计划**无代码重叠**（本计划只动 `refreshWindowCache` 阈值解析 + 摘要链删除），但实施时：

- 动手前后各跑一次 `git status`，`AutoCompactingChatMemory.java` / `AssistantRegistry.java` 若有他人未提交改动，diff 确认无交集再动
- 本计划改动**不代提**他人文件；提交时只 add 自己触碰的文件
- `AssistantRegistry` 构造器签名会漂移（删 `summaryProfileId` 参数），联动测试必改：`AssistantRegistryTest`（构造器调用点）、`HiMateServiceRuntimeStateTest`；改后必须 `mvn clean test-compile`（增量编译下旧桩字节码会掩盖签名漂移，表现为 NoSuchMethodError）

## 实施批次

| 批次 | 内容 | 验证 |
|---|---|---|
| B1 | per-model 覆盖：`CompactionOverrides` record + Jackson 解析 + `refreshWindowCache` 接入 + `keepRecentTokens` 动态化 | 单测：覆盖命中/未命中/坏 JSON/档案切换后生效 |
| B2 | 删三级摘要链：后端 4 处 + 测试 2 用例 | `mvn clean test-compile` + `AutoCompactingChatMemoryTest` 全绿 |
| B3 | 前端设置页：删「折叠摘要模型」下拉，补「压缩参数覆盖」只读展示（可选，纯文本展示 JSON 即可） | `npm run build` |
| B4 | 文档：ARCHITECTURE.md 记忆压缩段 + 本 plan 状态更新 | 人工核对 |

## 验收标准

- 配置 `agent.memory.compaction-overrides` 后，对应档案会话的压缩线/降级线/保留区预算按覆盖值生效（日志可见解析结果）
- 删除三级链后压缩摘要恒走会话主模型，`grep summary-profile-id` 仅剩 app_config 遗留键与本文档
- 全量 `AutoCompactingChatMemoryTest` / `AutoCompactingChatMemorySelfHealTest` / `AssistantRegistryTest` / `HiMateServiceRuntimeStateTest` 绿
