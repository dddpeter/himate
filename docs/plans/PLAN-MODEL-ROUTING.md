# PLAN-MODEL-ROUTING — 模型路由决策层规划

> 2026-12-23 · 基于 PilotDeck 决策模型研究（~/ai_files/docs/pilotdeck-decision-model.md）
> 状态：**已评估，主方案（tier 分档 + judge 裁决）搁置**——按量计费但单用户场景收益不抵 2-3 天成本 + 每轮 5s judge 延迟税；仅 failover 精简版推进，见 docs/plans/2026-12-23-PLAN-FAILOVER.md

## 1. 背景与缺口

PilotDeck 用「决策系统」自动选模型：LLM-as-Judge 按任务难度分档、粘性会话、缓存感知切换、执行期 failover，决策全程留痕。HiMate 目前模型档案由用户手选、选完定死，对照缺口：

| 缺口 | PilotDeck 做法 | HiMate 现状 |
|---|---|---|
| 难度分档路由 | judge 小模型输出 tier，按档选模 | 简单问题也跑旗舰档案 |
| 执行期 failover | provider/模型分级排除，预输出 ≤5 备选 | 失败基本即报错（仅误判防护） |
| 缓存感知换模 | 换模前算 cache 损失，省不够不换 | 无此权衡 |
| 决策可解释 | resolvedFrom 五态 + mutations 审计 | 无「为什么用这个模型」留痕 |
| 截断续跑换模 | continuationTarget 允许跨模型接续 | OUTPUT_TRUNCATED 沿用原档案 |

## 2. 目标与非目标

**目标**：把「选哪个模型」从用户手选升级为「用户定档 + 裁决自动选模」，决策过程可观测、失败可回退。改动集中在模型档案与回合发起两处，不引新框架。

**非目标**（明确不做）：
- 不做多 agent 编排、不做 PilotDeck 全量对齐
- 不动现有手动选择链路——手动锁定永远优先（对齐 explicit 语义）
- 缓存感知切换列 M4 可选，不阻塞主线
- 不做会话间模型健康度共享（按会话独立观察）

## 3. 方案设计

### 3.1 数据模型（M1）

`ModelProfile`（model/ModelProfile.java，存 model_providers 表）加一个字段：

```java
/** 路由档位：light（轻量/便宜）/ standard（常规）/ flagship（旗舰/强推理）。
 *  null=未标注，不参与路由决策（仅手动可选）。 */
private String tier;
```

- 不引档位表：三档枚举字符串 + 前端下拉即可，与 PilotDeck 的可配置 tiers 相比砍掉灵活性换简单性
- `ModelProfileCatalog` 读写透传；存量档案 tier=null 行为不变（灰度天然成立）
- 设置 → 模型档案编辑卡加档位下拉 + 「智能路由」区块（judge 档案选择、超时、开关），配置沿用 app_config 现有通道

### 3.2 裁决分类器（M2，核心）

新增 `service/ModelRouteJudge.java`，复用意图分类器的既有模式（LLM 语义判定 + 规则兜底）：

- **输入**：最新一条真实用户消息 + 上一轮档位（previousTier）
- **judge 模型**：设置里指定一个便宜档案（或复用「图片识别模型」式的从档案选择）；调用非流式、maxOutputTokens=256
- **输出协议**：`<tier>light|standard|flagship</tier>`
- **解析三级降级**（照抄 PilotDeck parseTier）：标签正则 → 全文精确 → 词边界正则（长档名优先）
- **短续跑白名单**：≤30 字的「继续/ok/好的/yes/冲」等直接继承 previousTier，不进裁判（PilotDeck isShortContinuation 同款——小裁判会把确认消息误判成 light）
- **提示词带 CRITICAL RULE**：previousTier 存在时，延续类消息必须返回上轮档位
- **健壮性**：默认 5s 超时（超时即放弃裁决）、最多重试 1 次（PilotDeck 3 次在对话场景太拖）、解析失败/超时/异常一律回退会话默认档案并记 telemetry
- **触发条件**：智能路由开关开启 且 本会话未手动锁定模型 且 消息非白名单短续跑

### 3.3 决策点接入（M2）

回合发起处（HiMateService 解析模型档案的位置）改为决策链，命中即停：

1. 手动锁定 → 用锁定档案（resolvedFrom=explicit）
2. 智能路由关闭 / 档位未标注 → 会话默认档案（resolvedFrom=default）
3. 短续跑白名单 → 上轮档案（resolvedFrom=sticky）
4. 会话有历史且上轮成功 → 上轮档案（resolvedFrom=sticky；保 cache 命中，避免每轮重判）
5. 裁决通过 → tier 对应档案（resolvedFrom=judge；judge 失败回退第 2 步）

**决策留痕**：新增 `ModelRouteDecision` 记录 `{resolvedFrom, tier, profileId, judgeFailure?}`——进现有 trace/决策链日志 + IntentTelemetry 同款遥测（裁决分布/兜底率/耗时）。前端 usage 事件徽章可后挂显示档位来源。

### 3.4 执行期降级链（M3）

基于现有 `StreamErrorClassifier`（错误已分类）+ `SelfHealingStreamingChatModel`（自愈骨架）扩展：

- 流式开始前报错且错误可重试（非 upstream_request_rejected 等误判类）→ 按候选链换档案重试一次：judge 档 → 同档其他启用档案 → 会话默认档案
- 候选链按「同 tier 优先、低一档兜底」构造；换档即记 `ModelRouteDecision(resolvedFrom=failover)`
- 每回合最多降级 2 次（PilotDeck ≤5 备选在单用户场景过重），超限原样报错
- provider 凭证类永久错误直接跳过该 provider 全部档案（对齐 PilotDeck provider 级排除）

### 3.5 可选项（M4，不阻塞）

- **缓存感知**：换档前比对 usage 上报的 cache 命中与价差，省不够不换——需先确认各网关 usage 是否上报 cached tokens，缺数据则放弃
- **截断续跑换模**：OUTPUT_TRUNCATED 自动续跑时允许换更低档模型接续（收益存疑，长输出质量风险，默认关）

## 4. 分阶段验收

| 阶段 | 内容 | 验收 |
|---|---|---|
| M1 | tier 字段 + 设置 UI | mvn -q compile；档案保存/回读含 tier；tier=null 存量行为不变 |
| M2 | 裁决器 + 决策链 + 遥测 | 定向单测（解析三级降级、白名单、超时回退）；实机两轮对话观察 trace 决策留痕 |
| M3 | 降级链 | StreamErrorClassifier 相关单测；模拟坏 key 触发降级并留痕 |
| M4 | 缓存感知（可选） | 数据可得才做，否则在本文档记录放弃原因 |

## 5. 风险与对策

- **裁判增加首 token 延迟**：5s 超时硬顶 + 粘性命中免判（会话第 2 轮起大多不进裁判）
- **裁决错误选档**：用户手动锁定永远覆盖；档位判错最坏是多花/少花 token，不损正确性
- **SQLITE_BUSY 并发写**：决策只读档案表，遥测走内存（IntentTelemetry 先例），无新增写热点
- **JDK21/Checkstyle**：新增类沿用现有分层与命名，MethodLength 300 行上限提前留意

## 6. 参照

- PilotDeck 研究报告：`~/ai_files/docs/pilotdeck-decision-model.md`
- 决策流程图：`~/ai_files/docs/pilotdeck-decision-flow.html`
- PilotDeck 源码：`/soft/download/PilotDeck-main/src/router/`（classifyAndRoute.ts / RouterRuntime.ts / decision.ts）
