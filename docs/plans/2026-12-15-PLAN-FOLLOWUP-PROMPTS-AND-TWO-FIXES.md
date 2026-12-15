# 2026-12-15 计划：封卡快捷提示词 + 两个 bug 修复（已实施）

三件事，互不耦合，分别提交。**状态：A / B / C 均已落地**（提交见各节末尾）。

| # | 事项 | 类型 | 状态 |
|---|---|---|---|
| A | 气泡封卡后提示「快速提示词」 | 新功能 | ✅ 已实施 |
| B | 指定技能只对当前会话生效 | bug | ✅ 已实施 |
| C | Ctrl+V 在输入区粘贴图片失效 | bug | ⚠️ 已加固，根因未实测复现 |

---

## A. 封卡气泡下的快速提示词

### 关键前提
前端没有 vitest/jest（`package.json` 无 test 脚本与测试依赖），前端行为无法用单测兜底——
所以逻辑尽量压到后端，让后端可测（`PromptSuggestionServiceTest` 7 例）。

### 目标行为（最终口径）
1. 一个回合自然结束（`done`、非 stopped/error、非空回复）后，在**该条助手气泡下方**渲染一行推荐条（2-3 条）。
2. 每条是一个短句按钮，点击后**填入输入框待用户编辑**（不自动发送）。
   > 拍板变更：计划初稿写「填入并发送」，用户 2026-12-15 拍板改为「填入输入框待编辑」，
   > 复用了既有的 `requestComposerEdit(text, true)`（`replace` 模式：替换而非追加）。
3. 推荐必须**要么高度贴合本轮对话，要么完全转向**——不允许不咸不淡的中间态。
4. 生成中、停止、报错的回合不出现。
5. 用户点击任意一条后，本条推荐条消失；发新消息时也立刻清空（旧推荐已过期）。

### 生成方案（实际实现）
- 后端端点 `POST /api/v1/himate/suggest-prompts`
  - 入参：`{userText, assistantText}`（前端从该助理消息前一条 user 消息 + 助理正文取值）
  - 出参：`{suggestions: string[]}`（2-3 条，每条 ≤ 20 中文字）
  - 实现：`service/PromptSuggestionService.java`（纯静态 `prompt()` / `parse()` 可测）
- 模型调用：`modelFactory.chatModelOf(profile, "none")` —— **显式关思考**。
  20 字短句不需要 reasoning，否则每回合多烧一轮思考 token + 数秒延迟；
  Anthropic 分支本就忽略该参数，无副作用（与意图分类器同一做法）。
- 失败静默：端点异常/超时 → 返回空数组 → 前端不显示推荐条，不影响主流程。
- 前端超时 20s（`client.ts` suggestPrompts）；计划初稿写的 800ms 未采用
  （网关首包延迟不稳定，800ms 会常态误杀）。
- **未做**：计划里提到的「模板关键词匹配」备选兜底未实施（LLM 失败即静默不显示）。

### 前端改动点（实际实现与计划差异）
- 不是 `MessageList` 传 prop，而是 `MessageItem` 内直接订阅 store：
  `useChatStore(s => s.suggestionsByMessage[messageId])`。
- 渲染条件：`!isUser && !isStreaming && content 非空 && !error && !stopped`。
- store：`suggestionsByMessage: Record<messageId, string[]>`；
  `setSuggestionsForMessage` **整体替换**（只留最新一回合一组）、
  `addMessage` 收到 `role==='user'` 即清空 —— 等价实现「只对最新一条助手消息渲染」。
- 触发：`useSSE.ts` 的 `done` 分支，`!watching && assistantId && !isAborted()`。
- 样式：`.message-item__suggestions` 上间距 26px，让位给
  `.message-bubble__actions`（absolute top:100% + 3px + 高 22px = 25px）动作条。

### 验证
- `PromptSuggestionServiceTest` 7/7 绿（组装、编号剥离不吃数字开头、钳制、去重、thinking 剥离、降级）。
- `backend/devtest.sh` 228 例绿；`npm run build` 通过。
- 真机手测：**未做**（需确认：出现/停止不出现/点击填入/切历史会话不出现）。

