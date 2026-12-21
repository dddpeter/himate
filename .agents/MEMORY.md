# 项目记忆

HiMate（数字员工/智能助手）项目知识。构建红线见根目录 AGENTS.md（动手前先读它），此处存 AGENTS.md 未覆盖的定案与踩坑。团队共享、随 git 管理；修正或补充项目事实时调用 saveMemory（项目会话自动写入本文件），也可按主题拆 .md 文件放在 .agents/ 下（注入自动聚合）。

## 构建与环境

- 后端编译/测试必须显式 JDK 21：`JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn ...`（备选 /usr/lib/jvm/java-21-openjdk-amd64）。系统默认 java 是 JDK 25，与 Lombok 不兼容 → @Data getter 批量「找不到符号」（报错弥漫在无关文件）；见此类错误先查 JDK 版本。单测必须带 `-DargLine=-Djava.io.tmpdir=<backend/target>`，否则 @TempDir 全报错。
- 会话 shell（sh 非交互）不继承用户 zsh 完整 PATH，which 失败≠没装，按已知管理器路径找勿盲目 find：nvm 在 /data/devsoft/nvm（node v24.19.0，前端构建 export PATH=/data/devsoft/nvm/versions/node/v24.19.0/bin:$PATH）；Java 走 jenv/JAVA_HOME。
- 桌面壳 cargo check「Permission denied (os error 13)」：jlink/jmod 产物默认 0400/0444，tauri resources 拷入 staging 后覆盖写失败；修法 `chmod -R u+rwX desktop/src-tauri/resources desktop/src-tauri/target/debug/resources`。build-deb.sh 重做 runtime 后复发，同命令再修；根治需脚本 jlink 后统一 chmod（未做）。

## 功能定案

