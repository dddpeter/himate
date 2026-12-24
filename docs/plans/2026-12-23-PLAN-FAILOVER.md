# 流式预输出 failover（档案级切换）实现计划

> **面向 AI 代理的工作者：** 逐任务实现本计划，步骤用复选框（`- [ ]`）跟踪进度。规格依据：docs/plans/PLAN-MODEL-ROUTING.md 的 M3 精简版（M1/M2/M4 已搁置）+ PilotDeck 研究（~/ai_files/docs/pilotdeck-decision-model.md）。

**目标：** 流式请求在「未向下游产出任何内容」阶段失败时，自动换下一个可用模型档案重试（每回合最多 2 次），已产出后失败照原样透传。

**架构：** 新增 `FailoverStreamingChatModel` 装饰器，包在 `SelfHealingStreamingChatModel` **外层**（自愈层已在模型内做同模型重试，failover 只接它放弃后的错误）；接线点在 `AssistantRegistry.streamingChatModelOf`，备选档案实时从 `ModelProfileCatalog.list()` 取（assistant 缓存按 profileId 失效，天然跟随档案编辑）。

**技术栈：** Java 21 + LangChain4j 1.18（StreamingChatModel / ChatRequest / StreamingChatResponseHandler 接口形态已从 SelfHealingStreamingChatModel 实码核实）。

**规格：** docs/plans/PLAN-MODEL-ROUTING.md（M3 节）；参照实现 /soft/download/PilotDeck-main/src/router/RouterRuntime.ts（execute 的候选链与分级排除）。

## 全局约束

- 编译一律 `JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn -q compile`（系统默认 JDK 25 与 Lombok 不兼容）
- 单测命令模板：`JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn test -Dtest='XxxTest' -DargLine=-Djava.io.tmpdir=/works/workspace/ai/himate/backend/target`
- commit 前 `bash backend/devtest.sh`（按 diff 推导受影响测试）；commit 零门禁但只提自己 diff，动手前后 `gitStatus` 查并行会话改动
- 中文 conventional commits，标题 ≤40 字，body ≤5 行（根因/影响/为何不选别的修法）
- 新类 ≤300 行（Checkstyle MethodLength 实拦）
- 涉及 `StreamErrorClassifier`/`MessageSanitizer` 语义的改动必须同步既有断言（MessageSanitizerTest.upstreamRequestRejectedIsNotContextOverflow 是红线：upstream_request_rejected 绝不得判为 CONTEXT_WINDOW_EXCEEDED）
- 改 StreamErrorClassifier/AssistantRegistry 用 editFile 单点改（不用 editFileBatch，有「——」破折号拼接错乱前科），改完读回复核落盘
- 不提交 logs/、dist/、.zcode/

## 审查重点（Review Focus）

1. **已产出后切换 → 下游重复渲染**：任何 onPartialResponse/onPartialThinking/onPartialToolCall 已转发后必须不再切换，错误原样透传。钉住：任务 2 测试 `forwardsErrorAfterPartialWithoutSwitch`
2. **切换重派与流取消归属错乱 → cancelStream 杀错流**：每次切换重派前必须 `cancellation.consumeArmed()`（SelfHealing 同款，评审黄档）。钉住：任务 2 测试 `dropsStaleSessionBeforeRedispatch`
3. **AUTH/QUOTA 同 provider 盲切 → 白烧请求**：凭证类失败后，同 providerId 的备选必须跳过（providerId 可能为 null，null 不参与匹配）。钉住：任务 2 测试 `skipsSameProviderOnAuthQuota`
4. **工具调用已缓冲后误判「未产出」→ 切换导致工具重复执行**：缓冲的 CompleteToolCall 不算已产出（下游未见过，可安全丢弃重跑），但完成响应时必须按到达顺序恰好转发一次。钉住：任务 2 测试 `buffersToolCallsAndFailsOverCleanly`
5. **ABORTED/CONTENT_REFUSED/CONTEXT_WINDOW_EXCEEDED 被切换放大**：用户停止、内容拦截、超限各自有专属下游处理链路，failover 不得碰。钉住：任务 2 测试 `passesThroughIneligibleErrors`

## 文件结构

- 创建 `backend/src/main/java/top/dddpeter/himate/llm/FailoverStreamingChatModel.java`：预输出 failover 装饰器（含嵌套 record `FailoverCandidate`）
- 修改 `backend/src/main/java/top/dddpeter/himate/llm/StreamErrorClassifier.java`：新增 `UPSTREAM_REJECTED` 码 + 归类分支（agnes 实证故障目前落 UNKNOWN，日志与 failover 门控都认不出它）
- 修改 `backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java`：`streamingChatModelOf`（:555）接线 + `withFailover` 私有方法
- 创建 `backend/src/test/java/top/dddpeter/himate/llm/FailoverStreamingChatModelTest.java`
- 修改 `backend/src/test/java/top/dddpeter/himate/llm/StreamErrorClassifierTest.java`
- 修改 `README.md`「已知限制」、`ARCHITECTURE.md` 运行时段落各一行（公开行为变更：模型可能静默切换）

