# CoMate 生产级改造方案（PLAN-PRODUCTION）

> 依据：《Hello-Agents》全部 17 个文件（3 个子代理完整研读提炼）+ 代码差距分析。
> 判据：第十六章毕业设计验收标准 + 第十二章评估体系。
> 原则：**每项独立可编译、可验证**；JDK21 编译（JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64）。

## 背景与差距

现有基础：意图路由（规则+LLM 兜底）、SSE 流式、双记忆（窗口+OpenViking）、媒体 Provider 注册表、工具失败不抛异常。

核心差距（对照文档）：
1. 无结构化可观测（意图分布、耗时、token、工具成败均无统计）
2. LLM 研究链路无硬性搜索预算（仅提示词软约束）
3. 搜索 Observation 未治理（无去重/截断/缓存）
4. LLM JSON 输出解析脆弱（意图分类仅一层 try-parse）
5. 会话无并发互斥（连发消息并发写记忆文件）
6. 提示词不分区、温度未按链路配置、LLM 兜底分类延迟不可见
7. SSE 错误无类型化错误码；客户端无防重入
8. 数值/长度输出无 clamp；FILE_QA 每请求重建 assistant
9. 无评测集、无健康自检（MCP/搜索/记忆连通性）、README 不达标

## 改造项（P0 = 生产门禁，P1 = 质量增强）

### P0-1 统一 LLM 输出解析器（已完成，接线）
- 文件：`service/LlmOutputParser.java`（已建）
- 动作：DigitalEmployeeService.classifyByLlm 与 LocalPptProvider.parseOutline 换用统一解析
- 验收：意图分类对"围栏包裹/夹带闲聊/尾逗号"三种脏输出均能解析

### P0-2 意图分类遥测 + LLM 兜底降级计数（已完成，接线）
- 文件：`service/IntentTelemetry.java`（已建）
- 动作：classifyIntent 全路径埋点；新增 `/api/v1/comate/metrics` 端点暴露快照
- 验收：curl metrics 返回 intentCounts/llmAvgLatencyMs 等字段

### P0-3 研究链路搜索硬预算
- 文件：`tools/SearchBudgetGuard.java`（已建，改为 ToolProvider 包装实现）
- 动作：研究 assistant 的工具注入包预算守卫（默认 8 次/会话，application.yml 可配）；会话删除时清理
- 验收：预算超限后 LLM 收到降级提示并收敛输出，不死循环

### P0-4 搜索结果治理
- 文件：`search/SearchResultsSanitizer.java`（已建）
- 动作：SearXNGSearchEngine.search 输出经 sanitizer（URL 去重+snippet 截断+查询缓存 5min）
- 验收：重复 URL 被去除；超长 snippet 截断到 1200 字符

### P0-5 会话级并发互斥
- 动作：chat/chatStream 按 sessionId 加锁（tryLock，冲突返回 409 语义的错误事件）；finally 释放
- 验收：同会话并发第二请求立即收到"处理中"错误而非排队

### P0-6 SSE 类型化错误码 + 客户端防重入
- 文件：`model/SseEvent.java`
- 动作：error 事件增加 code 字段（INTENT_FAIL/SEARCH_BUDGET/SESSION_BUSY/UPSTREAM_FAIL/INTERNAL）；前端 useSSE 忽略流未关闭时的重复提交
- 验收：错误事件含 code；连点发送不产生并行流

### P0-7 链路温度与参数配置化
- 文件：`application.yml`、`AiConfig`
- 动作：按第三章温度分档——文档问答/研究 temperature=0.2，普通对话 0.5，意图分类 0.0（贪心）；配置树 `hqai.llm.profiles.*`
- 验收：yml 有 profiles；日志输出各链路生效温度

### P0-8 健康自检端点（启动期 fail-fast + 运行时探活）
- 动作：`/api/v1/comate/health` 扩展为深度自检：LLM 可达性（可选 ping）、SearXNG、OpenViking、MCP 工具清单非空断言、媒体 provider 就绪数；各项独立超时 2s，返回分量状态
- 验收：curl health 返回 components 明细；SearXNG 停机时该项 degraded 但整体仍 UP

### P0-9 评测集与回归脚本（第十二章门禁）
- 文件：`backend/src/test/java/.../eval/IntentEvalTest.java` 等
- 动作：意图分类 20 条标注集（4 类×5 条含易混淆样本）离线评测（LLM 可 mock）；LlmOutputParser 单测覆盖 4 种脏输入；SearchResultsSanitizer 单测
- 验收：mvn test 全绿；评测输出含逐样本明细

### P0-10 README 与工程卫生（第十六章标准）
- 动作：README 按毕业设计结构重写（定位/功能/技术栈/快速开始/示例/性能/计划）；.env.example 与实际配置项对齐；确认 .gitignore 覆盖 memory/上传文件
- 验收：README 含快速开始与能力清单；.env.example 无缺失项

### P1-1 FILE_QA assistant 缓存（修 #7）
- 动作：文档问答复用缓存实例（专用 answerAboutDocument 实例），不再每请求 builder.build()

### P1-2 数值/长度 clamp
- 动作：LlmOutputParser.validString 接入 imagePrompt（上限 500 字）；PPT 大纲 slides 数 clamp 到 5-8、bullets clamp

### P1-3 业务决策链日志（第十五章）
- 动作：意图判定、工具调用、媒体生成记录结构化决策日志（输入摘要/结果/原因/耗时），统一 log 前缀 `[trace]`

### P1-4 提示词分区重构（第九章/第五章五段式）
- 动作：DigitalEmployeeAssistant/StreamingAssistant/IntentClassifier 的 @SystemMessage 改为 角色背景/能力边界/工具指引/硬性限制/输出格式 五段结构；研究提示词增加"逐条带来源链接"输出硬约束

### P1-5 会话互斥配套：deleteSession 清理预算计数器
- 动作：deleteSession 调 SearchBudgetGuard.clearSession

### 验收门禁（P0 全绿 = 具备生产条件）
1. mvn test 全绿（JDK21）
2. 后端启动冒烟：health 深度自检通过
3. metrics 端点返回意图遥测
4. SSE 全链路：text/tool_call/tool_result/media/done/error(code) 事件正常
5. README/.env.example 达标
6. 对照 16 章 9 项自检清单逐项打勾

## 明确不做（本轮）
- MQE/HyDE 检索扩展（依赖向量库，OpenViking 已有语义检索）
- 记忆遗忘/升格定时任务（OpenViking 侧职责，需其 API 支持）
- Reflection 评审员循环（成本高，对话场景文档明确不建议）
- 多 agent 拆分（当前单 agent 复合任务规模可控）
