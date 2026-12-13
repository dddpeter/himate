# PLAN-IMAGE-PIPELINE — 图片直注链路加固

- 日期：2026-12-13（定稿待实施）
- 代码基线：v0.2.84（9fddaa4，用户停止回收已上线）之后的工作区，文中行号均为当日核实值
- 调研依据：`D:\data\files\hermes-image-handling-research.md`（Hermes agent 图片四层防御机制深度调查）
- 形态：plan + 设计合一；分 R1~R3 三个实施阶段 + 1 个未来项

---

## 1. 背景与问题（三个实证案例）

| 案例 | 链路 | 现象 | 根因 |
|---|---|---|---|
| 图片理解1（2026-12-13） | cbcn 桥接（passthrough=0） | 模型对 `[image:path]` 标签幻觉"我能看到图"，输出英文思考独白 | 图根本没注入；系统提示未阻止模型谎称看到 |
| bigmodel coding 端点（2026-12-13） | `open.bigmodel.cn/api/coding/paas/v4`，passthrough=1 | 400 `{"code":"1261","message":"Prompt exceeds max length"}` | coding 端点把 image part 压平成 base64 文本，601KB 图 ≈62 万字符直超窗口 |
| agnes 网关（2026-12-12 探针） | image_url 直注 | 同一张 601KB 图按**文本计价** 62.7 万 token（书生网关 vision 计价仅 1024 token） | 网关表面接受 image_url，实际按文本计费 |

共性：**图片以超大 base64 进入上下文的那一刻就注定失败**——或超窗（1261）、或按文本计价烧穿预算、或压根没注入造成幻觉。v0.2.84 修的只是"停止路径 base64 滞留跨轮重放"这一条支线，入口三问（要不要缩、该不该注、网关配不配）均未设防。

## 2. 现状基线（2026-12-13 代码核实）

| 组件 | 位置 | 现状 | 缺口 |
|---|---|---|---|
| `ImageScale` | `tools/ImageScale.java`（120 行） | 长边 2000px 等比缩 + 超 5MB JPEG 质量阶梯重编码，解码失败 omission 原样返回 | **死代码**：`scaleIfNeeded`(L45)/`fromFile`(L117) 无任何生产调用方（仅 `ImageScaleTest` 引用；`fromFile` javadoc 自称"供 imageContentOf 调用"与现实不符） |
| `imageContentOf` | `HiMateService.java` L770-792 | 读字节 → `AttachmentMime.sniff` 嗅探 MIME → base64 构造 `ImageContent`；20MB 硬拒（L759） | **零图像域处理**：字节原样进 base64；无缩放、无尺寸感知、无预算判断 |
| 直注装配点 | `HiMateService.java` L573-589 | `profile.visionPassthroughEnabled()` 门（L573）→ path 标签与 image part 并存（L578-586）→ TextContent 居首（L588） | passthrough 开 = 无条件直注；唯一的调用点 `contents.add(imageContentOf(safe))`（L586） |
| 正常轮回收 | `AutoCompactingChatMemory.java` L502-507 | 模型出 AiMessage 当轮 `stripImageParts` 回收 base64 留 path 标签 | 已闭环（本轮使命完成即回收） |
| 停止/异常回收 | `HiMateService.java` L2217-2221、L2361-2367；`AssistantRegistry.evictSessionImageParts` | userStopped 分支兜底 `evictImagesAfterStop` | 已闭环（v0.2.84） |
| 驱逐策略 | `AutoCompactingChatMemory.evictImageParts`（L733）/ `stripImageParts`（L776） | 全量回收窗口内所有 image part，**不区分用户图与工具图** | 无 reserved 概念；无批量/锁存（Hermes #113517 级问题本仓库暂不成立） |
| 4xx 分诊 | `MessageSanitizer`（isContextOverflow / isMessageParamError / isRoundTripExhausted；`upstream_request_rejected` 非超限已被单测钉住） | 超限/参数错/轮次耗尽三分 | **无图片维度分诊**：1261、"is not a multimodal model"、"failed to decode image" 一律落入现有粗分类，压平网关与坏图不可辨识 |

## 3. 目标与非目标

**目标**
1. 任何经直注进入上下文的图片，像素与字节都在 provider 无损/友好区间内（源头压缩）。
2. 压平型网关在第一轮 4xx 后被自动识别并关闭该档案直注，用户得到明确指引，不再反复撞墙（分诊）。
3. 单轮直注图片总量有确定性预算门，超预算降级为 path 标签 + loadImage 按需重看（预算门）。
4. 缩放行为对模型透明：披露原始/最终尺寸与坐标系数。

