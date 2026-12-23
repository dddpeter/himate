# PLAN：chatStore 三路取消息抽 helper（16 处重复）

日期：2026-12-23
范围：`frontend/src/stores/chatStore.ts` 单文件
目标：消掉 16 处重复的「当前会话 / 后台缓存 / localStorage 回落」三路取消息表达式，行为零变更。

## 现状（证据）

同一模式在 `chatStore.ts` 出现 16 次：

```
sid === currentId ? currentMessages : (messagesBySession[sid] ?? loadMessages(sid))
```

变体只有取值来源不同（`get().messages` / 解构的 `st.messages` / `messages`；变量名 sid / sessionId / current）：

| 行号 | 所在 action |
|---|---|
| 960 | requestSuggestions |
| 994 | attachConfirm |
| 1145 | markUserQueued |
| 1224 | addInterjectedMessage |
| 1247 | markInterjectionsStuck |
| 1284 | markInterjectionsUndelivered |
| 1310 | dropInterjected |
| 1374 | addMessage（else 分支，无 inCurrent 三元） |
| 1386 | updateMessage |
| 1399 | mergeSkillsLoaded |
| 1416 | dropMessage |
| 1429 | addToolCall |
| 1446 | appendTimelineSegment |
| 1466 | appendTimelineThinking |
| 1488 | updateToolCall |
| 1581 | upgradeSessionTitle |

## 方案

1. 在 `chatStore.ts` 尾部（`getSessionMessageStats` 旁，`useChatStore` 声明之后）新增模块级私有函数：

```ts
/** 取某会话的消息：当前会话走 messages，其余走 messagesBySession，未缓存才回落 localStorage。
 *  helper 每次读 getState()，与既有 get() 等价；调用方均为同步 action，调用前无异步间隔。 */
function messagesOf(sid: string): Message[] {
  const st = useChatStore.getState()
  return sid === st.sessionId ? st.messages : (st.messagesBySession[sid] ?? loadMessages(sid))
}
```

2. 逐处替换 16 处为 `const source = messagesOf(sid)`（或 `messagesOf(sessionId)`）。
   - 三元结果进的是 `source` / `msgs` / `cache` 变量，替换时保留原变量名。
   - `inCurrent` 变量 **保留**：后续 `if (inCurrent) set(...) else ...` 分支还要用，只替换取消息那一行。
   - 1374 行（addMessage else 分支）本来就是单路回落，替换为 `const cache = messagesOf(sid)` 时注意语义：
     原式是 `messagesBySession[sid] ?? loadMessages(sid)`，**没有当前会话分支**（该行在 `sid !== get().sessionId` 的 else 里）。
     等价写法：`const cache = messagesOf(sid)` 在 else 分支下 `sid !== st.sessionId` 恒成立，结果一致；
     若担心可读性，保留原式不动。

3. 不改的东西（硬约束）：
   - 不改任何 `set(...)` 的形状、不改 `persistAndSync` 调用、不动幂等判断与注释。
   - 不顺手合并 set、不动 `messagesBySession` 缓存的增删策略。
   - `getSessionMessageStats` 已改内存优先（556d7f9），不在本次范围。

## 验证

无前端单测（package.json 仅 dev/build/preview），靠类型 + 构建 + 手工冒烟：

1. `cd frontend && npx tsc -b --noEmit`（退出码 0）
2. `cd frontend && npm run build`（收尾跑一次）
3. 手工冒烟（重点覆盖 16 处的调用方）：
   - 切会话 / 新建会话 / 后台会话流式期间切走再切回
   - 发消息（addMessage 幂等：停止后重试不重复气泡）
   - 插话：发送、停止后补发、跨窗口广播（同文本不重复）
   - 排队中徽章（markUserQueued）
   - 确认卡弹窗（attachConfirm）
   - 迟到终态补拉（hydrateFromServer / markInterjectionsStuck）
   - 会话标题自动升级（upgradeSessionTitle）

## 风险与回滚

- 风险：低。纯表达式抽取，无控制流变更；唯一语义面是 helper 用 `getState()` 而部分调用方用解构快照——
  已核对 16 处均为同步连续语句、取 source 前无 set 调用（addMessage 例外与否已在上文说明）。
- 回滚：单 commit，`git revert` 即可。

## 提交

单主题一次提交：`refactor(chatstore): 三路取消息抽 messagesOf helper`
