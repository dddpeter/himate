**方案**：`loadImage` 改为「调视觉模型读图 → 返回文字描述」。图片字节只进视觉模型那一次请求，绝不进工具结果——不违反「图片不走文本通道」铁律。视觉模型取值：设置指定 > 当前会话模型 > 都没有则诚实拒绝。

# PLAN-LOADIMAGE-VISION

## 目标
1. `loadImage(imagePath, question?)`：路径校验 → 读图缩放 → 视觉模型 → 返回 ≤2000 字描述
2. 设置 → 运行环境新增「图片识别模型」下拉，留空 = 跟随当前会话模型（默认）
3. 提示词同步：模型见 `[image:/path]` 标签时改调 `loadImage`，不再引导用户开 visionPassthrough

## 步骤

### 1. 配置项（照 `classifyProfileId` 范式）
- `config/AgentTuningSettings.java`：加 `KEY_VISION_PROFILE_ID = "agent.vision.profile-id"`、volatile `visionProfileId`、`visionProfileIdOrDefault()`、`saveVisionProfileId()`；构造器启动读库
- `controller/RuntimeController.java`：`agentTuning()` 下发 `visionProfileId`；`putAgentTuning()` 解析 + 校验档案存在 + 保存。**不进** `needInvalidate`——工具调用期实时读，非 assistant 构建期参数

### 2. ImageTools 真读图
- `tools/ImageScale.java`：新增 `public static ImageContent imageContentOf(Path)`（20MB 上限 + `AttachmentMime.sniff` + `scaleIfNeeded`）；`HiMateService` 的 `MAX_IMAGE_BYTES / imageContentOf / mimeTypeOf` 收编过来，原方法改一行委托
- `tools/ImageTools.java`：
  - `loadImage` 加 `@ToolMemoryId Object memoryId`（取 sessionId）与可选参数 `question`；入口 `StopCheck.throwIfStopped`
  - 新增视觉依赖 `AgentTuningSettings / ModelProfileCatalog / ModelFactory / Function<String,ModelProfile> sessionProfile`；`@Autowired` 构造器经 `ObjectProvider<AssistantRegistry>` 懒取 registry（避开 AssistantRegistry ↔ ImageTools 循环依赖）；现有两个测试构造器不动（视觉依赖 null → 旧拒绝文案）
  - 解析顺序：设置档案 `catalog.findById` → 空则 `sessionProfile.apply(sessionId)` → 档案 `visionEnabled()==false` 或为 null → 诚实拒绝
  - `modelFactory.chatModelOf(profile, "none")`（同标题/推荐词做法，关思考）；请求 = `UserMessage[TextContent(提示词+question), ImageContent]`；结果截 2000 字；异常转短文案（复用 `describeVisionError` 口径）
  - `@Tool` 描述改为「用视觉模型读图，返回文字描述」
- `service/AssistantRegistry.java`：加 `public ModelProfile sessionProfileOf(String sessionId)`，与 `contextWindowOf` 同构（`resolveSessionProfile(profileIdBySession.get(sid), catalog, defaultProfile())`）

### 3. 提示词（`HiMateAssistant` + `StreamingAssistant` 两处同文）
- `ATTACHMENT_GUIDE` 图片条：改为「标签出现 = 画面不在眼前，调 `loadImage` 查看」
- 「图片回合判定规则」第二条：删「告知用户开 visionPassthrough / 不要反复调 loadImage」，改为「调 loadImage 按路径查看，不要凭空猜画面」；第一条（直注时严禁调）保留

### 4. 前端设置
- `types/index.ts`：AgentTuning 类型加 `visionProfileId: string`
- `components/Settings/SettingsRuntimeTab.tsx`：加 `visionProfileDraft`，load / 保存 / 保存后回填三处接线；新增「图片识别」分组一个 select（`跟随当前会话模型` + `profileOptions`），hint「loadImage 读图用；需支持视觉，当前会话模型不看图时在此指定」

### 5. 测试与验证
- `tools/ImageToolsTest.java`：旧 5 例保留（无视觉依赖 = 拒绝）；新增 4 例（mock `ModelFactory`/`ChatModel`）：①请求含 ImageContent + question ②返回模型文本 ③`vision=false` 档案不调模型直接拒绝 ④模型抛异常 → 短文案不含堆栈
- `cd backend && mvn -q compile`
- `mvn test -Dtest='ImageToolsTest,PromptToolBindingTest,AssistantRegistryTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
- `cd frontend && npx tsc -b --noEmit`
- 实机：设置选 magpie `glm-5.3-flash`（实证真视觉）→ 非直注档案新会话发图 → 模型调 `loadImage` 出描述；`llm_call_stats` 可见该次调用

### 6. 文档与提交
- `AGENTS.md` 飞书硬约束第三条：「loadImage 只做存在性校验」→「loadImage 经视觉模型返回文字描述，仍绝不返回图片字节」
- 两笔提交：`feat(tools): loadImage 接视觉模型真读图`（后端 + 测试 + 文档）、`feat(settings): 图片识别模型下拉`（前端）

## 风险
- **计费**：当前会话模型若在压平 base64 的网关（agnes 类），一次 loadImage = 一次大文本请求。该调用不进会话记忆、不会砖会话；设置里指定真视觉档案即规避
- **统计归属**：视觉调用在 langchain4j 工具线程发起，`llm_call_stats.session_id` 可能 NULL（ThreadLocal 不跨线程）——只影响统计不影响功能
- **循环依赖**：`ObjectProvider` 懒取，启动期不解析；测试构造器不传 registry 走拒绝路径
- **Checkstyle**：`putAgentTuning` 现 ~117 行，加 ~10 行仍在 300 内；新构造器 6 参 ≤ 7

---
<!-- HiMate plan 模式自动存档 · session 1797729849813-ebvvbh · 2026-12-20T09:48:15 -->