**非目标（本期不做）**
- 不做阶梯批量驱逐 + 已退 id 锁存（Hermes 为 Anthropic 前缀缓存设计；HiMate 现用 OpenAI 兼容网关无前缀缓存，收益不成立）→ 记入 §8 未来项。
- 不做图转文辅助描述（loadImage 按需重看更省 token）。
- 不做 HEIC/AVIF/SVG 转码链（Java 侧需引第三方解码器，场景少；解码失败走既有 omission 口径）。
- 不动 `MAX_IMAGE_BYTES` 20MB 硬拒与 `AttachmentMime.sniff` 嗅探（现状已正确）。
- 不做自动重试轮（Hermes #21160 教训的反面：分诊后让用户重发，避免重试循环复杂化；`upstream_request_rejected` 误判教训已由单测钉住，不碰）。

## 4. 技术选型（成熟技术，零新依赖）

| 需求 | 选型 | 论证 |
|---|---|---|
| 图像解码/缩放/重编码 | JDK 内置 `javax.imageio.ImageIO` + `BufferedImage`（`ImageScale` 现成实现） | 零依赖、已在仓库、已有单测；明确**不引** Thumbnailator/Imgscalr——AGENTS.md 红线"不引入项目没用的框架"，且现有实现已覆盖需求 |
| 尺寸读取 | `ImageScale.decode` 已返回 `BufferedImage`，宽高现成 | 不需要 Hermes 式 32KB 头探针——HiMate 在**注入点单图处理一次**（可承受一次解码），不像 Hermes 每请求对几十张图分类（才需要零解码探针）。如实采用重方案，不过度移植 |
| base64 体量估算 | `java.util.Base64`：chars ≈ bytes × 4/3（向上取整） | 纯算术，无库；按 1 char ≈ 1 token 保守折算（agnes 实测 0.78，取 1.0 留余量） |
| 4xx 短语分诊 | 纯 `String.contains` 短语表（`MessageSanitizer` 既有模式） | 与现有 `isContextOverflow` 同构，沿用仓库分类器风格 |
| 档案级标记 | `AssistantRegistry` 内存 `volatile Set<String>`（key=profileId，会话/重启即失） | 与 Hermes `_image_rejecting_models`（内存集合）同口径；不落库——网关行为可能变化，误标可重启清除，保守 |

## 5. 总体设计：三层闸门 + 既有兜底

```
用户发图
  │
  ▼
[G1 源头压缩 R1] imageContentOf 内接 ImageScale：1568px / 字节阶梯 → 缩放披露写进 TextContent
  │
  ▼
[G2 预算门 R3] 装配点(L580循环)累计 base64 chars vs contextWindow×0.6 折算 → 超预算图不注，留 path 标签
  │
  ▼
[注入 UserMessage] ← 档案被 G3 标记压平则整段跳过（等效 passthrough=0）
  │
  ▼
[G3 网关分诊 R2] 4xx 短语三分诊：压平(标记档案+回收+告知) / 坏图(仅本次回收) / 真超限(既有 overflow 链路)
  │
  ▼
[既有兜底] 出 AiMessage → stripImageParts ｜ 用户停止 → evictImagesAfterStop（v0.2.84 已上线）
```

三层闸门分别回答：图该多大（G1）、该不该注（G2）、网关配不配（G3）。

## 6. R1 源头压缩（接线 ImageScale + 参数对齐 + 缩放披露）

### 6.1 改动点

1. **`ImageScale.java`**：
   - `MAX_EDGE_PX` 2000 → **1568**。依据：Anthropic 网关本就下采样到 1568px，超出部分零保真收益只烧字节（Hermes `vision_tools.py:358` 同款论证）；多数 vision 模型 2K 量级上限下 1568 是公共安全值。
   - `SOFT_MAX_BYTES` 5MB → **512KB 触发重编码**：601KB 级照片在文本计价网关即致命（agnes 62.7 万 token 实证），5MB 阈值形同虚设。重编码仍走既有 JPEG 质量阶梯 `{0.85, 0.7, 0.5}`；质量 0.5 仍超 512KB 时**接受结果不继续压**（omission 精神：不再为极限字节牺牲可辨识度，预算交给 G2 把关）。
   - `Scaled` record 扩展：`(bytes, mime)` → `(bytes, mime, Integer origW, Integer origH, Integer newW, Integer newH)`（未缩放时四个维度为 null）。仅供披露文案使用。