---

### 任务 1：StreamErrorClassifier 新增 UPSTREAM_REJECTED

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/llm/StreamErrorClassifier.java`
- 测试：`backend/src/test/java/top/dddpeter/himate/llm/StreamErrorClassifierTest.java`

- [ ] **步骤 1：先确认 Code 无穷举 switch 消费者**

运行：`grep -rn "StreamErrorClassifier.Code" backend/src/main --include=*.java`
预期：只有分类器自身与 LlmCallLogListener.java:164（`.name()` 字符串拼接），无 switch/穷举——新增枚举值安全。

- [ ] **步骤 2：编写失败的测试**

在 `StreamErrorClassifierTest` 追加（错误 JSON 逐字取自 MessageSanitizerTest:234-236 的实证样本）：

```java
@Test
void upstreamRequestRejectedMapsToUpstreamRejected() {
    RuntimeException e = new RuntimeException("{\"error\":{\"code\":\"upstream_request_rejected\","
            + "\"message\":\"Bad Request\",\"trace_id\":\"be6d1331bb61816492824c830f1c0c79\","
            + "\"type\":\"invalid_request_error\"},\"request_id\":\"req_45870c22-ec02\"}");
    assertEquals(StreamErrorClassifier.Code.UPSTREAM_REJECTED, StreamErrorClassifier.classify(e));
}
```

- [ ] **步骤 3：运行测试验证失败**

运行：任务 1 的单测命令模板，`-Dtest='StreamErrorClassifierTest'`
预期：FAIL（`UPSTREAM_REJECTED` 不存在，编译错误即失败证据）。

- [ ] **步骤 4：实现**

两处改动：
1. 枚举加值（放在 `SERVER` 之后）：`UPSTREAM_REJECTED`，javadoc 一行「上游网关自身拒绝（agnes 400 + trace_id 形态），provider 侧故障，非请求问题」。
2. `classifyOne` 里在 `isContextOverflow` 判定之后、401 判定之前插入：`if (m.contains("upstream_request_rejected")) { return Code.UPSTREAM_REJECTED; }`（前置到 401 之前是刻意的：这类消息含 "bad request"，若 `isMessageParamError` 放宽会抢跑）。

- [ ] **步骤 5：运行测试验证通过**

运行：同步骤 3，预期 PASS；再跑 `-Dtest='StreamErrorClassifierTest,MessageSanitizerTest'` 确认红线断言不破。

- [ ] **步骤 6：Commit**

```
feat(llm): 错误分类器新增 upstream_rejected 码
```

### 任务 2：FailoverStreamingChatModel 装饰器

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/llm/FailoverStreamingChatModel.java`
- 测试：`backend/src/test/java/top/dddpeter/himate/llm/FailoverStreamingChatModelTest.java`

- [ ] **步骤 1：编写失败的测试**

fake 模式参照 `SelfHealingStreamingChatModelTest` 既有写法（stub StreamingChatModel + 可编程 handler）。测试清单（每个一个 @Test，断言写在名后）：

1. `failsOverBeforeAnyOutputAndSucceeds` — primary 预输出 onError(SERVER 形态异常) → 自动派给候选 1 → 下游恰收到一次 onPartialResponse+onCompleteResponse，不收到 onError
2. `forwardsErrorAfterPartialWithoutSwitch` — primary 先 onPartialResponse 再 onError → 下游只收 onError，候选模型零调用
3. `skipsSameProviderOnAuthQuota` — primary(providerId="p1") AUTH 错误，候选 [c1(p1), c2(p9)] → 切到 c2 而非 c1
4. `exhaustsSwitchesThenForwardsLastError` — primary + 2 候选全预输出错误 → 下游收到**最后一次**错误，切换共 2 次
5. `buffersToolCallsAndFailsOverCleanly` — primary onCompleteToolCall 后 onError(SERVER) → 切换成功，下游按顺序收到候选的工具调用+响应各一次（primary 的缓冲调用被丢弃）
6. `passesThroughIneligibleErrors` — ABORTED（UserStoppedException）与 CONTENT_REFUSED 各来一次 → 零切换直接透传
7. `dropsStaleSessionBeforeRedispatch` — 真实 `LlmStreamCancellation` 实例 armCurrent("s1")，primary 预输出错误触发切换 → 切换派发前 `consumeArmed()` 已消费（此后 consumeArmed 返回 null）

- [ ] **步骤 2：运行测试验证失败**

运行：`-Dtest='FailoverStreamingChatModelTest'`（带 tmpdir 参数）
预期：FAIL（类不存在，编译错误）。

- [ ] **步骤 3：实现装饰器**

公开签名（测试与任务 3 共同钉死）：

