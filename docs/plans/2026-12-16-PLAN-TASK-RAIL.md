# 右侧任务浮层（todo 执行过程/结果/持续时间可视化）

> 状态：设计待评审 · 日期：2026-12-16 · 作者：HiMate 会话
> 前置：`2026-12-16-PLAN-TODO-VISUALIZATION.md`（已完成：SSE todo 事件 + GET /todos + 输入框上方面板）
> 本 plan 是**位置与内容重构**：面板从输入框上方迁到聊天窗口右侧浮动层，并补时间数据。

---

## 1. 现状与缺口

已完成的链路（不动）：
- 后端 `todo_write` → `TodoStore.replace` → SSE `todo` 事件（全量快照）→ 前端 `todosBySession`。
- `GET /sessions/{id}/todos` 读回，刷新/切会话恢复。
- `TodoPanel` 常驻**输入框上方**（与 PlanExecPanel 同位）。

缺口：
1. **位置不符**：用户要的是聊天窗口**右侧预留区域**的浮动组件，与消息流并列而非叠在输入区。
2. **无时间数据**：`todos` 表只有 `updated_at`（每轮全量替换时统一刷新），无法展示「执行过程/持续时间」。
3. **无扩展位**：右侧区域目前只有 `todo` 一种任务类型，用户预期「以后还能显示其他任务」。
4. **多批清单被覆盖**：`todo_write` 是全量替换——同一会话先做完 3 项任务，后面又开新任务建新清单时，旧清单被直接删除，用户看不到「这个会话干过哪几批活、各批花了多久」。长会话里这是主要使用形态，需要批次模型。

## 2. 目标与非目标

**目标**
- 右侧独立浮动层：todo 清单（状态 + 优先级 + 持续时间），支持展开/收缩。
- 区域化设计：浮层是「容器」，todo 是第一个入驻的「任务卡」，后续任务类型（长命令后台任务、调研报告等）按同一卡槽加入。
- 主题与响应式全支持（10 套主题令牌、prefers-reduced-motion、窄屏降级）。

**非目标**
- 不做拖拽/停靠自定义位置（固定右上区，贴聊天区右侧边缘）。
- 不做人工编辑清单（与 `todo_write` 全量替换打架，保持只读）。
- 不做跨会话任务聚合（todo 是会话级）。

## 3. 数据链路（后端）

### 3.1 todos 表加批次、id 与时间列

`todos` 表加六列：`batch_id TEXT`（批次号，UUID）、`id TEXT`（稳定任务 id，UUID）、`started_at INTEGER`、`ended_at INTEGER`（起止时间戳）、`removed_at INTEGER`（未完成即被剔除标记）、以及批次封批列 `closed_at`（批次级，冗余存行上）。

**批次（batch）语义——本 plan 的关键决策**：
- 全量替换不再删旧行，而是**写新批、封旧批**：`todo_write` 落库时先按下方判定规则决定旧批是否封批，封批则打 `closed_at`；仍被继承的条目跟随新清单继续存在。批次元数据（closed_at）冗余存在行上（封批时 UPDATE 该批全部行），**不建独立批次表**。
- 批次判定（按未完成任务继承判定，而非简单交集）：**旧批中未完成（pending/in_progress）条目无一条被新清单继承 → 旧批封批**（closed_at = 本次落库时刻）；反之视为同一批的修订，不封批，新增条目也归入当前批（batch_id 沿用）。`todo_write([])` 清空即封批，自然覆盖。
- 被新清单剔除的条目保留行：已完成的不动（随批完成）；未完成的标 `removed_at`（放弃）。当前批渲染排除 removed 行；历史批次里未完成+removed 的条目显示删除线与「已移除」。
- 旧批封闭后，其任务卡移入 rail「已完成批次」区（历史只读）。

**id 分配与继承（后端单点，`TodoStore.replace` 内）**：
- 新任务落库时后端生成 `UUID.randomUUID()`。
- 全量替换时按两层匹配继承：① 新清单条目带 id 且旧库存在该 id → 继承（同任务，含时间戳与 batch_id）；② 无 id / id 不存在 → content 完全匹配旧条目兜底。都不中 → 新 UUID 新 batch，从零计时。
- 模型侧：`todo_write` 入参 items 每项**可选**带 id（工具契约向后兼容，首次建清单不传）；`TodoTools.promptSection` 注入清单时带 id，工具描述中注明「更新清单时原样回传 id 保持任务连续性」。模型丢 id 时走 ② 兜底。

**时间口径**：继承的任务，状态首次变 in_progress 打 `started_at`、首次变 completed 打 `ended_at`；状态回退（completed → pending，模型重跑）清空时间戳重新计时。

### 3.2 SQL（DbConfig 建表 + 迁移）

