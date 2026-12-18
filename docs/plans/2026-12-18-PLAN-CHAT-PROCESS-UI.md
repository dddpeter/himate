# PLAN-CHAT-PROCESS-UI · 聊天过程区重做（旁白去重 / loading 独占行 / 工具折叠组）

> 2026-12-18 立项。目标：把「回复过程」从附属装饰提升为与回复气泡同等的呈现层，解决三个具体体感问题——
> ① 旁白在过程区和正文气泡里各显示一次（重复）；② 流式中无正文时冒出空气泡（空壳气泡 + 九宫格）；
> ③ 长任务工具行多到刷屏，看不出「在干什么、干得怎么样」。
> 参考实现：`D:\Downloads\pi-agent-desktop-main`（Next.js + src-tauri）的 `ToolStepGroup.tsx` / `lib/tool-step-groups.ts` /
> `useProcessThinking.ts`。**只借鉴结构，不照搬**：pi 的「思考默认隐藏」与本项目目标相反，不采用。

## 1. 问题陈述（三个可复现的现状）

| # | 现象 | 根因（已核实） |
|---|---|---|
| P1 | 旁白显示两遍 | `useSSE.ts:130 flushNarration()` 把工具调用前的正文切一段进时间线，但**正文 `content` 保留全文**（`applySplit` 用 `splitThink(raw)` 全量覆盖 content）。同一段话既在 `TurnProcess` 旁白行、又在气泡正文。 |
| P2 | 流式中无正文时出现空气泡 | `MessageItem.tsx:456-488`：流式分支渲染 `.message-bubble` 空壳容器 + 内含 `.message-typing` 九宫格；非流式且内容空时渲染 `(回复为空)` 占位。 |
| P3 | 长任务过程区噪音大、层级弱 | `TurnProcess.tsx`：过程区有虚线外框 + 独立底色，但状态行点击会**整体折叠**全部块；工具行逐条平铺，无分组折叠；工具行状态只有右侧文字徽章，没有视觉上的成败区分。 |

## 2. 目标 / 非目标

**目标**
1. 旁白只显示一次（留在过程区），正文气泡不再重复。
2. 流式中无正文时，不出现空壳气泡；改为**独立一行**的 loading 占位，容器**无边框、背景透明**。
3. 过程区与回复气泡地位等同：去掉整体折叠，状态行不再是折叠按钮。
4. 工具行连续 ≥3 个时折叠成一行摘要（工具名 × 次数、总次数、总耗时），点击展开。
5. 思考块收起时显示首行预览（替代纯字数）。
6. 工具行按结果着色（完成绿 / 失败红 / 中止灰）。

**非目标**
- 不引入 UI 框架（沿用项目既定口径：只用令牌 + 自绘）。
- 不做思考内容持久化到后端（见 §5 风险 R2）。
- 不改 SSE 协议与后端接口（全部改动落在前端渲染层 + 一个派生工具函数）。
- 不改回复气泡的复制/编辑语义（复制仍复制最终正文）。

## 3. 现状事实核对（本 plan 的事实基线）

| 事实 | 位置 | 影响 |
|---|---|---|
| 时间线 `timeline` 只存本地（随消息持久化在浏览器），**后端无 timeline 字段** | `backend` 全仓 grep `timeline` 仅命中飞书卡片无关代码；`frontend/src/types/index.ts:157` | 老消息/换浏览器后 timeline 可能为空 → 旁白去重必须**条件生效**（见 §4.1） |
| `TurnSegment.kind` = `thinking` / `text` / `tool` / `skill` | `types/index.ts:131-137` | `text` 段即旁白，是去重锚点 |
| 正文 `content` 由 `applySplit` 全量写入 | `useSSE.ts:142-154` | 不能靠改写入路径做去重（会破坏流式重放与 done 收尾） |
| 文档产物卡 `DocArtifactCards` 挂在气泡**内部** | `MessageItem.tsx:490` | 气泡不显示时卡片会一起消失 → 必须外移（§4.2） |
| 工具调用状态字段 `toolCalls[].status` = completed/error/aborted | `types/index.ts` ToolCall | 工具行着色数据源 |
| 现有 spinner：九宫格 `NineSpinner`、三竖条 `BarsSpinner` | `frontend/src/components/Chat/` | loading 独占行复用 `NineSpinner` |

