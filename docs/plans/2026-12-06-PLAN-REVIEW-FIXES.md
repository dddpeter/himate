# 评审修复实现计划：b030d80..HEAD 评审的 3 红 + 14 黄

> **面向 AI 代理的工作者：** 必需子技能：使用 executing-plans（原生执行）逐任务实现此计划。步骤使用复选框（`- [ ]`）语法跟踪进度。

**目标：** 修复 `docs/reviews/2026-12-06-b030d80-head-adversarial-review.md` 中全部 3 个红级与 14 个黄级 finding。

**架构：** 后端按主题改 cron 生命周期（级联删除/校验收口/投递异步化）、FileTools 读取治理、默认技能上限、DB 迁移列补齐；前端改 EditDiff 透传、自动续跑（退避+sid 隔离）、停止气泡语义、dock 容错；文档修正独立收尾。每任务独立 commit。

**技术栈：** Spring Boot 3.4 / Java 21 / React 18 + TS / SQLite。

**规格：** `docs/reviews/2026-12-06-b030d80-head-adversarial-review.md`（论证依据，执行者两份都读）

## 全局约束

- 后端编译用 `JAVA_HOME=/data/devsoft/jdk-21-latest`（JDK 25 下 Lombok 不跑）
- 后端单测命令：`mvn test -DargLine=-Djava.io.tmpdir=/works/workspace/ai/himate/backend/target`
- 前端验证：`cd frontend && npm run build`（tsc -b && vite build）
- 中文 conventional commits；一次提交只讲一件事
- 现有 5 个环境性测试失败（MemoryControllerTest×1、ShellToolsTest×2、Media×2 需清 env）为基线，不算回归
- 不动绿级 finding（本计划范围 = 红 + 黄）

## 审查重点（Review Focus）

1. 删会话与 cron 投递并发：删除时投递正在跑 → 期待 deleteSession 抛「会话正在生成中」而非半删状态（既有锁检查已覆盖，级联清理须在其后仍成立）
2. readFile 续读：140K 预算截断长行文件后，用工具提示的 start_line 续读必须拿到新内容（不被 repeatBlock 拦截）
3. 自动续跑退避：上游持续 5xx 时自动续跑间隔必须递增，20 段内不得以固定 800ms 连发
4. 跨会话续跑：budget 耗尽会话 A 时用户正浏览会话 B，续跑消息必须落在 A
5. DB 恢复旧备份：vision 列重建后 key_id/secret_key 数据必须保留

---

### 任务 1（R1）：删除会话级联清理 cron 任务

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/cron/CronManager.java`
- 修改：`backend/src/main/java/top/dddpeter/himate/service/HiMateService.java`（deleteSession 约 1788 行 + 构造器注入）
- 修改：`backend/src/main/java/top/dddpeter/himate/service/HiMateService.java` 构造器调用方（Spring 自动装配，无手动 new）
- 测试：创建 `backend/src/test/java/top/dddpeter/himate/db/CronJobStoreTest.java`

- [ ] **步骤 1：写失败的测试**（参照 SessionMetaStoreTest.java:33-54 的 sqlite 临时库模式建 store）

```java
@Test
void listBySessionAndDeleteBySession() {
    // 建 store，insert 两个 job：A 会话 1 个、B 会话 1 个（用 store.create / 直插）
    // assertEquals(1, store.listBySession("A").size())
    // assertTrue(store.deleteBySession("A") >= 1)
    // assertEquals(0, store.listBySession("A").size()); assertEquals(1, store.list().size())
}
```

- [ ] **步骤 2：运行验证失败**：`mvn test -Dtest=CronJobStoreTest`（类不存在→编译失败即红）
- [ ] **步骤 3：实现** `CronManager.cancelBySession(String sessionId)`：

```java
/** 会话删除级联：取消该会话全部任务的排队并删除任务行。 */
public synchronized void cancelBySession(String sessionId) {
    for (CronJobStore.CronJob job : jobStore.listBySession(sessionId)) {
        cancel(job.id());
    }
    jobStore.deleteBySession(sessionId);
}
```

- [ ] **步骤 4：接线** HiMateService 构造器加 `CronManager cronManager` 参数；deleteSession 在「正在生成中」守卫通过后、`registry.clearSession` 之前调 `cronManager.cancelBySession(sessionId)`
- [ ] **步骤 5：运行测试通过**（CronJobStoreTest PASS + 全量编译通过）
- [ ] **步骤 6：Commit** `fix(cron): 删除会话级联取消并清理定时任务`

### 任务 2（R2）：readFile 只把实际展示区间记为已读

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/tools/FileTools.java:273`
- 测试：`backend/src/test/java/top/dddpeter/himate/tools/FileToolsTest.java`

