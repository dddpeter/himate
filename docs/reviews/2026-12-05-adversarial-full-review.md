# 全库对抗性审查报告：2026-12-05

- **审查范围**：`backend/src` 152 个 Java 类 + `frontend/src` 44 个文件，重点为信任边界（文件/命令/抓取/技能/MCP）、会话并发、数据保全、资源上限。
- **审查方式**：全库危险模式扫描（进程/线程池/无界集合/吞异常/路径/HTTP/密钥）→ 精读 18 个核心类与 4 条前端链路 → 对每个疑点构造攻击或故障路径 → 强制重编译 + 371 项单测 + 前端生产构建。
- **总评**：上一轮修复方向正确，但**工作区当前源码原本无法编译**（2 处硬编译错误，测试和发布都会失败），另有一处路径穿越可读任意本机文件。已修复 7 项（4 项硬伤 + 3 项会话流问题）并补 2 个回归测试；其余按优先级列在「未修」中。

---

## 结论先行

| 级别 | 数量 | 状态 |
|---|---|---|
| 编译级阻塞 | 2 | 已修复 |
| 安全边界击穿 | 1 | 已修复 |
| 功能承诺落空 | 1 | 已修复 |
| 会话流重连/超时兜底 | 2 | 已修复 |
| SSE 广播并发 | 1 | 已修复 |
| 中（数据保全/资源） | 7 | 待处理 |
| 低/提示 | 10 | 待处理 |

验证证据：`mvn -o -Dmaven.compiler.useIncrementalCompilation=false test` → **371/371 通过**；`npm run build` → **通过**（1264 模块，2.98s）。

---

## A. 已修复并验证（5 项）

### A1. `McpConfigStore.readFileRoot` 不可达语句 → 全库编译失败

- **位置**：`backend/.../config/McpConfigStore.java`（`readFileRoot`，处理顶层非对象的 `throw` 之后仍留 `return mapper.createObjectNode();`）
- **故障**：`try` 块只能 `return` 或 `throw`，`catch (IOException)` 也只 `throw`，`return` 不可达。javac 报 `缺少返回语句`，**clean 构建直接失败**。
- **修复**：删除不可达 `return`。语义不变：不存在→空对象；解析成功→返回；顶层非对象/IO 失败→抛 `IllegalStateException`（不重建、不覆盖原文件）。
- **验证**：强制全量编译通过。

### A2. `WebFetchTools.redactUrl` 调用不存在的构造器 → 单测 3 个 Error

- **位置**：`backend/.../web/WebFetchTools.java:251`，`new StringBuilder(url, 0, q)`
- **故障**：JDK 的 `StringBuilder` 没有 `(String,int,int)` 构造器；模块 class 里留下 unresolved compilation problem，运行期 `WebFetchToolsTest` 3 个用例直接 Error（缓存命中、失败日志、URL 脱敏）。
- **修复**：`new StringBuilder(url.substring(0, q)).append('?')`。
- **验证**：`WebFetchToolsTest` 15/15 通过，全量 371/371。

### A3. `DocumentTools.parseDocument` 路径穿越 → 可读存储根之外任意文件

- **位置**：`backend/.../tools/DocumentTools.java:43`（读类入口）
- **故障**：`fileStorageService.resolve(filePath)` 后只做 `resolved.toAbsolutePath().startsWith(root)`。`Path.startsWith` 是**路径段前缀比较**，`root/../secret.txt` 的元素序列以 `root` 开头 → 校验通过；随后 `Files.readString` 跟随 `..` 读到根目录之外。`filePath` 来自聊天请求（前端/本机浏览器可控），内容会原样进入模型上下文。
- **修复**：`resolved = resolve(...).toAbsolutePath().normalize()`，根路径同样 normalize 后再 `startsWith`；`absPath` 取归一化结果。
- **回归**：新增 `DocumentToolsTest`，两个用例——`../outside-secret.txt` 必须返回「文件路径不合法」，根内文件正常读取。2/2 通过。

### A4. 技能清单在 assistant 构建时快照 → 「启停/新装技能下一轮生效」落空

