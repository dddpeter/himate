# HiMate 2026-12-07 上午变更全量初评报告

**评审范围**：0382ca6..86fd0ba（38 提交，73 文件，+3155/-187），主题覆盖登录授权（PLAN-AUTH）、评审修复批次（R1-R3/C1-C3/D1-D2/A1-A4/S1-S4/W1）、SVG 消毒强化、cron 竞态与投递池、UX 三连、CDS 冷启动、虚拟线程调优、前端交互增强。
**评审方式**：通读 code.diff 全量 + 逐文件读取当前版本核对上下文 + node 实测正则/实体行为。
**结论先行**：⚠️ **有条件通过**——架构与安全意识整体到位，但 svgSanitize 存在 1 处可实证的 XSS 绕过 + 1 处可实证的渲染崩溃（同函数），修复前不应发版；其余为低危跟进项。

---

## P0（必须修，blocking）

### P0-1 svgSanitize 命名实体 `&Tab;`/`&NewLine;` 绕过 javascript: 判定（XSS）
- **文件**：`frontend/src/utils/svgSanitize.ts` L8-16（`normalizeUrlVal`）
- **问题**：`normalizeUrlVal` 只解码数字实体（`&#x61;`/`&#x9;`）与 `&colon;`，未处理 HTML5 命名实体 `&Tab;`（→U+0009）、`&NewLine;`（→U+000A）。实测：`normalizeUrlVal('java&Tab;script:alert(1)')` 返回 `"java&tab;script:alert(1)"`，不以 `javascript:` 开头 → `isScriptUrl` 判 false → 属性保留。
- **危险**：输出经 `dangerouslySetInnerHTML`（DiagramBlock.tsx L110、FilePreview.tsx L236）走 **HTML 解析器**，属性值内 `&Tab;` 被解码为 tab；URL 解析剥 tab 后 `javascript:` 协议成立。模型产出或预览文件中的恶意 SVG 可在本地 WebView 内执行脚本——正是该文件威胁模型声明要拦的面。复审红2 修了数字实体却漏了命名实体，属同一对抗层。
- **修法**：在 `&colon;` 替换后追加 `.replace(/&tab;/gi, '\t').replace(/&newline;/gi, '\n')`（或更彻底：剥全部 `&[a-z]+;` 形态后再判定）。同步补 `java&Tab;script:` 用例进（缺失的）svgSanitize 单测。

### P0-2 恶意实体 `&#x110000;` 使 sanitizeSvg 抛 RangeError，整个聊天界面崩溃（DoS）
- **文件**：`frontend/src/utils/svgSanitize.ts` L11-12（`String.fromCodePoint(parseInt(h,16))`）
- **问题**：数字实体解码无码点范围校验。实测 `String.fromCodePoint(0x110000)` 抛 `RangeError: Invalid code point`。SVG 内含 `href="&#x110000;javascript:x"` 时，replace 回调抛异常 → `sanitizeSvg` 整体抛出 → `SvgBlock`/预览在 render 期抛错 → 无 ErrorBoundary，**整棵聊天组件树崩溃白屏**。
- **危险**：模型返回含恶意/畸形 SVG 代码块即触发全应用 DoS，一次消息即可打挂界面，且刷新后重新拉取同一会话仍崩（持久化内容反复触发）。
- **修法**：解码处加边界保护：`String.fromCodePoint(clamp)` 或 try/catch 回退原串；`parseInt` 结果 `> 0x10FFFF || < 0` 时保留原实体文本。同样建议为 svgSanitize 建立首个测试文件（当前前端零单测，该文件连续两轮评审改动却无回归网）。

## P1（建议修）

### P1-1 build-deb.sh CDS 训练未隔离数据库，打包机真实 ~/.himate 被写入
- **文件**：`desktop/build-deb.sh` L49-51
- **问题**：训练命令只覆盖 `--server.port=18999 --himate.log.dir=$(mktemp -d)`，**未设 `--himate.db.path` 或 `HIMATE_DB_PATH`**。`-Dspring.context.exit=onRefresh` 恰好保证全部 singleton 初始化完成才退出——即完整跑了一遍应用启动副作用：`DbConfig` 打开 `~/.himate/db/himate.db` 建 `auth_credential` 表、`MediaEnvMigrator.migrate()` 检查/写 `media_providers` 与迁移标记、技能扫描等。
- **危险**：在含真实数据的开发机上发版构建，训练进程会写开发库（幂等建表无害，但媒体 env 迁移、legacy 会话文件迁移等会真实落库）；多实例并发写 SQLite 亦是本项目 README 明令禁止的形态。构建产物正确性不受影响，属「构建机环境污染」。
- **修法**：训练命令追加 `--himate.db.path="$(mktemp -d)/train.db"`（一行）。

