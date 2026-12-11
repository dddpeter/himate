# 设计：飞书入站附件处理升级（借鉴 Octop 附件管线）

> 2026-12-11 设计。参考实现 `D:/code/Octop`（`src/octop/infra/gateway/media/` 落盘层 + `.venv/.../octop_gateway/channels/feishu.py` 协议层）。
> 与既有文档的关系：`PLAN-FEISHU-UPGRADE.md` §二.7 定义了「入站附件」一期形态（单文件、`filePath` 字段）；`2026-12-09-PLAN-INPUT-ATTACHMENTS.md` §R4 定义了桌面端多附件（`ChatRequest.attachments` 列表）。**本文补的是这两者之间的缝**：飞书通道仍在用单数 `filePath`，没接上早已存在的 `attachments` 能力。
> 配套实现计划：`docs/plans/2026-12-11-PLAN-FEISHU-ATTACHMENTS.md`。

## 一、现状诊断

### 1.1 himate 现有链路（`PLAN-FEISHU-UPGRADE §二.7` 落地态）

```
飞书 WS 消息 → FeishuChannel.onReceive
  ├─ msgType: text/image/file/media/audio/post
  ├─ extractFileKey(msgType, content) → 单个 fileKey（image_key / file_key）
  ├─ extractFileName(msgType, content) → 单个 file_name
  └─ InboundMessage(单 msgType / 单 fileKey / 单 fileName)
       ↓
ChannelInboundDispatcher.dispatch()
  ├─ 仅 image / file 两类下载（audio/media 一期不下载）
  ├─ downloadResource(messageId, fileKey, msgType) → byte[]（上限 25MB）
  ├─ storage.store(bytes, ext) → UUID.ext（原始文件名丢失）
  └─ request.setFilePath(storedFile) + setFileType(fileType)   ← 单数！
```

### 1.2 七个具体问题

| # | 问题 | 证据 | 后果 |
|---|---|---|---|
| P1 | **一次只能处理一个附件** | `InboundMessage` 单 `fileKey` 字段；`dispatch` 只下载一个 | 用户一次发 3 个文件，只有第 1 个进模型，其余静默丢失 |
| P2 | **原始文件名彻底丢失** | `FileStorageService.store(byte[], ext)` 生成 `UUID.ext` | 模型只看到 `a1b2c3.pdf`，不知道是"季度报告.pdf"；解析提示无法指明文件 |
| P3 | **post 富文本里的图全丢** | `extractPostText` 只递归收集 `text` tag，不碰 `img` tag | 飞书里图文混排的富文本（最常见的分享方式）图片收不到 |
| P4 | **下载失败与不支持的提示混为一谈** | `dispatch` 里 `audio/media` 与下载失败都只是拼进正文 | 用户发语音得到「语音/视频暂不支持」，发超限文件得到「可能超过 25MB」——但真实原因可能是权限缺失，两者无法区分 |
| P5 | **类型判定靠猜** | `attachmentFileType` 只区分 image / 其他（其余按扩展名），`attachmentExtension` 无扩展名就 bin | 无扩展名文件落成 `.bin`，下游解析链路直接失败，且提示语不解释原因 |
| P6 | **不校验 MIME 与实际内容** | 下载后直接落盘，扩展名来自文件名 | 上游传个 `.exe` 或伪装扩展名的文件照样落盘；与 Octop 的 MIME 白名单差一个量级 |
| P7 | **群聊附件一律下载** | `dispatch` 不区分 p2p/group，只要有 fileKey 就下 | Octop 有 `should_persist_media` 门槛（mention-only 群不下载被动文件）；himate 无条件下载，大群刷文件会打爆磁盘与 token |

### 1.3 Octop 的对应做法（借鉴清单）

