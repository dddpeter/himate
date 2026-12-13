# PLAN：飞书补投递附件修复（月度汇报-齐胜.pptx 事故）

> 2026-12-13 制定。来源：当日晚师兄发 PPT《月度汇报-齐胜.pptx》（file 消息，21:28:39），
> 恰逢 21:29:28 后端重启发版——WS 断线，消息只能走 catchUpMissed 补投递，附件全丢，
> 模型收到裸 `{"file_key":...}` 文本，后续 parseDocument FileNotFoundException。
> 文件本体已通过开放平台 API 手工拉回（tenant_access_token → list messages → download resource），
> 本 plan 修根因：**补投递链路不带附件**。

---

## 一、事故链复盘（逐点实锤）

| # | 环节 | 实证 |
|---|---|---|
| 1 | 师兄 21:28:39 发 file 消息 | 飞书 list messages 原始数据：`om_x100b7edd96bd60a8b363677955fc712`，msg_type=file |
| 2 | 21:29:28 后端重启发版，WS 断线 | himate.log 重启时间线 |
| 3 | 补投递拉历史走 `listMessages` → `HistoryMessage` | `FeishuChannel.java:813` record 只有 messageId/createTimeMs/senderId/text 四字段 |
| 4 | text 由 `extractText(content)` 填充 | file 消息 content 无 "text" 键 → **回退返回原始 JSON 当正文**（`FeishuChannelTest:46` 钉住的行为） |
| 5 | `catchUpOne` 过滤 `text 非空` 通过（JSON 非空） | `ChannelInboundDispatcher.java:257` |
| 6 | `buildCatchUpBatch` 把 JSON 拼进批文本 | `ChannelInboundDispatcher.java:292` |
| 7 | `InboundMessage` 末两参 `(null, null)` | `ChannelInboundDispatcher.java:272-274`——msgType 与 attachments 全丢 |
| 8 | dispatch 走纯文本路径，模型调 parseDocument(原名) → FileNotFoundException | 文件从未被下载落盘，原名查无此文件 |

**结论**：实时 WS 路径 2026-12-11 附件升级后已正常（图片已可读图）；**补投递路径完全没跟上附件架构**——HistoryMessage 信封太瘦、InboundMessage 重建时附件字段传 null、extractText 的「回退原文」行为把附件 JSON 喂给了模型。

---

## 二、修复设计（五处，按依赖顺序）

### Fix-1 `extractText`：附件类消息返回空而非原始 JSON

`FeishuChannel.extractText` 当前行为：content JSON 无 "text" 键时回退返回原文。对 image/file/media/audio 四类附件消息，content 就是 `{"image_key"/"file_key":...}` 结构——回退原文等于把资源描述 JSON 当正文喂模型（实时路径同脏，只是实时路径附件已下载、模型能容错）。

改法：**已知附件类（image/file/media/audio）的 content 返回空字符串**；未知类型维持回退原文兜底（不丢未来新类型的信息）。

- 判据：入参只有 content 字符串，无 msgType。用 key 嗅探：content 顶层含 `image_key` 或 `file_key` 键 → 附件类，返回空。
- **同时改钉行为的测试**：`FeishuChannelTest:46 非文本content回退原文`——`{"image_key":"k"}` 断言从原文改为 `""`。行为变更理由：该「回退原文」行为已被本次事故实证为 bug 温床。
- 保留 case：`{"post":{},"text":"兜底"}`（post+text 混合）与纯文本不受影响。

### Fix-2 `HistoryMessage` 信封加字段

`FeishuChannel.HistoryMessage` record 四字段 → 六字段：

```java
public record HistoryMessage(String messageId, long createTimeMs, String senderId, String text,
                              String msgType, String content) {
}
```

- **msgType**：补投递下游分类分流（dispatch 里 `resolveAttachmentType` 回退依据）与附件下载 type 参数。
- **content**：原始 content JSON。`extractAttachments(msgType, content, 0)` 的输入——不在 FeishuChannel 里预先解析，保持信封薄、解析靠近使用点（与实时路径同一函数，行为天然一致）。
- **SDK 能力已 javap 确认**：`com.lark.oapi.service.im.v1.model.Message` 自带 `getMsgType()`，`getBody().getContent()` 现取——零新依赖。
- 构造点两处同步：`listMessages`（L861 附近）与 `listLatest`（L898 附近，基线锚定只读 messageId/createTimeMs，新字段填上即可）。

### Fix-3 `catchUpOne` 过滤条件放宽

`ChannelInboundDispatcher.catchUpOne` L257 现过滤 `m.text() != null && !m.text().isBlank()`——Fix-1 之后 file 消息 text 为空，会被这行过滤掉，附件白带。改：

```java
private static boolean hasContent(HistoryMessage m) {
    return (m.text() != null && !m.text().isBlank())
            || !extractAttachmentsOf(m).isEmpty();
}
```

其中 `extractAttachmentsOf(m)` = `FeishuChannel.extractAttachments(m.msgType(), m.content(), 0)`（空安全包装）。

### Fix-4 批合成与派发：附件消息独立派发，文本消息合成批

`buildCatchUpBatch` 是纯文本拼接，`InboundMessage` 单条信封挂不了多条消息的附件。策略按消息形态分组：