### P1-2 LOCAL_PATH_RE 把 URL 协议尾识别为本地路径，链接化点击必弹错误
- **文件**：`frontend/src/components/Chat/MarkdownContent.tsx` L26（第一分支 `[A-Za-z]:[\\/]`）
- **问题**：盘符分支无 lookbehind。实测 `URL https://example.com/a/b 路径` 匹配出 `s://example.com/a/b`（`s:` 被当成盘符），经 `posixPlausible`（只挡 `/` 开头）放行 → 渲染成可点击"本地文件"链接 → 点击 `openFilePreview('s://...')` → 后端白名单拒绝弹错误卡。与本提交声称的「lookbehind 防误伤 URL」直接矛盾（lookbehind 只加在了 POSIX 分支）。
- **危险**：模型回复里引用任何 http(s) URL，其协议段起被误链接化，用户点击即见"拒绝预览"错误——高频 UX 污染；也训练用户"路径链接常报错"的习惯，削弱真路径链接的可信度。
- **修法**：盘符分支加 `(?<![A-Za-z0-9])` 前置（实测 URL 归零、`D:\works\a.txt` 与 POSIX 分支不受影响）。

### P1-3 `/files/**` 静态豁免面：局域网无 token 可拉取任意已知文件名
- **文件**：`frontend/src/components/Chat/MarkdownContent.tsx` L86（`urlTransform={(url) => url}` 放行面）、`backend/.../config/WebMvcConfig.java` L29（`/files/**` 映射）+ `AuthFilter.isExempt`（非 `/api/` 一律放行）
- **问题**：PLAN-AUTH §7 已自我记录该风险（`<img src="/files/...">` 不能带 Authorization 的结构性矛盾），本次评审确认现状：局域网模式下无 token 请求 `/files/<uuid>.png` 直接 200。文件名 UUID 不可枚举是主要缓解，但消息接口一旦泄露任一 fileUrl（日志、截图、转发），该文件永久匿名可读、30 天 token 撤销均无法覆盖。
- **危险**：中低（需先拿到文件名），但与"局域网全接口强制鉴权"的发版叙事不一致，README 宣称"全来源调用 /api/** 均需 Bearer token"未提及该旁路。
- **修法**：短期在 README/ARCHITECTURE 风险段如实补一句（发版文档准确性）；中期按 follow-up 计划走 blob fetch 或短时签名 URL。至少不要让文档宣称强于实际。

### P1-4 登录失败限速表 `failures` 无界增长
- **文件**：`backend/.../auth/AuthService.java` L36、L77
- **问题**：`failures.computeIfAbsent(source, ...)` 只增不减、永不清理。局域网模式下任意来源各建一条目（含伪造源不可行——key 是 remoteAddr，但扫描器每 IP 一条仍成立）。服务生命周期内单调增长，且 `computeIfAbsent` 在 login 的热路径上。
- **危险**：长期运行的局域网实例可被撑出数千条目（内存缓慢泄漏）；更重要的是**每次成功登录只 reset 不移除**，条目结构常驻。
- **修法**：`reset()` 处顺带 `failures.remove(source)`（一行，语义不变——下失败会重建）；或上限 N 条 LRU。单机场景一行 remove 足够。

## P2（可选/风格）

### P2-1 FileDock 拖宽收尾存的是未钳制值
- **文件**：`frontend/src/components/Chat/FileDock.tsx`（A4 修复的 `onUp`）
- **问题**：`const clamped = ...; setDockWidth(w); style.width = clamped` —— DOM 回写用了钳制值，但 zustand store 存的还是原始 `w`。读档侧 `readDockWidth` 有 clamp 兜底，故仅"本会话内 state 与 DOM 不一致"，不外溢。修法：`setDockWidth(clamped)`（一行）。