### 提交
- `9721658 feat(chat): 封卡后推荐快捷提示词（后端 /suggest-prompts + 前端推荐条）`
- `d66dfbb fix(chat): 推荐词评审修复——数字开头被剥、动作条遮挡、旧推荐残留、关思考`
- 后续补 `stopped` 守卫与 `done` 分支 abort 判断（见「收尾修正」）

---

## B. 指定技能只对当前会话生效

### 根因
`InputArea.tsx` 的 `selectedSkills` 是组件本地 `useState`，而 `InputArea` 在
`ChatWindow.tsx` 是常驻组件（不按会话 re-key）→ 切会话后 state 原样保留，技能被串用。
对照：`sessionModels` / `sessionEfforts` / `sessionChatModes` 三兄弟都存 `chatStore` 的
`Record<sessionId, value>` 并持久化，**只有 selectedSkills 漏了**。

### 修法（已实施）
1. `chatStore.ts` 新增 `sessionSkills: Record<string, string[]>` + `setSessionSkills(sessionId, names)`，
   持久化 key `sessionSkills`，与三兄弟同构：
   - localStorage 即时写入（`himate-active-skills`）
   - app_config 防抖推送（`pushSessionPrefs`）
   - 启动水合（`hydrateSessionPrefs`，独立 `parseSkills` 解析数组型值）
   - `removeSession` 三分支同时清理该键
2. `InputArea.tsx`：`selectedSkills` 改为读 `sessionSkills[sessionId] ?? []`，写走 `setSessionSkills`。
3. 空数组即删除键（不存空数组），防止按会话 map 无限增长。

> 拍板：用户 2026-12-15 选定「按会话长驻」——切走再切回仍在，刷新后仍在。

### 验证
- `npm run build` 通过。手测（切 A→B→A 技能条）**未做**。

### 提交
- `c046f67 fix(chat): 指定技能按会话存储，切会话不串用`

---

## C. Ctrl+V 粘贴图片失效

### 现状（根因**未经实测确认**）
原逻辑只读 `e.clipboardData.files`。可疑点：
1. 截图工具写入 `clipboardData.items`（`kind:'file'`），部分 WebView 下 `files` 为空。
2. Tauri webview 对 `ClipboardEvent` 的行为差异。
3. textarea 在 `confirmPending` 时 `disabled`（属预期）。
4. 粘贴图片 `File.name` 常为空串 → 后端 `/upload` 返回 400「文件名为空」。

### 修法（已实施：加固 1 与 4）
- `handlePaste` 同时读 `items` 与 `files`，按 `name|size|type` 合并去重。
- 空文件名兜底：`normalizePastedFile` 按 MIME 生成 `pasted-image-<ts>.<ext>`。
- 上传失败走既有 `uploadError` 通道展示（不静默）。

### 未做 / 待确认
- **计划第 1 步「先实测复现」未做**：没有在桌面版真机抓过 `e.clipboardData` 的真实内容。
- 疑点 2（Tauri webview 拦事件）未验证；若实测仍失败，需按原计划改
  Tauri 全局快捷键或提示改用上传按钮。
- 后端上传白名单无需改（图片已在白名单内）。

### 提交
- `679d4bd fix(chat): 输入区粘贴图片兼容 clipboardData.items 与空文件名`

---

## 执行顺序与提交拆分（实际）

1. **B** → `c046f67 fix(chat): 指定技能按会话存储，切会话不串用`
2. **C** → `679d4bd fix(chat): 输入区粘贴图片兼容 clipboardData.items 与空文件名`
3. **A** → `9721658 feat(chat): 封卡后推荐快捷提示词`
4. 评审修正 → `d66dfbb fix(chat): 推荐词评审修复`
5. 收尾修正 → `stopped` 守卫 + `done` 分支 abort 判断（本文件同步提交）

## 两个拍板点（结论）

1. **A 的交互**：点击推荐词 = **填入输入框待编辑**（计划初稿默认「直接发送」已废弃）。
2. **B 的语义**：技能指定 = **按会话长驻**（计划初稿给的二选一，取前者）。

## 遗留项

- A 的 `stopped` 回合过滤（已补，见收尾修正）。
- C 的真机实测复现与根因确认。
- A / B 的真机手测（4 条 + 1 条）。
- A 的模板关键词兜底（可选，未实施）。
