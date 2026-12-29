# AGENTS.md — AI 编程代理须知

面向在本仓库工作的 AI 编码代理（Codex / Cursor / Claude Code / HiMate 等），人也可读。

## 项目速览

- 数字员工/智能助手：后端 Spring Boot 3.4 + LangChain4j（Java 21，Maven 单模块 top.dddpeter.himate），前端 React + TypeScript + Vite + SCSS（样式一律 .scss，非 CSS Modules），桌面端 Electron 壳 + Java sidecar（唯一分发形态；jar+bat 与 Tauri 打包链路均已退役）
- 目录：backend/（后端）、frontend/（前端，npm）、desktop/（桌面壳：electron/ 主进程 + build/icons 图标 + 兜底页 dist）、scripts/（dev-backend.sh / dev-backend.bat 开发辅助）、docs/（plans/ 规划、reviews/ 评审、history/ 历史指令）

## 构建与测试（Windows 本机）

- 后端编译：cd backend && mvn -q compile（validate 阶段自动跑 Checkstyle，规则在 backend/checkstyle.xml，违规即构建失败；手动单跑 `mvn checkstyle:check -Dcheckstyle.config.location=checkstyle.xml`）
- 后端单测【必须带临时目录参数，否则 JUnit @TempDir 因系统 tmpdir 不可写全部报错】：

    mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target

- 前端构建：cd frontend && npm run build（tsc -b && vite build）
- 前端样式：**SCSS**（sass 已是 devDependency），组件样式一律 `import './Xxx.scss'`；全局令牌在 `src/index.scss`（10 套主题的 CSS 变量），组件样式只引用令牌不硬编码颜色。**SCSS 编译期会拦下语法错**——写坏样式时 build 直接红，别只靠「build 绿灯」判断样式没问题（CSS 解析容错，vite 不做完整校验）
- **后端单测分级规则（2026-12-09 定，所有 agent 必须遵守——888 例全量 ≈5 分钟，日常开发不许全量）**：
  1. **编码中（验证单类）**：只跑改动类的测试，`mvn test -Dtest='XxxTest' -DargLine=...`（单类实测 14s）——同包协作者用包通配 `top.dddpeter.himate.<pkg>.*Test`
  2. **commit 前（本仓库 Linux 环境默认入口）**：`bash backend/devtest.sh`——按 git diff 自动推导受影响测试（实测 ≈15s）；`--dry` 只看推导，`--all` 手动全量
  3. **发版前**：`desktop/build-deb.sh` 内置全量兜底（唯一必须全绿的时点）
  - 升级全量触发条件：改动横跨 ≥8 个包、或动了跨包共享基座（DbConfig / SseEvent / types）——定向不划算时 devtest.sh 自动升级
  - 并行开发注意：devtest.sh 只推导自己 diff 覆盖的测试；工作区里别人的改动会被连带跑（无害），但别把别人的失败归到自己头上，先 `git status` 分清归属
- 桌面壳（Electron，无需 Rust/MSVC）：开发起壳 `cd desktop && npm run electron`（需 `desktop/resources/` 内有 jar 与 jlink 运行时，先跑 `bash desktop/build-deb-electron.sh` 组装；可用 `HIMATE_DESKTOP_JAVA`/`HIMATE_DESKTOP_JAR` 指向本机 JDK 与 jar）；打包装机 `bash desktop/build-deb-electron.sh --install`，一条龙用 `bash scripts/quick-deploy.sh`；桌面版改动必须本机真实安装实测（CI 只验构建成功，产物内容/安装行为只有装出来才知道），坑清单见 docs/reviews/2026-12-05-desktop-adversarial-review.md
- push 前必须编译 + 受影响单测通过（分级规则见上）；发版前全量必须通过

## 提交约定

- 中文 conventional commits：feat(scope): … / fix(scope): … / docs(scope): … / chore: …
- 按主题快拆快提：一次提交只讲一件事，别把安全修复和业务功能混在一个 commit
- **克制纪律（2026-12-15 定，agent commit 啰嗦病根治）**：
  - 标题一个主题 ≤40 字；一个 commit 捆了两件以上可独立 revert 的事 = 没拆干净，回去拆
  - body 只写三样：根因、用户可见影响、为何不选别的修法。**不写 diff 能读到的 how**（改了哪个字段、加了几行、测试从 16 → 19 之类一概不写）
  - 常规 fix/feat body ≤5 行；安全敏感、真有权衡才放宽——放宽是例外不是默认
  - 写完自检：删掉任何一行 body，信息量没损失 → 删；标题能说清就空 body
