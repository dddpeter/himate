# DESIGN-FEISHU-ATTACHMENTS-V2：附件统一路径标签 + 工具按需读

> 2026-12-12 制定。来源：picoclaw（`D:/code/picoclaw`）vs himate 飞书附件处理全链路对比。
> 前置改动：`2026-12-12-PLAN-FEISHU-STABILITY-REPAIR.md` 批次 2 已把图片切到路径标签路线（`buildMultimodalMessage` + `ImageTools.loadImage`）。
> 本文在此基础上把**非图文件**也纳入同一路线，并统一附件安全边界。
> **代码已落地，2026-12-12 完成，319 个 channel+service 测试全绿。**

---

## 一、问题诊断

### 1.1 himate 当前架构（分流式）

```
飞书入站消息
  │
  ├── ChannelInboundDispatcher.downloadResource()     ← 下载 + AttachmentMime 嗅探 + 黑名单 + 25MB 过滤
  │                                                     安全边界完整 ✓
  │
  ├── 按 MIME 分流到 ChatRequest.Attachment
  │     type="image"   type="pdf"/"docx"/...   type="audio"/"media"
  │         │                │                        │
  │         ▼                ▼                        ▼
  │   视觉链路          docAttachments() 里         直接跳过 ← 批次 2 改
  │   （buildMulti-     parseDocument()           （提示"暂不支持"）
  │    modalMessage）   解析文本拼进 user message
  │
  └── HiMateService 分场景处理
       handleImageChat()   →   chatWithImage()    （图片理解）
       chat()              →   含文档附件文本注入   （普通聊天）← 批次 1 改
       SIMPLE_CHAT/RESEARCH → 附件完全丢失         ← 批次 1 改
```

**两个结构性问题**：

1. **Service 层硬分流卡死扩展**。加一种新格式（Markdown、CSV、SQL 脚本、数据库 dump）= 改 dispatcher + 改 service + 加 parser。成本线性增长。
2. **`parseDocument()` 一刀切**。PDF/Word/PPT 还行，zip/csv/json/py 脚本等走 parser 要么解析失败（错误文本塞进 user message 尾部），要么解析出的文本质量差但被直接注入。模型拿到的是 parse 的结果，看不到原始文件——模型自己无法决定要不要 grep、要不要 head、要不要看二进制。

### 1.2 picoclaw 当前架构（统一入口）

```
飞书入站消息
  │
  ├── downloadResource()     ← 下载（无 AttachmentMime 过滤、无黑名单、无上限）
  │
  ├── 统一存 MediaStore → media://xxx 引用
  │     image/file/audio/media 不区分
  │
  ├── InboundMessage.Media = ["media://xxx"]
  │     Content 注入 [image:/path] / [audio:/path] / [file:/path] 标签
  │
  └── AgentLoop.resolveMediaRefs()
        user msg → 路径标签注入 Content（不清 Media）
        tool msg → base64 encode + 合成 synthetic user message
  
  模型按需调工具：
    [image:/path] → loadImage() 读 data URL
    [file:/path]  → readFile / grep / executeCommand
    [audio:/path] → （无 load_audio 工具，跳过）
```

**picoclaw 的核心洞见**：**不在后端替模型做决定**。后端只负责存文件 + 给路径 + 给 MIME，模型自己决定怎么处理。

### 1.3 两者核心差异

| 维度 | himate 分流式 | picoclaw 统一式 |
|---|---|---|
| 后端是否替模型读文件 | ✅ parseDocument 自动读进 user message | ❌ 只存路径，模型自己读 |
| 加新格式成本 | 高（改 dispatcher + service + 加 parser） | 低（加对应工具，入口零改动） |
| 安全边界 | ✅ AttachmentMime 嗅探 + 可执行黑名单 + 25MB + 群聊 @ 门槛 | ❌ 无 |
| DOCQA 链路 | ✅ parseDocument 适配（专用"文档问答"场景） | ❌ 无此链路 |
| 模型自由度 | 低（后端已把文件解析成文本塞进去） | 高（模型自己决定 grep/read/head） |
| 工具结果图片 | ❌ 无 | ✅ tool block 结束后自动 base64 + synthetic user message |

