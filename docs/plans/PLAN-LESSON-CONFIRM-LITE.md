# PLAN-LESSON-CONFIRM-LITE — 教训确认轻量闭环（阶段 3 半天版）

> 承接 PLAN-LESSON-PIPELINE：阶段 1 捕获（61ad3fa）+ 阶段 2 蒸馏（2a08b5b）已 push，
> observations → lessons_pending 已通，但候选无出口——「模型无直接写权」铁律缺兑现
> 通道。本方案用最小代价闭环出口，**不照抄原阶段 3 的 ShellConfirmService 阻断范式**。

## 为什么降档

原阶段 3 设计 = Shell 确认卡范式：阻断流程、60s 未确认自动拒绝、浮卡胶囊切换。
那套语义是为「危险命令必须当场拍板」设计的；教训确认是**低频、无时效、不挡路**
的事——四闸触发（COMPLETED+观察≥3+强信号+无积压）下更稀疏。杀鸡不用玄铁重剑。

## 方案（四件套）

### 1. 候选曝光：拉取为主，推送 best-effort

- **兜底主通道**：前端加载会话时调 `GET /api/v1/himate/lessons/pending?sessionId=`，
  有候选就在聊天区顶部渲染一条轻提示（「本会话有 N 条教训候选待确认」+ 点击展开）
- **SSE 事件 best-effort**：`distillFor` 返回 >0 时推 `lesson_candidates` 事件（照
  compacting/compacted 的 CompactionEvent 范式）。蒸馏是收尾后异步跑的，原 SSE 流
  可能已 done——推得出去是加分，推不出去靠下次拉取兜底，**不做重试不做补推**
- 不做浮卡、不做胶囊、不做 60s 超时

### 2. 薄接口（三个）

| 方法 | 路径 | 语义 |
|---|---|---|
| GET | `/api/v1/himate/lessons/pending?sessionId=` | 候选列表（PENDING 状态，旧→新） |
| POST | `/api/v1/himate/lessons/adopt` | `{id, scope?}`——scope 可改（蒸馏判错的用户纠正机会） |
| POST | `/api/v1/himate/lessons/discard` | `{id}` |

复用现有 token 认证；不做批量（低频场景单条点足够）。

### 3. 采纳分级落盘（核心）

- **scope=project**：写 `{projectRoot}/docs/lessons/YYYY-MM-<slug>.md`（title/body/
  来源观察锚 sourceIds/日期）+ `AGENTS.md` 尾部追加一行指针——git 管理、所有 agent
  会话经 ProjectContext 自动注入，**注入零新代码**
- **scope=global**：`~/.himate/MEMORY.md` **追加**一条完整自包含陈述句（对齐现有
  条目格式；只追加不重写——遵守 12-15 教训：MEMORY.md 不做日常 rewriteMemory）
- 落库状态流转：PENDING → ADOPTED / DISCARDED

### 4. 前端列表组件

普通列表：候选卡片（title/body/confidence/来源数）、采纳（可切 scope）/丢弃按钮。
入口两个：轻提示点击 + 会话侧固定入口。

## 与原阶段 3 的差异（不做什么）

| 原设计 | 半天版 | 理由 |
|---|---|---|
| ShellConfirmService 阻断范式（60s 自动拒绝） | 主动拉取、随时处理 | 教训确认无阻断语义、无时效 |
| SSE 浮卡 + 多条胶囊切换 | 一行轻提示 + 列表页 | 低频事件不值重交互 |
| agent_turns.approvals_json 挂钩 | lessons_pending.status 字段 | 候选已有自己的表，不借回合审批字段 |

## 改动清单（预估）

后端：
- `db/LessonPendingStore`：补 `listPending(sessionId)` / `markAdopted(id, scope)` /
  `markDiscarded(id)`（幂等：非 PENDING 状态再点返回 0）
- `service/LessonAdoptService`（新）：落盘编排——先写 docs/lessons 正文，再追
  AGENTS.md 指针行；global 走 MEMORY.md 追加。**写失败保持 PENDING 可重试**，
  指针行追加失败只 warn（正文已在，教训不丢）
- `service/HiMateService`：distillFor >0 时 best-effort 推 `lesson_candidates`
- `controller/HiMateController`（或新 LessonController）：三接口

前端：
- Chat 区轻提示（收 lesson_candidates 事件 + 会话加载拉取两路）
- `LessonPendingList` 组件 + 采纳/丢弃调用

## 决策点（师兄拍板）

1. **无归属项目的会话**，project 候选采纳时：降级落 global，还是拒绝并提示先绑
   项目？（倾向：降级落 global——不挡用户，教训宁落错位不丢失）
2. **AGENTS.md 追加的并发写**：append-only + 失败重试一次（并行会话小概率撞），
   还是上文件锁？（倾向：append + 重试——AGENTS.md 撞写面极小，锁不值）
3. 蒸馏真实质量未在真网关验证过——是否先让 pending 攒两周看成色再上前端？
   （倾向：接口+落盘先落，前端可以晚——接口就绪后用 curl 也能确认采纳）

## 验证

- 单测：LessonPendingStore 状态流转（幂等/未知 id）；LessonAdoptService 落盘
  （@TempDir 伪项目根：docs/lessons 文件内容、AGENTS.md 指针行、MEMORY.md 追加、
  写失败保持 PENDING）；接口层
- 手动：真会话攒候选 → 确认采纳 → 验落盘文件 + 新会话 system message 含指针行
  （ProjectContext 注入生效）
- 回归：distillFor 零产出不推事件；未处置候选仍挡后续蒸馏（防重不变）

## 风险

- 写 AGENTS.md/MEMORY.md 是真实用户文件：半写状态必须可恢复（正文先行、指针
  失败容忍、状态只在落盘成功后流转）
- SSE best-effort 语义要在代码注释里写死「推不出去不补推」，防止后人好心加重试

## 时长预估

后端半天（store 状态 + adopt 落盘 + SSE + 三接口 + 4 类单测）；前端不足半天
（一个列表组件 + 一行提示）。合计一个工作日内。
