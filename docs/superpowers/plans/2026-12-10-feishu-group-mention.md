# 实现计划：飞书群聊 @机器人 触发回复

实现飞书通道的群聊被 @ 处理：群聊消息被 @机器人 时进聊天链路回复，未 @ 时静默丢弃。开关默认关，群聊必须配置 chat 白名单才响应（fail-closed）。

## 愿景与背景

- HiMate 渠道网关（`backend/src/main/java/top/dddpeter/himate/channel/`）目前仅支持飞书 p2p：`FeishuChannel.onReceive` L366 硬编码 `boolean mentionMe = "p2p".equals(chatType)`，`ChannelInboundDispatcher.allowed()` L594 对群聊一律拒绝——机器人被拉进群聊后，@ 它不会触发任何回复。
- 目标行为：群聊里 @机器人 的消息（含命令「停止/新建」）等同 p2p 消息处理；未 @ 的群聊消息静默忽略；既有 p2p 行为零变化。

## 架构与技术栈

- 后端 Spring Boot 3.4 + LangChain4j（Java 21），飞书官方 SDK `com.lark.oapi`（WS 长连接收 `im.message.receive_v1`）。
- 既有链路：`FeishuChannel.onReceive`（解析事件→InboundMessage→通知 listener）→ `ChannelInboundDispatcher`（命令路由→白名单→绑定解析→HiMateService 聊天→流式卡片或同步引用回复）→ `ChannelBindingRegistry`（SQLite 绑定表 + 补投递游标）。
- 前端 React 18 + Vite：设置 → 渠道页（SettingsChannelTab）。

## 规格路径

无独立设计文档，设计决策内嵌于本计划（brainstorming 对话已完成，HARD-GATE 已过）。

## 设计决策（已定，实施者照做不重议）

1. **触发条件（群聊四门）**：`chatType=group && mentionMe && cfg.groupMentionEnabled() && chat 白名单命中`；sender 白名单沿用既有语义（非空须命中）。**群聊 chat 白名单空名单 = 拒绝**（与 p2p「空=全允许」刻意不同：机器人加了群就应答风险高，fail-closed）。白名单命中逻辑复用 `lower()` 现有实现。
2. **机器人身份识别**：`GET https://open-apis bot/v3/info`（Bearer tenant_access_token）取机器人 open_id，按凭证指纹缓存（对齐 `api()` L287 模式）；识别方式 = 事件 `mentions[].id.open_id` 命中机器人 open_id。**拿不到 open_id = 群聊一律不响应（fail-closed）+ warn 日志**。端点与响应结构（`{"code":0,"bot":{"open_id":...}}`）实施时以官方文档为准核对。
3. **文本处理**：群聊消息 text 剥离 `@_user_N` 占位符（正则 `@_user_\d+` 全局替换后 trim；注意 `@_user_10` 与 `@_user_1` 的边界——正则带 `\d+` 天然覆盖）。p2p 不剥。
4. **补投递**：群聊绑定跳过补投递（历史拉取 API 无可靠 mentions 字段，重放群聊闲聊无意义且有风险）。`channel_bindings` 表加 `chat_type TEXT` 列（复用 `addColumnIfMissing` L50 基建）。
5. **开关默认关**：`Config` 新增 `Boolean groupMention`，`groupMentionEnabled()` = `groupMention != null && groupMention`（null=旧配置=关）；save 时 null = 沿用当前值（镜像 streaming L67-68 逻辑，防表单回写翻开关）。
6. **流式卡片**：群聊沿用现有 FeishuCardStreamer 路径，代码不分支；群聊卡片样式列入手工实测验收点。
7. **门控收口单点**：群聊判定全部在 `Dispatcher.allowed()` 静态函数内完成；`FeishuChannel` 只负责如实上报 `mentionMe` 与干净 text。`dispatch()`/`catchUpOne` 调用点不改（双保险：补投递群绑定已在源头跳过）。

## 全局约束

