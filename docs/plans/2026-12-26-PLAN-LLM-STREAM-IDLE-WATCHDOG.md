# PLAN · LLM 流式读空闲看门狗（LLM-STREAM-IDLE-WATCHDOG）

- 日期：2026-12-26
- 状态：待评审
- 范围：后端 `llm` 包（StopCapableHttpClient / LlmStreamCancellation / Builder）+ 定向单测

## 1. 问题

上游模型（`group/strong-code-cheap`）流式响应**中途静默挂死**：响应头已到、吐了一部分 token 后
停止发送，连接保持打开、不报错、不关闭。

日志证据（sessionId=1798241011323-ccnw6o）：

```
08:41:21  chatStream 新回合开始
08:41:51  最后一次 token 事件（之后 LLM 再无输出）
08:56:51  运行态租约到期（无进展超 300000ms，强制收割）→ 掐断 LLM 流
08:56:51  LLM_CALL 耗时=429663ms error=ABORTED
```

用户侧表现：会话卡 15 分钟（5 分钟租约 + 用户等待），最后被当成「用户停止」收口，
已生成内容丢失、无自动续跑。

## 2. 根因（字节码实证，langchain4j-http-client-jdk 1.18.0）

`JdkHttpClient.toJdkRequest` 把 `readTimeout` 设到 **`HttpRequest.Builder.timeout()`**——
这是 JDK HttpClient 的**整请求超时**，对 `sendAsync + BodyHandlers.ofInputStream()` 的流式响应
**只在响应头到达前生效**。头到了、body 开始流之后，这个超时不再管读取。

`ModelFactory` 配的 `.timeout(120s)` 因此只保护「首字节前」与同步调用，**流式读取无任何超时**。

`SelfHealingStreamingChatModel` 的瞬态重试只对「报错」生效，对「静默挂死」无能为力。
唯一兜底是 `HiMateService` 的 5 分钟租约收割，且收割走的是 `INTERRUPTED`（用户停止语义），
不触发自动续跑。

## 3. 方案：在 HttpClient 装饰层加读空闲看门狗

### 3.1 为什么放这一层

- `StopCapableHttpClient.SessionTrackingListener` 已经是「每个 SSE 事件的必经之路」，
  且已持有 `InFlight`（含 `parsingHandle` 取消句柄）——续租与掐断的原料都在。
- 不动 langchain4j、不动模型层、不动 HiMateService 收口逻辑。
- HQAI 协议（`HqaiHttpClient`）同样经 `StopCapableHttpClient` 包装，一处覆盖两条协议。

### 3.2 行为

1. **续租**：`onEvent` 每收到一个事件刷新 `lastEventAt`。
2. **看门狗**：`SessionTrackingListener` 登记时向 `LlmStreamCancellation` 持有的单线程
   `ScheduledExecutorService`（守护线程，随 Spring 单例生命周期）登记固定周期检查任务，
   发现 `now - lastEventAt > idleTimeoutMs` 且流未收口 → 判定挂死。
3. **掐断**：置 `idleTimedOut` 标记 + `flight.cancelHandle()` 关闭响应流。
   **句柄未捕获时**（首事件前挂死）标记先行，首事件到达时补刀——复用现有「叫停落在首事件前」的模式。
4. **翻译优先级**：终态回调里 `isCancelledByUser` 优先于 `isIdleTimedOut`——用户先点停止、
   看门狗后触发时，以用户停止为准（用户意图优先于故障判定）。
5. **收口**：挂死终态翻译为 **`StreamIdleTimeoutException`**（新类型，`RuntimeException` 子类）。
   `MessageSanitizer.isTransientError` 按类名后缀识别 → `HiMateService.onError` 走已有
   `UPSTREAM_TRANSIENT` 分流：有产出则自动续跑（进度已落记忆，上限 3 段），
   零产出则 `UPSTREAM_UNREACHABLE` 硬错误提示手动重试。
6. **清理**：终态回调（onClose/onError）取消看门狗任务；`deregister` 时一并清。

### 3.3 阈值

- 默认 **90s**：思考模型长思考时可能数十秒无输出，不能太短；正常 token 间隔在毫秒级。
- 可配：`himate.llm.stream-idle-timeout-ms`（≤0 关闭看门狗）。
- 与租约 TTL（300s）的关系：看门狗先于租约触发，租约退化为「看门狗也挂了」的兜底。

### 3.4 不做的事

- **不改 `JdkHttpClient`**：langchain4j 的 `readTimeout` 语义是整请求超时，改它会影响同步调用。
- **不在 `SelfHealingStreamingChatModel` 层做**：那一层看不到事件流，只有 token 回调，
  思考模型的 `onPartialThinking` 与 `onPartialResponse` 都算有产出，判定口径会乱。
- **不把挂死翻译成 `UserStoppedException`**：会走 INTERRUPTED 收口，丢掉自动续跑。

## 4. 改动范围

| 文件 | 改动 |
|---|---|
| `llm/StreamIdleTimeoutException.java` | 新增 |
| `llm/LlmStreamCancellation.java` | `InFlight` 加 `lastEventAt` / `touch()` / `isIdle(ms)` / `markIdleTimedOut()` |
| `llm/StopCapableHttpClient.java` | `SessionTrackingListener` 加看门狗登记/续租/取消；终态翻译 |
| `llm/StopCapableHttpClientBuilder.java` | 透传 idleTimeout 配置 |
| `config/ModelFactory.java` | 注入配置值到 Builder |
| `llm/MessageSanitizer.java` | `isTransientError` 识别 `StreamIdleTimeoutException` |
| 测试 | `StopCapableHttpClientIdleTest`（新）、`MessageSanitizerTest`（补） |

## 5. 验证

1. `mvn -q compile`（Checkstyle）。
2. 定向单测：
   - 假时钟/短超时下，流在 N ms 无事件后被掐断，终态为 `StreamIdleTimeoutException`；
   - 持续有事件的流不被误杀；
   - 终态后看门狗任务取消（无泄漏）；
   - `isTransientError` 对新类型返回 true。
3. 实机：用 `group/strong-code-cheap` 复现挂死场景（或用 mock 服务器模拟中途停发），
   确认 90s 后自动续跑而非 5 分钟租约收割。

## 6. 风险与取舍

- **误杀长思考**：思考模型可能 60-90s 无输出。阈值可配，默认 90s 偏保守；
  若实测误杀，调大或改为「思考事件也算续租」（`onPartialThinking` 已走 `onEvent`，天然算）。
- **看门狗线程池**：每流一个定时任务，流收口即取消；用单线程 `ScheduledExecutorService`
  （守护线程）足够——检查是纯内存比较，无 IO。
- **与租约收割的竞态**：两者都可能掐断同一流，`InFlight.cancelHandle()` 与
  `StreamFinale.release()` 都是幂等 CAS，先到先得，后到空转。
- **HQAI 协议**：`HqaiHttpClient` 自己有 `readTimeout`（整请求），看门狗叠加无害。
