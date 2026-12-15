# PLAN-AGENTSCOPE-BORROW：吸收 agentscope-harness 五项机制

> 2026-12-15 定稿，同日实施前评审修订。来源：对 D:\code\agentscope-java\agentscope-harness（io.agentscope:agentscope-harness，Apache-2.0，542 个 Java 文件）的图谱调查（10718 节点/81760 边）+ 六个核心文件精读。
> 目标：把 harness 成熟运行时里 himate 缺的五个机制搬过来，每项独立可回滚、不动 himate 主干分层。

## 实施前评审（2026-12-15，对 himate 真实代码核验）

- ✅ **T1+T2+T6 成立照做**：doFold 无前置减量、只兜调用失败不兜产出垃圾，两窟窿均实锤存在
- ❌ **T4 砍掉**：himate 已有 `ToolRepetitionGuard`（config 包，340 行）——同参同结果熔断（2 轮起拦）+ 90s 窗口按签名累计（交错重放不重置）+ 弱熔断硬终止（count>10）+ 拦截指引注入，飞书死循环事故三轮失效修复实战检验。harness RepeatedFailureGuard 的剩余增量（错误类别归并）不值一个新守卫
- ⚠️ **T3 降为触发式**：`SkillRegistry.promptSection()` 已有描述截断（MAX_PROMPT_DESCRIPTION），34 技能清单实测 ≈5-6K < 10K 阈值，当下无痛点。触发条件：清单段 >10K 或技能数 ≥50 才实施
- ⚠️ **T5 降 P2**：`ContextWindowResolver` 端点发现 + `MessageSanitizer.isContextOverflowError` + `markContextOverflow` 强折重试已兜主场景，学习窗口增益仅限「发现失败且未手配 contextWindow」档案，缓做
- 执行序变更：本 plan 只做阶段 1（T1+T2+T6）；随后接 PLAN-LESSON-PIPELINE 全程；T3/T5 触发条件满足时另起
- 勘误：初稿 T4 挂点「HiMateService 工具执行 catch 处」写错——工具执行在 langchain4j ToolExecutor 链内（McpFirstToolProvider.provideTools 统一包装），非 HiMateService 手写 catch；此勘误同步 PLAN-LESSON-PIPELINE

## 调查结论（速览）

harness = AgentScope Java 的增强 agent 运行时：HarnessAgent 门面（3600 行）+ 21 个子包 + 中间件链（21 个 middleware）。核心资产分布：memory/compaction（压缩三件套）、skill/runtime+curator（技能分页目录）、context（窗口学习）、middleware（防重犯守卫）。

himate 已有对位能力（不重复吸收）：增量折叠 + 机械兜底（AutoCompactingChatMemory，已发版实证）、技能目录式启停 + 按需读正文（readSkillResource）、意图遥测 + 检查点归档。

## 值得借鉴的六项（按优先级）

### T1. 折叠前非 LLM 减量层（源：ConversationCompactor.compactStandard 步骤 1a/1b）

harness 做法：摘要前先跑两级零成本减量——① truncateArgs：老 ASSISTANT 消息里超长工具参数值截为 `前20字+省略标记`；② pruneToolResults：从尾向前保护最近 protectTokens 的工具结果，更早的超大结果替换为 head+tail 预览并带 `(...chars pruned)` 计数标记，metadata 置 pruned 防二次重剪。减量后才判摘要触发——多数会话根本到不了 LLM 摘要那步。

himate 现状：doFold 直接入摘要，无前置减量。工具输出大（grep/executeCommand/网页抓取）时摘要输入线性膨胀，正是慢网关摘要超时的主燃料。

落法（AutoCompactingChatMemory）：
1. 新私有方法 `mechanicalShrink(List<ChatMessage> region)`：遍历待折区间，AiMessage 的 ToolExecutionRequest 参数超 600 字截断、ToolExecutionResultMessage 超 2000 字替换为头 800+尾 400+删除计数标记（形如 `⟪已减量 N 字符，原文=检查点 #seq⟫`，与既有折叠标记风格一致）
2. doFold 里 summarize 之前调用；机械兜底路径共用同一减量结果
3. 减量产物只进摘要输入，不改消息本体——落库消息保持原样（与 harness「修剪的是请求投影」同哲学，但 himate 折叠区本来就要归档检查点，正好归档原文）