```sql
CREATE TABLE IF NOT EXISTS todos (
    session_id TEXT NOT NULL, seq INTEGER NOT NULL, content TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending', priority TEXT,
    batch_id TEXT,                                   -- 新增：批次号（UUID）
    id TEXT,                                         -- 新增：稳定任务 id（UUID）
    started_at INTEGER, ended_at INTEGER,            -- 新增：起止时间戳
    removed_at INTEGER,                              -- 新增：未完成即被新清单剔除的标记
    updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (session_id, seq)
);
```

迁移：`DbConfig` 里既有 `ALTER TABLE ... ADD COLUMN` 模式照抄，对存量库补列（`batch_id`/`id`/`started_at`/`ended_at` 为 NULL；下次 `todo_write` 落库时按继承规则补齐，历史会话时间显示「—」）。注意 PRIMARY KEY 仍是 `(session_id, seq)`，但 seq 改为**会话内全局递增**（不再批内 1..n，否则新批会撞旧批 seq）——seq 分配 = 会话内已用最大 seq 续编。

### 3.3 SSE 事件与读回接口载荷加批次、id、时间字段

`SseEvent.todo` 与 `GET /sessions/{id}/todos` 的 item 载荷统一为：

```json
{ "id": "u8f3c...", "batchId": "b01a...", "content": "...", "status": "in_progress", "priority": "high",
  "startedAt": 1797400000000, "endedAt": 1797400123456 }
```

`TodoItem` record 加四字段（id/batchId String、startedAt/endedAt Long，均可空）+ `removed` 布尔（removedAt 非空）；批次壳 `batchId/closed`。前端列表项 `key` 从数组下标改为 `item.id ?? 下标`，避免重排后 React 复用错节点。载荷按批次分组：`{ "batches": [ { "batchId", "closed": false, "items": [...] } ] }`，当前批在前，已封批按 closed_at 倒序。

### 3.4 持续时间展示口径（前端）

- pending：不显示时间。
- in_progress：实时跳动「已进行 Xm Ys」（本地 setInterval 每秒刷新，以事件到达时刻为基准）。
- completed：显示「Xs / Xm Ys」静态时长（endedAt - startedAt）。
- 时间数据缺失（NULL）：显示「—」。
> 实时计时不追求与服务端绝对同步，以 SSE 事件到达时刻计（误差≤网络延迟）。后续任务类型（长命令）如需精确，另加起止时间戳字段。

## 4. 前端设计

### 4.1 布局：右侧浮动层容器 `TaskRail`（新）

```
┌─────────────────────────────┬──────────────┐
│                             │ TaskRail(浮动)│
│      消息流（聊天区）        │ ┌──────────┐ │
│                             │ │任务卡:todo │ │
│                             │ │✓后端编译  │ │
│                             │ │◐SSE事件   │ │
│                             │ │  已进行2m │ │
│                             │ │○前端面板  │ │
│                             │ └──────────┕ │
│                             │  收起态:     │
│                             │  ◐2/3 · 2m ⌃ │
└─────────────────────────────┴──────────────┘
输 入 框（底部横跨，不被浮层遮挡）

```

- 挂载点在 ChatWindow 的消息流容器右侧加 flex 列或 absolute 浮层，**贴右边、垂直范围约上 1/3 至下 1/3**（视内容高度），不遮输入框。
- `position: absolute; right: 变量; top: 计算值` 或 flex row + margin-left:auto。实现取简单方案：ChatWindow 相对布局，消息流 `flex:1`，右侧 rail 宽度 `--task-rail-w: 260px` 固定、窄屏（<900px）自动收起成右上角胶囊。
- 空状态：无任务卡时不渲染 rail（零噪音）。
- rail 内任务卡纵向堆叠（每卡一个来源类型），卡与卡互不影响。

### 4.2 `TaskRailCard`（任务卡外壳）+ `TodoCard`（第一个入驻卡）

- `TaskRailCard`：头部（图标+标题+收缩钮）+ 内容区，收缩态只显示头部（紧凑高度）。
- `TodoCard` = 现有 `TodoPanel` 迁入 + 时间显示。迁移策略：**改造 TodoPanel 为 TodoCard**，挂到 TaskRail 下，从 ChatWindow 卸载旧挂载点；`TodoPanel.tsx/.scss` 重命名为 `TodoCard.tsx/.scss`（git mv 保历史）。

### 4.3 状态视觉（沿用 + 时间）

- pending：空心圆 ○ + 次要色。
- in_progress：呼吸点 ◐ + 加粗 + 右侧「已进行 Xm Ys」实时计时。
- completed：✓ + 删除线 + 行尾静态时长。
- 优先级 high 标签、完成度进度条、折叠摘要行全部沿用现有实现。
- 呼吸动画、展开收起动效尊重 `prefers-reduced-motion`。

### 4.4 主题

- 全部颜色引用 `index.scss` 令牌（`--color-*`/`--surface-*`/`--border-*`），零硬编码。
- TaskRail / TaskRailCard / TodoCard 是新前缀，主题令牌沿用现有 10 套主题变量体系，无需新增令牌。