- [ ] **步骤 1：写失败的测试**——建一个单行超长文件（单行 >140K 字符），首次 `readFile`（触发预算截断），随后按输出提示的 start_line 续读，断言返回含该行内容而非「重复读取」拦截文案
- [ ] **步骤 2：运行验证失败**（当前被 repeatBlock 拦截）
- [ ] **步骤 3：实现**——读循环内已有 `shown` 计数（273 行 log 在用），改为 `markRead(memoryId, file, from, from - 1 + shown)`；长行截断分支只把该行记到 from（截断行视为已读，内容经 grep 可取）
- [ ] **步骤 4：运行测试通过** + 全量 FileToolsTest 无回归
- [ ] **步骤 5：Commit** `fix(tools): readFile 已读标记改为实际展示区间，修复预算截断后续读死路`

### 任务 3（R3）：EditDiff 透传工具名

**文件：**
- 修改：`frontend/src/components/Chat/ToolCallParts.tsx:60`（EditDiff props 加 `name`）、`frontend/src/components/Chat/TurnProcess.tsx:250`（传 `name={tc.name}`）

- [ ] **步骤 1：实现**——`EditDiff({ name, input })` → `editDiffPairsOf(name, input)`；调用方 `<EditDiff name={tc.name} input={tc.input} />`
- [ ] **步骤 2：验证**：`npm run build` 通过；grep 确认 EditDiff 调用点只有 TurnProcess 一处
- [ ] **步骤 3：Commit** `fix(frontend): EditDiff 透传工具名，修复 editFile 红绿 diff 恒为空`

### 任务 4（C1）：CronController 校验收口

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/cron/CronTools.java:152`（validateCommon 改 static 包私有）
- 修改：`backend/src/main/java/top/dddpeter/himate/cron/CronController.java:41-76`

- [ ] **步骤 1：实现**——controller create/update 在写 store 前依次：`CronTools.validateCommon(...)` → `CronSpec.parse(scheduleSpec)` → sessionId 空白校验；失败直接抛 IllegalArgumentException（GlobalExceptionHandler.java:29 已映射，返 400 带文案）
- [ ] **步骤 2：验证**：编译通过；手工 curl 一次缺 name 的 create 返回 400 中文文案（或临时集成断言）
- [ ] **步骤 3：Commit** `fix(cron): REST 端点复用 CronTools 校验，缺参/非法 spec 不再假成功`

### 任务 5（C2+C3）：cron 投递顺序修复 + 专用投递线程池

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/cron/CronDelivery.java`（deliverAgent 约 70-107 行）
- 修改：`backend/src/main/java/top/dddpeter/himate/cron/CronManager.java`（fire 约 96-124 行）

- [ ] **步骤 1（C2）实现**——deliverAgent：把 `appendMessage(user, message)` 移到 `hiMateService.chat(request)` 成功返回之后、`appendMessage(assistant)` 之前；chat 返回 error 类型（含 SESSION_BUSY）时直接 `Result(false)` 不落任何副本
- [ ] **步骤 2（C3）实现**——CronManager 增加 `ExecutorService deliveryPool = newFixedThreadPool(2, daemon "cron-delivery")` 与 `Set<String> inFlight`（ConcurrentHashMap.newKeySet）；fire 改为：`inFlight.add(jobId)` 失败（已有同任务在跑）→ 直接 reschedule 跳过本轮；成功 → `deliveryPool.execute(() -> { deliver...; scheduler.execute(() -> recordRun+重排+inFlight.remove) })`；oneShot 语义与禁用判断保持
- [ ] **步骤 3：验证**：编译 + 全量单测无回归；日志确认 fire 不再阻塞调度线程（code review diff 自审）
- [ ] **步骤 4：Commit** `fix(cron): AGENT 投递先跑后落副本 + 专用投递线程池防调度互饿`

