# PLAN-INTERJECT-MEMORY-PERSIST：插话写入记忆 + 未消化插话强制续跑

> 状态：待师兄拍板 ｜ 日期：2026-12-27 ｜ 关联：KNOWN-ISSUE-INTERJECT-TAIL-RACE、PLAN-STOP-INTERJECT-QUEUE-UX
> 参考：deepseek-harness `packages/core/agent-loop`（inbox.ts / agent.ts）的 steering 语义

## 一、问题

用户在生成中插话（如「别改 A 文件，改 B」），模型口头答应后继续工具循环，**第 3 轮起插话从上下文消失**，模型凭原始指令又去改 A。

### 根因（`AssistantRegistry.java:843-858`）

```java
if (entry.consumed().get()) continue;   // 注入即消费：只送一轮
next = appendMessage(next, UserMessage.from(entry.text()));
entry.consumed().set(true);
```

两个结构性缺陷：

| # | 缺陷 | 后果 |
|---|---|---|
| 1 | 插话只挂出站请求尾部，**不进 ChatMemory** | 模型只看到一次；记忆压缩/窗口滚动后彻底蒸发 |
| 2 | 插话**不能阻止回合结束** | 最终作答轮到达的插话 → `interjection_undelivered` → 前端补发成新回合，打断当前任务流 |

### deepseek-harness 的对照

- 插话（steer）进 `next-step` 队列，在下一个 step 边界（工具调用之间）插入
- 插话作为真实 `user/message` **写进 session 日志**，后续每一轮都在历史里
- `agent.ts:383-388`：`if (turnEnds && inbox.nextStep.length === 0) break` —— **队列非空不许结束回合**

## 二、方案

### A. 插话写入 ChatMemory（根治「只看一次」）

**改动点 1：`AssistantRegistry.baseTransformers()` 插话注入段（L843-858）**

注入出站请求的同时，把插话写进会话记忆：

```java
var interjections = sessionId == null ? null : pendingInterjections.get(sessionId);
if (interjections != null) {
    AutoCompactingChatMemory memory = sessionId == null ? null : memoryStore.get(sessionId);
    for (InterjectionEntry entry : interjections) {
        if (entry.consumed().get()) {
            continue;
        }
        next = appendMessage(next, UserMessage.from(entry.text()));
        entry.consumed().set(true);
        // 方案 A：同步写入记忆——插话成为真实 user message，后续每轮可见、压缩按正常消息折叠
        if (memory != null) {
            memory.add(UserMessage.from(entry.text()));
        }
    }
}
```

**为什么安全**：
- `AutoCompactingChatMemory.add()` 是框架标准入口，已有 CAS 重试、占位降级、归档等全套保护
- 插话文本已带 `【用户插话】` 前缀（`HiMateService.interjectionText`），模型能区分插话与原始指令
- 写入时机在 transformer（每轮请求构建前），此时上一轮 AiMessage 已 add 完毕，不会出现「user→user 连续两条」的协议违规——**需验证**（见测试用例 T-A4）

**改动点 2：`HiMateService.interject()` 文档注释更新（L1364-1374）**

删掉「也从不写入记忆」这句，改为「插话经 transformer 注入出站请求的同时写入会话记忆，后续每轮可见」。

### C. 未消化插话强制续跑（对齐 deepseek-harness「队列非空不许结束」）

**改动点 3：`HiMateService.finishComplete()`（L2269-2313）**

在 `markClosingQuietly` + `hub.send(done)` 之前加一道闸：

```java
// 方案 C：插话未消化不许收尾——对齐 deepseek-harness「队列非空不许结束回合」。
// 最终作答轮到达的插话此前走 undelivered→前端补发新回合，打断当前任务流；
// 改为后端直接续跑一段把插话消化掉（复用 OUTPUT_TRUNCATED 的 autoResume 链路）
if (autoResumeSegment == null && registry.hasUnconsumedInterjections(sessionId)) {
    keepInterjections.set(true);
    log.info("插话未消化，强制续跑一段: sessionId={} turnId={}", sessionId, turnId);
    scheduleBackendAutoResume(sessionId, turnId, "chat", autoResumeSegment);
    self.run();
    return;
}
```

**改动点 4：`AssistantRegistry` 新增 `hasUnconsumedInterjections(String sessionId)`**

```java
/** 是否存在从未到达模型的用户插话（方案 C 收尾判定用）。 */
public boolean hasUnconsumedInterjections(String sessionId) {
    var q = pendingInterjections.get(sessionId);
    if (q == null) {
        return false;
    }
    for (InterjectionEntry e : q) {
        if (!e.consumed().get() && !e.system()) {
            return true;
        }
    }
    return false;
}
```