---

## 二、设计：统一路径标签 + 安全边界前置 + DOCQA 保持分流

### 2.1 架构总览

```
飞书入站消息
  │
  ├── ChannelInboundDispatcher 【安全边界层——保留不动】
  │     downloadResource()           — API 下载
  │     AttachmentMime.sniff()       — magic bytes 嗅探
  │     isBlockedFile()              — 可执行黑名单拒收
  │     > 25MB / 群聊未 @            — 拒收或跳过
  │     resolveAttachmentType()      — 嗅探优先扩展名，分类为 image/audio/video/file
  │     storeWithName()              — 保留原名落盘
  │
  ├── 统一组装 ChatRequest.Attachment
  │     （type="image"/"audio"/"video"/"file" 固定分类值）
  │
  ├── HiMateService 【链路分流层——改】
  │     CHAT / RESEARCH 家族
  │       messageWithTags() → 【统一路径标签注入】
  │         image → [image:/abs/path]
  │         file  → [file:/abs/path]
  │         audio → [audio:/abs/path]
  │         video → [video:/abs/path]
  │         safeFilePath() 统一做路径穿越 + 存储根目录校验
  │
  │     DOCQA 家族
  │       answerAboutDocument() → 【保持 parseDocument 分流不变】
  │         专用"文档问答"场景，路由明确，后端自动解析是合理的
  │
  └── AssistantRegistry 【工具层——加】
        DocumentTools.parseDocument()  （已有 @Tool，批次 5 补 CHAT/RESEARCH 注册）
        ImageTools.loadImage()          （已落地，批次 2）
        FileTools.readFile() / grep()   （已有）
        ShellTools.executeCommand()     （已有，模型自己决定用 grep/head/xxd）
```

### 2.2 为什么保留安全边界？

picoclaw 无安全过滤（它假设用户不会发 exe）。himate 不能这么做——**桌面端 + 中文用户群**，飞书里混入可执行文件是真实威胁。

`AttachmentMime` 的四件套（黑名单扩展名列 + magic bytes 嗅探 + 25MB 上限 + 群聊 @ 门槛）是 himate 的硬安全资产，**必须保留不动**。

### 2.3 为什么 DOCQA 不跟 picoclaw？

picoclaw **没有专用 DOCQA 链路**。它的 tool result 直接喂模型，模型自己理解文件内容。himate 的 DOCQA 路线是 parseDocument → 分段 → 向量化 → 检索问答——这是一个**专门优化过的、路由明确的场景**（用户意图就是"问答文档"，不是"聊天里夹个 PDF"）。

DOCQA 保持后端自动 parseDocument 是合理的：意图明确 → 后端做 heavy lifting → 前端 UI 也知道这是问答模式。

只有 CHAT/RESEARCH 家族（普通聊天里夹附件）才切 picoclaw 路线。

---

## 三、实际改动清单（已落地）

### 批次 1：附件统一路径标签 + safeFilePath 通用化（核心）✅

**文件**：`HiMateService.java`

**实际改动（比设计范围大，因为发现 SIMPLE_CHAT/RESEARCH 链路原完全丢失附件）**：

1. `safeImagePath(String)` → **重命名**为 `safeFilePath(String)`，日志通用化（不再写"图片路径穿越"），签名不变——所有附件类型（image/file/audio/video）统一用这一套路径安全校验
2. `buildMultimodalMessage()` 去掉 `docAttachments` 循环里的 `parseDocument()` 自动调用，改为调统一 helper `appendAttachmentTags()`
3. 新增 `appendAttachmentTags(String text, ChatRequest request)`：按 `AttachmentType.of()` 分类注入 `[image:...] / [file:...] / [audio:...] / [video:...]` 路径标签
4. 新增 `messageWithTags(ChatRequest request)`：text null 兜底 + 调 `appendAttachmentTags`
5. 新增 `allAttachments(ChatRequest request)`：attachments 优先，旧单字段 filePath/fileType 兜底
6. 新增 `enum AttachmentType`：分类 IMAGE/AUDIO/VIDEO/FILE，支持固定分类值 + 旧扩展名回退（兼容历史重发场景）
7. **handleSimpleChat / handleResearch / 流式 simple chat / 流式 research** 4 处全部改为调 `messageWithTags(request)` 替代 `request.getMessage()`