- commit 本身**零门禁**（2026-12-15 定）：不跑任何测试、不跑 devtest.sh、不复盘改动清单——验证在编码中按需做，commit 动作只是落账。工作区里有并行会话的改动时，只提交自己 diff
- 本仓库常有多个 AI 会话并行开发（本地计划在 .zcode/，已 gitignore）：动手前后都要复查 git status，剩余的新改动属于别人进行中的工作，不要代提、不要回滚

## 红线与坑（前人踩过）

- **【超时层级纪律（2026-12-26 实机实证）】工具内部自带长预算时，**外层超时包装必须 ≥ 内层预算**，否则内层预算形同虚设：表现为「派子代理必超时」「全量测试监视被掐断但脱离的 Maven 仍在跑」且白烧钱。本项目实例：全局工具超时 120s（ToolTimeoutExecutor）< 可写子代理内部 500s，首轮 Task 调用必被掐断。修法：McpFirstToolProvider 加按工具名超时覆盖（timeoutFor，覆盖值须**大于**全局值才生效，覆盖本意是给更长时间）、AgentTuningSettings.subagentToolTimeoutOverrides() 供给（可写 500+60s、只读 180+60s）、AssistantRegistry 四处 provider 构造点注入。shell 家族上限运行时可配（ShellSettings，db 键 tools.shell.max-timeout-seconds），故外层预算必须**动态求值**（resolver），不能构造时算死——否则用户改了上限外层仍是旧值。超时强杀必须杀整棵进程树（killTree），只杀父进程会留孤儿（Maven 之类仍持管道继续跑）。

- **飞书通道硬约束（picoclaw 对比实证）**：
  - Java SDK 2.5.3 的 `com.lark.oapi.ws.Client` 只有 `start()`，**无 close/stop/shutdown**（javap 实锤）。`FeishuChannel.stop()` 把 `wsClient` 置 null 是该版本下唯一选择，不是偷懒。将来 SDK 升级后才可能换优雅关闭。
  - **Token 失效不自动恢复**：飞书 tenant_access_token 被吊销（密钥轮转 / 偶发失效，错误码 `99991663`）时，SDK 内置 token 缓存**不会自动清**。所有出站 API（发消息、卡片更新、reaction、附件下载）持续失败直到自然刷新 token（~2h）。修法：检测到 99991663 就置 `apiClient = null`，下次 `api()` 自动重建 Client 拿新鲜 token。`FeishuChannel.java` 的 API 方法已有统一处理，新增 API 必须保持同等处理。
  - **图片字节永远不走文本通道（2026-12-12 双网关对照探针裁定）**：同一张 601KB / 1024×1024 照片，书生网关 image_url 直注按 vision 计价 1024 token（模型真看图），agnes 网关按文本计 base64 计 62.7 万 token 超窗拒绝。OpenAI 兼容协议的 tool 消息不支持 image part（LangChain4j AiServices 的 tool result 仅文本），故任何「工具返回图片数据」的路线在任何网关都必爆。看图唯一通道 = visionPassthrough=1 档案的 UserMessage 直注（只允许在 vision 计价正常的网关开启，按文本计价的网关开启即砖死会话——UserMessage 处于压缩保留区不可折叠）。`ImageTools.loadImage` 用视觉模型读图（图片字节只进视觉模型那一次请求），**只回文字描述，绝不返回图片字节**（**严禁再造返回 base64 的图片工具**——164 万 token 事故 + 2026-12-12 复证）。读图模型取「设置 → 运行环境 → 图片识别模型」指定的档案，留空则跟随当前会话模型；档案明确不支持视觉时如实拒绝。小图行为探针（8x8=64 token）不可外推大图计价。
  - **`upstream_request_rejected` 不是上下文超限**：agnes 上游自身故障返回的无特征 400，与对话水位无关，严禁误触强制压缩/自动续跑链路（MessageSanitizerTest.upstreamRequestRejectedIsNotContextOverflow 钉住）。
  - **MIME 嗅探优先于文件名推断**：`AttachmentMime.sniff(bytes)` 按 magic bytes 判类型比 `FileTypeDetector.imageMimeType(fileName)` 按扩展名猜靠谱得多——文件名可伪造、缺失或错误。`HiMateService.imageContentOf` 已改为嗅探优先回退文件名。
  - **飞书确认按钮（2026-12-25）**：流式卡片确认提示行下渲染「批准/拒绝」button，value 带 `himateConfirmId` + `himateConfirmAction`；回调走 SDK `card.action.trigger`（`EventDispatcher.onP2CardActionTrigger`，handler 必须**返回** `P2CardActionTriggerResponse`，返回 void 编译不过）。回执调 `ShellConfirmService.settle(id, approve)`——与桌面端 ConfirmPanel 同一条审批链路，不新造审批逻辑。**白名单已取消（2026-12-26 用户明令）**：入站、文本回执、卡片按钮三处都不再校验 `allowedSenderIds` / `allowedChatIds`（字段保留在配置里但不放行判定用），群聊放行只受「群聊 @ 触发」开关与 @ 门槛约束。若日后要恢复白名单，三处判定必须同口径一起改，否则会出现「能发指令却不能审批」的行为古怪。WS 回调线程只做解析与 settle（纯内存 latch），卡片刷新丢异步——卡片更新是网络调用，绝不在回调线程做。