| Octop 做法 | 位置 | himate 是否已有等价物 |
|---|---|---|
| 附件统一为 `ContentPart` 列表（一条消息 N 个附件） | `octop_gateway/models.py` | ❌ 有列表能力（`ChatRequest.attachments`）但通道没用 |
| 下载 URL 与 message_id 绑定 | `feishu.py:1007` 注释 | ✅ 已同口径 |
| 认证下载（Bearer tenant_access_token） | `feishu.py:808` | ✅ SDK 同口径 |
| 落盘保留原名 `{ts}_{原名}` | `channel.py:626` `_resolve_media_filename` | ❌ UUID 覆盖 |
| MIME 白名单 + 别名归一 | `inbound_store.py:28-173, 341` | ❌ 无 |
| 大小上限校验（默认 20MB） | `inbound_store.py:330` | ✅ 25MB，口径不同 |
| 重名自动加 `-2`/`-3` | `inbound_store.py:394` | ⚠️ UUID 天然不撞名，但丢了可读性 |
| 文件名清洗（保留中文，剥路径分隔符与控制字符，截断 180） | `inbound_store.py:368` | ⚠️ 扩展名正则有防护，文件名主体未过 |
| 图片走视觉内联、其余给 agent **路径提示**（而非内联字节） | `attachment_hints.py:118` | ⚠️ 文档走解析文本拼接，语义不同但方向一致 |
| 群聊媒体持久化门槛 | `group_context.py:159` | ❌ 无 |
| 下载失败降级不炸主链路 | `channel.py:600` catch | ✅ 同口径 |

## 二、目标与非目标

### 2.1 目标

1. 一条飞书消息里的**多个附件**全部进模型（图片 + 文档混发也算）。
2. 落盘**保留原始文件名**，模型与用户都能看到真实名字。
3. post 富文本里的**内嵌图片**能收到。
4. 附件类型按 **MIME 嗅探**判定，不再靠文件名猜；无扩展名文件能落成正确类型。
5. 下载失败/不支持/超限/无权限**四种原因给用户不同的可执行提示**。
6. 群聊附件下载有门槛，避免大群被动文件刷爆资源。

### 2.2 非目标（明确不做，留二期）

- **不做语音转写、视频理解**（一期沿用「暂不支持」，但提示语要说清）。
- **不做 outbound 附件回传**（Octop 的 upload image/file 链路不在本期）。
- **不改 Octop 式的 workspace/inbound 目录结构**——himate 的存储根目录 + `ChatRequest.attachments` 体系已够用，不引入第二套路径语义。
- **不做历史消息附件补下载**（Octop 的 catch-up 只补消息不补附件）。
- **不改前端输入框附件**（`2026-12-09-PLAN-INPUT-ATTACHMENTS.md` R1-R3 已覆盖，本期只动后端通道）。

### 2.3 关键决策

| 决策 | 选择 | 理由 |
|---|---|---|
| D1 多附件承载 | 复用 `ChatRequest.attachments`（`List<Attachment>`），**不新增字段** | 能力已存在于 `HiMateService.imagePathList/docAttachments`（:496/:518），零改造即可消费；单数字段保留作兼容 |
| D2 附件结构落点 | `InboundMessage` 改为携带 `List<ChannelAttachment>` | record 加组件，破坏面仅限构造点与既有单测；与 Octop 的 `ContentPart` 列表同构 |
| D3 落盘命名 | `{ts}_{清洗后原名}`，重名加 `-2` | 借鉴 Octop `inbound_store.build_timestamped_inbound_name`；保留可读性 + 避免覆盖 |
| D4 类型判定 | **MIME 嗅探优先**（magic bytes），文件名扩展名兜底 | Octop 用「扩展名映射表 + MIME 白名单」，himate 加嗅探更准（`.pdf` 假装的 png 能识破） |
| D5 图片/文档分流 | 图片走 `attachments.type=image` → 视觉分支；其余走文档解析 | 复用 `HiMateService` 既有分流，不动核心链路 |
| D6 群聊门槛 | 群聊仅在 **@机器人** 或 **私聊** 时下载附件 | himate 已有 `mentionMe` 判定（`FeishuChannel.isBotMentioned`），比 Octop 的三级策略简单，但覆盖主要场景 |
| D7 大小上限 | 保持 25MB（与现有 `MAX_ATTACHMENT_BYTES` 一致），但**下载前先查 Content-Length**，超限不发请求 | 现状是下载完才判（`downloadResource` 内部截断），浪费带宽 |
| D8 失败降级 | 每类失败给不同提示，且**附件失败不阻断文本** | 沿用 `appendNote` 模式，但文案分类 |