### 批次 2：ChannelInboundDispatcher audio/media 不再跳过 ✅

**文件**：`ChannelInboundDispatcher.java`

**改动**：

1. 去掉 `if ("audio".equals(att.msgType()) || "media".equals(att.msgType())) continue` 硬跳过
2. 新增 `isAudioMime(String)` / `isVideoMime(String)`（类比既有的 `isImageMime`）
3. 新增 `resolveAttachmentType(String mime, String msgType)`：嗅探优先、msgType 回退，返回固定分类值 `image / audio / video / file`
4. `ChatRequest.Attachment.setType()` 改为 `resolveAttachmentType(mime, att.msgType())`，不再用扩展名当 type
5. `defaultAttachmentPrompt()` 保持原样不变（之前改动测试失败已回退）

### 批次 3：System prompt 附件标签指引 ✅

**文件**：`HiMateAssistant.java` + `StreamingAssistant.java`

**改动**：

1. HiMateAssistant 新增共享常量 `ATTACHMENT_GUIDE`：说明 `[image:] / [file:] / [audio:] / [video:]` 四类标签的含义与对应工具（loadImage / readFile / grep / parseDocument）
2. HiMateAssistant.chat() / chatWithImage() / research() 三条链路的 @SystemMessage 都加入 ATTACHMENT_GUIDE
3. StreamingAssistant 从旧版"图片直接注入 ImageContent"路线同步到新版路径标签 + ATTACHMENT_GUIDE 路线（之前严重漂移，测试 PromptToolBindingTest 第 2 层同步/流式一致性检查一直过不了）

### 批次 4：安全边界确认 ✅（代码已就绪，审计结论）

| 边界 | 位置 | 状态 |
|---|---|---|
| AttachmentMime 嗅探 + 黑名单 | `ChannelInboundDispatcher` | ✅ 保持不动，audio/media 进来也过 |
| 25MB 上限 | `ChannelInboundDispatcher` + `HiMateService.MAX_IMAGE_BYTES` | ✅ 保持不动 |
| 群聊 @ 门槛 | `shouldDownloadAttachments()` | ✅ 保持不动 |
| 路径穿越防御 | `HiMateService.safeFilePath()`（原 safeImagePath 通用化） | ✅ 所有附件类型统一校验 |
| 附件路径都过 safeFilePath | `appendAttachmentTags()` 循环里统一调 | ✅ |

### 批次 5：parseDocument 工具化（补注册）✅

**原始设计**：在 DocumentTools 上新增 @Tool 方法

**实际发现**：`DocumentTools.parseDocument()` **已经有 @Tool 注解**（批次 2 之前就有）！缺的是 AssistantRegistry 没把 DocumentTools 挂到 CHAT/RESEARCH 链路的工具列表。

**实际改动**：

1. `AssistantRegistry.java` 加 `DocumentTools documentTools` 字段 + 构造器参数 + 赋值
2. `builtinToolsFor(Family.CHAT)` 加 `tools.add(documentTools)`
3. `builtinToolsFor(Family.RESEARCH)` 加 `tools.add(documentTools)`

---

## 四、测试与验收

| 测试类 | 测试数 | 状态 | 说明 |
|---|---|---|---|
| FeishuChannelAttachmentsTest | 12 | ✅ | 批次 2 audio/media 改后全绿 |
| ChannelInboundDispatcherTest | 22 | ✅ | resolveAttachmentType + 默认提示 |
| AssistantRegistryTest | 13 | ✅ | 构造器补 DocumentTools mock |
| HiMateServiceAttachmentRoutingTest | 6 | ✅ | 附件路由没变（DOCQA 走 handleFileQa 不受影响） |
| HiMateServiceRuntimeStateTest | 6 | ✅ | 构造器补 DocumentTools mock |
| PromptToolBindingTest | 5 | ✅ | ImageTools + DocumentTools 进 CHAT/RESEARCH 清单；StreamingAssistant 同步 |
| **service 包全量** | **158** | ✅ | **0 failures, 0 errors** |
| **channel 包全量** | **161** | ✅ | **0 failures, 0 errors** |
| **合计** | **319** | ✅ | **BUILD SUCCESS** |