2. **`HiMateService.imageContentOf`（L770）**：`Files.readAllBytes` 后调 `ImageScale.scaleIfNeeded(bytes, mime)`，用返回字节/MIME 构造 `ImageContent`（原样保留 sniff 优先逻辑）。同时修正 `fromFile` javadoc（"供 HiMateService.imageContentOf 调用"——接线后成真）。
3. **缩放披露（装配点 L578-588）**：`imageContentOf` 改为返回小 record `InjectedImage(ImageContent content, String scaleNote)`；`scaleNote` 非空时追加进 tagged TextContent，文案对齐 Hermes `_build_scale_note`：
   `（图片已从 {ow}x{oh} 缩至 {nw}x{nh}；你报告的坐标请乘 {fx} 映射回原图）`
   多图逐条披露，TextContent 居首结构不变。

### 6.2 行为不变量

- 限内图（≤1568px 且 ≤512KB）字节零改动，G1 无感通过。
- 解码失败（损坏/不支持格式）原样返回 omission，交 provider 裁决——不在本地猜（既有口径，Hermes 同款）。
- GIF 等多帧格式：`ImageIO.read` 读首帧后重编码会丢动画——`scaleIfNeeded` 对 `image/gif` 直接 omission 原样返回（补一个类型判断，避免静默丢帧）。

### 6.3 验收

- `ImageScaleTest` 更新：1568px 断言替换 2000px；新增 512KB 阶梯用例、gif omission 用例、Scaled 维度字段用例。
- 手工验收：601KB/1024×1024 实测图（图片理解1 同款）直注后，llm_call_stats input_tokens 回到 vision 计价量级（≈1K 级而非 62 万）。
- `mvn test -Dtest='ImageScaleTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target` 绿 + `bash backend/devtest.sh` 推导集绿。

## 7. R2 压平网关分诊（4xx 三分诊 + 档案标记）

### 7.1 分诊规则（`MessageSanitizer` 新增两个静态判定）

| 短语表 | 命中示例 | 处置 |
|---|---|---|
| `_IMAGE_REJECTION_PHRASES` | "is not a multimodal model"、"does not support image input"、"Prompt exceeds max length"（1261）**且本轮有直注图** | 压平/拒图：标记档案 + 回收 + 告知 |
| `_IMAGE_CORRUPT_PHRASES` | "failed to decode image"、"image data ... not a valid image" | 坏图：仅回收本次，**不标记**（模型能看，只是这张坏了） |
| 均未命中 | — | 走既有分类（overflow/参数错/轮次耗尽），行为不变 |

关键裁定：1261 **只有在本轮确实直注了图片**时才归入压平类；纯文本轮的 1261 是真超限，走既有 `markContextOverflow` 链路。这避免重蹈 `upstream_request_rejected` 误判覆辙（该教训已有单测钉住，本改动同步补对称单测：`imagePresent` 与否分叉两例）。

### 7.2 标记与生效

1. `AssistantRegistry` 新增 `volatile Set<String> imageRejectiveProfiles`（key=profileId）+ `markImageRejective(id)` / `isImageRejective(id)`。
2. 装配点 L573 门条件扩为：`passthroughEnabled && !registry.isImageRejective(profileId)`——被标记档案自动走 text-only 分支（path 标签仍在，loadImage 通道完好）。
3. streamToken 错误分支：命中压平类且 `registry.isImageRejective` 未标记过 → 标记 + `evictSessionImageParts(sessionId)` + 向流内发一条可见提示（沿用现有 notify 通道）：
   `⚠️ 网关疑似压平图片输入（{错误摘要}），已对本档案关闭直注；图片保留为 [image:path] 标签可凭 loadImage 查看。看图请换支持视觉计价的档案（如实测书生）。`
4. 坏图类：只 `evictSessionImageParts`，提示"图片无法解码已从上下文移除"，不标记。

### 7.3 为什么不自动重试

Hermes 在分诊后原请求重发（剥离图片后重试）。HiMate 的流式回合涉及 SSE/多窗口/锁，自动重发复杂度高且 `upstream_request_rejected` 事故证明误判路径危险。**分诊后终止本回合 + 明确告知 + 用户重发**是等价体验、零循环风险的选择。

### 7.4 验收

- 新增 `MessageSanitizerTest` 用例：1261 带图/不带图两分叉、multimodal 短语、corrupt 短语、`upstream_request_rejected` 回归不破。
- `AssistantRegistryTest`：标记后装配点走 text-only、重启即失效（volatile 语义）。
- 手工验收：对 bigmodel coding 档案发图 → 第一轮 4xx 后收到告知，第二轮文本问答正常，档案列表无需手工改配置。