- **JDK 21 显式声明**（系统默认 java 是 25，Lombok 不兼容）：所有 mvn 命令带 `JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1` 前缀。
- **单测必须带** `-DargLine=-Djava.io.tmpdir=/works/workspace/ai/himate/backend/target`，否则 @TempDir 全报错。
- 编译验证：`cd /works/workspace/ai/himate/backend && JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 mvn -q compile`（validate 阶段跑 Checkstyle，违规即失败；主代码方法名沿用英文、中文注释，与现状一致）。
- commit 前跑 `JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 bash backend/devtest.sh`（按 diff 推导受影响测试）。
- 前端构建：`cd frontend && export PATH=/data/devsoft/nvm/versions/node/v24.19.0/bin:$PATH && npm run build`。
- **并行工作区**：动手前 `git status` 复查。当前工作区有他人未提交改动（memory/*、SettingsCronTab、SettingsDrawer.css、**frontend/src/api/client.ts**、未跟踪的 docs/plans/2026-12-10-PLAN-UNIFIED-RUNTIME-STATE.md）。任务 6 要动 client.ts——实施到该任务时若 client.ts 仍未提交，只追加字段不回滚他人 hunk，且 commit 只 add 本任务相关文件；拿不准就先做后端任务（1-5）并此处暂停询问用户。
- 提交纪律：中文 conventional commits（feat(channel): …），一任务一 commit，不混主题。
- 不提交 logs/、dist/、.zcode/。

## 审查重点（自审清单）

- mention 门只收口在 `allowed()` 一处，`FeishuChannel` 不做第二道判定（单一事实源）。
- 所有 fail-closed 路径：bot open_id 拿不到、chat 白名单空、chatType 非法值（非 p2p/group）。
- `@_user_10` 不被 `@_user_1` 误剥（测试断言覆盖）。
- p2p 回归：既有白名单/命令/补投递测试全绿且语义未变。
- `channel_bindings` 迁移不破坏既有数据（addColumnIfMissing 幂等）。

---

## Task 1：Config 加 groupMention 字段并贯通配置链路

**文件**：
- `backend/src/main/java/top/dddpeter/himate/channel/FeishuSettings.java`：L35 `Config` record 在 `streaming` 后加 `Boolean groupMention`；L40 旁加 `public boolean groupMentionEnabled() { return groupMention != null && groupMention; }`；save()（L63-85）镜像 streaming 的 null-沿用逻辑构造新 Config；`normalize` 调用处与实现同步带上该字段（动手前先读 normalize 全文，跟随其对 streaming 的处理方式）。
- `backend/src/main/java/top/dddpeter/himate/controller/ChannelController.java`：L59-66 Config 构造处按 `body.containsKey("groupMention")` 解析（镜像 streaming L62-64 写法）。
- `backend/src/main/java/top/dddpeter/himate/channel/ChannelManager.java`：status()（L109 旁）`out.put("groupMention", cfg.groupMentionEnabled())`。
- 既有构造点适配（编译器会全部揪出）：`ChannelController` 1 处 + 测试 8 处（FeishuChannelTest 3 处、ChannelInboundDispatcherTest 5 处），一律补 `Boolean.FALSE` 或按测试语义给值。

**步骤**：
1. 先改测试：在 `ChannelInboundDispatcherTest` 末尾新增 `群聊开关缺省与沿用()`：null→`groupMentionEnabled()` 为 false；Boolean.TRUE→true；save 传 null 沿用旧值（参照 FeishuChannelTest L233-236 的 streaming 沿用测试写法，用 `@TempDir` 落 FeishuSettings 实例）。
2. 跑 `mvn test -Dtest='ChannelInboundDispatcherTest,FeishuChannelTest'`（带 JAVA_HOME + tmpdir 参数），确认编译失败（record 构造点参数不匹配）与新测试红。
3. 最小实现：record 加字段、accessor、save/normalize/Controller/Manager 贯通、8 处构造点补参。
4. 同一命令复跑至绿。
5. commit：`feat(channel): 飞书配置加群聊@开关 groupMention 字段贯通`

## Task 2：FeishuChannel 静态纯函数（mention 判定 + 占位符剥离 + bot open_id 解析）

**文件**：`backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java`、`backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelTest.java`

**步骤**：
1. 动手前先确认 SDK getter：`grep -r "getMentions" backend/ 或查 lark-oapi 依赖 jar 内 `P2ImMessageReceiveV1` 相关类（MentionEvent/getId/getOpenId/getKey 具体类名以依赖为准），必要时 `mvn dependency:sources` 后 grep sources。**本计划的 mentions getter 名是按飞书 SDK 惯例推断，实施时必须核实**。
2. 先写失败测试（仿 L24-76 extractText 测试风格）：
   - `群聊mention命中机器人()`：mentions 列表含 `id.openId == "ou_bot"` → `isBotMentioned(mentions, "ou_bot")` 为 true；
   - `群聊mention非机器人()`：只有其他人的 open_id → false；
   - `mentions空或botId空()`：null/空列表/blank botId → false（fail-closed）；
   - `剥mention占位符()`：`"@_user_1 你好"` → `"你好"`；`"@_user_10 帮我"`（边界）→ `"帮我"`；`"@_user_1 看 @_user_2 这个"` → `"看  这个"`（多人提及剥空，多余空格容忍）；无占位符原样返回。
   - `botInfo响应解析()`：`extractBotOpenId` 静态函数吃 `{"code":0,"bot":{"open_id":"ou_x"}}` → `"ou_x"`；code≠0 / 结构异常 → null。
3. 最小实现（全部 static 包可见，对齐 extractText/isAttachmentType 惯例）：
   - `static boolean isBotMentioned(List<X> mentions, String botOpenId)`（X 为 SDK mention 类型）；
   - `static String stripMentionPlaceholders(String text)`；
   - `static String extractBotOpenId(String body)`。
4. 跑 `mvn test -Dtest='FeishuChannelTest'` 至绿。
5. commit：`feat(channel): 飞书mention判定与占位符剥离纯函数`

## Task 3：bot open_id 惰性获取与 onReceive 接线

**文件**：`FeishuChannel.java`

**步骤**：
1. bot open_id 网络层（模式照抄 precheckError L184-205 + api() L287 指纹缓存）：
   - 字段：`private volatile String botOpenId; private String botOpenIdKey;`（key=appId:secret 指纹）；
   - `private String botOpenId()`：指纹命中直接返回；否则用 tenant_access_token（可从 precheck 同款 token 端点取——先读 precheckError 全文，若其 token 获取是私有逻辑则抽 `fetchTenantToken` 复用）调 bot/v3/info，成功缓存、失败 warn 返回 null 并**不缓存失败**（下次重试，但同指纹 60s 内节流防重试风暴——简单静态 lastFailAt 时间戳即可）。
2. onReceive 接线（L359-369，只动这两行逻辑）：
   ```java
   boolean p2p = "p2p".equals(chatType);
   boolean mentionMe = p2p || (isBotMentioned(msg.getMentions(), botOpenId()));  // getter 名以 Task 2 核实为准
   String text = isAttachmentType(msgType) ? "" : extractText(msg.getContent());
   if (!p2p) { text = stripMentionPlaceholders(text); }
   ```
   删除 L366 旧注释，新注释写明群聊 @ 判定口径与 fail-closed 语义。
3. 验证：`mvn -q compile` + `mvn test -Dtest='FeishuChannelTest,ChannelInboundDispatcherTest'` 全绿（onReceive 本身不单测，编排层靠静态函数已测 + Task 5 的门控测试覆盖）。
4. commit：`feat(channel): 群聊消息真实mention判定接入事件解析`

## Task 4：channel_bindings 加 chat_type 列，补投递跳过群聊

**文件**：`ChannelBindingRegistry.java`、`ChannelInboundDispatcher.java`、对应两个 Test。

**步骤**：
1. 先写失败测试（`ChannelInboundDispatcherTest`）：
   - `补投递跳过群聊绑定()`：把 catchUp 的跳过判定抽成包可见静态函数 `static boolean catchUpEligible(String chatType)`（或对 catchUpOne 的 chatType 过滤参数化后直接测该纯函数），断言 "group"→false、"p2p"→true。
   - 若现有测试直接测 catchUpOne 私有路径，允许把 chatType 过滤放在 `catchUpMissed` 循环内（L206-215）：从绑定行取 `chat_type` 列，非 p2p 跳过并 debug 日志。
2. 实现：
   - `ChannelBindingRegistry.run()`：`addColumnIfMissing("chat_type", "TEXT")`（L44-45 旁）；
   - `bind()` 加参 `String chatType`，INSERT 带列；
   - `catchUpMissed()` 循环里 `!"p2p".equals(row.get("chat_type"))` → continue（旧行 chat_type 为 null 时：查不到类型按跳过处理，warn 一次提示重新绑定补全——绑定表是运行时重建成本低）；
   - `bind()` 调用点（dispatcher 内建会话处，grep `bindings.bind(` 定位）传 `msg.chatType()`。
3. 复跑测试 + `mvn -q compile` 至绿；顺手确认 status() 的 bindings 列表（L115 `bindings.list()`）SELECT 带上新列（list() 的 SQL 加 chat_type）。
4. commit：`feat(channel): 渠道绑定记录聊天类型，补投递跳过群聊`

## Task 5：Dispatcher.allowed() 群聊门（核心任务）

**文件**：`ChannelInboundDispatcher.java` L588-599、`ChannelInboundDispatcherTest.java` L123-150。

**步骤**：
1. 先改测试（保留既有 p2p 断言原样，改写一条 + 新增群聊组）：
   - L144-146 `"群聊一期直接拒"` 改写为 `"群聊未@拒"`：cfg 开关开 + group + mentionMe=false → false；
   - 新增 `群聊mention放行与拦截()` 组（≤5 个断言一组）：
     - 开关开 + group + mentionMe=true + chats=[oc_1] 命中 + senders 空 → **true**（核心放行路径）；
     - 开关关（groupMention=false 与 null 各一）+ group + mentionMe=true → false；
     - group + chat 白名单空名单 → false（fail-closed，与 p2p 空名单语义刻意不同，注释写明）；
     - group + chats 命中但 senders 非空不匹配 → false；
     - chatType 非法值（"external"）→ false。
2. 实现 allowed()：
   ```java
   static boolean allowed(FeishuSettings.Config cfg, InboundMessage msg) {
       boolean p2p = "p2p".equals(msg.chatType());
       boolean group = "group".equals(msg.chatType());
       if (!p2p && !(group && msg.mentionMe() && cfg.groupMentionEnabled())) return false;
       if (group && lower(cfg.allowedChatIds()).isEmpty()) return false; // 群聊白名单必配
       // 既有 sender/chat 双名单逻辑不变（空名单全允许仅对 p2p 成立）
       ...
   }
   ```
   注意 `lower()` 已有实现（读 allowed 附近确认），空名单判定用现成集合方法。
3. 复跑 `mvn test -Dtest='ChannelInboundDispatcherTest'` 至绿，再跑 `FeishuChannelTest` 回归。
4. commit：`feat(channel): 群聊@机器人触发门控（白名单必配，默认关）`

## Task 6：前端设置页群聊 @ 开关

**文件**：`frontend/src/api/client.ts`（L744-748 `FeishuStatus` 加 `groupMention: boolean`；L763-768 patch 参数类型加 `groupMention?: boolean`）、`frontend/src/components/Settings/SettingsChannelTab.tsx`（镜像 streaming 开关：status 加载回填 L38-41、保存 payload L62-66、新增 Switch 控件——动手前读该文件找到 streaming 开关的渲染位置照抄结构）。

**步骤**：
1. 读 SettingsChannelTab.tsx 现有 streaming 开关实现。
2. 照抄加 groupMention 开关（label：「群聊 @ 触发」，说明文案：「群聊里 @机器人 才会回复；需先在群聊白名单里配置该群（保存后生效）」）。
3. `npm run build`（PATH 带 nvm node v24）至绿。
4. **client.ts 归属复查**（见全局约束）：若他人改动仍未提交，只追加不回滚。
5. commit：`feat(channel): 设置页加飞书群聊@开关`

## Task 7：README 与手工实测清单

1. README.md 渠道功能相关行补一句群聊 @ 能力（grep「飞书」定位段落；改动公开行为需同步 README 是 AGENTS.md 约定）。
2. commit：`docs(channel): README 补群聊@触发说明`
3. **手工实测（真机飞书，构建桌面版或 dev 起后端）**：
   - [ ] 群里 @机器人 提问 → 正常回复（流式卡片开启时走卡片）；
   - [ ] 群里不 @ 说话 → 无任何反应；
   - [ ] 群聊白名单外的群 @ 机器人 → 无反应；
   - [ ] @机器人 发「停止」「新建」命令 → 命令生效；
   - [ ] 开关关掉后 @ 机器人 → 无反应；
   - [ ] p2p 全流程回归（提问/命令/重启补投递）不变；
   - [ ] 机器人重启后群聊绑定不重放历史消息。

## 完成标准

- `JAVA_HOME=/data/devsoft/jdk-21.0.12.1+1 bash backend/devtest.sh` 全绿；`npm run build` 绿；手工实测清单勾完。
- 全程 6 个 commit（Task 1-6 各一 + docs 一），主题干净不混提。