## 4. 设计

### 4.1 旁白去重（渲染层条件生效，零协议改动）

新增 `frontend/src/utils/narrationDedup.ts`：

```
stripNarration(content: string, timeline?: TurnSegment[]): string
```

规则（保守前缀剥离，逐段贪心）：
1. 取 `timeline` 中 `kind === 'text'` 的段，按其在时间线中的顺序。
2. 对每段：跳过 `content` 开头空白 → 若剩余部分以该段 `text.trim()` 开头，则剥离该前缀并继续下一段；否则**立即停止**（不匹配就不猜）。
3. 一段都没剥离成功 → 返回原 `content`（历史无 timeline 的老消息保持现状，不丢内容）。
4. 结果为纯空白 → 返回 `''`（交由上层判定「无正文」）。

**为什么不改 `useSSE` 写入路径**：正文是模型历史与 SSE 重放的载体，动它会牵连 done 收尾、空回复兜底、历史消息兼容；渲染层剥离只在「有 timeline 且能匹配」时生效，失败即退回原文，**最坏情况是重复，不是丢内容**。

**挂载点**：`MessageItem.tsx` 渲染正文处，对 assistant 消息调用 `stripNarration(message.content, message.timeline)` 的结果作为正文源；用户消息不处理。

### 4.2 流式中无正文：loading 独占一行

判定「无正文」：assistant 消息 `isStreaming` 且 `stripNarration(...)` 结果为空白，且**无文档产物卡**。

渲染：
- 命中 → 不渲染 `.message-bubble` 容器；在消息项位置渲染一行
  `<div className="message-typing-line"><NineSpinner/></div>`，
  样式：**无边框、背景透明**（不套 `.message-bubble` 的底色/圆角/阴影），独占一行、左侧与气泡内容对齐。
- 未命中 → 现状不变（正常气泡）。

**文档产物卡外移**：`DocArtifactCards` 从气泡内部移到消息项层（气泡之后），条件改为「有产物即渲染」，与正文气泡显隐解耦 → 空气泡消失后卡片不丢。

**口径修订（2026-12-18 实现后）**：原「有卡片则 loading 不出现」作废——卡片是产出、不是「回复已出」，此时缺一条「还在处理」的指示会显得卡死。实现为**卡片与 loading 并存**：loading 只看「流式 + 无正文 + text 型」，与卡片无关。

### 4.3 过程区去整体折叠

- `TurnProcess.tsx`：状态行由可点击 `<button>` 改为纯展示 `<div>`；删除折叠状态与 `.turn-process__collapse-icon` 渲染。
- `TurnProcess.scss`：移除 `.turn-process__header` 的 `cursor:pointer` / hover 底色，改为静态状态行样式；`.turn-process__collapse-icon` 规则删除。
- 保留 `.turn-process__more`（展开其余块）作为**唯一的**折叠入口——只影响工具组之外的块，不整体收起。

### 4.4 工具折叠组（连续 ≥3 个）

在 `TurnProcess` 的 flow 渲染层做**分段分组**（不改数据结构、不改后端）：

1. 遍历 `timeline` 段序列，把**连续**的 `kind === 'tool'` 段并成一组。
2. 组内工具数 ≥3 → 渲染一行摘要（可点击，展开态显示全部工具行）；<3 → 逐条平铺。
3. 摘要行内容：工具名 + 次数（按工具名聚合，如「read_file ×3 · execute_command ×2」）、总调用数、总耗时（复用 `formatToolDuration`）。
4. 折叠组**不吞思考与旁白**：思考/旁白/技能段天然打断分组，保持在组外（与 pi 的分组口径一致）。
5. 展开态默认收起，状态存组件内 `useState`（`Set<string>` 记已展开组 id）。