## 8. R3 注入预算门（确定性降级）

### 8.1 规则

装配点 L580 循环内累计：`estimatedChars += ceil(bytes × 4 / 3)`；预算 `budgetChars = contextWindow × 0.6`（tokens≈chars 保守折算；0.6 与压缩阈值挂钩公式同源，2b115a9 口径）。单图 `estimatedChars > budgetChars` → **该图不注入**（contents 不加 ImageContent），tagged 里该图标签行追加 `(图片过大未直注，可调 loadImage 查看)`。

### 8.2 与 G1 的分工

G1 管"单图物理尺寸"（provider 事实域），G2 管"单轮总量 vs 窗口"（会话事实域）。G1 之后一张 1568px JPEG 约 300-500KB ≈ 40-67 万 chars，小窗口档案（如 32K）单张即超预算——G2 兜住；大窗口档案正常直注。两闸串联后，"第一发就超限"在数学上不可能到达 provider（除非网关压平，由 G3 兜底）。

### 8.3 依据来源

`contextWindow` 取当前会话模型档案字段（`model_profiles` 表已有，`AssistantRegistry` 可达）；拿不到时（null/0）**跳过预算门放行**——估算不可信时宁可信 provider 的 4xx（G3 兜底），不误杀正常直注。与"删除 OutboundBudgetTrimmer：估算不可信"的历史口径不冲突：那条砍的是**截断注入**（半截 base64 是错误封装），本门是**整图级取舍**（注或不注，无中间态）。

### 8.4 验收

- 单测：小窗口 + 大图 → 不注入且标签带说明；大窗口 + 同图 → 正常注入；contextWindow 缺失 → 放行。
- 手工：32K 窗口档案发 601KB 图 → 模型收到纯文本标签，调 loadImage 成功重看。

## 9. 未来项（本期不实施，记录在案）

- **用户图 reserved**：`evictImageParts` 区分用户图（保留）与工具图（可退）——待 HiMate 出现工具自产图（截图类工具）后才有真实收益，届时连同批量驱逐+锁存一起评估。
- **压缩期历史清理三规则**（Hermes `_strip_historical_media`）：HiMate 压缩已有锚点保留区机制，图片在保留区不可折叠是**设计使然**（直注图当轮即回收，留存区图极少），暂无对应需求。
- **档案级视觉计价探测**：发 8×8 探针图按 token 用量自动判压平（AGENTS.md 已证 8×8=64 token 探针仅对小图有效，不可外推大图，价值有限）。

## 10. 实施与发布

| 阶段 | 内容 | 规模 | 提交 |
|---|---|---|---|
| R1 | ImageScale 接线 + 1568/512KB + 披露 | 2 文件 + 测试，≈1h | `feat(image): 直注前源头压缩与缩放披露` |
| R2 | 4xx 三分诊 + 档案标记 | 3 文件 + 测试，≈2h | `feat(image): 压平网关分诊与档案标记` |
| R3 | 注入预算门 | 1 文件 + 测试，≈1h | `feat(image): 直注预算门与过大图降级` |

- 每阶段独立可发布、独立回滚（revert 单提交即可，三层互不依赖运行时开关）。
- commit 前跑 `bash backend/devtest.sh`（分级规则）；R2 涉及 MessageSanitizer 属共享基座，devtest 自动升级全量时接受。
- 版本推进随各阶段 version up 提交（仓库惯例）。

## 11. 风险与开放问题

| 风险 | 缓解 |
|---|---|
| 1568px 对超高分辨率截图（医片/报表细节）降质 | 披露文案让模型知情；真需要细节时用户可裁剪后重发（区域裁剪工具列入未来项评估）；GIF omission 保证不丢动画 |
| 1261 误判（真超限被当压平） | 带图前置条件 + 只在未标记时标记一次 + 重启即清；误标代价 = 该档案退回 path 标签模式（功能不砖死） |
| 预算门低估（网关按文本计价且系数 >1 char/token） | 折算系数已取 1.0 保守值；压平类 4xx 有 G3 兜底闭环 |
| ImageScale 解码 OOM（超大像素图） | 20MB 硬拒在前（L773）；BufferedImage 解码 20MB JPEG 峰值内存可控（≈ 数百 MB 峰值，单机场景可接受）；如遇实炸再加像素数前置检查 |
| 与并行开发冲突 | 工作区他人改动不代提；R1/R2/R3 触碰文件集（ImageScale/HiMateService/MessageSanitizer/AssistantRegistry）动手前后复查 git status |