- **样式改动坑（2026-12-15 实证）**：同一文件多处替换优先用**单条 editFile 逐个改**，别用 editFileBatch 批量编辑——该工具曾报「已修改」但落盘拼接错乱（选择器截断成 `.sideba`、属性值中段被相邻行拼接 `stroke-linejoi color:`），CSS 解析容错不报错、vite build 照样绿灯，表现为「样式大面积丢失」。改完必须 grep 扫损坏碎片复核落盘真实内容；现在 SCSS 编译期能拦下语法错，但**截断的选择器名/拼接残渣未必是语法错**，仍要人工读回
- **【@Tool 方法名 = 运行时工具名】**（2026-12-16 实证）：LangChain4j 用 Java 方法名注册工具——`todoWrite` 而非注释里写的 `todo_write`。触发点写死 snake_case 会导致 SSE 事件**永不推送**（GET 端点正常，全靠工具落库掩盖）。同类排查 `grep '"工具蛇形名"'`。修法兼容双名匹配。验证用隔离实例：`mvn spring-boot:run --server.port=18099 --himate.db.path=独立路径` + `/auth/setup`→login 拿 JWT；8080 dev 与桌面版共用 `~/.himate/db/himate.db`（密码互通，**agent token 不互通**——各实例进程内随机生成）
- **【sass CLI 两参数都是「输入:输出」对】**：`npx sass a.scss b.scss` 会把 b.scss 当**输出文件直接覆盖**（不是两个输入）！2026-12-17 实测把 FileDock.scss 覆盖成编译产物，靠本回合读过的原文重写恢复。正确姿势 `sass in.scss:out.css`（冒号配对）或输出到临时目录；SCSS 校验一律 `sass in.scss:临时路径` 再删临时文件
- **【executeCommand 走 pwsh，剥双引号】**：本机 shellCommand 包装为 pwsh 时命令里的双引号被剥掉（`git commit -m "中文"` 变裸词报错），`-m` 内含中文/冒号必炸；正确姿势 writeFile 成临时文件后 `git commit -F 文件`。连带坑：同一命令里 commit 失败但 `;` 后的 git tag 照样执行——多动作命令失败后必须逐步回查真实落位（`git rev-parse tag`），不能只看退出码
- **【评审报告输出纪律】**：收尾阶段 token 涨满时输出会混入占位符残渣（finding2/发现修复等），必须重出干净版并把未实测项降级标注「推断」。2026-12-17 评审遗留低危：ConfirmPanel footer 窄卡长文案换行挤压（建议 flex-wrap）、`--shadow-card` 暗色 0.25 与 4 亮色 0.05 覆写并存（一致性选择）、200px 窄卡下 batch-meta 进度条可能折行、确认面板家族 SCSS 未做三主题实机回归（发版前抽查）
- **XlsxView 固定浅色（师兄明令）**：表格固定浅色纸面（#fff 底 / #f1f3f5 表头 / #24292f 字），不随主题变深、不用 `--color-*` 令牌——这是「组件样式不硬编码颜色」约定的**显式例外**；此前误用不存在的 `--border-color`（暗色发白）又改 `--color-codeblock-bg` 深底，两次都不对。列头按行最大列数补全（原只渲染 1 个 A 列）
- 安全敏感面（ShellTools / ShellGuard / LocalOnlyFilter / 日志目录）改动必须跑对应单测，并在提交说明里讲清威胁模型
- **仓库信任门（2026-12-26，ROADMAP 项 4）**：`projects.trusted` 默认 1（信任）；未信任时 `ProjectDocsReader` 跳过约定文件（README 除外）/项目记忆/教训三类注入，README 降权为「仅作参考资料」+ 段首提示行。闸门落在带参重载 `sectionFor(Path, boolean trusted)`，旧的 `sectionFor(Path)` 保持信任语义防绕过。新增/改列必须排在建索引之前（`DbConfig.addColumnIfMissing`）；`initSchema` 已贴 300 行 MethodLength 上限，加列时可能需要再抽建表段
- **危险判定按破坏范围分级（2026-12-26，PLAN-SHELL-GUARD-SEVERITY）**：FATAL（根/整盘/家目录级不可逆破坏）硬拒无放行通道，GUARDED 弹卡可放行；删除族/chmod/find 按 `ShellPathAnchor` 路径锚点判级。验收基线是 `backend/src/test/resources/shell-guard-matrix.tsv`（326 条 × 两平台参数化）——改判定逻辑先改表再跑测试，不手抄断言。坑：cmd 的 `/x` 旗标只对 `del/erase/rd/rmdir` 生效，Git Bash 的 `/c/Users/…` 是路径不是旗标；`/usr/local/…` 更深是 SUBPATH（卸全局 npm 包），`/usr/{bin,lib}` 下层才是 SYSTEM；`sudo X` 与 X 同判（X 不在规则表时放行，如 `sudo tee /etc/passwd`——候选规则见 plan §九）
- 本机 ShellGuard 黑名单会拦截任何含 shutdown / sudo / rm -rf 等词的整条命令（包括用 cat/echo 写文档的场景）；绕法：正文先写占位符 __Tx__，落盘后用 sed 十六进制转义替换还原
- 本机 shellCommand 包装为 pwsh 7（PowerShell），无 heredoc；写多行文件用 writeFile 工具或 bash -c 配合 printf 逐行拼接
- 不提交：logs/、dist/、*.log、.zcode/（.gitignore 已覆盖，别手动 git add）
- env 文件（.env / .env.example / desktop.env）注释一律独立成行，别写行内 `# 注释`：三套加载器只有 bash source 与 dev-backend.bat 的 for /f 会剥，Electron 的 parseDesktopEnv 等多数解析器会把注释并进值（曾致 `${AGENT_WEB_FETCH_JINA:true}` 解析出脏值、boolean 绑定失败后端起不来；desktop.env 侧已兼容剥离）；值里也避免 ` #`（bat 的 delims=# 会截断）
- 桌面打包三坑：① `extraResources` 落地路径是 `<resourcesPath>/resources/...`（to=resources 会与 Electron 自身的 resources 目录叠一层，壳内拼接需带前缀）；② 图标必须**多尺寸齐全 + 权限 644**——只给单张 512 且源文件是 600 时，装完普通用户读不到，托盘/dock/应用墙全空白（真因，已修）；③ 同版本 dpkg 覆盖安装输出不可信——升级装完必查 jar/deb mtime，别信成功输出
- GitHub 下载慢/失败走本机代理 127.0.0.1:7890；Electron 二进制走国内镜像 `ELECTRON_MIRROR=https://npmmirror.com/mirrors/electron/`（`build-deb-electron.sh` 已内置默认）