### 4.5 思考块首行预览

思考块头当前显示字数 → 改为**首行预览**（首行截断至约 40 字，超出省略号），无内容时回落字数。

### 4.6 工具行结果着色

工具行左侧加 2px 竖条，颜色由 `toolCalls[].status` 派生：
- `completed` → `--color-success`
- `error` → `--color-error`
- `aborted` → `--color-faint`（灰）
- 运行中 → `--color-warning`（与现有 running 徽章一致）

**口径修订（2026-12-18 实现后）**：竖条方案作废——师兄口径「不要 border-left 这类装饰线」，过程区所有左边条（思考块/工具行/旁白/技能行）一并移除。状态区分改由**右侧徽章**承载：`执行中`（running 色）/`执行失败`（error 色 + 警告图标）/完成态只显耗时。aborted 无独立徽章，与完成态同款（只显耗时）。

## 5. 风险与边界

| # | 风险 | 处置 |
|---|---|---|
| R1 | 旁白剥离误伤正文（正文恰好以旁白开头） | 只做**前缀**贪婪匹配，不做全局替换；不匹配即停；无法区分时保留原文（宁可重复不丢内容） |
| R2 | 老消息 timeline 丢失（换浏览器/清缓存） | 去重条件生效：timeline 为空 → 正文保持全文，行为与今天一致 |
| R3 | 工具组折叠后用户看不到单个工具详情 | 摘要行可点击展开；组内顺序与原时间线一致 |
| R4 | 思考耗时无数据源 | **本 plan 不做思考耗时**（P2 待办）：前端无思考段时间戳，后端 `thinking` 事件未带时间，补齐需改协议，收益不匹配风险 |
| R5 | 与并行会话改动冲突 | 动手前后 `git status` 复核；只改本 plan 列出的前端文件 |
| R6 | 空气泡判定与文档卡片耦合 | 卡片外移（§4.2）后两者解耦，判定不再依赖卡片 |

## 6. 改动清单

| 文件 | 改动 |
|---|---|
| `frontend/src/utils/narrationDedup.ts` | **新增**：旁白前缀剥离纯函数 |
| `frontend/src/components/Chat/MessageItem.tsx` | 正文走剥离结果；loading 独占行条件与渲染；文档卡外移 |
| `frontend/src/components/Chat/MessageItem.scss` | `.message-typing-line`（无边框、背景透明、独行）样式 |
| `frontend/src/components/Chat/TurnProcess.tsx` | 去整体折叠；工具分组（≥3 折叠）；思考首行预览；工具行状态竖条 |
| `frontend/src/components/Chat/TurnProcess.scss` | 状态行去点击态；删除 collapse-icon 规则；新增工具组摘要行与状态竖条样式 |
| `frontend/src/types/index.ts` | 如需扩展 `TurnSegment` 字段则改（默认不改，改用既有 `toolCalls` 派生） |

**不改**：`useSSE.ts`（SSE 写入路径不动）、后端任何文件、`docs/` 以外的项目文档。

## 7. 验收标准

1. 一轮含 ≥2 次工具调用的会话：过程区有旁白行，**正文气泡不再重复**同一段话。
2. 老消息（timeline 为空）：正文仍显示全文，**不丢内容**。
3. 流式中模型尚未产出正文：界面出现**一行** loading 占位，**无气泡边框与底色**；不出现空壳气泡。
4. 流式中模型只写了文档、无正文：文档卡正常显示，loading 行**照常显示**（卡片是产出不是回复，口径见 §4.2 修订）。
5. 过程区状态行点击**不再整体折叠**；过程块始终可见。
6. 连续 ≥3 个工具调用折叠为一行摘要（显示工具名 × 次数、总次数、总耗时），点击展开列出全部。
7. 连续 2 个工具调用**不折叠**（门槛是 3）。
8. 工具行按状态显示右侧徽章：执行中 / 执行失败（带警告图标）/ 完成只显耗时（原竖条方案作废，见 §4.6 修订）。
9. 思考块头显示首行预览。
10. `cd frontend && npx tsc -b --noEmit` 通过；`npm run build` 通过。
11. 实机浏览器验证上述 1-9（不能只靠 build 绿灯——CSS 渲染语义需肉眼确认）。

