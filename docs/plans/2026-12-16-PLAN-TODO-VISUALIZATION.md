# 会话任务清单可视化（todo 面板）设计

> 状态：设计待评审 · 日期：2026-12-16 · 作者：HiMate 会话
> 关联：`backend/.../tools/TodoTools.java`、`backend/.../db/TodoStore.java`、`frontend/src/hooks/useSSE.ts`

---

## 1. 现状

后端已经完整：`todo_write` 工具（全量替换语义）→ `TodoStore.replace` 落 SQLite `todos` 表
（`session_id, seq, content, status, priority, updated_at`）→ 每轮由
`AssistantRegistry` 经 `TodoTools.promptSection` 注入 system，跨重启不丢。

**缺口只在前端**：`frontend/src` 里 `grep -i todo` 零命中。模型写下的清单用户看不见，
只能从 `tool_call` 轨迹里读原始 JSON 参数。同时没有「读回」接口——刷新页面后清单不可恢复。

## 2. 目标与非目标

**目标**
- 会话内实时看到任务清单：进度、当前进行项、优先级。
- 刷新/换浏览器后清单可恢复（服务端为事实源）。
- 零清单会话零噪音（与后端「空清单零注入」口径一致）。

**非目标**
- 不做跨会话全局任务看板：todo 是会话级且随时被全量替换，跨会话聚合没有稳定语义。
- 不做人工编辑清单：清单是模型的工作状态，用户手改会与下一轮 `todo_write` 全量替换打架。
- 不改 `todo_write` 的语义与校验（全量替换、in_progress 至多一条、上限 100 条）。

## 3. 数据链路

### 3.1 新增 SSE 事件 `todo`

`SseEvent` 增加：

```java
/** todo：会话任务清单全量快照 {items:[{content,status,priority}]}（全量替换语义，无增量）。 */
public static SseEmitter.SseEventBuilder todo(List<Map<String, Object>> items) {
    return of("todo", Map.of("items", items));
}
```

发送点：`HiMateService` 的 `onToolExecuted` 回调里，`req.name()` 为 `todo_write` 时，
读 `todoTools.currentTodos(sessionId)` 后 `hub.sendProcess("todo", SseEvent.todo(items))`。

- 走 `sendProcess` 而非 `send`：快照键用固定字符串 `"todo"`（覆盖式，只留最新一条），
  观看端 join 重放时能拿到当前清单，与 `round`/`progress` 同构。
- 只在工具**执行成功**后发（`todo_write` 校验失败时清单未变，不发）。
- 载荷是全量 items，前端整体 setState，不做 diff——与工具的「全量替换」语义一一对应。

### 3.2 新增读回接口

```
GET /api/v1/himate/sessions/{sessionId}/todos
→ { "items": [ { "content": "...", "status": "in_progress", "priority": "high" } ] }
```

实现：`HiMateController` 加一个方法，委托 `todoStore.find(sessionId)`（已存在，按 seq 排序）。
无清单返回 `{"items": []}`，不 404。

前端在会话切换 / 页面加载时拉一次，与 SSE 事件共用同一个 store 字段。

## 4. 前端设计

### 4.1 组件：`TodoPanel`

位置与 `PlanExecPanel` 同位——常驻输入框正上方（`ChatWindow.tsx` 中 `<PlanExecPanel />` 附近），
消息流滚动不影响可见性。独立前缀 `.todo-panel`，样式文件 `TodoPanel.scss`，颜色只引用
`index.scss` 令牌。

```
折叠态（默认）：
  ◐ 任务 2/5 · 进行中：加 SSE todo 事件            ──────── 40%   ▾

展开态：
  ✓ 读 TodoStore.java
  ◐ 加 SSE todo 事件                        〔high〕
  ○ 前端 TodoPanel
  ○ 单测
```

- 仅当 `todos.length > 0` 时渲染；空清单返回 `null`。
- 全部 `completed` 时自动收起为一行「已完成 5/5」，可点开。
- 折叠态进度条宽度 = completed / total；`in_progress` 不计入完成。
- 状态视觉：`pending` 空心圆 + 次要文字色；`in_progress` 呼吸点 + 行加粗；
  `completed` ✓ + 删除线 + 次要文字色。`prefers-reduced-motion: reduce` 下关闭呼吸动画。
- 优先级 `high` 显示为行尾弱标签，`medium`/`low` 不显示（避免视觉噪音）。
- 展开/折叠状态记在组件本地 state（不落库，刷新回到默认折叠）。

### 4.2 状态

`chatStore` 增加：

```ts
todosBySession: Record<string, TodoItem[]>
setTodos: (sessionId: string, items: TodoItem[]) => void
```

`useSSE.ts` 的 `handleEvent` switch 增加：

```ts
case 'todo':
  if (Array.isArray(payload.items)) setTodos(sid, payload.items)
  break
```

`TodoItem = { content: string; status: 'pending'|'in_progress'|'completed'; priority?: 'high'|'medium'|'low' }`。

会话删除时清理对应 key（与现有 `deleteSession` 清理路径同处）。

### 4.3 与现有 UI 的关系

- 与 `TurnProcess`（思考过程轨迹）不冲突：轨迹里 `todo_write` 的 tool_call 照常显示，
  TodoPanel 是它的「结果态」常驻视图。
- 与 `ConfirmPanel` / `PlanExecPanel` 同区域堆叠：三者互斥概率低，按现有 flex 纵向排列即可，
  不新增层级逻辑。

## 5. 改动清单

| 文件 | 改动 |
|---|---|
| `model/SseEvent.java` | 新增 `todo(items)` 工厂 + 类注释事件表补一行 |
| `service/HiMateService.java` | `onToolExecuted` 里 `todo_write` 分支发 `todo` 事件 |
| `controller/HiMateController.java` | 新增 `GET /sessions/{sessionId}/todos` |
| `frontend/src/hooks/useSSE.ts` | `case 'todo'` |
| `frontend/src/stores/chatStore.ts` | `todosBySession` + `setTodos` + 删除会话清理 |
| `frontend/src/api/client.ts` | `getSessionTodos(sessionId)` |
| `frontend/src/components/Chat/TodoPanel.tsx` / `.scss` | 新组件 |
| `frontend/src/components/Chat/ChatWindow.tsx` | 挂载 `<TodoPanel />` |
| `backend/src/test/.../TodoToolsTest.java` | 补事件断言（若已有测试类则追加） |

## 6. 验证

1. 后端：`cd backend && JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn -q compile`；
   单测 `mvn test -Dtest='TodoToolsTest' -DargLine=-Djava.io.tmpdir=backend/target`。
2. 前端：`cd frontend && npm run build`。
3. 手工：发一条多步任务让模型调 `todo_write` → 面板出现且随进度更新 → 刷新页面清单仍在
   → 删除会话后清单消失 → 闲聊会话无面板。

## 7. 风险与取舍

- **事件时序**：`onToolExecuted` 里读 `currentTodos` 是落库后读，与工具回执同源；
  若读库失败按 `TodoTools.currentTodos` 既有旁路容错返回空列表，此时不发事件（宁缺勿错）。
- **观看端**：`sendProcess` 快照键 `"todo"` 覆盖式，join 重放只带最新一条，符合「全量快照」语义。
- **不选纯前端解析 tool_call input 的方案**：依赖历史消息里 tool input 的持久化形态，
  且刷新后无恢复路径；后端发事件 + GET 读回是唯一自洽链路。