### P2-2 CronController.create/update 的 sessionId 缺格式校验
- **文件**：`backend/.../cron/CronController.java` L44-53
- **问题**：REST 面 `validateCommon` 校验了 name/spec/type/prompt，sessionId 只查非空不查 `SAFE_ID`。非法串入 → AGENT 投递时 `ensureSession` 抛 IllegalArgumentException → 任务每轮静默失败（有失败通知气泡，但用户不明原因）。参数化 SQL 无注入面。修法：复用 `SessionMetaStore.SAFE_ID` 一行校验。

### P2-3 CronManager.deliveryPool 未在 @PreDestroy 关闭
- **文件**：`backend/.../cron/CronManager.java` L219-221
- **问题**：`shutdown()` 只 `scheduler.shutdownNow()`，2 线程 deliveryPool 未 shutdown。daemon 线程随 JVM 退出兜底，无泄漏；但优雅停机时进行中的 AGENT 投递会被硬杀，`inFlight` 语义在关停路径不闭环。修法：追加 `deliveryPool.shutdownNow()`（一行）。

### P2-4 虚拟线程 + synchronized 内做 DB 调用会 pin carrier（JDK 21 已知限制）
- **文件**：`backend/.../auth/AuthService.java` L55（`synchronized setup`）、L163-177（FailureState）
- **问题**：`spring.threads.virtual.enabled=true` 后请求跑在虚拟线程上；JDK 21 虚拟线程在 synchronized 块内阻塞（setup 里的 BCrypt+SQLite、key() 首次加载）会 pin 住 carrier 平台线程，JDK 24（JEP 491）才解除。当前 Tomcat 平台线程池仍存在（threads.max=32 兜底），单用户桌面负载下无可观察影响——仅作技术备忘，不建议为此改锁（JDK 升级时自愈）。另注：VT 模式下 `threads.max` 实际不参与执行（executor 已换虚拟线程），注释里"兜底上限"的说法成立、无害。

### P2-5 AuthGate 存在死分支（initialError 之外的 `authenticated && !token`）
- **文件**：`frontend/src/components/Auth/AuthGate.tsx` L52-56
- **问题**：`/auth/status` 的 `authenticated` 来自 `verifyToken(token)`——token 为 null 时必为 false，故 `data.authenticated && !token` 永假，属防御性死代码。无行为危害，删或留均可；若留着建议加注释说明"理论不可达"。

### P2-6 directoryListing 手拼 JSON 而非复用 ObjectMapper
- **文件**：`backend/.../controller/FilePreviewController.java` L111-144
- **问题**：手写 `jsonEscape`（已正确覆盖引号/反斜杠/控制符/`<0x20`，实测逻辑无误）+ 字符串拼接，而项目内 Jackson ObjectMapper 随处可用。当前实现正确但多养了一个转义函数（约 30 行）。规范层面 KISS 违例；行为无风险，可在下次触碰该文件时顺手换 `objectMapper.writeValueAsString`。

### P2-7 renameSession 本地先行、远端失败静默
- **文件**：`frontend/src/stores/chatStore.ts`（`renameSession`）
- **问题**：`void putSessionMeta(...)` 不等结果；失败时本会话显示新标题、刷新后回旧标题，且 `titleSource=user` 已锁死语义标题升级（服务端没收到）。低频（本机服务），一次 toast 即可弥补；当前静默。

---

## 各主题亮点