### T2. 摘要产物验证三闸（源：ConversationCompactor.SummaryCollection.toValidatedSummary）

harness 做法：摘要流聚合后验证：finishReason 是输出截断→拒；混入工具调用→拒；空文本→拒。拒绝≠失败：轻量减量结果照常生效。另有「候选 token 不小于现状则拒绝替换」守卫。

himate 现状：机械兜底接住了「摘要调用失败」，但没接「摘要调用成功却产出垃圾」——超限截断的半截摘要会被当成功落盘，折叠块永久烂尾。

落法（AutoCompactingChatMemory.summarize 出口）：
1. 验证：非空且 > 50 字；不含 tool call 痕迹；开头不是被截断的半句（首尾完整启发式）
2. 不过闸 → 走既有 buildMechanicalFallbackSummary 路径，日志记 `摘要验证失败`——机械兜底从「调用失败兜底」升级为「调用失败+产物不合格」双兜底
3. 现有测试加两个用例：垃圾摘要不落盘、验证失败走机械兜底

### T3. 技能清单分页目录（源：SkillPromptBuilder.render/renderIndex + SkillLoadTool）

harness 做法：系统提示里的技能目录硬上限 12000 字符；超限自动降级为分页索引（每条只留 name/skill-id/description 截 160 字），带 `Catalog entries 0..7 of 34` 计数与翻页指引；`load_skill_through_path(query, offset)` 工具支持按关键词检索+翻页。`<code_execution>` 段只在有技能可 shell 到达时才注入，避免误导。

himate 现状：34 个技能全量 frontmatter 注入 system message，且系统提示里另有项目上下文/模板/用户记忆多路注入互相挤压。技能继续增长清单线性膨胀。

落法（SkillService 或注入组装处）：
1. 注入前算字符数；≤10K 照旧全量，>10K 出分页索引（name+description 截 160）
2. 新工具 `skill_catalog(query, offset)`：清单检索+翻页，返回目录页；既有 readSkillResource 不动（正文读取链路已好）
3. 系统提示技能段加一行使用说明（点技能名 → 先查目录再读正文）

### T4. 同错不重犯守卫（源：RepeatedFailureGuard，725 行）

harness 做法：失败签名 = `toolName|errorKind[|errorScope]`——两个不同文件 not_found 不合并计数，同一文件 not_found 才累积；同签名失败达阈值（固定，不出调参）时向下一次模型请求注入一条**不持久化**的短提醒；另有参数级重复检测（相同 args+相同流式结果）。

himate 现状：无。模型对同一不存在文件反复 read_file 时，长会话折叠后失败教训也被折掉，重蹈覆辙。

落法（HiMateService 工具执行 catch 处）：
1. per-session 内存 Map<签名,计数>；签名=工具名+错误类别（FileNotFound/超时/权限）+关键参数（文件路径）
2. 同签名 ≥3 次 → 下一轮请求注入一行系统侧提示（不落库、不进折叠，类似 interject 的注入形态）：`注意：read_file 对 <路径> 已连续 3 次失败（FileNotFound），换路或放弃前先确认路径`
3. 会话结束清 Map；零持久化成本

### T5. 溢出报错学习真实窗口（源：context/LearnedContextWindows）

harness 做法：模型声明窗口为 0（未知）时，从 provider 上下文溢出报错里正则解析真实窗口（8 组 pattern 覆盖 Anthropic/OpenAI/Gemini/DashScope/generic），取更小值记入 LRU(64)；声明值永远优先。同一模型不再反复撞窗。

himate 现状：ContextRing 口径已知保守偏小；师兄自配网关（magpie/agnes）模型窗口常未知，配错时反复触发压缩。

落法（HiMateService 或 AssistantRegistry）：
1. 捕获上下文超限异常时跑同一套 pattern 解析（照抄 8 组正则，注明来源）
2. 内存 map 记住 model→learnedWindow；压缩阈值计算处 effectiveWindow() = 声明值 || 学习值
3. 不落库、重启即忘（溢出本身低频，够用）