### 任务 6（D1+D2）：默认技能总量上限 + rescan 不修剪

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/service/AssistantRegistry.java:518-543`（appendForcedSkills）
- 修改：`backend/src/main/java/top/dddpeter/himate/skills/SkillRegistry.java:174-176`（rescan 修剪段）
- 测试：`backend/src/test/java/top/dddpeter/himate/skills/SkillRegistryTest.java`（已有）

- [ ] **步骤 1（D2）实现**——rescan 删除 defaultSkills 的 retainAll 修剪段（持久化名单保持权威；注入点 463-468 行已按现存技能名过滤，目录抖动后自动回落）
- [ ] **步骤 2（D1）实现**——新增 `static final int FORCED_SKILL_TOTAL_CHARS = 64_000`；appendForcedSkills 累计已注入字符，超限时停止追加后续技能并追加一行 `（技能注入已达上限，其余技能本轮未加载）`；同时修正 effectiveDefaults 注释「保持传入顺序」→「按名称排序」与 appendForcedSkills 的「新会话」措辞（实际作用所有未显式指定技能的会话）
- [ ] **步骤 3：验证**：SkillRegistryTest 全绿 + 编译
- [ ] **步骤 4：Commit** `fix(skills): 默认技能注入加 64K 总上限；rescan 不再修剪默认技能名单`

### 任务 7（A1+A2）：自动续跑退避 + 跨会话隔离

**文件：**
- 修改：`frontend/src/hooks/useSSE.ts:351-361`（dispatch 处）
- 修改：`frontend/src/components/Chat/InputArea.tsx:381-389`（autoResumeHandler）

- [ ] **步骤 1（A1）实现**——dispatch 前按段数退避：`const delayMs = Math.min(30_000, 1000 * 2 ** (seg - 1))`，setTimeout 后再 dispatch；payload 无 goal（resumeGoal 为 null）时不派发自动续跑事件
- [ ] **步骤 2（A2）实现**——`detail` 加 `sid`；InputArea handler 校验 `detail.sid === useChatStore.getState().sessionId`：一致走现有 `sendRef.current(message, { autoResumeSegment: seg })`；不一致改为 `useChatStore.getState().addMessage({ role: 'user', content: message, type: 'text' }, detail.sid)` + `void streamChatRef 路径直发`（streamChat 带第二参数 detail.sid，经 store 里已有的 autoResumeSegment 语义）
- [ ] **步骤 3：验证**：`npm run build` 通过
- [ ] **步骤 4：Commit** `fix(frontend): 自动续跑按段数退避 + 事件携带会话 ID 防跨会话错投`

### 任务 8（A3+A4）：停止气泡语义 + dock 容错

**文件：**
- 修改：`frontend/src/hooks/useSSE.ts`（streamChat catch AbortError 分支，约 650 行）
- 修改：`frontend/src/components/Chat/FileDock.tsx:27,134-155`

- [ ] **步骤 1（A3）实现**——AbortError 分支：非 watching 且该气泡 `content` 为空、无 toolCalls 时 `dropMessage(assistantId, sid)`（对齐 62de866「有产出保留」口径）
- [ ] **步骤 2（A4）实现**——fetchPreview 加 `.catch` → 置 tab 错误态复用 PreviewBody 错误 UI；resizer 补 pointercancel 清理 + pointerup 时把 setDockWidth 返回的钳制值回写 `asideRef.current.style.width`
- [ ] **步骤 3：验证**：`npm run build` 通过
- [ ] **步骤 4：Commit** `fix(frontend): 停止后撤除空气泡；文件 dock 错误兜底与拖宽清理`

### 任务 9（S1）：svgSanitize 强化

**文件：**
- 修改：`frontend/src/utils/svgSanitize.ts:13`

- [ ] **步骤 1：实现**——href 剥除改用带值捕获：`(href|xlink:href)\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)`，剥引号后值以 `javascript:` 或 `data:`（`data:image/` 除外）开头时移除整个属性；`<animate attributeName="href" values="javascript:...">` 一并按 attributeName=href 剥 values
- [ ] **步骤 2：验证**：`npm run build` 通过；本地 dev 页贴一个 `href=javascript:alert(1)` 的 svg 断言属性被剥（ponytail：正则兜底天花板有限，威胁模型升级再引入 DOMPurify）
- [ ] **步骤 3：Commit** `fix(frontend): SVG 消毒覆盖无引号 javascript:/data: 与 animate href`

### 任务 10（S2+S3）：双构造器 @Autowired + vision 重建列补齐

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/memory/UserMemoryStore.java:33`、`media/MediaStorageService.java:54`、`coupon/CouponAuthStore.java:37`（public 构造器加 `@Autowired`）
- 修改：`backend/src/main/java/top/dddpeter/himate/db/DbConfig.java:289-314`（vision 重建表 CREATE 与 INSERT 列表补 `key_id TEXT`、`secret_key TEXT` 并带值拷贝）

