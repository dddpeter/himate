# 项目记忆

HiMate（数字员工/智能助手）项目知识。构建红线见根目录 AGENTS.md（动手前先读它），此处存 AGENTS.md 未覆盖的定案与踩坑。团队共享、随 git 管理；修正或补充项目事实时调用 saveMemory（项目会话自动写入本文件），也可按主题拆 .md 文件放在 .agents/ 下（注入自动聚合）。

## 构建与环境

- 后端编译/测试必须显式 JDK 21：`JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn ...`（备选 /usr/lib/jvm/java-21-openjdk-amd64）。系统默认 java 是 JDK 25，与 Lombok 不兼容，会导致 @Data getter 批量「找不到符号」（报错弥漫在无关文件）——看到这类错误先查 JDK 版本。单测必须带 -DargLine=-Djava.io.tmpdir=<backend/target>，否则 @TempDir 全报错。
- HiMate 会话 shell（sh 非交互）不继承用户 zsh 的完整 PATH，which 失败≠机器没装，先按已知管理器路径找勿盲目 find：nvm 在 /data/devsoft/nvm（node v24.19.0，前端构建 `export PATH=/data/devsoft/nvm/versions/node/v24.19.0/bin:$PATH`）；Java 走 jenv/JAVA_HOME。
- 桌面壳 cargo check「Permission denied (os error 13)」根因：jlink/jmod 产物默认 0400/0444，被 tauri resources 拷入 staging 后覆盖写失败；修法 `chmod -R u+rwX desktop/src-tauri/resources desktop/src-tauri/target/debug/resources`。build-deb.sh 重做 runtime 后会复发，同命令再修；根治需脚本 jlink 后统一 chmod（未做）。

## 功能定案

