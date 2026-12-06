# 2026-12-06 全量对抗评审：b030d80..HEAD（116 提交，v0.2.24→0.2.29）

**结论：可用，3 个 🔴 建议尽快修复。** 整体质量良好——MCP 同名优先、会话锁/StreamHub/压缩链路并发语义、版本号四处同步等关键声明均实证通过；未发现编译/回归级门禁问题。

## 评审方式

- 4 个并行对抗评审 subagent 分片（后端核心链路 / 后端工具面 / 前端 / 桌面与文档），只读约束，diff 快照 + 提交清单注入
- 门禁独立复跑：后端 `mvn test` 695 跑 **0 真实失败**（5 失败均为环境性：本机代理改连接报错文案 ×1、Linux 无 cmd.exe 的 Windows 定向测试 ×2、本机 shell 的 API key 环境变量污染 media 测试 ×2——清掉环境变量后 11/11 全绿）；前端 `tsc -b && vite build` ✅（本地补装 mermaid/docx-preview 即绿，依赖已在 package.json 声明）
- 仓库收尾核对：`HEAD == origin/main`（e6d1514），工作区干净，评审过程未污染

## 🔴 红级（3 个，确定性缺陷）

### R1. 删除会话不级联清理定时任务（僵尸任务烧 token）
- 位置：`HiMateService.deleteSession`；`CronJobStore.deleteBySession`（全仓库零调用，死代码）
- 影响：删除会话后绑定的 cron 任务继续存活——TEXT 型每 tick 向已删会话写孤儿 message 行；AGENT 型经 `ensureSession` 重建 ChatMemory，循环任务给已删会话永久烧 token 并复活消息/记忆数据
- 修法：deleteSession 先 `jobStore.listBySession` 逐个 `manager.cancel`，再 `deleteBySession`

### R2. readFile 重复读取硬拦截 × 预算截断死路
- 位置：`FileTools.readFile`（markRead 记录请求区间而非实际展示区间）+ repeatBlock
- 影响：140K 字符预算中途截断（长行文件/压缩 bundle）且文件 ≤~4000 行时，未展示的行也被标记已读；模型按工具自身提示用 `start_line` 续读会被硬拦截，永远拿不到这些行（仅剩 grep 兜底）
- 修法：markRead 只记录实际展示区间（clippedLongLine 时仅记录 from 单行）；补长行截断后续读不被拦截的测试

### R3. editFile 红绿 diff 恒为空
- 位置：`frontend/src/components/Chat/ToolCallParts.tsx:60`（EditDiff 调 `editDiffPairsOf('', input)`），调用方 `TurnProcess.tsx:250`
- 影响：`editDiffPairsOf` 只在 name 为 editFile/editFileBatch 时解析，name 传空串恒返回 []——hasDiff 判 true 走 diff 分支后用户看到空 diff 容器，原始输入视图被吞。1892528/c8c9666 引入，确定性复现
- 修法：`<EditDiff name={tc.name} input={tc.input} />` 透传

## 🟡 黄级（10 项，建议排期）

### cron 健壮性
- **C1** `CronController.create/update` 直调 store 绕过全部校验：缺参撞 NOT NULL 抛 500、无长度钳制、非法 scheduleSpec 入库后端点仍返回 ok:true（对照 CronTools.createValidated 补齐）
- **C2** `CronDelivery.deliverAgent` 先 appendMessage(用户副本) 再进 chat 取锁：会话忙时残留无回复的孤儿用户气泡；deliverText 完全无锁
- **C3** `CronManager` 单守护线程同步执行投递：一次长 AGENT 任务可独占调度线程几十分钟，多任务互饿（建议投递入独立小线程池）

### 默认技能
- **D1** 默认技能全文注入无总量上限（每技能最多 32K、每轮注入、不进 ChatMemory），N 个大技能时请求膨胀无界；且作用面是「所有未显式指定技能的会话」而非注释所称「新会话」
- **D2** `SkillRegistry.rescan` 对默认技能的修剪只改内存不回写：目录短暂不可见后默认技能静默失效直到重启

### 自动续跑 / 前端
- **A1** UPSTREAM_TRANSIENT 自动续跑无退避：800ms × 20 段失败风暴，每段向记忆写入污染 + 计费（有 20 段硬上限，非死循环）；建议指数退避
- **A2** `auto-resume` 事件不带 sessionId：长任务切走会话后续跑消息错投进当前正在浏览的会话（useSSE dispatch 处丢 sid）；ErrorBlock「继续」quick-send 同理
- **A3** 62de866「停止气泡无条件撤除」在 AbortError 主路径不可达：产出前点停止仍渲染「(回复为空)」空气泡
- **A4** `FileDock.tsx:27` fetchPreview 只有 .then 无 .catch：网络错误时 tab 永久「加载中」；拖宽缺 pointercancel 清理、钳制值不回写 DOM

