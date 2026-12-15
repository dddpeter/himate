# PLAN-LESSON-PIPELINE：教训记忆流水线（捕获 → 蒸馏 → 确认 → 分级落盘）

> 2026-12-15 定稿。动机：MEMORY.md 手工维护反模式实锤（模型既当记录员又当管理员、判重靠自觉、注入全量白烧 token、教训/偏好/环境混锅）+ 本日会话两次现场翻车（重复追加、多余 rewrite）。
> 目标：教训记忆从「模型的美德」变成「harness 的功能」——模型无权直接写记忆文件，捕获零 LLM，蒸馏按需，落盘经用户确认，项目教训骑现成的项目上下文注入。

## 设计总纲

```
工具报错/用户纠正/测试红绿 ──(零LLM钩子)──> observations 表(SQLite)
        会话收尾且有强信号 ──(一次短LLM调用)──> lessons_pending 候选
              用户确认卡点头 ──(服务端写文件)──> 项目: docs/lessons/*.md + AGENTS.md 指针行
                                               > 全局: MEMORY.md 追加
项目教训落盘后 ──(现有 ProjectContext 注入,零新代码)──> 所有 agent 会话自动可见
```

四条铁律：
1. **捕获零 LLM 默认开**，蒸馏/注入是 opt-in 分级（agentmemory 同款哲学：capture 与 compress 解耦）
2. **模型无直接写权**：蒸馏产出只是候选，写盘动作由服务端在用户确认后执行，不经模型工具调用
3. **教训默认落项目文件夹**（git 管理、ProjectContext 注入白吃）；MEMORY.md 只收真正跨项目的事实
4. **注入薄、按需读厚**：AGENTS.md 红线段只留指针行，正文进 docs/lessons/ 按月归档，模型 read_file 按需读（技能目录同款哲学）

## 挂点核实（2026-12-15 grep 实证）

| 挂点 | 真实类/表 | 状态 |
|---|---|---|
| 回合生命周期 | `AgentTurnStore`（agent_turns 表，RUNNING/COMPLETED/FAILED/INTERRUPTED 终态流） | 已有 |
| 收尾钩子 | `StreamFinale.release(status, error)`——COMPLETED 时触发蒸馏 | 已有 |
| 旁路写库容错哲学 | `LlmUsageStatsStore`（写失败只 warn 不影响对话） | 已有，照抄 |
| 短 LLM 调用形态 | `PromptSuggestionService`（chatModelOf(profile,"none") 单次短调用+防御式解析+失败静默） | 已有，照抄 |
| 确认卡交互形态 | `ShellConfirmService` + agent_turns.approvals_json + SSE 推送浮卡 | 已有，借鉴形态不复制门禁 |
| system 注入位 | `AssistantRegistry.baseTransformers()`（TodoTools.promptSection 先例） | 已有 |
| 项目上下文注入 | ProjectContext（AGENTS.md ≤8K/文件、≤20K 总量、改动热更新） | 已有，白吃 |
| 原子替换写文件 | 技能上传安装（先拷贝再原子替换，失败不丢旧版） | 已有，照抄 |
| **工具执行统一挂点** | `McpFirstToolProvider.provideTools` 的 ToolExecutor 装饰链（ToolRepetitionGuard/ToolCallStatsExecutor/McpToolGuard 同层）——所有工具调用必经 | 已有，评审勘误：初稿写「HiMateService catch 处」是错的 |

缺的只有三件：observations 表+钩子、蒸馏服务、确认卡+落盘服务。

## 步骤

### 阶段 1：捕获层（零 LLM，约 3 小时）
1. `DbConfig` 加表 `observations`（id, session_id, turn_id, kind, payload_json, created_at；kind ∈ TOOL_ERROR / USER_CORRECTION / TEST_SIGNAL）。旁路容错照 LlmUsageStatsStore。30 天清理挂现有对账/清理机制
2. `LessonObservationRecorder`（新类，包 ToolExecutor 装饰器）三个挂点：
   - **TOOL_ERROR**：`McpFirstToolProvider.provideTools` 装饰链新包一层（与 ToolRepetitionGuard 同层，在其外侧包错误观察、内侧照旧）——工具名+错误类别（FileNotFound/超时/权限）+关键参数（路径）；同签名后续成功 → 补一条 RESOLVED 观察并配对（「错误→修复」对才是教训原材料）
   - **USER_CORRECTION**：用户消息入队处正则启发（不对/应该是/错了/别这*写/重新）——零 LLM 只记不判，payload 存用户消息 id + 前一条 assistant 消息 id（蒸馏时取上下文）
   - **TEST_SIGNAL**：工具结果文本匹配 `BUILD FAILURE` / `Tests run:.*Failures: [1-9]`（模型跑 mvn/npm 的回执）——红绿序列是教训最强信号
3. 测试：三挂点各一条 + 配对逻辑 + 写失败不影响对话
4. 提交：`feat(lesson): 教训观察捕获层——工具错误对、用户纠正、测试信号零LLM落库`