- **纯文本消息**：行为不变，合成批（单条直发、多条加头、超 50 条保留最新——现状口径全保留）。
- **带附件消息**：从批中切出，**独立 InboundMessage 派发**——`new InboundMessage(TYPE, chatId, "p2p", senderId, text, true, createTimeMs, messageId, msgType, extractAttachments(msgType, content, 0))`。文本为空时 dispatch 侧已有 `defaultAttachmentPrompt`（file → "请解析这个文件。"）兜底，链路自然走通。
- 派发顺序：按消息时间序，文本批与附件单发交错 execute（executor 串行 channel，天然保序）。
- 多附件消息（post 内嵌图等）`extractAttachments` 的 index 参数传 0 起始——与实时路径同签名同语义。
- **边界**：超 CATCH_UP_CAP=50 截断掉的最早消息若含附件，附件随之省略（批头部已有省略说明，可接受；50 条积压极端罕见）。
- `buildCatchUpBatch` 微调：附件消息不进批文本（避免 `- ` 前缀空行）；若批内因此一条不剩（全是附件消息），跳过批派发。
- 游标推进、markSeen 判重、白名单门、命令过滤（parseCommand）逻辑全部不动。

### Fix-5 dispatch 插话判定的自然兼容（验证即可，无需改码）

补投递带附件的 InboundMessage 走 dispatch 时：
- L587 `isStreamingActive && attachments.isEmpty()` 才插话——带附件自动走完整回合，正确（视觉/文档链路需要工具，插话通道不带，2026-12-15 已定的语义）。
- L575 `text.isBlank() && collected.isEmpty()` 早退——附件消息 text 空 + 附件下载失败时 collected 也空，早退合理（不会再把空 JSON 喂模型）。
- L579 `text.isBlank() && hasDocument` → `defaultAttachmentPrompt("file")` → "请解析这个文件。"——师兄 PPT 场景的正解。

**此五处不需要动 dispatch 主逻辑**——附件 InboundMessage 一旦重建正确，下游全链路（下载/嗅探/黑名单/落盘/分类分流）复用 2026-12-11 附件升级的既有设施。

---

## 三、涉及文件

| 文件 | 改动 |
|---|---|
| `backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java` | HistoryMessage +2 字段；两处构造点；extractText 附件类返回空 |
| `backend/src/main/java/top/dddpeter/himate/channel/ChannelInboundDispatcher.java` | catchUpOne 过滤条件 + 分组派发 + InboundMessage 附件参数 |
| `backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelTest.java` | `非文本content回退原文` 断言改空串；HistoryMessage 构造点更新 |
| `backend/src/test/java/top/dddpeter/himate/channel/ChannelInboundDispatcherTest.java` | 既有 buildCatchUpBatch 构造点更新；新增补投递附件用例 |

不涉及：InboundMessage / ChannelAttachment / dispatch 主逻辑 / 前端。

---

## 四、测试计划

### 单测（定向，按分级约定）

```bash
mvn test -Dtest='FeishuChannelTest,ChannelInboundDispatcherTest,FeishuChannelAttachmentsTest' \
  -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target
```

新增用例：
1. **补投递单条 file 消息附件不丢**：HistoryMessage(msgType=file, content= file_key JSON) → 派发的 InboundMessage.attachments 含 1 条、msgType=file、text 不含 JSON 原文。
2. **补投递批内附件消息独立派发**：2 条文本 + 1 条 file → 文本合成 1 批 + file 独立 1 条，共 2 个 InboundMessage。
3. **纯文本补投递行为回归**：现有三个 buildCatchUpBatch 用例断言不变（单条直发/多条加头/超上限省略）。
4. **extractText 附件类返回空**：`{"file_key":"..."}` → `""`；未知类型 `{"new_type":"x"}` → 原文兜底。
5. **HistoryMessage 新字段构造**：listLatest 锚定行为回归（messageId/createTimeMs 不受影响）。

### 真机验收（发版前）

1. 飞书 p2p 发一份 .pptx → 立即重启后端 → 等补投递日志 `渠道补投递: chat=... 新增 1 条`
2. 模型收到附件落盘路径并 parseDocument 成功，回复 PPT 内容摘要
3. 对照回归：纯文本消息重启补投递行为不变；实时路径发图/发文件不变

---

## 五、风险与边界

| 风险 | 评估 |
|---|---|
| HistoryMessage public record 改签名 | grep 全仓使用面仅 FeishuChannel / ChannelInboundDispatcher / 两个测试类，无外部依赖，一次改齐 |
| extractText 行为变更影响实时路径 | 实时路径 file 消息 text 从"原始 JSON"变空串——实时路径附件照常下载，正文噪音反而消失，纯改善 |
| 未知消息类型 content 回退原文仍可能喂 JSON | 维持兜底（不丢信息）优于一刀切清空；新类型出现时按附件类逐个纳入白名单 |
| 50 条截断丢附件 | 极端场景，批头已有省略说明；不为低频边界加复杂度 |
| 补投递与 WS 实时抢占竞态 | markSeen 判重机制不动，附件消息独立派发同样过 markSeen，无双投 |
| dispatch 插话语义 | 带附件消息天然走完整回合，与 2026-12-15 插话降级排队设计一致，无冲突 |

---

## 六、实施顺序

1. Fix-1 extractText（含测试断言改写）——独立可测
2. Fix-2 HistoryMessage 加字段（两构造点）
3. Fix-3 + Fix-4 catchUpOne 过滤与分组派发（同一方法内，一起改一起测）
4. 全部定向单测绿 → 真机验收 → commit（feat(feilan): 补投递链路附件透传）