- 词边界口径（2026-12-09 commit 20fe382）：containsKeyword 新增 isTechConnector——连字符/数字/下划线/点号贴边不算词边界，"ppt-master" 不再命中裸关键词（"ppt"/"deck"），汉字/空格贴边放行；同 commit 加 extractPptTopic。排查路由误判先查此口径与排除守门。
- 「MCP 工具优先于内置，搜索除外」（2026-12-10）：McpFirstToolProvider 加 protectedBuiltinNames，AssistantRegistry 传 MCP_MERGE_PROTECTED_BUILTIN_TOOLS=Set.of("webSearch")——内置搜索带预算守卫+降级指引不被顶掉；RoutingSearchEngine 无引擎时给结构化配置指引。
- 记忆压缩「上下文粘滞」修复（2026-12-10，commit 0b487aa+b1c533f）：keepFromFor 折叠边界护 pending 问答链（遇纯文本 AiMessage 即停）；sanitize 加 synthesizeUser 参数，持久化传 false 防幽灵「继续。」落盘。测试坑：毫秒级单测里折叠会被「增量过小（MIN_SUMMARY_REGION_TOKENS=500）+ SKIP_COOLDOWN_MS=5s 冷却」静默吞掉且零日志，工具对体量须 ≥500 tok；toolRounds fixture 自带 system 勿手动加。
- 桌面版 Linux 粘贴图片修复（2026-12-16 commit 79caa8a，实机通过）：WebKitGTK paste 的 clipboardData.items/files 对图片恒空（bug 218519 + 2.52 回归 325114）；修法 InputArea.tsx handlePaste 空文件分支降级 navigator.clipboard.read()。deb 里前端产物嵌在 Tauri 二进制，验证安装版是否含修复不能 grep 二进制（压缩后搜不到），看 /usr/bin/himate mtime。
- 项目级记忆功能（2026-12-16 commit 6704852+0d836e7，已发版）：ProjectMemoryStore 按项目目录实例化，单文件 16KB 上限+80% 软水位+超限 dedupeExact 重试；UserMemoryTools 用 @ToolMemoryId 自动路由——项目会话 saveMemory/rewriteMemory 落 {项目}/.agents/MEMORY.md，否则回落用户级（rewrite 与 save 同路由防跨文件误重写；目录不存在不建幽灵目录）；注入走 ProjectDocsReader.projectMemorySection 实时读，AssistantRegistry 零改动。recallProjectMemory 聚合 .agents/*.md（升序、README 除外、单文件 64KB、最多 6 文件/总预算 16000 字符）。
- 插话气泡去重口径（2026-12-17）：interjected 是前端乐观气泡（本地 uid）+ persistAndSync 双写。①addInterjectedMessage 同文本幂等检查必须无条件生效（否则刷新后 map 复位 → 跨窗口广播无条件再加一条）；②未送达插话补发转正式消息前必须 dropInterjected 摘原气泡（否则双份固化落盘）。排查插话重复先查这两处。
- TodoCard 两级折叠语义（2026-12-16 实测通过）：`.todo-card__head` 收起整卡；`.todo-card__batch-meta` 只收当前批 items；历史批各有独立展开开关——三状态互不干扰。
- 聊天过程区 UI 定案（2026-12-18，plan docs/plans/2026-12-18-PLAN-CHAT-PROCESS-UI.md，已推 main）：①过程区与气泡地位等同，连续 ≥3 工具折成摘要；②旁白只在时间线显示一次，正文按 narrationDedup 剥前缀（不匹配即停，宁重复不丢），老消息无 timeline 保持全文；③流式无正文不渲染气泡壳，loading 独立一行，产物卡出现不算「回复已出」；④滚动跟随用 ResizeObserver 监听真实高度，无静置自动回底（用户上滑是打断），落点漂移 |Δ|<4px 判程序滚动残余；⑥叫停后在上一条用户气泡给重试入口（复用 requestRetry）。两处 TODO：终止提示纯前端不落库（跨刷新丢）、思考耗时无数据源。
- 内嵌字体随 jar 静态路由分发（2026-12-16 commit d039b2f）：IBM Plex Sans + JetBrains Mono 可变字体放 frontend/src/assets/fonts/，编译进 jar BOOT-INF 静态资源，桌面壳经后端静态路由分发，不受 origin 漂移影响；CJK 靠 unicode-range 挡在字体外穿透系统中文字体栈——中文全量嵌 Tauri 拖慢打包、缺字回退造成中英粗细不齐。
- 桌面壳端口漂移致 localStorage 整库丢失（2026-12-16 commit 42bb500）：壳按 18089 起顺延，换端口即换 origin，localStorage 分库 → 偏好重启即回默认。修法 localStorage 降级为首帧缓存 + 服务端 app_config 为真源，登录后水合拉回（hydrateTheme 挂 ChatWindow 而非 App——App 层 effect 早于鉴权 401 必拉空），水合带 dirty 守卫防服务端旧值覆盖新选择。字号/字体族/侧栏宽窄暂不迁移。
- 前端 UI 框架调研（2026-12-18，Peter 采纳）：不引完整 UI 框架（antd/MUI/shadcn 均否——与 455 令牌 + 9 主题块 + --ui-font-size 缩放体系冲突，AGENTS.md 禁 CSS-in-JS/Tailwind）；补无障碍 focus trap 用 Radix Primitives 无样式层单包（Dialog/Popover/Select 先试）。select option 主题色统一走 index.scss 全局规则 + 主题块 color-scheme。
- Hooks 策略闸（2026-12-18，commit 5bc5fdf）：Claude Code 兼容 hooks.json（用户级 ~/.himate + 项目级 .himate 两级合并，热重载 POST /hooks/reload）5 事件——SessionStart/UserPromptSubmit 回合门禁与 additionalContext、PreToolUse/PostToolUse 经 HookToolExecutor 装饰工具链最外层、Stop 审计挂 endRuntimeStream。语义：exit 2=deny、permissionDecision=allow/deny/ask、deny>ask>allow 合并、配置损坏降级 0 hook。updatedInput 改写（HookRewriteRegistry，TTL 1h/上限 1000）生效条件=总开关开+放行路径+工具∈REWRITABLE_TOOLS（shell 家族三件套），SSE tool_result 带 effectiveInput。
- ContextRing 双口径定案（2026-12-19，已 push main，0.3.21 部署）：占用 = contextTokens（最后一跳 input，服务端展示锚），成本 = turnCumulativeTokens（每跳累加 input+output，tooltip 注明「不代表占用」）；档案窗口缺失/非正时下发 FALLBACK_CONTEXT_WINDOW(256K)，1.5M 假水位实证=旧 jar legacy 估算把多跳累加当占用。

## 工程坑

- 【MessageList 切会话卡顿修复（2026-12-21，tsc+build 绿待提交）】主因：MessageList.tsx 无 selector 全量订阅 useChatStore()——后台会话流式 delta 每帧打列表重渲染（后台 delta 只写 messagesBySession 不动 messages，selector 化后对本列表不可见）；照 InputArea 先例改逐字段 selector + useShallow 合并 actions。次因：切会话冷加载 loadMessages 新引用让 MessageItem memo 全失效、每条重跑 react-markdown+hljs——MarkdownContent 包 memo（text 引用稳定跳过全量重解析）缓解。诊断口径：卡片流畅与否先查「后台流是否在打前台组件」+「冷加载是否让 memo 全失效」两处。
- 【OUTPUT_TRUNCATED 输出截断自动续跑（2026-12-21，已提交 d606435）】HiMateService onCompleteResponse 抽出 finishComplete——finishReason=LENGTH 且正文非空发 error("OUTPUT_TRUNCATED") 带 autoResumeExtras；首段截断才自动续（autoResumeSegment==null），续跑段再截断只发硬错误防无限接力；前端 useSSE 续跑白名单同 BUDGET_EXHAUSTED 档 20 段，MessageItem/FeishuCardStreamer 文案同档。streamToken 方法 300 行上限靠抽方法解决（Checkstyle 实拦一次）。
- 【PLAN 双执行（2026-12-19，已 push main）】①PlanArchiveService 回合收口 archiveIfPlan（plan 档+结束标记+≥200字+项目归属才落盘 docs/plans/），收口判定用 ChatModeService 回合模式快照（lockTurnMode/clearTurnMode 防中途切档误判），planNotices 独立槽位；②ChatResponse.builder 必须 aiMessage 非空；③MessageList 无静置自动回底，距底阈值 NEAR_BOTTOM_PX=64；④plan 存档复评验证后端 compile + 定向单测 21 例全绿、前端 tsc/build 通过。
- editFileBatch old_text 含「——」破折号时曾发生落盘拼接错乱（残渣混进 javadoc、选择器截断，CSS 容错不报错 build 照绿），改完必须 sed 读回复核落盘真实内容；大文件加代码先看 MethodLength 300 行上限（HiMateService streamToken 曾实拦）。
- 评审遗留低危清单（2026-12-17）：ConfirmPanel footer 窄卡长文案换行挤压（建议 flex-wrap）、--shadow-card 暗色 0.25 与 4 亮色 0.05 覆写并存（一致性选择）、200px 窄卡下 batch-meta 进度条可能折行、确认面板家族 SCSS 未做三主题实机回归（发版前抽查）。
- 桌面壳 WebKit 环境变量定案（2026-12-21，cargo check 通过未实机验证 GPU）：main.rs linux cfg 块 WEBKIT_FORCE_COMPOSITING_MODE=1（开 GPU 硬件合成，与 DISABLE_COMPOSITING 互斥勿同设），WEBKIT_DISABLE_DMABUF_RENDERER=1 保留黑屏兜底（实测无渲染异常可删它启用完整 DMABUF 路径）。排查桌面渲染问题先看这组变量。