| 主题 | 亮点 |
|---|---|
| 登录授权 | AuthFilter 白名单用 `startsWith(AUTH_PREFIX)` 精确前缀且有 `authx` 混淆路径负例测试；`RequestSource` 只信 `getRemoteAddr` 不信转发头的口径与 LocalOnlyFilter 一致；setup 的 loopback 收口注释直接写明"局域网先到者可抢占接管 shell"的威胁模型——安全代码带威胁模型注释是本批最值得保持的习惯 |
| cron | `inFlight` 防重叠 + 投递池出队后二次复核任务行（防 deleteSession 竞态）+ finishFire 异常路径补偿重排——三层防御把「投递超时互饿」「孤儿气泡」「删会话复活」一次收口；`SessionMessageStore.save` 的 sessions 存在性检查构成 R1 的最后兜底，闭环完整 |
| SVG 消毒 | 方向正确：意识到 dangerouslySetInnerHTML 的 HTML 解析器会先解码实体、URL 解析器剥 tab/LF/CR，判定前先归一化是对抗思路的质变（数字实体已封）；只差命名实体最后一步（P0-1）。`<animate>/<set>` attributeName=href 封堵覆盖了 SVG 特有攻击面，ponytail 注释明确标注天花板与升级路径 |
| CDS 冷启动 | 归档训练失败降级为警告不 fail 构建、运行期 `-Xshare:auto` 不匹配静默回退——两层失败安全设计扎实；tauri.conf.json 用显式资源条目避开已知的 glob 丢目录坑 |
| 前端 auth 集成 | 手写 fetch 的三处（SSE/preview/beacon）逐一补 token + 401 广播 `himate:unauthorized`，与 axios 拦截器形成一致的 401→回登录闭环；`AUTH_EXEMPT` 用精确 endsWith 白名单而非 `/auth/` 子串，注释写明了误伤推理 |
| readFile mtime | FileTime 全精度对比 + 注释写明 ext4 纳秒/NTFS 100ns 依据，R2 的"记实际展示区间"修复连带打通了续读死路 |

---

## 结论

⚠️ **有条件通过**。

- **Blocking**：P0-1（`&Tab;` XSS 绕过）与 P0-2（`&#x110000;` 渲染崩溃）必须修复后才能发版——两处同在 `svgSanitize.ts` 的 `normalizeUrlVal`，合计改动 <10 行，并应补建该文件的第一个测试文件（当前前端零单测覆盖此连续两轮修改的安全函数）。
- **发版前建议顺手**：P1-1（CDS 训练 DB 隔离，一行）与 P1-4（failures.remove，一行）。
- **其余 P1/P2 可进 follow-up 清单**：与 PLAN-AUTH §7 的既有 follow-up 合并跟踪。
- 未发现鉴权绕过、SQL 注入、路径穿越类结构性漏洞；DbConfig vision 重建、虚拟线程、cron 三处竞态修复均有对应测试且逻辑核对无误。

---

## 修复记录（2026-12-07 评审核实后追加）

核实结论：全部 P0/P1/P2 结论逐条对照代码 + node 实测复核，均成立（P0-1/P0-2/P1-2 附运行时复现证据）。

已修复 8 处：

| 编号 | 文件 | 修法 | 验证 |
|---|---|---|---|
| P0-1 | svgSanitize.ts | 补 `&Tab;`/`&NewLine;` 命名实体解码 | tsx 断言 ALL PASS |
| P0-2 | svgSanitize.ts | 新增 `safeCodePoint` 越界钳制，超界保留原文本 | tsx 断言 ALL PASS |
| P1-1 | build-deb.sh | 训练命令加 `--himate.db.path=$(mktemp -d)/train.db` | shell 检查通过 |
| P1-2 | MarkdownContent.tsx | 盘符分支加 `(?<![A-Za-z0-9])` lookbehind | tsx 断言：URL 归零、盘符/POSIX 无回归 |
| P1-3 | README.md | 已知限制段如实补 `/files/**` 免鉴权说明 | — |
| P1-4 | AuthService.java | 登录成功即 `failures.remove(source)` | AuthServiceTest 5/5 绿 |
| P2-1 | FileDock.tsx | `setDockWidth(clamped)` 存钳制值 | 前端构建通过 |
| P2-2 | CronController.java | create 补 `SAFE_ID` 格式校验 | Checkstyle+编译通过 |
| P2-3 | CronManager.java | shutdown 补 `deliveryPool.shutdownNow()` | 编译通过 |

未修（记录原因）：P2-4 虚拟线程 synchronized pin（JDK 21 已知限制，JDK 24 自愈，不动锁）；P2-5 AuthGate 防御性死分支（无害留作防御）；P2-6 手拼 JSON（行为正确，下次触碰该文件时顺手换）；P2-7 renameSession 静默失败（本机服务低频，进 follow-up）。

门禁证据：后端 `mvn test` 全量 709 测试，3 失败均为 12-06 晚间存量（ShellToolsTest×2 来自 ba4c324 shell 可选化、MemoryControllerTest×1 来自 40a3218），与本次改动无关；改动相关测试类（AuthServiceTest/CronManagerTest/FileToolsTest/AuthFilterTest）全绿；前端 `npm run build` 绿；Checkstyle 随构建通过。