- 词边界口径（2026-12-09 commit 20fe382）：containsKeyword 新增 isTechConnector——连字符/数字/下划线/点号贴边不算词边界，"ppt-master" 等技术词不再命中裸关键词（"ppt"/"deck"），汉字/空格贴边正常放行；同 commit 加 extractPptTopic 主题提炼。排查路由误判先查词边界口径再查排除守门。
- 「MCP 工具优先于内置，搜索除外」（2026-12-10）：McpFirstToolProvider 加 protectedBuiltinNames 豁免名单，AssistantRegistry 传 MCP_MERGE_PROTECTED_BUILTIN_TOOLS=Set.of("webSearch")——内置搜索带会话预算守卫+降级指引，不被 MCP 顶掉；RoutingSearchEngine 无可用引擎时给结构化配置指引。
- 前端聊天 loading 双指示器并存（2026-12-10，MessageItem.tsx/css）：meta 行三竖条 BarsSpinner（条件 !isUser && !content && isStreaming，有正文即消失）+ 气泡内 NineSpinner 九宫格占位，两态不重叠；streaming-cursor 角标已删。勿改回单一指示器方案。
- 记忆压缩「上下文粘滞」修复（2026-12-10，commit 0b487aa+b1c533f 已推 main）：keepFromFor 折叠边界护 pending 问答链（遇纯文本 AiMessage 即停防穿透历史回合）；sanitize 加 synthesizeUser 参数，记忆持久化传 false 防幽灵「继续。」UserMessage 落盘。测试坑：毫秒级单测里折叠会被「增量过小（MIN_SUMMARY_REGION_TOKENS=500）跳过 + SKIP_COOLDOWN_MS=5s 冷却」静默吞掉且零日志，工具对体量须 ≥500 tok；toolRounds fixture 自带 system 勿再手动加。
- 桌面版 Linux 粘贴图片修复（2026-12-16 commit 79caa8a 已推 main，实机验证通过）：根因是 WebKitGTK paste 事件的 clipboardData.items/files 对图片恒为空（WebKit bug 218519 + 2.52 回归 bug 325114，2.52.6 复现），修法是 InputArea.tsx handlePaste 空文件分支降级调 navigator.clipboard.read()。deb 里前端产物嵌在 Tauri 二进制内，验证安装版是否含修复不能 grep 二进制字符串（压缩后搜不到），看 /usr/bin/himate mtime 对版本。
- 项目级记忆功能（2026-12-16 commit 6704852+0d836e7 已推 main，已发版）：ProjectMemoryStore（memory/ 包）按项目目录实例化，单文件 16KB 上限+80% 软水位+超限先 dedupeExact 再重试；UserMemoryTools 用 @ToolMemoryId 自动路由——项目会话 saveMemory/rewriteMemory 落 {项目}/.agents/MEMORY.md，否则回落用户级（rewrite 与 save 同路由防跨文件误重写；目录不存在不建幽灵目录）；注入走 ProjectDocsReader.projectMemorySection（实时读，与 lessons 段并列），AssistantRegistry 零改动。注入与 recallProjectMemory 聚合 .agents/*.md（文件名升序、README.md 除外、单文件 64KB 上限、最多 6 文件/总预算 16000 字符）。

## 工程坑

- editFile/writeFile 偶发草稿残留落盘（2026-12-16 实证 3 次：重复行/占位符/拼接错乱），每次写完必须读回复核；同文件多处替换优先单条 editFile 逐个改，慎用 editFileBatch（AGENTS.md 已知坑复发）。
- PLAN-TASK-RAIL 活体联调抓出事件名 bug（2026-12-16 已修未提交）：HiMateService.java:2297 触发条件写死 "todo_write"，但 LangChain4j 用 Java 方法名注册工具，实际名是 "todoWrite"——SSE todo 事件从未推送过（GET 端点正常全靠工具落库）。修法：匹配 todoWrite || todo_write 双名兼容。教训：@Tool 方法名=运行时工具名，注释/文档里的 snake_case 口径不算数；同类触发点用 grep '"工具蛇形名"' 排查。验证环境：隔离 dev 实例（mvn spring-boot:run --server.port=18099 --himate.db.path=独立路径）+ 新设密码走 /auth/setup→login 拿 JWT；8080 dev 与桌面版共用 ~/.himate/db/himate.db（密码互通，agent token 不互通——各实例进程内随机生成）。
- 内嵌字体资源随 jar 静态路由分发（2026-12-16 commit d039b2f 已推 main，实机验证通过）：IBM Plex Sans + JetBrains Mono 可变字体（latin/latin-ext 子集共 132KB）放 frontend/src/assets/fonts/，@font-face 用相对路径引用，vite 产物 URL 编译成绝对路径 `/assets/xxx-hash.woff2` → 打进 jar 的 `BOOT-INF/classes/static/assets/`，桌面壳经后端静态路由分发（`http://127.0.0.1:18089/assets/...` 返回 200、字节数与源文件一致），不受 origin 漂移影响。CJK 靠 unicode-range 挡在字体外自动穿透系统中文字体栈——中文全量字体 5-15MB 嵌进 Tauri 二进制会拖慢打包，且任意中文聊天缺字回退会造成中英粗细不齐。可变字体单文件覆盖全部字重（wght 100-700/800），不按字重各存一份。
- 桌面壳端口漂移导致 localStorage 整库丢失的持久化方案（2026-12-16 commit 42bb500 已推 main）：壳按 18089 起顺延探测端口（上限 18098），换端口即换 origin，localStorage 分库存储（本机实测 18089/18090/33933 三库并存）→ 主题偏好与侧栏项目/分组开合态重启即回默认。修法：localStorage 降级为首帧缓存 + 服务端 app_config 为真源，双写（写操作同步 putConfig）并在登录后水合拉回（hydrateTheme 挂 ChatWindow 而非 App——App 层 effect 早于鉴权，401 不重试必拉空）；水合须带 dirty 守卫防止服务端旧值覆盖用户刚做的选择（与 Sidebar 折叠态同款）。未采用自定义 scheme 根治 origin（牵连同源 API 与桌面架构），字号/字体族/侧栏宽窄等偏好暂不迁移。
TodoCard 两级折叠语义定案（2026-12-16 实测通过）：`.todo-card__head` 点击收起整卡（132px 窄条，只剩标题）；`.todo-card__batch-meta` 点击只收当前批 items（范围更小，概要行与进度条保留）；历史批各有独立展开开关——三个状态互不干扰。batch-meta 已改原生 button（hover/focus-visible/aria-expanded 免费获得），行尾进度条 56×3px 圆角轨道在概要行右端，全部完成时填充转 success 绿。
聊天切会话跳底修复定案（2026-12-17 commit 4aaf627，浏览器实测通过）：MessageList.tsx 三层修法——①跳底结算循环固定跑满 20 帧、不因 dist=0 提前收工（layout effect 跑在浏览器布局前，首几帧量到的是 content-visibility 估算高度，实测空态期首跳落在 sh=652 估算窗口、首帧绘制后真实高度替换成 7455）；②消息首达（prevCount=0→N）走 settleToBottom 重开结算窗口（冷会话消息异步到达时 20 帧已耗在空态上）；③跳底后 1.5s 内落点未漂移（|ΔscrollTop|<4px）的 scroll 事件不翻 stick——根因是跳底触发的 scroll 事件派发可迟到（实测 115ms）越过 100ms 静默窗口，此刻真实高度已替换估算高度，距底>64 误判用户离底、stick 翻 false、结算循环提前终止。调试基建：kimi-webbridge CDP Page.bringToFront 恢复后台标签 rAF（hidden 标签 rAF 冻结）、Element.prototype scrollTop/scrollHeight defineProperty 探针抓写入时间线与调用栈。
2026-12-17 代码评审定案：当日 15 commit（b7861da^..HEAD，18 文件 +1041/−245）全部前端 UI 修复/增强，tsc+build+sessionOrder 自检全绿，0 阻断项。评审遗留 5 条低危记录：①ConfirmPanel footer 窄卡长文案换行挤压（建议 flex-wrap:wrap）；②sessionEnterTick remount 路径由 settleToBottom 防护（语义复核过）；③--shadow-card 暗色默认 0.25 与 4 亮色 0.05 覆写并存（一致性选择）；④200px 窄卡下 batch-meta 内进度条可能折行；⑤确认面板家族 SCSS 重写未在本机做三主题实机回归（发版前抽查）。教训：评审报告收尾阶段 token 涨满时输出会混入占位符残渣（finding2/发现修复等），必须重新输出干净版并降级未实测项为「推断」。