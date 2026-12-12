# 2026-12-12 KNOWN-ISSUE — 飞书发图后模型只看到 base64 文本（Peter 实测报）

来源：飞书私聊实测，2026-12-12 00:35 前后，本地安装版 HiMate。

## 现象

给 HiMate 发一张图片，让它描述画面。模型拒答，回复要点：

- 「落到我手里的只有图片的 base64 编码串，画面没渲染给我，我目视不到」
- 「UserMessage 里带了 ImageContent」「看到的是 UserMessage 的序列化文本，里面是海量的 base64 字符串」
- 「从 `/9j/4AAQ...` 看出是 JPEG，但无法从 base64 看出画面」
- 按系统提示词硬性规则：禁调 analyze_image/OCR 再识别、禁把 base64 当路径、看不清就直说

末尾「停止 / 当前没有正在生成的任务。/stop 当前没有正在生成的任务」是当轮输出粘连，归到已有 stop bug（见 `2026-12-09-KNOWN-ISSUE-feishu-channel-bugs.md` BUG-1），不并入本条。

## 关键：这是 12-09 BUG-2 的复发，当时的「已修」是假修

`docs/plans/2026-12-09-KNOWN-ISSUE-feishu-channel-bugs.md` BUG-2 记过同一现象，状态写着「已修（8455bd6）」。
`git show --stat 8455bd6` 实际只动 3 个文件：

| 文件 | 改了什么 |
|---|---|
| ChannelInboundDispatcher.java | 图片回合分发 |
| HiMateAssistant.java | 提示词：图已注入视觉 + 禁识别工具 + 禁 base64 当路径 |
| StreamingAssistant.java | 同上 |

没有动图片构造、模型调用、出站序列化任何一行。**只改提示词，没改数据**——把「模型对着 base64 硬编」变成「模型照新提示词诚实拒答」，根因原封不动。这次模型那段话正是新提示词逼出来的结果。

## 代码侧已确认的事实

| 环节 | 位置 | 结论 |
|---|---|---|
| 飞书下载 | `FeishuChannel.downloadResource` | byte[]，本轮升级后保留原名 |
| 附件组装 | `ChannelInboundDispatcher.dispatch` | `type=image` 进 `ChatRequest.attachments` |
| 图片构造 | `HiMateService.imageContentOf` L628-646 | byte[] → Base64 → `Image.base64Data` → `ImageContent.from(image)`，LangChain4j 标准写法 |
| 多模态打包 | `buildMultimodalMessage` L544-566 | `TextContent` + N×`ImageContent` → `UserMessage.from(contents[])` |
| 模型接口 | `HiMateAssistant.chatWithImage` L190 | 参数是 `UserMessage` 不是 `String`，类型上保留多模态 |
| 提示词 | HiMateAssistant L180-189 / StreamingAssistant L29-38 | 「图已注入，视觉可直接看到」+ 三条禁令 |

HiMate 侧对象构造看着是对的。问题在出站到上游模型这一段：模型实际拿到的是序列化文本形态的 base64，不是被当图像 token 消费的 `image_url` content。

## 怀疑方向（按优先级，均未验证）

1. **MIME 与字节不符**：`imageContentOf` 的 MIME 走 `mimeTypeOf(文件名)` → `FileTypeDetector.imageMimeType`，未知扩展名回退 `image/png`。师兄贴的 base64 开头 `/9j/` 是 JPEG；若落盘名无扩展名或叫 `img_v2_xxx`，就会发出 `data:image/png;base64,/9j/...`，网关可能解码失败后降级成文本。注：本轮附件升级已改用 `AttachmentMime.resolveExtension` 按 magic bytes 嗅探落盘扩展名；若实测跑的是旧 jar / 旧桌面版则更容易命中。
2. 上游模型或兼容网关不支持 vision，把 `image_url` content 压平进 text。
3. 中间代理（师兄在搞的 AI 适配器/代理系统）把多模态 content 数组序列化成字符串。
4. 某个 transformer 重建 `UserMessage` 时丢了 `ImageContent`：`MessageSanitizer.repairBlankUserMessage` L202 已确认跳过多模态；`AssistantRegistry` 还有别的 `UserMessage.from(...)` 重建点待逐一查。

## 排查入口（可执行）

1. 抓出站请求体：`LlmCallLogListener` / `CALL_LOG`，确认发给上游的 JSON 里图片是不是
   `{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,..."}}`，还是被拼进 `text` 字段。
2. 确认当前模型档案是否声明支持视觉：模型名 + provider。
3. 查落盘文件名与实际字节的 MIME 是否一致（看文件头 4 字节 + `FileTypeDetector.imageMimeType`）。
4. 若在代理后面，代理侧抓一份原始请求，看 content 数组有没有被压平。

## 验收标准

- 飞书发一张内容明确的图（如写了字的纸），模型能直接描述画面，全程不调任何识别工具。
- 出站日志里图片是独立 `image_url` content，不是 text 里的 base64 串。

## 状态

- [ ] 未修。12-09 的「已修」仅改提示词，此处回退。定位出站 content 结构后再动代码。
