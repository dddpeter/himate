# PLAN-INPUT-ATTACHMENTS — 聊天输入框附件能力补全（粘贴 / 拖拽 / 多附件）

- 日期：2026-12-09
- 状态：待评审（师兄拍板 §5 决策点后开工）
- 前置调研：已实测代码（下述行号均为 2026-12-09 现状）

## 1. 背景与目标

现状输入框只有「上传文档」按钮一个入口，且一次只能带 **1 个**附件：

- 不支持 Ctrl+V 粘贴截图 / 粘贴文件（贴图问 bug 是日常高频刚需）
- 不支持拖拽文件进窗口
- 不能一次发多张图 / 多份文档 / 图文混发

目标：三入口（按钮 / 粘贴 / 拖拽）+ 多附件（多图、多文档、图文混发），桌面版与浏览器行为一致。

## 2. 现状摸底（2026-12-09）

**前端**（frontend/src/components/Chat/InputArea.tsx，751 行）：

- `attached` 为单对象状态 `{name, path, type} | null`（:28）；handleFile 单文件上传（:478）；隐藏 `<input type="file">` accept 已含 4 文档 + 4 图片后缀（:744）
- 全仓 grep 无 onPaste / onDrop / DataTransfer —— 粘贴与拖拽**均未实现**
- 插话路径 `currentBusy && !attached`（:311）仅纯文本；带附件走打断重发（steer）——本计划不改此语义
- 消息模型为单附件字段：`fileName / filePath / fileUrl / type: text|image|file`（addMessage :337-342）

**后端**（backend）：

- 上传：`POST /upload`（HiMateController:371）后缀白名单（pdf/docx/pptx/txt/png/jpg/jpeg/webp/gif）+ fileStorageService.store 落盘；大小限 100MB（application.yml）
- 分流：`isImageRequest`（HiMateService:290，单 filePath + fileType=="image"）→ 多模态**单图**：`UserMessage.from(TextContent, imageContentOf(path))`（同步 :301 / 流式 :819）
- 文档问答：`answerAboutDocument(doc 全文, question)`（HiMateService:399）——单文档解析文本进 `@V("doc")`
- ChatRequest（model/ChatRequest.java）为单附件字段 `filePath / fileType`
- 图片路径安全：`safeImagePath` 逐一校验落在存储根内防穿越（:325）——多图沿用逐一校验

**桌面端**：Tauri WebView2 的 clipboardData.files / dataTransfer 行为与 Chromium 一致，无需原生插件。

## 3. 方案总览（四层，各自独立可交付）

| 层 | 内容 | 估计 |
|---|---|---|
| R1 | 粘贴入口（截图/文件 → 上传 → 附件条） | 1–2h |
| R2 | 拖拽入口（拖文件进输入区） | 1h |
| R3 | 前端多附件（状态数组 + chips UI + 消息模型新字段 + 旧数据迁移） | 3–4h |
| R4 | 后端多附件（ChatRequest.attachments + 多图 ImageContent + 多文档拼接 + 回归兼容） | 3–4h |

**交付顺序**：R1+R2 可先行上线（单附件语义：粘贴/拖入第二张**覆盖**第一张并提示「已替换」）；R3+R4 成对交付（同批发版，桌面版整包前后端同 jar 无灰度问题）。

合计 ~8–11h。

## 4. 技术设计

### R1 粘贴（InputArea.tsx）

- textarea 加 `onPaste`：`e.clipboardData.files` 非空 → `preventDefault()` → 复用现有 `uploadFile` → `setAttached`
- files 为空（纯文本粘贴）不拦截，走默认行为
- 复用现有 `uploading` 状态与 `uploadError` 提示条（白名单外类型走 400 错误链路现成文案）
- 粘贴截图在 Chromium/WebView2 下 files[0] 为 image/png，天然走现有图片链路

### R2 拖拽

- 输入区容器 `onDragOver`（preventDefault + 高亮样式 `.input-area--dragover`）+ `onDrop`（`dataTransfer.files` → 同 R1 上传链路）
- v1 只挂输入区容器；拖到消息列表区域属体验增强，暂不做

### R3 前端多附件

- 状态：`attached: Attachment | null` → `attachments: Attachment[]`，上限 5（超限提示条报错）
- UI：附件 chips 多行排列（改造现有 `.input-area__attachment` 样式）；图片 chip 带缩略小图
- 消息模型：新增 `files?: { name; path; url?; kind: 'image' | 'doc' }[]`；渲染层优先 `files`、回退旧 `fileName/filePath` 字段（历史会话零迁移成本展示）；`loadMessages` 挂一次性迁移：旧单字段 → files 数组写回
- 请求体：新字段 `attachments: [{name, path, type}]`；**单附件时同时写旧 `filePath/fileType`**（升级窗口期对旧后端仍可用）
- `send()` 内 `message || '请描述这张图片的内容。'` 的默认文案改为按附件构成生成（多图/图文混发/多文档各有默认问题）

### R4 后端多附件

- ChatRequest 新增 `List<Attachment> attachments`（Attachment: name/path/type）；`isImageRequest` 改为「attachments 含 image 即走多模态」
- 多图：`UserMessage.from(TextContent, imageContentOf(p1), imageContentOf(p2), …)`（langchain4j varargs 天然支持）；每张逐一 `safeImagePath` 校验
- 图文混发：文档解析文本拼进 TextContent，图片走 ImageContent，同一 UserMessage
- 多文档：多份解析文本拼接进 `answerAboutDocument` 的 doc 变量，沿用现有截断逻辑
- 旧字段 `filePath/fileType` 保留：请求无 attachments 时走现有单附件逻辑（**观看端旧版前端 / 历史重发全兼容**）
- 同步（handleImageChat :301）与流式（:819）两条多模态路径同步改造

## 5. 边界与决策点（待师兄拍板）

1. **单消息附件上限**：建议 5 总数 / 图片 ≤4（多模态 token 与上游报错风险）——可调
2. 插话仍仅纯文本；生成中带附件发送 → 维持走 steer 打断重发（现状语义）
3. 100MB 单文件限制不动；白名单后缀不动（新增类型另立计划）
4. 前端先上 / 后端先上：桌面版整包发版无此问题；仅 dev 浏览器直连场景需后端先部署
5. 粘贴富文本（HTML）v1 不做 HTML→Markdown 转换，只取 files

## 6. 测试与验收

- R1/R2 手动五场景：截图粘贴 / 多选文件粘贴 / 纯文本粘贴不受扰 / 拖单图 / 拖文档
- R3/R4：`npm run build` + `bash backend/devtest.sh`；后端新增单测：多图分流 / 多文档拼接 / 图文混发 / 空 message 默认问题 / 旧单附件请求回归
- 桌面版实测：MSI 装机后 WebView2 内粘贴截图（剪贴板权限行为）

## 7. 非目标

- 视频附件、OCR 文本化、粘贴富文本转 Markdown、消息区全域 drop target、附件断点续传