- **位置**：`backend/.../service/AssistantRegistry.java:486`（`skillAppendingTransformer`）
- **故障**：`String section = skillRegistry.promptSection()` 在 `buildSync/buildStream` 时执行一次，transformer 只捕获该字符串；assistant 实例又缓存在 `cache`（容量 32、按档案失效）。`SkillController` 的 install/rescan/setEnabled 都没有失效这个缓存，所以技能启停与清单变更要等缓存被挤掉或重启才生效，与界面承诺不符。
- **修复**：transformer 改为**每次请求**调 `skillRegistry.promptSection()`（只遍历内存技能列表，不扫盘）；空清单时原样返回。
- **验证**：编译 + 371 单测通过；`SkillRegistryTest` 16/16。

### A5. 上一轮已修项的编译级核对

- `FileTools` 会话级确认通知器、`resolveForWrite` 悬空符号链接、`grep` 时限与深度、文件大小上限：均已落地，`FileToolsTest` 46/46。
- `SkipSkill` 密钥文件拦截、`HistoryRecallTools` 扫描上限、`WebFetchTools` 日志脱敏：均已落地。
- 说明：**上述改动此前大概率没有经过一次 clean 编译**——A1/A2 在同一个工作区里，任何 `mvn package` 都会失败。建议合入前固定执行一次 clean build。

---

## B. 会话流问题（本轮已修复，3 项）

### B1【已修复】前端「观看模式」重发退化为高频重连

- **位置**：`frontend/src/hooks/useSSE.ts`（原 `if (watching) void streamChatRef.current?.(req)`）
- **复核结论**：正常路径下观看流会一直等到第一条流结束才返回 `watching`，因此不会毫秒级打转；但 **SSE 5 分钟超时/连接中断**时，`consumeSSE` 会带着 `watching=true` 提前返回，前端立即重发 → 再次 join → 再等 5 分钟 → 再重发，形成周期性重连，并且每次新建一条空 assistant 气泡。这是真实但低频的故障。
- **修复**：改为**有限排队**——观看结束后先退掉本地占位气泡，轮询 `GET /chat/streams/active`（最多 90s）等原流真正结束后再重发；每会话最多重试 3 次，超限显示 `SESSION_BUSY` 提示。`streamChat` 增加 `targetSid` 参数，排队重发始终归属原会话，不受用户切走影响。
- **顺手修正**：`setProcessing` 增加 `targetSessionId`，后台会话收尾不再误减前台会话的生成计数。

### B2【已修复】SSE 超时只 `complete`，不取消上游流、不解会话锁

- **位置**：`HiMateController.chatStream` 的 `emitter.onTimeout`；`HiMateService.streamToken` 的 `finishUp`。
- **故障**：`SseEmitter` 超时由容器触发，和 LangChain4j 的 `TokenStream` 无关。上游迟迟不回调时，`onTimeout` 只关闭 emitter，会话锁要等模型流自己结束才释放；同会话后续请求只能 join 一个已完成的 hub。
- **修复**：`streamToken` 把 `finishUp` 登记到 `streamFinishers`；新增 `HiMateService.cancelStream(sessionId)`，幂等执行收尾（关闭订阅、移除 hub、摘监听、解锁），`onTimeout` 显式调用。正常完成路径重复调用无副作用。

### B3【已修复】`StreamHub.replayBuffer` 是非线程安全的 `StringBuilder`

- **位置**：`backend/.../service/StreamHub.java`
- **故障**：`join()` 在 HTTP/SSE 线程读 `replayBuffer.toString()`，`broadcastText()`/`ensureParagraphBreak()` 在流线程 `append`，多开窗口接入时可能读到半截字符串或越界。
- **修复**：读写统一走 `bufferLock`；补空行的判断与写入在锁内完成，`send` 移到锁外，避免订阅者阻塞拖住缓冲锁。新增 `后接入窗口重放已积累文本` 测试（5/5）。

## C. 未修（待决策或改动较大）
### B4【中】`FileChatMemoryStore` 非原子写 + 读失败按空 + cache 无上限