- [ ] **步骤 1：实现**（三处一行注解 + 迁移列补齐；addColumnIfMissing(key_id/secret_key) 已先于重建执行，重建时旧表必有这两列，直接硬编码拷贝）
- [ ] **步骤 2：验证**：编译 + 全量单测（DbConfig 相关测试类全绿）
- [ ] **步骤 3：Commit** `fix(db): 双构造器补 @Autowired 消除首启崩触发面；vision 重建迁移保留 hqai 凭证列`

### 任务 11（S4）：media 测试环境隔离

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/media/MediaEnvMigrator.java`（构造器）
- 修改：`backend/src/test/java/top/dddpeter/himate/media/MediaMultiInstanceTest.java`、`backend/src/test/java/top/dddpeter/himate/controller/MediaControllerTest.java`（受影响用例）

- [ ] **步骤 1：实现**——MediaEnvMigrator 加重载构造器 `MediaEnvMigrator(store, meta, props, Function<String,String> envLookup)`，原三参构造器委托 `System::getenv`；`getenv("SENSENOVA_API_KEY")` 等两处调用改走 lookup；测试注入 `k -> null` 消除本机 env 依赖
- [ ] **步骤 2：验证**：带本机 env（不清变量）跑 `mvn test -Dtest='MediaControllerTest,MediaMultiInstanceTest'` 全绿
- [ ] **步骤 3：Commit** `fix(media): MediaEnvMigrator 注入 env lookup，测试与本机环境变量解耦`

### 任务 12（W1）：文档修正

**文件：**
- 修改：`README.md:104-105,113,217`（0.1.0 示例名→0.2.29 或 `<version>` 占位；删「544 用例」具体数字改「全量绿」）
- 修改：`docs/plans/2026-12-06-compaction-doom-loop-fix.md:5`（状态→已实施，回填 2b115a9/011a107）
- 修改：`docs/plans/2026-12-06-PLAN-CONTEXT-ANCHOR.md:6`（状态→已实施，回填 69c3814/7dd1f35/a31771d）

- [ ] **步骤 1：实现并 Commit** `docs: 修正过期的产物名/测试数与两份计划文档状态行`

## 收尾门禁

- [ ] 全量后端单测：基线 5 失败之外 **0 新失败**；media 两类在本机 env 下直接全绿
- [ ] 前端 `npm run build` 通过
- [ ] `git diff` 自审 + 派一轮独立对抗复审（双门禁规矩）
- [ ] 复审通过后 commit push（等 Peter 确认 push）