**边界与防无限续跑**：
- `autoResumeSegment == null` 守卫：只在首段触发，续跑段再遇到未消化插话不接力（同 OUTPUT_TRUNCATED 口径）
- `scheduleBackendAutoResume` 自带 `BACKEND_RESUME_MAX_SEGMENTS` 上限 + `claimAutoResume` 原子互斥 + 用户叫停作废
- 续跑消息用 `resumeMessageOf(goal)`，插话已在记忆里（方案 A），模型续跑时自然看到

**与 OUTPUT_TRUNCATED 的优先级**：OUTPUT_TRUNCATED 判定在前（L2278-2305），截断优先续跑；截断续跑段再遇插话由方案 C 接管。

## 三、改动清单

| 文件 | 行号 | 改动 |
|---|---|---|
| `service/AssistantRegistry.java` | L843-858 | 插话注入时同步 `memory.add()` |
| `service/AssistantRegistry.java` | 新增 | `hasUnconsumedInterjections()` |
| `service/HiMateService.java` | L2269-2313 | `finishComplete` 加插话续跑闸 |
| `service/HiMateService.java` | L1364-1374 | `interject()` 注释更新 |

## 四、测试用例

### 方案 A

| ID | 用例 | 断言 |
|---|---|---|
| T-A1 | 插话注入后记忆里有一条 UserMessage | `memory.messages()` 含 `【用户插话】` 文本 |
| T-A2 | 同一插话不重复写入 | 两轮 transformer 后记忆里只有一条 |
| T-A3 | 插话进记忆后，下一轮出站请求**不再**追加（consumed 已置位） | 第 2 轮 request.messages() 不含插话文本（已在记忆里由框架带入） |
| T-A4 | **消息序列合法性**：插话写入后记忆末尾不是连续两条 UserMessage | 写入前末尾若是 UserMessage 则跳过写入（或合并）——需实测 langchain4j 行为 |
| T-A5 | 记忆压缩时插话按正常 user message 折叠 | 压缩后摘要含插话要点 |
| T-A6 | 插话写入失败（记忆已过期被清理）不炸回合 | `memory == null` 时静默跳过 |

### 方案 C

| ID | 用例 | 断言 |
|---|---|---|
| T-C1 | 最终作答轮有未消化插话 → 不发 `done`，触发续跑 | `hub` 未收到 done；`scheduleBackendAutoResume` 被调用 |
| T-C2 | 插话全部已消化 → 正常收尾 | `hub` 收到 done；不触发续跑 |
| T-C3 | 续跑段（`autoResumeSegment != null`）再遇未消化插话 → 不接力 | 不触发第二次续跑；走正常 undelivered |
| T-C4 | 用户叫停后不触发续跑 | `stoppedTurns` 命中时续跑作废 |
| T-C5 | 续跑达 `BACKEND_RESUME_MAX_SEGMENTS` 上限停手 | `markResumeBlocker` 被调用 |
| T-C6 | `hasUnconsumedInterjections`：system 引导类不算 | 只有 system 条目时返回 false |
| T-C7 | `hasUnconsumedInterjections`：已 consumed 的不算 | 全部 consumed 时返回 false |
| T-C8 | OUTPUT_TRUNCATED 与插话同时存在 → 截断优先 | 走 OUTPUT_TRUNCATED 分支，不走插话续跑 |

### 回归

| ID | 用例 | 断言 |
|---|---|---|
| T-R1 | 现有 `interjection_undelivered` 链路在「续跑段」仍正常 | 续跑段未消化插话照旧下发 undelivered |
| T-R2 | 叫停时插话摘发逻辑不变 | `stop()` 路径的 `drainUnconsumedInterjections` 行为不变 |
| T-R3 | 媒体回合插话收尾不变 | `drainMediaInterjections` 行为不变 |

## 五、验证方式

```bash
cd backend
mvn test -Dtest='AssistantRegistryTest,HiMateServiceTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target
```

手动验证：
1. 发「帮我改 A 文件」，生成中插话「别改 A，改 B」
2. 观察模型第 2 轮答应后，第 3 轮工具调用是否改 B（此前会改 A）
3. 观察插话到达最终作答轮时，是否自动续跑而非弹「未送达」

## 六、风险与回滚

| 风险 | 缓解 |
|---|---|
| T-A4 消息序列违规（user→user 连续） | 写入前检查末尾消息类型，是 UserMessage 则合并进同一条 |
| 方案 C 续跑烧 token | `autoResumeSegment == null` 只首段触发 + 段数上限 |
| 插话进记忆后被压缩折叠丢失 | 与普通 user message 同等待遇，可接受；`【用户插话】` 前缀提高摘要保留优先级 |

回滚：两个方案各自独立，可单独 revert。

## 七、工作量

- 方案 A：~30 行 + 6 个测试 ≈ 2 小时
- 方案 C：~25 行 + 8 个测试 ≈ 2 小时
- 合计 ≈ 4 小时（含手动验证）