- **位置**：`backend/.../memory/FileChatMemoryStore.java`
- **三个问题**：
  1. `updateMessages` 直接 `Files.writeString` 覆盖 JSON；磁盘满/断电/中断会留下半截文件。
  2. `getMessages` 反序列化失败 `return List.of()`，随后 `updateMessages` 用空/新列表覆盖 → **整段会话记忆静默丢失**。
  3. `cache` 是 `ConcurrentHashMap` 且无淘汰；`cleanupExpiredMemory` 只清 `AutoCompactingChatMemory` 实例，不清这个 cache，历史会话越多内存越高。
- **修复方向**：同目录临时文件 + 原子替换（与 `McpConfigStore`/`CouponAuthStore` 对齐）；解析失败先备份损坏文件再返回空；给 cache 加上限或随 memory TTL 一起清理。

### B5【中】`DbConfig.normalizeVisionColumn` 表重建没有事务

- **位置**：`backend/.../db/DbConfig.java`（`ALTER TABLE ... RENAME` → `CREATE` → `INSERT SELECT` → 换名）
- **故障**：SQLite 不能改列约束，这里用重建表。任一步失败（磁盘满、库锁）后外层只 `log.warn` 继续启动，可能留下 `model_providers_legacy` 存在、`model_providers` 不存在或半套的状态；下次启动 `PRAGMA table_info` 查不到列，不会自动修复。
- **修复方向**：整段放进 `TransactionTemplate`；失败时明确拒绝启动或从 legacy 表恢复。

### B6【中】`MediaStorageService.downloadToLocal` 下载远端资源无 URL 校验、无大小上限

- **位置**：`backend/.../media/MediaStorageService.java:50+`
- **故障**：`URI.create(remoteUrl)` 直接请求 provider 返回的任意 URL，没有 `UrlGuard`，也没有 `Content-Length`/累计字节上限；`Files.copy` 会把超大响应写满磁盘，内网地址也可被探测（返回值不直接回显，但状态码/失败日志可侧信道）。
- **修复方向**：复用 `UrlGuard` 逐跳校验；`readLimited` 式限量读取；只接受 2xx + 允许的 Content-Type。

### B7【中】`CouponAuthStore.data()` 解析失败按空返回，随后 `save` 会覆盖损坏文件

- **位置**：`backend/.../coupon/CouponAuthStore.java`（`data()` / `save()`）
- **故障**：`auth.json` 损坏或读到半截时返回空 `JSONObject`；用户下一次登录/同意协议触发 `save`，用新对象覆盖原文件，`user_token`/`device_token` 不可逆丢失。写侧已经是原子替换，读侧却静默降级。
- **修复方向**：解析失败保留原文件并备份 `.bak`，或在 `save` 前检测到损坏就拒绝覆盖并提示。

### B8【中】`AutoCompactingChatMemory` 的摘要线程池是无界 `newCachedThreadPool`；`add` 与压缩写回存在窗口

- **位置**：`backend/.../memory/AutoCompactingChatMemory.java`（`SUMMARY_EXECUTOR`、`add`/`doCompact`）
- **问题**：
  1. 超时后 `call.cancel(true)` 只是取消 Future，模型调用线程可能继续跑；cached 线程池没有上限，极端情况下每次超时泄漏一个线程。
  2. `add()` 不是 `synchronized`，`doCompact` 在 `messages.set(next)` 前若另一条 `add` 先写入，压缩结果会被覆盖（当前靠会话锁把并发挡在外面，但同步 `chat()` 与流式路径共用同一 memory，锁语义变化时就是 bug）。
- **修复方向**：有界线程池 + 拒绝策略；`add`/压缩写回用同一把会话级锁或 CAS 重试。

### B9【中低】`SessionMessageStore.save` 事务内 DELETE+逐条 INSERT，重复 id 会让整批保存回滚

- **位置**：`backend/.../memory/SessionMessageStore.java:49`
- **故障**：前端全量 PUT，`messages` 主键 `(session_id,id)`。若一次列表里出现重复 id（前端 uid 碰撞、观看模式复用 id、旧数据混入），`INSERT` 抛唯一约束 → 整批事务回滚，前端 `catch` 静默，服务端副本永远停在旧版本。
- **修复方向**：`INSERT OR REPLACE` 或先按 id 去重；单条失败只跳过该条并留痕。