### 安全 / 存量
- **S1** `svgSanitize.ts:13` 正则消毒可绕过：无引号 `href=javascript:alert(1)` 原样保留，data:text/html 与 animate 标签未覆盖；产物经 dangerouslySetInnerHTML 内联主文档（本地 WebView 场景点击即本页执行）
- **S2** 三个 @Component 双构造器（UserMemoryStore/MediaStorageService/CouponAuthStore）无 @Autowired，靠单 public 构造器兜底规则存活——与本轮两次首启崩同触发面，各补一行 @Autowired
- **S3** `DbConfig` vision 重建迁移硬编码旧列集缺 key_id/secret_key：恢复旧备份场景整表重建静默丢弃 hqai 凭证（线上现存库因迁移顺序为 no-op，纯恢复场景隐患）
- **S4** media 测试不隔离环境变量（SENSENOVA_API_KEY 等被 env 迁移链路读入，本机 2 个假失败的根源）；测试内应显式清 env

### 文档
- **W1** README 仍写 `HiMate_0.1.0` 产物示例名与「544 用例全绿」（实际 0.2.29、用例数已漂移）；`docs/plans/2026-12-06-compaction-doom-loop-fix.md`（已实施仍标待实施）与 `PLAN-CONTEXT-ANCHOR.md`（已实施标实施中）状态行停滞

## 🟢 绿级（记录在案，不阻塞）

1. runNow 对 interval 任务会重置间隔相位（与「不改变既有排程」承诺不符）
2. CronSpec 与标准 crontab 两处分叉：日/周同限 AND（标准 OR，`0 9 13 * 5` 永不触发）；步长钳在字段区间内（标准全域）
3. `forceSimpleChat` 前端可传（契约未闭环，本机 LocalOnly 下风险低）
4. @Lazy 循环依赖环仍在（AssistantRegistry→CronTools→CronManager→CronDelivery→HiMateService），@Lazy 软化一条边，建议后续事件化解耦
5. grep 格式化阶段二次读文件竞态（文件截短时 IndexOutOfBoundsException 逃出工具）
6. SelfHealingStreamingChatModel onError 修复分支不清 pendingCompleteCalls（理论边界，实际时序难触发）
7. McpFirstToolProvider 对两个 MCP server 同名工具不去重（可能触发框架重名异常）
8. readFile 工具描述写 10 万字符，实际 140K（模型可见契约失真）
9. MediaEnvMigrator 空串 env key 也置迁移标记（需手动界面补 key）
10. Cargo.toml version 仍 0.1.0（第五处版本号，当前无害）；deploy-local.ps1 硬编码 0.2.29 msi 文件名靠人工同步

## 已验证无误的关键声明（对抗证伪未击穿）

- MCP 工具同名优先经 McpFirstToolProvider 在 buildSync/buildStream/同步降级三通道统一生效；MCP 全部不可用时内置工具完整可用
- 会话锁与 StreamHub 并发语义：tryLock/unlock finally 配对、join 重放无重复丢失、StreamFinale 三段 CAS 幂等、SSE 超时路径收尾无滞锁面
- AutoCompactingChatMemory：指数退避封顶 30min、增量防抖、硬裁保护 UserMessage、先归档后置换——无空转/死循环
- ShellConfirmService 超时/回执竞态 fail-closed；HITL bypass 仅覆盖 shell confirm，ShellGuard 黑名单与敏感文件确认永不可 bypass
- 前端 busy 计数/观看模式无回归（steer/停止/观看三路径增减正确，本机 0915a61/00196f4 修复未被破坏）；思考正文自适应高度无滚动回归；localStorage 旧数据兼容良好
- 版本号四处同步实测一致（tauri.conf/pom/deploy-local/ARCHITECTURE 全 0.2.29）；0.2.26/0.2.27 跳版本号防 REINSTALL 空转的说法与 msiexec/WiX 机制吻合
- Windows bash→PowerShell→cmd 探测在 Linux 短路返回 sh 无副作用

## 评审证据

- 分片 diff 快照与 116 提交清单：/tmp/himate-rev-{be-a,be-b,frontend,misc}.diff、/tmp/himate-rev-commits.txt（临时目录，可重建：`git diff b030d80..HEAD -- <scope>`）
- 门禁日志：/tmp/himate-gate-mvn.log（695 跑 5 失败均环境性）、/tmp/himate-gate-fe.log
- 4 份 subagent 实时转录：profiles/coder/cache/delegation/live/deleg_818c5966/task-{0..3}.log
