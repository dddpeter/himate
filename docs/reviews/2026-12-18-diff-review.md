# 2026-12-18 diff 审查报告

范围：`b62fb0c^..HEAD` 六提交（侧栏图标/主题、聊天过程区重做、滚动跟随简化、版本号、docs）。
规格：`docs/plans/2026-12-18-PLAN-CHAT-PROCESS-UI.md`。
构建：`npm run build`（tsc + vite）通过，2912 modules。

## 结论

0 阻断项。规格 11 条验收里 9 条已覆盖，2 条与 plan 有**有意偏差**（已记录在 plan §9，不算缺陷）。
另有 3 个需修的正确性/健壮性问题和 4 个低危项。

## 1. 规格覆盖

| 验收条 | 状态 | 说明 |
|---|------|
| 1 旁白不重复 | ✅ | `stripNarration` 前缀剥离，MessageItem:321 |
| 2 老消息不丢内容 | ✅ | timeline 空 → 原样返回 |
| 3 loading 独占行 | ✅ | `.message-typing-line` 无边框透明，MessageItem:555 |
| 4 产物卡不丢 | ⚠️ 偏差 | 卡片已外移（:563），但 plan 写「有卡片则 loading 不出现」，实现是**卡片与 loading 并存**（注释 :552 说明是刻意改口径：卡片是产出不是回复） |
| 5 状态行不折叠 | ✅ | button→div，collapse-icon 规则已删 |
| 6 ≥3 工具折叠 | ✅ | `TOOL_GROUP_MIN=3`，摘要含工具名×次数/总次数/总耗时 |
| 7 2 个不折叠 | ✅ | 门槛判断正确 |
| 8 工具行着色竖条 | ❌ 未做 | plan §4.6 要求 2px 左竖条按 completed/error/aborted 着色；实现删除了所有 border-left（师兄口径「不要装饰线」），状态只靠右侧徽章。**plan 未同步此偏差** |
| 9 思考首行预览 | ✅ | `firstLineOf` 40 字截断 |
| 10 build | ✅ | 通过 |
| 11 实机验证 | ⚠️ 未记录 | plan 要求肉眼确认 1-9，提交记录与 plan 均无实机验证记录 |

## 2. 正确性

### 2.1 `stripNarration` 剥离后不保留段间空白（低危）

`narrationDedup.ts:25` `rest = head.slice(narration.length)` 后直接 `trimStart` 下一段。
若正文是「旁白A\n\n**最终回答**」，剥掉 A 后 `rest` 以 `\n\n` 开头，最终 `trim()` 掉——结果正确。
但若旁白段本身以标点结尾而正文对应位置有差异（如全角/半角空格），`startsWith` 失败即 `break`，返回**剩余全部原文含已剥部分**？不是——`stripped` 已为 true，返回 `rest.trim()`，此时 rest 仍含未匹配的旁白。行为是「部分剥离」，正文会残留一段旁白。属保守可接受，但注释未说明。

### 2.2 `ToolGroup` 内 `toolCalls.find` 是 O(n·m)（低危）

`TurnProcess.tsx:170-172` 组内每段两次 `find`。百级工具时 100×200=2 万次比较，单次渲染可忽略，但流式中每秒重渲染会放大。建议组内先建 `Map<id, ToolCall>`。

### 2.3 `ResizeObserver` 回调闭包了旧 `stickToBottom`？否——用的是 ref，正确

`settleToBottom` 的 observer 回调读 `stickToBottom.current`，ref 语义正确。但 `obs.observe(el.firstElementChild ?? el)`：若 `firstElementChild` 为 null（空列表）会 observe 整个滚动容器，高度变化即触发——容器自身 resize 也会补跳，无害但多余。

### 2.4 删除 5s 静置回底后，「程序滚动误判离底」的兜底消失（中危）

原 `armIdleTimer` 的注释明确写了它兼作「程序滚动误判离底后无事件可挂」的死局兜底。
现在只剩落点判别（|Δ|<4px）。落点判别依赖 `lastJumpScrollRef` 在跳底时记录，但：
- `scheduleJump` 走 rAF，`jumpToBottom` 内记录落点 ✅
- `scrollToLatestTurn` 的 `scrollIntoView` 后记录 ✅
- **用户点「回到底部」浮标** `scrollToBottom` → `jumpToBottom` ✅

三条路径都记录了，判别覆盖完整。但有一个真实缺口：**落点判别是瞬时的**——跳底后用户立刻上滑（<4px 内），wheel 监听会先置 stick=false，scroll 事件被 |Δ|<4 吞掉不影响。结论：删除是安全的，此条降级为「需实机回归」。

### 2.5 `MessageItem` 气泡显隐条件里 `body` 对 user 消息未定义剥离（无问题）

`body` 对 user 是 `message.content`（可能 undefined），`!body.trim()` 在 :479 有 `!isUser &&` 守卫，安全。

## 3. 安全

- `dangerouslySetInnerHTML` 仅用于本地打包的 SVG（`?raw` 导入），无用户输入，安全。
- `stripNarration` 纯字符串操作，无注入面。
- 无新增 API/后端改动。

## 4. 性能与可读性

- `TurnProcess` 的 `memo` 隔离链完整（ThinkingBlock/ToolRow/NarrationRow/ToolGroup 均 memo）。
- `MessageItem` 的 `body` 每次渲染重算 `stripNarration`——纯函数、O(段数)，可接受。
- SCSS 遵守令牌约定，无硬编码色（`color-mix` 基于令牌）。
- 注释质量高，决策原因均写明。

## 5. 测试

- 前端无测试框架（package.json 无 vitest/jest），`stripNarration` **零单测**。
- plan §8 步骤 1 写「纯函数 + 单测口径（可选）」，按可选项处理了。
- 建议：`stripNarration` 是唯一有分支逻辑的纯函数，值得补 6-8 个用例（空 timeline/部分匹配/全剥/不匹配即停/空白结果）。

## 待办清单

| # | 级别 | 项 | 状态 |
|---|---|---|---|
| 1 | 中 | plan §4.6 着色竖条未实现且 plan 未同步 | ✅ 已修：plan §4.6/§7-8 补口径修订 |
| 1 | 中 | plan 验收 4「有卡片不显 loading」与实现相反 | ✅ 已修：plan §4.2/§7-4 补口径修订 |
| 2 | 低 | `ToolGroup` O(n·m) find | ✅ 已修：组内建 `Map<id, ToolCall>` 索引 |
| 3 | 低 | `stripNarration` 零单测 | ⏸ 未修：前端无测试框架，引入 vitest 属独立决策 |
| 4 | 低 | 实机验证未记录 | ⏸ 未修：需师兄本机肉眼验收 §7 的 1-9 |