### T6. 摘要输入防伪转义（源：ConversationCompactor.renderMessageForSummary 尾注）

harness 做法：消息文本里行首的 `Human:/AI:/Tool:` 标签统一反斜杠转义，防用户引用文本伪装成消息边界骗摘要器；DocumentBlock 附件引用不进预览预算（防截断丢附件痕迹）。

himate 现状：机械兜底正则收割 + LLM 摘要输入均为平文本拼接，行首标签可伪造。低频但一旦中招折叠块结构被污染。

落法：拼接摘要输入时一条 `replaceAll("(?m)^(用户|助手|工具|折叠摘要):", "\\\\$1:")` 的事，放 T1 的 mechanicalShrink 里顺手做。折叠块 metadata 补 `coveredMessageIds`（进 SQLite messages 表已有的 metadata 列，无 schema 改动）。

## 看过不借鉴（防止将来重翻）

- 中间件链架构（21 个 middleware）：动 himate 主干分层，迁移成本 > 收益
- subagent/team/gateway 三大编排体系：himate 是个人单助手，无多 agent 编排诉求
- sandbox（E2B/本地隔离）+ PathPolicy 路径策略：桌面单机场景，LocalOnlyFilter+ShellGuard+文件白名单已覆盖
- journal/InvocationRecorder 调用日志：himate 检查点+意图遥测已对位
- skill/curator 技能晋升（agent 自建技能→安全扫描→审批门→晋升）：好东西但重，等 himate 技能生态成型再说；安全扫描器（SkillSecurityScanner）思路可单独抄

## 步骤（评审后定版）

### 阶段 1：T1+T2+T6（唯一实施阶段，同一文件 AutoCompactingChatMemory，合箱最省）
1. mechanicalShrink（参数截断+工具结果预览+防伪转义+coveredMessageIds）
2. summarize 出口验证三闸，失败改道机械兜底
3. AutoCompactingChatMemoryTest 新增：减量后摘要输入字符数断言、垃圾摘要不落盘、防伪转义生效、验证失败走兜底
4. 验证：`mvn test -Dtest='AutoCompactingChatMemoryTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
5. 提交：`feat(memory): 折叠前非LLM减量与摘要产物验证三闸`

### 阶段 2（触发式，缓做）：T3 技能分页目录
触发条件：技能清单段实测 >10K 或技能数 ≥50。未触发不实施。

### 阶段 3（P2，缓做）：T5 学习窗口
触发条件：出现「端点发现失败且未手配 contextWindow」的档案反复撞窗实例。未触发不实施。

### 已砍掉：T4
ToolRepetitionGuard 已覆盖（见评审段落）。失败信号采集归 PLAN-LESSON-PIPELINE 阶段 1。

## 验证闭环

- 编码中：定向单测（AutoCompactingChatMemoryTest / SkillServiceTest / HiMateService 对应测试类），~14s 级
- 提交前按需 devtest.sh（改动横跨 memory/skill/service 三个包，阶段收口时跑一次 --all 推导确认）
- 发版前全量照旧

## 风险

1. T1 改折叠输入形状：既有窗口形状断言可能成批变更——逐个改不批量替换（FOLD 教训）
2. T3 分页后模型找技能多一跳：目录页带明确指引 + readSkillResource 链路不变，技能 34 个时全量仍 <10K 无感知，只在未来膨胀后生效
3. T5 正则误学（把 max_tokens 当窗口）：照 harness 的 MIN_PLAUSIBLE_TOKENS=1024 下限 + 只学声明为 0 的模型
4. 并行开发：动手前后 git status，只提交自己 diff
5. 回滚：三阶段各自独立 commit，单 revert 即回

## 来源索引（复查用）

- memory/compaction/ConversationCompactor.java（1171 行，T1/T2/T6 全部细节）
- skill/runtime/SkillPromptBuilder.java（298 行，T3）
- middleware/RepeatedFailureGuard.java（725 行，T4）
- context/LearnedContextWindows.java（211 行，T5）
- 索引图谱：agentscope-harness 模式（10718 节点），复查可直接对文件读原文