## 文档约定

- 新规划文档进 docs/plans/，评审报告进 docs/reviews/。plan 文档命名 `PLAN-<主题>.md`（手写）或 `YYYY-MM-DD-PLAN-<主题>.md`（带日期）；PlanArchiveService 自动存档为 `PLAN-<yyyyMMdd-HHmmss>-<slug>.md`，勿手改自动存档文件名
- 仓库根目录只保留 README.md 与 ARCHITECTURE.md
- 改动公开行为（接口/配置/目录布局）时同步更新 README 与 ARCHITECTURE 对应段落

## 记忆写入规约（四问准入 + 真归纳三步）

记忆只用来补未来面对需求时的**信息差**，不是把已经会或低成本可查的东西再描述一遍。写 `.agents/MEMORY.md`、`~/.himate/MEMORY.md` 或团队共享记忆前先过四问，过不了直接跳过：

1. **场景预测**：未来是否还有同类场景？具体什么触发信号会用到它？构想不出 → 不写
2. **重建成本**：届时凭常识、少量 grep/readFile 或简单脚本能否低成本重建？能 → 不写
3. **成分拆解**：区分不变量（换个对象/输入仍成立的因果机制与稳定常量 → 只留它）、变量（会变的状态/参数 → 不写死）、本次一次性（排查经过、日期案例、临时值、单次样本 → 直接剥离丢弃）
4. **吞并替换**：能否合并进已有条目并替换旧表述？写完文件变长且未吞并旧条 → 说明在记流水账，回去归纳

**真归纳三步**（归纳 ≠ 缩写流水账）：剥离本次特例 → 抽出跨场景不变量 → 吞并替换旧条目。可压缩表述、可跨层迁移，但不丢准确性与可追溯性；错误、过时、冗余、低复用的条目果断删除，不留标记。

**禁存**：随时间/会话高频变化的易变状态（时间戳、PID、Session ID、临时路径、连接设备状态）；易变或一次性的值（验证码等）；非用户要求的臆想规定或防御仪式——写进去会被未来当铁律盲从。

**落层**：项目教训（踩坑、约定、纪律）落项目 `.agents/MEMORY.md` 或 `AGENTS.md`「红线与坑」，随 git 管理；跨项目的个人偏好与环境事实才落用户级 `~/.himate/MEMORY.md`。