## 三、目标架构

```
飞书 WS 消息（一条消息含 N 个附件）
  ↓
FeishuChannel.onReceive
  ├─ 解析 msgType
  ├─ text  → extractText（含 post 富文本 text 收集）
  ├─ 附件  → extractAttachments(content, msgType)
  │    ├─ image/file/media/audio → 各取 image_key/file_key
  │    ├─ post  → 递归收集 img tag 的 image_key
  │    └─ 产出 List<ChannelAttachment>(resourceKey, fileName, msgType)
  ↓
InboundMessage（新增 attachments 列表，保留旧单数字段作兼容）
  ↓
ChannelInboundDispatcher.dispatch()
  ├─ 门槛判定：D6（群聊需 @机器人）+ D7（Content-Length 预检）
  ├─ 逐个下载 → MIME 嗅探（D4）→ 落盘（D3 命名）
  ├─ 组装 List<ChatRequest.Attachment>（D1）
  └─ 失败分类降级（D8），文本照常进链路
  ↓
HiMateService（零改动）
  ├─ imagePathList() → 图片走多模态
  └─ docAttachments() → 文档解析文本拼接
```

### 3.1 新增数据结构

```java
// channel/ChannelAttachment.java（新增）
public record ChannelAttachment(
        String resourceKey,   // 飞书 image_key / file_key
        String fileName,      // 原始文件名（post 图片为 null）
        String msgType,       // image / file / media / audio / post-image
        int index) {          // 消息内序号，用于命名去重
}
```

`InboundMessage` 改为：

```java
public record InboundMessage(
        String channelType, String chatId, String chatType, String senderId,
        String text, boolean mentionMe, long ts, String messageId, String msgType,
        List<ChannelAttachment> attachments)   // 替代原 fileKey/fileName 单字段
```

> **兼容策略**：`fileKey`/`fileName` 两个旧字段被 `attachments` 取代。既有构造点只有 `FeishuChannel.onReceive` 一处 + 6 个测试类；按「快拆快提」原则，这是破坏性重构而非双字段并存——避免两套语义并存导致下游取错。

### 3.2 提示文案（D8 分级）

| 场景 | 正文追加 |
|---|---|
| 下载失败（权限/网络/资源失效） | `（附件下载失败：飞书应用缺少「获取消息中的资源文件」权限，或资源已失效）` |
| 超过大小上限 | `（附件超过 25MB 未下载：{文件名}）` |
| 类型不支持（audio/media） | `（暂不支持语音/视频，请发文字或文件）` |
| MIME 不在白名单 | `（附件类型不支持：{文件名}（{mime}））` |
| 落盘失败 | `（附件保存失败：{原因}）` |

### 3.3 群聊门槛（D6）

```
if (chatType == "p2p")          → 全部附件下载
else if (mentionMe)              → 全部附件下载
else                            → 跳过附件下载，正文提示「群聊中请 @机器人 以发送附件」
```

> himate 已有 `mentionMe`（`FeishuChannel.isBotMentioned`，fail-closed 口径），无需引入 Octop 的三级可见性策略。差异记录在决策表。

### 3.4 MIME 嗅探（D4）

新增 `AttachmentMime`：按 magic bytes 判定 image/png、image/jpeg、image/gif、image/webp、image/bmp、application/pdf、application/zip 等；嗅探不出时按文件名扩展名映射（复用 `FileStorageService` 的扩展名白名单口径）；两者都判不出 → `application/octet-stream` + `.bin`。嗅探**优先于**文件名——名为 `photo.jpg` 实为 PDF 字节的文件按 `.pdf` 落盘。

白名单沿用 Octop 思路但**从宽**：允许常见办公文档与压缩包，拒绝可执行文件与脚本（`.exe`/`.dll`/`.bat`/`.cmd`/`.ps1`/`.sh`/`.com`/`.scr`/`.msi`/`.jar`）。