### 阶段 2：蒸馏层（按需 LLM，约 2 小时）
1. `LessonDistillService`：StreamFinale COMPLETED 且本会话 observations ≥3 → 仿 PromptSuggestionService 单次短调用（关思考）；prompt 给观察摘要+前后文，产出 0-3 条候选 `{scope: project|global, title, body, confidence, sourceTurnIds}`，防御式解析+数量钳制
2. 强信号分级：USER_CORRECTION+TEST_SIGNAL 优先蒸馏；纯 TOOL_ERROR 无配对的不蒸（可能只是网络抖动）
3. 候选入 `lessons_pending` 表；蒸馏失败静默（主对话零感知，同推荐词哲学）
4. 测试：触发条件、候选解析、失败静默、空候选
5. 提交：`feat(lesson): 会话收尾教训蒸馏——强信号触发短调用产出候选`

### 阶段 3：确认卡与落盘（约 4 小时，前后端）
1. 确认卡：借鉴危险命令浮卡交互形态但**非门禁**——SSE 推送「N 条教训候选待确认」，会话末尾弹轻量卡列表，不阻塞对话、不 60s 丢弃（挂 pending，设置页「教训」区可集中处置：采纳/改写/丢弃）
2. 用户采纳 → 服务端写文件（**不经模型工具**）：
   - scope=project：正文 append 到会话归属项目的 `docs/lessons/YYYY-MM.md`（无则创建，含来源锚 session/turn id）；同项目 AGENTS.md「红线与坑」段若尚无指针行则补一行「教训归档见 docs/lessons/，动手前 read_file 按需读」——只加一次，幂等
   - 写入限定在项目工作目录白名单内（复用文件工具的目录约束逻辑）；先拷贝再原子替换
   - scope=global：append MEMORY.md（带来源锚），只在用户明确点「存为全局」时——默认勾 project
3. 前端：确认卡组件 + 设置页教训区 + store 状态（照 sessionSkills 的 per-session 形态）
4. 测试：落盘幂等、目录越界拒绝、原子替换失败不丢旧版、MEMORY.md 只追加
5. 提交：`feat(lesson): 教训候选确认卡与分级落盘——项目docs/lessons+全局MEMORY.md`

### 阶段 4：注入复用（近零代码，约 0.5 小时）
1. 项目教训：ProjectContext 已自动读 AGENTS.md（指针行+热更新白吃）；docs/lessons 正文靠模型按需 read_file——零新代码，只在 AGENTS.md 指针行里写清动作指引
2. 全局教训：USER.md/MEMORY.md 注入链路已有
3. 端到端验证：一次真实「工具报错→修正→收尾→蒸馏→确认→落盘→新会话可见」全链路手测
4. 提交：`feat(lesson): 教训流水线端到端打通`

## 与 PLAN-AGENTSCOPE-BORROW 的关系

PLAN-AGENTSCOPE-BORROW 的 T4（同错不重犯守卫）已被评审砸掉——himate 已有 `ToolRepetitionGuard` 覆盖会话内重放拦截。本 plan 的 observations 表从「T4 与教训共用」改为**教训流水线独享**：只服务跨会话沉淀（蒸馏→确认→落盘），与会话内熔断互不干扰（ToolRepetitionGuard 在装饰链上继续独立工作）。

## 验证闭环

- 编码中：定向单测（LessonObservationRecorderTest / LessonDistillServiceTest / 落盘服务测试），~14s 级
- 阶段 3 收口跑一次 devtest.sh（横跨 db/service/controller/前端）
- 端到端：真会话走一遍全链路（捕获→蒸馏→确认→落盘→新会话注入可见），这是本 plan 的最终验收
- 发版前全量照旧

## 风险

1. 用户纠正误判（正则命中「不对」实为确认语气）→ 只是候选，确认卡人工过滤，误报成本≈0（蒸馏少触发一次而已）
2. 蒸馏烧 token → 强信号才触发、收尾才一次、关思考短调用、失败静默；无强信号整会话零调用
3. 写 AGENTS.md 破坏既有内容 → 只追加指针行一次（幂等）、正文全进 docs/lessons/、先拷贝原子替换、git 可回滚
4. observations 膨胀 → 30 天清理 + 蒸馏消费后可清；量级估算：重度会话 ~50 条/天，SQLite 毫无压力
5. 教训落盘后 AGENTS.md 超 8K 截断 → 指针行设计正是为此：红线段永不膨胀，正文按需读
6. 并行开发：动手前后 git status，只提交自己 diff
7. 回滚：三阶段独立 commit；停用只关蒸馏（捕获无害留着）

## 不做（防将来重翻）

- 不做向量检索/语义召回：教训量级 10-100 条/项目，指针+按需读足够；量真上来再议
- 不做 observations 全量 LLM 压缩（agentmemory 的 AUTO_COMPRESS 路线）：强信号触发式蒸馏已覆盖价值，省 token
- 不给模型直接写教训的工具：生产端权限收在用户确认后由服务端执行
- 不做跨项目教训共享网络：global 教训走 MEMORY.md 已够