### B10【中低】标题升级仍有跨窗口竞态

- **位置**：`frontend/src/stores/chatStore.ts:486` `upgradeSessionTitle` + 服务端 `SessionMetaStore.upsertSession`
- **故障**：前端先判断本地标题仍是自动兜底再 `putSessionMeta`，但另一窗口的 `touchSession` / `putSession` 可能在此期间把同一行更新为新标题，服务端 `upsertSession` 不区分 `title_source`，后到者覆盖。
- **修复方向**：sessions 表加 `title_source` 或版本列，服务端只允许「自动标题 → 语义标题」单向升级；前端按版本回写。

### B11【低】`HistoryRecallTools` 的「未检索检查点数」多算 1

- **位置**：`backend/.../memory/HistoryRecallTools.java`（`unsearched = c + 1`）
- **说明**：`c` 是当前（含）及更早的检查点数；提示文案会多报一个。不影响检索结果。

### B12【低/提示】

1. `HiMateService.ensureSession` 只判空就返回，不校验 `SAFE_ID`；下游 `SessionMessageStore`/`MemoryCheckpointStore` 会抛 `IllegalArgumentException`，表现为 500 或压缩失败。建议入口统一生成/校验 UUID。
2. `HiMateController` 的 `chat/chatStream` 把完整用户消息打进 `log.info`，可能落盘敏感内容；建议截断/脱敏。
3. `WebFetchTools` 的 `cache` 键未归一化（`url.trim()`），`?a=1&b=2` 与 `?b=2&a=1` 会重复抓取；`acquireBudget` 在 `memoryId==null` 时不计数。
4. `ShellGuard.check` 每次调用都 `Pattern.compile` 30 条内置规则，建议构造时预编译。
5. `UserMemoryStore.writeUser/writeMemory` 覆盖写没有大小上限（`appendMemory` 才有），模型可写入超大文件。
6. `SkillInstaller.replaceDirectory` 在 `Files.move(targetDir, backup)` 失败后，`catch` 里再 `Files.move(backup, targetDir)` 可能抛第二个异常，掩盖原始错误。
7. `McpConfigStore` 的 import/delete/setEnabled 没有串行化，两个并发导入可能丢更新（管理端点单用户，概率低）。
8. `SharedMemorySettings` 与 `model_providers.api_key` 仍以明文落 SQLite（文档已标注，属既有取舍）。
9. `WebFetchTools.cleanHtml` 对 5MB 响应做多条正则替换，无匹配时限；大页面可能占用较长 CPU。

---

## D. 验证与未覆盖

- **已执行**：后端强制全量编译；`mvn test` **371/371**；`npm run build` 通过；`DocumentToolsTest` 2/2、`StreamHubBreakTest` 5/5。
- **未执行**：8080/5173 端到端联调（本机并存多实例，避免杀错进程）；浏览器内多窗口观看模式的真实复现（B1 由代码路径推演得出，建议按修复方向补一次手工回归）；SSE 超时（B2）需要至少 5 分钟的挂起上游才能复现。

## E. 建议的合入顺序

1. 先以当前工作区跑一次 **clean build + 全量测试**（A1/A2 证明此前没有）。
2. B1/B2/B3 已在本轮修复；合入前用「同会话多窗口 + 长生成 + 手动断开」场景手工回归一次（排队重发、超时解锁、观看接入三个点）。
3. 再收 B4–B10（数据保全与资源上限），B11–B12 可随后。
4. A3、B3 的回归测试保留，后续路径校验/广播缓冲改动先跑它们。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 4983312b-eeb4-41fd-b0d4-4b212c23b60f:38db8dc4-3447-4563-932e-b3059d10550d
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 4983312b-eeb4-41fd-b0d4-4b212c23b60f:38db8dc4-3447-4563-932e-b3059d10550d
  ReservedCode2: ""
---