## 8. 分步执行顺序

1. `narrationDedup.ts` 纯函数 + 单测口径（可选，纯函数可先手验）。
2. `MessageItem.tsx`：正文剥离 → loading 独占行 → 文档卡外移（同一文件，先做后两项互不冲突）。
3. `MessageItem.scss`：`.message-typing-line`。
4. `TurnProcess.tsx`：去整体折叠 → 工具分组 → 思考预览 → 状态竖条。
5. `TurnProcess.scss`：配套样式（每步改完即 grep 复核落盘，防选择器截断）。
6. `npx tsc -b --noEmit` → `npm run build` → 实机验证 §7 的 11 条。

## 9. 待拍板（本 plan 已按默认口径推进，拍板可微调）

| 项 | 默认口径 |
|---|---|
| 折叠门槛 | 连续 **3** 个工具（已定） |
| loading 位置 | 独立一行，无边框、背景透明（已定） |
| 工具组摘要内容 | 工具名 × 次数 + 总次数 + 总耗时 |
| 思考耗时 | **不做**（无数据源，见 R4） |
| 旁白折叠 | 旁白**不折叠**，常驻显示（用户此前口径） |
| 尾段条数省略 | **取消**（2026-12-18 师兄追加）：原「超 14 块只留前 8 块 + 展开其余 N 块」会藏住末尾过程，长任务看不出最新进展；改由工具折叠组（≥3 连续工具收一行）压缩，旁白/思考一律全量渲染 |
| 旁白视觉层级 | 主色 `--color-primary` + `font-size: 1.08em` + `font-weight: 500` + 2px 实线左边条（原：正文色 + 1px 虚线边条），比工具行小字更突出 |

## 10. 滚动逻辑简化（2026-12-18 追加）

`MessageList.tsx` 现有约 300 行滚动逻辑，本次改动不增加其复杂度，但有三块可顺势简化：

| # | 现状 | 简化方案 | 改动量 |
|---|---|---|---|
| S1 | 跳底后防「程序滚动被误判成用户离底」有两层防护：100ms 时间窗口（`:309`）+ 1.5s 落点漂移判别（`:315-316`） | 删 100ms 窗口，只留落点判别且**去掉时间限制**——真实用户滚动必然改变 scrollTop，落点未漂移即程序滚动残余 | ~10 行 |
| S2 | 跳底后 20 帧结算循环（`:251-268`）逐帧补跳，帧数拍脑袋 | 换 `ResizeObserver` 监听内容区高度变化，变化时 stick 为真则补跳；加「距底 ≤2px 不写」守卫防自激 | ~15 行 |
| S3 | 用户上滑离底后 5s 静置自动回底（`:177-189` + 三处挂载点） | **删除**——用户上滑就是在看历史，5 秒后被拽回是打断；其存在理由（防误判死局）的根因由 S1 修掉 | 净删 ~30 行 |

**执行注意**：
- `.turn-process__header` 类名**必须保留**——`MessageList.scrollToLatestTurn`（`:392`）靠它定位「回到最新进度」按钮的目标；plan §4.3 只改元素类型（button→div）不改类名。
- S1 需同步改 `scrollToLatestTurn`：`scrollIntoView` 后把实际 scrollTop 记入 `lastJumpScrollRef`，否则落点判别对它失效。
- S2 的 `ResizeObserver` 挂在内容区（`bottomRef` 的父级），卸载时 disconnect；切会话不重挂（容器元素不变）。

**不动的**：合帧跳底 `scheduleJump`（高频 delta 必需）、wheel 意图监听（防流式快时上滑被弹回）、渐进加载位置补偿、切会话渲染期重置折叠。