### 4.5 批次展示（多批清单历史）

- TodoCard 内部自上而下分两区：**当前批**（进行中的清单，三态视觉 + 实时计时）与**已完成批次**（历史，默认折叠）。
- 当前批头部展示批次概要：`第 N 批 · 2/3 · 已进行 4m`。
- 历史批次区：每批一行折叠条 `第 N 批 · 3项全部完成 · 耗时 12m`（批次总时长 = 批内最大 endedAt − 批内最小 startedAt，缺失取更新时刻兜底），点开看该批完整任务列表（只读、带各自时长）。
- 封批判定发生在后端，前端只按 `batches[].closed` 分区渲染，不做本地推断。
- 批次序号 N 是会话内递增计数（前端按 batches 数组顺序推算），不落库。

## 5. 改动清单

| 文件 | 改动 |
|---|---|
| `db/DbConfig.java` | todos 表建表 SQL 加 `batch_id`/`id`/`started_at`/`ended_at`/`removed_at` 五列 + 存量库 ALTER 迁移；封批列 `closed_at` 同步加 |
| `db/TodoStore.java` | `TodoItem` record 加 `id/batchId/startedAt/endedAt`（可空）；`replace` 改为写新批+封旧批（id→content 匹配继承）；`find` 改为按批次分组返回 |
| `tools/TodoTools.java` | 入参 items 可选带 id；`promptSection` 只注入当前批（未封批）清单并带 id；工具描述注明回传 id 保持连续性 |
| `model/SseEvent.java` | `todo(items)` 载荷改批次分组结构（batches 数组，含 batchId/closed/items） |
| `service/HiMateService.java` | `todoItemsOf` 转换补字段 |
| `controller/HiMateController.java` | GET 读回补字段（与 SseEvent 同源） |
| `frontend/src/components/Chat/TodoPanel→TodoCard.tsx/.scss` | 改造为任务卡，加时间显示与实时计时 |
| `frontend/src/components/Chat/TaskRail.tsx/.scss` | 新建：右侧浮动容器 |
| `frontend/src/components/Chat/TodoCard` 挂载 | `ChatWindow.tsx`：卸载 TodoPanel 挂载点，挂 TaskRail+TodoCard |
| `frontend/src/types/index.ts` | `TodoItem` 加 `id?/batchId?/startedAt?/endedAt?`（可选）；新增 `TodoBatch` 类型 |
| `frontend/src/api/client.ts` & `useSSE.ts` | 载荷过滤/透传时间字段 |
| 测试：`TodoStore` id/时间/批次继承单测 | 新建 `TodoStoreBatchTest`：id 继承、content 兜底、断链新建、封批判定、修订不封批、状态回退重计时 |

## 5.5 时序图（archify）

数据链路 + 界面时序见 `docs/plans/2026-12-16-PLAN-TASK-RAIL/diagram.html`（archify sequence，展示从 `todo_write` 到浮层渲染的端到端时序，plan 评审用，随实施文档入库 docs）。

## 6. 验证

1. 后端：编译 + `TodoStore` id/时间/批次单测（id 继承、content 兜底、断链新建、封批判定、修订不封批、completed 补 endedAt、状态回退重计时）。
2. AI 调 todoWrite 三步清单→浮层出现，in_progress 实时计时跳动；完成后静态时长。**本会话即测试场**（你确认 plan 后我调 todoWrite，你看浮层实时效果）。
3. 刷新页面：浮层从 GET 读回恢复（含时间与批次）。
4. 主题切换抽查 3 套（默认/暗色/高对比）。
5. 窄屏 <900px：rail 收起为右上胶囊，点击展开。

## 7. 风险与取舍

- **content 兜底匹配仍保留**：模型丢 id 时按 content 匹配，措辞变化断链显示「—」，可接受（不影响状态与 id 重新生成）。
- **id 不展示给用户**：id 只用于继承匹配与前端 key，不出现在界面上。
- **SSE 事件到达时刻为计时基准**：误差≤网络延迟，展示用足够。
- **右浮层与消息流抢宽度**：rail 占 260px 固定宽，窄聊天区（<900px 总宽）收起为右上胶囊，消息流保底可用。
- **后端改动面小**：继承与封批逻辑集中在 `TodoStore.replace` 单点，其他链路只透传字段，回滚成本低。
- 时间戳单位统一毫秒（与 `updated_at` 一致）。

## 8. 实施顺序（9 步）

1. DbConfig 建表+迁移（五列+closed_at）
2. TodoStore：TodoItem+批次/时间继承+按批分组 find
3. SseEvent+HiMateService+Controller 载荷改批次结构
4. TodoTools 入参/promptSection 支持 id
5. 编译+单测（TodoStoreBatchTest）
6. types+client+useSSE 前端链路批次结构
7. TaskRail 容器+TodoCard 改造（git mv，含批次区与计时）
8. ChatWindow 挂载重构
9. build+联调（本会话活体测试）