```java
public class FailoverStreamingChatModel implements StreamingChatModel {
    public record FailoverCandidate(String profileId, String providerId, String label, StreamingChatModel model) {}
    public FailoverStreamingChatModel(StreamingChatModel primary, String primaryProviderId,
                                      List<FailoverCandidate> candidates, LlmStreamCancellation cancellation)
}
```

实现要点（算法已定，函数体自写）：
- 常量 `MAX_SWITCHES = 2`；eligible 集合 `Set.of(SERVER, TRANSPORT, RATE_LIMIT, AUTH, QUOTA, INVALID_REQUEST, UPSTREAM_REJECTED)`
- `chat(request, handler)`：委托 primary + 包 `FailoverHandler`（转发/已决 CAS/缓冲语义全部镜像 SelfHealingStreamingChatModel.HealingHandler 的既有模式，包括「重试在 onError 回调线程同步发起」的线程模型注释）
- onError 决策序：CAS settled 失败→透传；`forwarded`→透传；code∉eligible→透传；AUTH/QUOTA→把当前活跃模型的 providerId 记入 failedProviders；选下一个候选（按 profileId 排除已试过的、providerId 与 failedProviders 非空相等则跳过）且还有额度→`consumeArmed()` + 清缓冲 + settled 复位 + 换 active 派发同一 request；否则透传原始错误
- onCompleteToolCall 只缓冲不转发；onCompleteResponse 时按序 flush 缓冲再转发响应（镜像 SelfHealing，保证 LENGTH 判废场景——内层只发 stripped 响应不发工具回调——外层缓冲自然为空）
- 透传方法 doChat/defaultRequestParameters/listeners/provider/supportedCapabilities 固定委托 primary

- [ ] **步骤 4：运行测试验证通过**

运行：`-Dtest='FailoverStreamingChatModelTest'` 预期 7 例全 PASS；再 `-Dtest='SelfHealingStreamingChatModelTest'` 确认内层行为未受影响。

- [ ] **步骤 5：Commit**

```
feat(llm): 新增流式预输出 failover 装饰器
```

### 任务 3：AssistantRegistry 接线 + 文档

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java:555-566`
- 修改：`README.md`、`ARCHITECTURE.md`

- [ ] **步骤 1：接线**

`streamingChatModelOf(profileId, profile)` 的 `m != null` 分支改为 `return withFailover(effective, m);`，并新增私有方法（签名钉死，常量 `FAILOVER_MAX_CANDIDATES = 2`）：

```java
private StreamingChatModel withFailover(ModelProfile primary, StreamingChatModel primaryModel)
```

实现口径：`catalog.list()` 过滤 `enabledOrDefault()` 且 id≠primary 且 `modelFactory.streamingCapable(p)`，limit 2；逐个 `modelFactory.streamingChatModelOf(p)` 构造 `FailoverCandidate(id, providerId, name+"/"+model, model)`，model 为 null（编辑竞态关了流式）则丢弃该候选；候选为空返回原模型不包；否则 `new FailoverStreamingChatModel(primaryModel, primary.getProviderId(), candidates, llmCancellation)`。类顶部 javadoc 补一行 failover 语义。

- [ ] **步骤 2：编译验证**

运行：`JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn -q compile`
预期：BUILD SUCCESS（Checkstyle 同跑，300 行上限注意）。

- [ ] **步骤 3：受影响测试**

运行：`bash backend/devtest.sh`，预期全绿；并行会话的失败先 `gitStatus` 分归属。

- [ ] **步骤 4：文档一行**

README「已知限制」与 ARCHITECTURE 运行时段落各加一句：流式请求在产出任何内容前失败时，自动按启用档案顺序切换重试（每回合至多 2 次），切换记录在日志「切换备选档案」关键字下。

- [ ] **步骤 5：Commit**

```
feat(service): 流式助手接入档案级 failover
```

- [ ] **步骤 6（可选，实机冒烟）**

隔离实例（`--server.port=18099 --himate.db.path=独立路径`）建一个坏 key 档案设为默认 + 一个正常档案，发消息观察日志出现「切换备选档案」且回复正常。此步依赖人工操作环境，无法自动化——不做则如实标注「未实机验证」。

---

## 自检记录

- 规格覆盖：M3 全部四条语义（预输出门控/候选链/额度上限/凭证级排除）→ 任务 2+3；M4 两项明确不在本计划（已搁置）
- 依赖 API 真实性：StreamingChatModel/Handler 全部方法名、`ChatRequest.toBuilder()`、`CompleteToolCall`、`consumeArmed()` 均取自本仓已编译实码（SelfHealingStreamingChatModel / LlmStreamCancellation / ModelFactory），非记忆
- 类型一致：FailoverCandidate 字段与任务 3 构造处一一对应；UPSTREAM_REJECTED 在任务 2 eligible 集合中引用任务 1 的枚举名
- 比例：计划 ≈ 规格 M3 节的 3 倍，全部为签名/测试断言/验证命令，无函数体照抄