## 四、任务边界

| 子系统 | 是否本期 | 说明 |
|---|---|---|
| 飞书入站附件解析（多附件 + post 图） | ✅ | 核心 |
| 落盘命名与 MIME 判定 | ✅ | 核心 |
| 失败提示分级 | ✅ | 核心 |
| 群聊下载门槛 | ✅ | 核心 |
| `HiMateService` 多附件消费 | ❌ 已具备 | `imagePathList`/`docAttachments` 零改动 |
| 前端输入框附件 | ❌ | 已有独立计划 |
| 出站附件回传 | ❌ | 二期 |
| 语音转写 / 视频理解 | ❌ | 二期 |

## 五、风险与缓解

| 风险 | 缓解 |
|---|---|
| `InboundMessage` record 改签名波及既有 6 个测试类 | 一次性改到位（构造点唯一），单测随任务一起更新，不留双字段 |
| 多附件拉高 token / 打爆上游 | 图片沿用 `MAX_IMAGES_PER_REQUEST=4` 截断（`HiMateService:510` 已实现）；文档解析文本沿用既有截断逻辑；附件总数上限 **8**（与服务端既有 `HiMateController.MAX_ATTACHMENTS_PER_REQUEST` 一致） |
| 下载大文件占带宽 | D7：先查 Content-Length，超限不发请求 |
| MIME 嗅探库引入依赖 | 优先手写 magic bytes 表（仅十余种类型），不引第三方库（保持后端依赖精简） |
| 群聊门槛误伤正常用法 | 门槛只拦附件下载，不拦文本消息；提示语明确给出「@机器人」解法 |
| 白名单过严挡住合法文件 | 白名单按「扩展名 + MIME」双口径，扩展名不在表内但 MIME 合法时放行 |

## 六、验收标准

1. 飞书一次发 3 个文件（2 文档 + 1 图）→ 模型能看到全部 3 个，文件名分别是原始名。
2. 飞书发图文混排富文本 → 图片被接收，文本正常。
3. 发无扩展名文件 → 按 MIME 嗅探落盘，类型正确或明确提示不支持。
4. 发 30MB 文件 → 不下载，正文提示超限及文件名。
5. 发语音 → 正文提示不支持（且与下载失败文案不同）。
6. 群聊不 @机器人发文件 → 不下载，正文提示 @机器人。
7. 私聊发文件 → 正常下载。
8. 飞书应用缺资源权限 → 下载失败提示与超限提示可区分。

### 6.1 实现后的口径修正（2026-12-11 实施记录）

| # | 计划里的期望 | 实际落地口径 | 原因 |
|---|---|---|---|
| 6 | 群聊不 @机器人 → 提示「群聊中请 @机器人 以发送附件」 | **整条群消息在白名单层就被静默丢弃**（既有口径），用户收不到任何提示；派发器里的 D6 门槛是纵深防御 | 2026-12-10 用户拍板「群聊未 @ 一律静默」，README 同步过；派发器门槛在当前白名单口径下不可达（`allowed()` 要求 group && mentionMe），但保留并有单测覆盖——将来放开群消息白名单时它才生效 |
| 4 | 超限前先查 Content-Length 不发请求 | **先下载后判大小**（30MB 文件会完整下载再被拒，内存峰值约 2× 文件大小） | 飞书 SDK `GetMessageResourceResp` 只暴露 `ByteArrayOutputStream`，无 Content-Length（已 javap 核实）；预检留二期，或改走原始 HTTP 请求 |
| 1 | 多附件全部进模型 | 达成，但需配套改 `HiMateService` 两处（意图门槛 + 流式 FILE_QA 逐份解析） | 原实现只认单个 `filePath`，多文档在渠道默认的流式链路里只解析第一份 |

---

**关联文档**
- 实现计划：`docs/plans/2026-12-11-PLAN-FEISHU-ATTACHMENTS.md`
- 一期设计：`docs/plans/PLAN-FEISHU-UPGRADE.md` §二.7
- 桌面端多附件：`docs/plans/2026-12-09-PLAN-INPUT-ATTACHMENTS.md` §R4