---

## 五、不做的事（故意）

| 不做 | 理由 |
|---|---|
| 不引入 picoclaw 的 MediaStore（media://xxx 引用体系） | himate 有 FileStorageService，两套并存会混乱。himate 用绝对路径直标就够 |
| 不做 picoclaw 的 tool result 自动 base64 encode + synthetic user message | himate 当前工具结果进 ChatMemory → 模型自己看，不需要自动合成下一条。tool result 里的图片如果是工具产出的（比如画图），picoclaw 路线才需要合成下一条。**用户发图**（user message 里的 image 标签）和工具产出图是两个不同场景——我们走前者 |
| 不做 picoclaw 的 image provider（bedrock/anthropic 各自构建 image_url content） | himate 统一走 OpenAI 兼容网关，网关接受 data URL 就行 |
| 不引入 loadAudio/loadVideo | 一期先让标签进上下文，模型没有工具就自然跳过。有需求再加 |
| 不改 DOCQA 链路 | 专用场景，路由明确，后端自动 parseDocument 是合理的 |
| 不放宽安全边界（黑名单/嗅探/25MB/群聊门槛） | picoclaw 没有这些，himate 有且必须保留 |

---

## 六、代码变更总览

| 文件 | 改动类型 |
|---|---|
| `ChannelInboundDispatcher.java` | 批次 2：去掉 audio/media 跳过，加 resolveAttachmentType/isAudioMime/isVideoMime |
| `HiMateService.java` | 批次 1：safeImagePath→safeFilePath，buildMultimodalMessage 去 parseDocument，新增 AttachmentType/appendAttachmentTags/messageWithTags/allAttachments，handleSimpleChat/handleResearch/流式链路全改 messageWithTags |
| `HiMateAssistant.java` | 批次 3：新增 ATTACHMENT_GUIDE 常量，chat/chatWithImage/research 三链路 systemMessage 加它 |
| `StreamingAssistant.java` | 批次 3：chat/chatWithImage 同步到路径标签路线 + ATTACHMENT_GUIDE（之前严重漂移） |
| `AssistantRegistry.java` | 批次 5：注入 DocumentTools 并注册到 CHAT/RESEARCH builtinToolsFor |
| `PromptToolBindingTest.java` | ImageTools + DocumentTools 加进 CHAT/RESEARCH_TOOL_CLASSES |
| `AssistantRegistryTest.java` | 构造器补 DocumentTools mock |
| `HiMateServiceRuntimeStateTest.java` | 构造器补 DocumentTools mock |

---

## 七、附：picoclaw 相关代码定位（参考）

| picoclaw 模块 | 文件 | 行 | 作用 |
|---|---|---|---|
| 入站媒体下载 | `pkg/channels/feishu/feishu_64.go` | 859-920 | `downloadInboundMedia()` image/file/post/card 统一走 MediaStore |
| 资源下载 fallback | `pkg/channels/feishu/feishu_64.go` | 922-1000 | `downloadResource()` + `fetchResourceData()` Image.Get API 降级 |
| agent 层统一解析 | `pkg/agent/agent_media.go` | 65-162 | `resolveMediaRefs()` media:// → 本地路径 → `[image:/path]` / base64 data URL |
| 路径标签注入 | `pkg/agent/agent_media.go` | 339-396 | `buildPathTag()` + `injectPathTags()` |
| base64 编码 | `pkg/agent/agent_media.go` | 237-284 | `encodeImageToDataURL()` |
| tool result 合成 | `pkg/agent/agent_media.go` | 91-93 | tool block 结束后 `toolImageFollowUpPromptMessage()` |
| 附件工具调用 | `pkg/agent/agent_message.go` | 192 | 历史消息 Media 保留 |
