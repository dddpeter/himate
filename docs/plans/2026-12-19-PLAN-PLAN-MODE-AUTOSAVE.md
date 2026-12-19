# PLAN：plan 模式自动落盘计划文件（docs/plans/ + 时间戳文件名）

日期：2026-12-19　｜　状态：待师兄拍板执行

## 目标

会话处于「只出计划」（plan）模式时，模型输出的计划自动保存为工作目录下的
`docs/plans/PLAN-yyyyMMdd-HHmmss-<slug>.md`，SSE 通知前端展示保存路径，用户后续确认执行时模型/人可直接引用该文件。

## 现状

- plan 档由 `ChatModeService`（chat/chat，粘滞 app_config）+ `AssistantRegistry:629` system 注入约束实现；
- plan 档**写类工具全被拒**（`FileTools.chatModeDenial`），模型只能输出 Markdown 正文，以「—— 计划结束 ——」收尾；
- 计划目前只存在于聊天气泡里，刷新无丢失但跨会话/跨人不可引用，与 docs/plans 人工惯例脱节。

## 设计

### 1. 谁写文件：服务端写，不是模型写

plan 档禁写工具是能力面约束，不能为落盘开口子（开口子=绕过 HITL 红线）。改为**流收口后服务端落盘**：
模型正常出计划 → 服务端截取正文写入文件 → SSE 推 `plan_saved` 事件。模型侧无需新知识，只改一行 system 提示告知「计划会自动存档，用户确认执行时会引用」。

### 2. 落盘位置

- 会话归属项目时：`{项目工作目录}/docs/plans/`（目录不存在自动创建，含 docs 层）；
- **无项目归属（普通聊天会话）：不落盘**，SSE 不发事件——避免往不可预期的 cwd 乱丢文件。要不要兜底落 `~/.himate/plans/` 属决策点，默认不做。

项目工作目录取值：复用项目记忆链路的 session→project 目录解析（`ProjectMemoryStore` 同源），不新造映射。

### 3. 文件名与内容

```
docs/plans/PLAN-20261219-142530-上下文占用超100修复.md
```

- 时间戳 = 回答完成时刻（本地时区，秒级）；同秒冲突（极小概率）顺延 +1s 重试；
- slug = 从计划标题（首个 `#`/`##` 行或首行非空文本）截 30 字、清洗文件系统非法字符（`\/:*?"<>|` → 下划线）；无标题回退 `plan`；
- 内容 = 模型回答全文（剥「—— 计划结束 ——」行）+ 尾部一行元数据注释：来源会话 id、模式、生成时间。

### 4. 触发条件（全部满足才落盘）

1. `chatModeService.modeOf(sessionId) == plan`；
2. 回答含「—— 计划结束 ——」收尾标记（无标记=模型没按格式走，**不落盘不报错**，保持零噪音）;
3. 会话归属项目目录且可写。

失败（目录建不了/写失败）只 log.warn + SSE `plan_save_failed`，不影响回合收尾（与 emitUsage 同样的吞异常纪律）。

### 5. 前端

- useSSE 加 `plan_saved` 事件处理：toast/气泡系统提示「计划已存档：<相对路径>」（样式复用现有 toast 通道，无新组件）；
- `plan_save_failed` 同通道展示失败文案。

### 6. 可开关

`himate.chat.plan-autosave`（默认 true，application.yml + env `HIMATE_CHAT_PLAN_AUTOSAVE`）——关闭后行为与现状完全一致。极端降级用。

## 改动清单

| 层 | 文件 | 改动 |
|---|---|---|
| 后端 | 新增 `chat/PlanArchiveService.java` | 落盘 + 文件名清洗 + 目录创建，~80 行；依赖 session→项目目录解析 |
| 后端 | `HiMateService` | 流收口处（emitUsage 附近）调 PlanArchiveService；吞异常；SSE `plan_saved` |
| 后端 | `AssistantRegistry:629` plan 提示 | 追加一句「计划完成后由系统自动存档至项目 docs/plans/，用户确认执行时按存档路径执行」 |
| 后端 | `SseEvent` | 加 `planSaved(path)` 工厂 |
| 前端 | `useSSE.ts` + `types/index.ts` | plan_saved 事件接入，toast 展示路径 |
| 测试 | `PlanArchiveServiceTest` | 文件名清洗/时间戳/目录自动创建/无标记不落盘/无项目不落盘/写失败不抛 |
| 测试 | 既有 ChatMode 相关测试 | plan 提示文案变更同步断言 |

## 风险与边界

- **plan 档纯聊天也会落盘**：只要模型带收尾标记就存——可能出现零碎小计划文件。缓解：内容 <200 字符不落（标记为决策点，默认不落）。
- 工作目录在允许目录之外（项目目录漂移）→ 写失败走 plan_save_failed，不绕过文件工具的允许目录校验（PlanArchiveService 直接 java.nio 写，但路径本身就是会话归属项目目录，与 ProjectDocsReader 读的目录同源，风险等同现有项目上下文注入）。
- 并行会话同时落盘：文件名带秒级时间戳+slug，冲突窗口极小，同秒顺延兜底。
- A2A/飞书同步链路：plan 档经同步 chat 也生效，落盘逻辑在服务端收口处天然覆盖；`plan_saved` 对渠道观察者走 onUsage 同款通知位（可选，v1 只做 SSE，渠道不发）。

## 验证

1. `mvn test -Dtest='PlanArchiveServiceTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
2. dev 起后端，建一个归属 himate 项目的会话，切「只出计划」，发「规划一个 XX 功能」：
   - 回答带「—— 计划结束 ——」→ `D:\code\himate\docs\plans\` 出现 `PLAN-<时间戳>-<slug>.md`，前端 toast 显示路径；
   - 无标记回答（追问细节）→ 不落盘；
   - 切回 craft 再问 → 不落盘。
3. 关闭开关 env 重启 → 行为回退现状。

## 提交

单 commit：`feat(chat): plan 模式计划自动存档至项目 docs/plans/，带时间戳文件名`

- 用户价值：只出计划的产物可跨会话/跨人引用，与仓库 docs/plans 惯例打通；
- 服务端落盘而非模型写文件：plan 档禁写工具的能力面约束不破。
