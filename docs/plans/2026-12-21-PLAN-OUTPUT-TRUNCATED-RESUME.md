# PLAN-OUTPUT-TRUNCATED-RESUME：长任务输出截断自动续跑

## 背景

长任务回复超过模型 maxTokens（openai/hqai 缺省 32768，anthropic 缺省仅 4096）时，
`finishReason=LENGTH`。现状：

- LENGTH+工具调用：`ToolArgumentNormalizer` 已判废（剥工具调用，下轮重发完整参数）✅
- **LENGTH+纯文本：截断文本照常落记忆、回合正常收尾——用户看到半截话，无人处理** ❌

仓库已有「BUDGET_EXHAUSTED 自动续跑」机制：error 事件带 `autoResumeExtras(turnId)`
（autoResume + resumeGoal）→ 前端 useSSE 自动补发「继续当前任务：<goal>」，截断文本
已在记忆里，续跑从断点接着写。**本计划只是把 OUTPUT_TRUNCATED 接上这条现成链路。**

## 改动点（3 文件后端 + 2 文件前端）

### 后端

1. `service/HiMateService.java` onCompleteResponse（~L2347）：
   - 判 `resp.aiMessage() != null && finishReason() == FinishReason.LENGTH && text 非空`
   - 命中则 `keepInterjections.set(true)` → 发
     `SseEvent.error(msg, "OUTPUT_TRUNCATED", null, autoResumeExtras(turnId))`
     → `notifyObserverFinal(sessionId, null, "OUTPUT_TRUNCATED", msg)` → `self.run()` 后 return
   - 未命中走原收尾（done → notifyObserverFinal → self.run()）
   - turnId/keepInterjections/rtEntry/self 均为 streamToken 局部 final 变量，lambda 直用

### 前端

2. `hooks/useSSE.ts`（~L466）：auto-resume 条件加 `|| payload.code === 'OUTPUT_TRUNCATED'`
   （与 BUDGET_EXHAUSTED 同档，resumeCap 20 段）
3. `components/Chat/MessageItem.tsx`（~L233）：ERROR_HINTS 加 OUTPUT_TRUNCATED 文案
4. `types/index.ts`：error code 注释补 OUTPUT_TRUNCATED（code 本身是 string，无需改类型）
5. `channel/FeishuCardStreamer.java`（~L693）：footerFor 加 case，同「进度已保留」文案

## 不做的事

- 不动 SelfHealingStreamingChatModel（l 层已管 LENGTH+工具调用判废，文本透传正确）
- 不动 maxTokens 配置（那是模型档案管理问题，另案）
- 不做「半成品落盘」：截断文本已落会话记忆，续跑即续写，无需额外存档

## 验证

- 后端：`JAVA_HOME=jdk21 mvn -q compile` + 若有 HiMateService 相关测试跑定向
- 前端：`npx tsc -b --noEmit`
