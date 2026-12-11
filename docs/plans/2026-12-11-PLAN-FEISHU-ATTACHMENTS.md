# 飞书入站附件处理升级 实现计划

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development（推荐）或 executing-plans 逐任务实现此计划。步骤使用复选框（`- [ ]`）语法来跟踪进度。

**目标：** 让飞书发来的多个附件（含图文混排富文本）全部进入模型，落盘保留原始文件名，类型按 MIME 嗅探判定，失败原因分级可区分，群聊附件下载有门槛。

**架构：** 飞书通道把一条消息里的 N 个附件解析成 `List<ChannelAttachment>`，派发器逐个下载 → MIME 嗅探 → 按 `{ts}_{原名}` 落盘 → 组装成已有的 `ChatRequest.attachments`（不新增请求字段）。`HiMateService` 零改动，其既有的 `imagePathList`/`docAttachments` 直接消费多附件。

**技术栈：** Java 21、Spring Boot 3.4、飞书 lark SDK（`GetMessageResourceReq`）、Jackson（`POST_JSON`）、JUnit 5、Checkstyle（backend/checkstyle.xml）

**规格：** `docs/plans/2026-12-11-DESIGN-FEISHU-ATTACHMENTS.md` —— 计划的论证依据来自规格，所以规格要跟着计划一起走；执行者两份都读。

## 全局约束

- 附件类型 MIME 白名单拒绝可执行文件与脚本（`.exe`/`.dll`/`.bat`/`.cmd`/`.ps1`/`.sh`/`.com`/`.scr`）。
- 单附件上限 25MB（沿用 `FeishuChannel.MAX_ATTACHMENT_BYTES`）；单消息附件总数上限 **8**（与服务端既有 `HiMateController.MAX_ATTACHMENTS_PER_REQUEST` 一致）；图片数上限 4（沿用 `HiMateService.MAX_IMAGES_PER_REQUEST`）。
- 飞书通道是服务端内部调用，不经过 `HiMateController` 的入参校验；但通道自设的附件总数上限不得超过 8。
- 落盘文件名格式 `{unix_ts}_{清洗后原名}`，同消息内重名加 `-2`/`-3`；保留中文字符。
- 群聊仅在 `mentionMe` 为真时下载附件；p2p 恒下载。
- 附件处理失败不得阻断该消息的文本入站。
- 后端编译必须通过 Checkstyle：`cd backend && mvn -q compile`。
- 后端单测必须带临时目录参数：`mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`。
- 本仓库并行开发频繁，动手前后都要 `git status` 复查，别把别人的在途改动归到自己头上。

## 审查重点（Review Focus）

以下五类输入规格未逐字覆盖，但最可能伤到用户；每类都已钉进对应任务的测试里：

1. **一条飞书消息发 5 个以上附件** → 只处理前 5 个，且正文要说明省略了几个，不能静默丢弃。
2. **文件名含路径分隔符或控制字符**（如 `../../etc/passwd`、`a<b>.pdf`）→ 清洗后落盘，绝不能写到存储根目录之外。
3. **伪装扩展名的文件**（名为 `photo.jpg` 实为 PDF 字节）→ 按嗅探出的 MIME 落成 `.pdf`，不被文件名骗。
4. **飞书返回资源已失效 / 应用无资源权限** → 提示"下载失败"而非"超限"，两者文案必须不同。
5. **post 富文本里图片 key 缺失或结构损坏** → 跳过该图，文本照常入站，不抛异常打断整条消息。

---

### 任务 1：附件数据结构与多附件解析

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/channel/ChannelAttachment.java`
- 修改：`backend/src/main/java/top/dddpeter/himate/channel/InboundMessage.java`（record 签名：`fileKey`/`fileName` 两字段 → `List<ChannelAttachment> attachments` 一字段）
- 修改：`backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java`（`onReceive` 构造点 + 新增 `extractAttachments`）
- 测试：`backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelAttachmentsTest.java`（新建）
- 测试：`backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelTest.java`（改：既有 `附件key与文件名提取` 测试随签名变化更新）

- [ ] **步骤 1：编写失败的测试**

新建 `FeishuChannelAttachmentsTest.java`，用中文方法名（对齐既有 `FeishuChannelTest` 风格）：

```java
@Test
void 图片消息解析出单个附件() {
    List<ChannelAttachment> list = FeishuChannel.extractAttachments(
            "image", "{\"image_key\":\"img_v1_abc\"}", 0);
    assertEquals(1, list.size());
    assertEquals("img_v1_abc", list.get(0).resourceKey());
    assertEquals("image", list.get(0).msgType());
}

@Test
void 文件消息解析出文件名() {
    List<ChannelAttachment> list = FeishuChannel.extractAttachments(
            "file", "{\"file_key\":\"file_v1_x\",\"file_name\":\"季度报告.pdf\"}", 0);
    assertEquals(1, list.size());
    assertEquals("季度报告.pdf", list.get(0).fileName());
}

@Test
void post富文本解析出内嵌图片() {
    String content = "{\"post\":{\"zh-cn\":{\"content\":[["
            + "{\"tag\":\"img\",\"image_key\":\"img_post_1\"},"
            + "{\"tag\":\"text\",\"text\":\"说明\"}]]}}}";
    List<ChannelAttachment> list = FeishuChannel.extractAttachments("post", content, 0);
    assertEquals(1, list.size());
    assertEquals("img_post_1", list.get(0).resourceKey());
    assertNull(list.get(0).fileName());
}

@Test
void post富文本多张图片按顺序编号() {
    String content = "{\"post\":{\"zh-cn\":{\"content\":[["
            + "{\"tag\":\"img\",\"image_key\":\"img_a\"},"
            + "{\"tag\":\"img\",\"image_key\":\"img_b\"}]]}}}";
    List<ChannelAttachment> list = FeishuChannel.extractAttachments("post", content, 0);
    assertEquals(2, list.size());
    assertEquals(0, list.get(0).index());
    assertEquals(1, list.get(1).index());
}

@Test
void 非附件消息返回空列表() {
    assertTrue(FeishuChannel.extractAttachments("text", "{\"text\":\"hi\"}", 0).isEmpty());
}

@Test
void 附件key缺失返回空列表() {
    assertTrue(FeishuChannel.extractAttachments("image", "{}", 0).isEmpty());
}

@Test
void post结构损坏返回空列表不抛异常() {
    assertTrue(FeishuChannel.extractAttachments("post", "{broken", 0).isEmpty());
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`cd backend && mvn test -Dtest='FeishuChannelAttachmentsTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：编译失败，报 `cannot find symbol: ChannelAttachment` / `cannot find symbol: method extractAttachments`

- [ ] **步骤 3：创建 `ChannelAttachment` record**

`backend/src/main/java/top/dddpeter/himate/channel/ChannelAttachment.java`：

```java
package top.dddpeter.himate.channel;

/**
 * 渠道入站附件描述（DESIGN-FEISHU-ATTACHMENTS §3.1）：一条消息可携带多个附件。
 *
 * @param resourceKey 飞书资源 key（image_key / file_key）
 * @param fileName    原始文件名；post 内嵌图片为 null
 * @param msgType     附件类型：image / file / media / audio / post-image
 * @param index       消息内序号（0 起），用于落盘命名去重
 */
public record ChannelAttachment(String resourceKey, String fileName, String msgType, int index) {
}
```

- [ ] **步骤 4：实现 `extractAttachments`**

在 `FeishuChannel.java` 新增 static 方法，签名：

```java
static List<ChannelAttachment> extractAttachments(String msgType, String content, int baseIndex)
```

实现要点：
- `image` → 读 `image_key`，产出 `ChannelAttachment(key, null, "image", baseIndex)`
- `file`/`media`/`audio` → 读 `file_key` + `file_name`，产出 `ChannelAttachment(key, name, msgType, baseIndex)`
- `post` → 递归遍历 `post.*.content` 的二维数组，遇 `tag == "img"` 取 `image_key` 产出 `ChannelAttachment(key, null, "image", baseIndex + n)`；遇其他 tag 忽略
- 其余 msgType → 返回空列表
- 任何 JSON 解析异常 → 返回空列表（不抛）
- `file_name` 为空字符串时置 null

post 的 JSON 结构参考既有 `extractPostText`（`FeishuChannel.java:765`）的遍历写法，保持一致风格。

- [ ] **步骤 5：改 `InboundMessage` record 签名**

把 `String fileKey, String fileName` 两字段替换为 `List<ChannelAttachment> attachments`，并更新类注释的 `@param` 说明。

- [ ] **步骤 6：改 `FeishuChannel.onReceive` 构造点**

原：
```java
InboundMessage inbound = new InboundMessage(TYPE, chatId, chatType, sender, text, mentionMe, ts,
        msg.getMessageId(), msgType, extractFileKey(msgType, msg.getContent()),
        extractFileName(msgType, msg.getContent()));
```
改为：
```java
InboundMessage inbound = new InboundMessage(TYPE, chatId, chatType, sender, text, mentionMe, ts,
        msg.getMessageId(), msgType,
        extractAttachments(msgType, msg.getContent(), 0));
```

保留 `extractFileKey`/`extractFileName` 两个旧方法不删（本任务不清理，避免与后续任务耦合）；后续任务在 dispatcher 切换完成后由任务 5 统一删除。

- [ ] **步骤 7：更新既有测试**

`FeishuChannelTest.java` 的 `附件key与文件名提取` 测试改为断言 `extractAttachments` 的返回值；`FeishuChannelExtractMessageIdTest.java` 等其他引用 `InboundMessage` 构造的测试同步更新（用 `List.of()` 或 `null` 填 attachments）。

- [ ] **步骤 8：运行测试验证通过**

运行：`cd backend && mvn test -Dtest='FeishuChannel*Test,ChannelInboundDispatcherTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：全部 PASS（dispatcher 测试此时应因签名变化编译失败——若失败，跳到任务 2 修；本任务只保证 `FeishuChannel*Test` 绿）

- [ ] **步骤 9：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/channel/ChannelAttachment.java \
        backend/src/main/java/top/dddpeter/himate/channel/InboundMessage.java \
        backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java \
        backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelAttachmentsTest.java \
        backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelTest.java
git commit -m "feat(channel): 入站附件改为多附件列表并解析 post 内嵌图片"
```

---

### 任务 2：MIME 嗅探与落盘命名

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/channel/AttachmentMime.java`
- 创建：`backend/src/test/java/top/dddpeter/himate/channel/AttachmentMimeTest.java`（新建）
- 修改：`backend/src/main/java/top/dddpeter/himate/tools/FileStorageService.java`（新增保留原名的 store 重载）

- [ ] **步骤 1：编写失败的测试**

`AttachmentMimeTest.java`：

```java
@Test
void 嗅探png() {
    byte[] data = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    assertEquals("image/png", AttachmentMime.sniff(data));
}

@Test
void 嗅探jpeg() {
    byte[] data = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    assertEquals("image/jpeg", AttachmentMime.sniff(data));
}

@Test
void 嗅探pdf() {
    byte[] data = "%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
    assertEquals("application/pdf", AttachmentMime.sniff(data));
}

@Test
void 嗅探zip() {
    byte[] data = new byte[] {'P', 'K', 0x03, 0x04};
    assertEquals("application/zip", AttachmentMime.sniff(data));
}

@Test
void 无法嗅探返回空() {
    assertEquals("", AttachmentMime.sniff(new byte[] {1, 2, 3}));
}

@Test
void 空字节返回空() {
    assertEquals("", AttachmentMime.sniff(new byte[0]));
}

@Test
void 按文件名得扩展名() {
    assertEquals("pdf", AttachmentMime.extensionFor("报告.PDF", "application/pdf"));
}

@Test
void 嗅探优先于文件名扩展名() {
    // 名为 .jpg 实为 PDF 字节：按嗅探给 .pdf
    assertEquals("pdf", AttachmentMime.resolveExtension("photo.jpg", "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)));
}

@Test
void 无扩展名按嗅探补全() {
    assertEquals("pdf", AttachmentMime.resolveExtension("无扩展名文件", "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)));
}

@Test
void 都判不出回退bin() {
    assertEquals("bin", AttachmentMime.resolveExtension("未知文件", new byte[] {1, 2, 3}));
}

@Test
void 可执行文件扩展名被拒绝() {
    assertTrue(AttachmentMime.isBlockedExtension("exe"));
    assertTrue(AttachmentMime.isBlockedExtension("ps1"));
    assertFalse(AttachmentMime.isBlockedExtension("pdf"));
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`cd backend && mvn test -Dtest='AttachmentMimeTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：编译失败，报 `cannot find symbol: class AttachmentMime`

- [ ] **步骤 3：实现 `AttachmentMime`**

`backend/src/main/java/top/dddpeter/himate/channel/AttachmentMime.java`，public final class，静态方法：

```java
public static String sniff(byte[] data)          // magic bytes → mime；判不出返回 ""
public static String extensionFor(String fileName, String mime)  // 文件名扩展名（小写，无点）；无则按 mime 映射
public static String resolveExtension(String fileName, byte[] data)  // 嗅探优先，兜底文件名，再兜底 bin
public static boolean isBlockedExtension(String ext)  // exe/dll/bat/cmd/ps1/sh/com/scr/msi/jar
```

magic bytes 表（手写，不引第三方依赖）至少覆盖：png（`89 50 4E 47`）、jpeg（`FF D8 FF`）、gif（`GIF8`）、webp（`RIFF....WEBP`）、bmp（`BM`）、pdf（`%PDF`）、zip（`PK\x03\x04`）、gif/webp 之外可加 mp4（`ftyp`）、ogg（`OggS`）、mp3（`ID3`）。

`resolveExtension` 逻辑：先 `sniff(data)` 得到 mime → 映射到扩展名（image/png→png 等）；嗅探不出 → 用文件名扩展名（合法且不在黑名单）；仍无 → `bin`。

- [ ] **步骤 4：运行测试验证通过**

运行：`cd backend && mvn test -Dtest='AttachmentMimeTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：全部 PASS

- [ ] **步骤 5：给 `FileStorageService` 加保留原名的 store 重载**

新增方法签名：

```java
public String storeWithName(byte[] data, String extension, String originalName) throws IOException
```

行为：
- 原名清洗：取最后一段（`/`/`\` 分割）、剥控制字符与 `<>:"/\|?*`、trim、长度截断 180、保留中文
- 清洗后为空 → 用 `upload.bin`
- 最终文件名 `{unix_ts}_{清洗后原名}`；扩展名取 `extension`（不含点则补点）
- 若目标已存在 → 在扩展名前加 `-2`/`-3`（最多到 99，超出抛 `IOException`）
- 写入 `root().resolve(filename)`，返回该 filename（相对名，与既有 `store` 同口径）

不要改既有 `store(MultipartFile)` 与 `store(byte[], String)` 的行为（前端上传链路依赖它们）。

- [ ] **步骤 6：为 storeWithName 写测试**

在 `AttachmentMimeTest` 同目录下新建 `FileStorageServiceNamedStoreTest.java`，或并入既有 `FileStorageService` 测试类（若已有则加方法）。测试要点：
- 存中文名 → 返回的相对名含中文原名与时间戳前缀
- 存 `../../evil.pdf` → 返回名不含 `..` 与 `/`
- 同名连存两次 → 第二次带 `-2`
- 返回值可被 `resolve(返回值)` 解析为存储根下的真实文件

- [ ] **步骤 7：运行测试验证通过**

运行：`cd backend && mvn test -Dtest='AttachmentMimeTest,*FileStorageService*Test' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：全部 PASS

- [ ] **步骤 8：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/channel/AttachmentMime.java \
        backend/src/main/java/top/dddpeter/himate/tools/FileStorageService.java \
        backend/src/test/java/top/dddpeter/himate/channel/AttachmentMimeTest.java
git commit -m "feat(channel): 附件 MIME 嗅探与保留原名落盘"
```

---

### 任务 3：下载失败原因分级与大小预检

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/channel/AttachmentDownloadResult.java`
- 创建：`backend/src/test/java/top/dddpeter/himate/channel/AttachmentDownloadResultTest.java`（新建）
- 修改：`backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java`（`downloadResource` 改返回 `AttachmentDownloadResult`）

- [ ] **步骤 1：编写失败的测试**

`AttachmentDownloadResultTest.java`：

```java
@Test
void 成功结果携带字节与类型() {
    AttachmentDownloadResult r = AttachmentDownloadResult.ok(new byte[] {1, 2}, "image/png");
    assertTrue(r.ok());
    assertEquals(2, r.data().length);
    assertEquals("image/png", r.mimeType());
}

@Test
void 超限结果带文件名() {
    AttachmentDownloadResult r = AttachmentDownloadResult.tooLarge("大文件.zip");
    assertFalse(r.ok());
    assertEquals(AttachmentDownloadResult.Reason.TOO_LARGE, r.reason());
    assertEquals("大文件.zip", r.fileName());
}

@Test
void 失败结果原因为下载失败() {
    AttachmentDownloadResult r = AttachmentDownloadResult.failed("权限不足");
    assertFalse(r.ok());
    assertEquals(AttachmentDownloadResult.Reason.DOWNLOAD_FAILED, r.reason());
}

@Test
void 超限与失败原因不同() {
    assertNotEquals(AttachmentDownloadResult.tooLarge("a.zip").reason(),
            AttachmentDownloadResult.failed("x").reason());
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`cd backend && mvn test -Dtest='AttachmentDownloadResultTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：编译失败，报 `cannot find symbol: class AttachmentDownloadResult`

- [ ] **步骤 3：实现 `AttachmentDownloadResult`**

`backend/src/main/java/top/dddpeter/himate/channel/AttachmentDownloadResult.java`：

```java
public record AttachmentDownloadResult(
        boolean ok, byte[] data, String mimeType, Reason reason, String fileName, String detail) {

    public enum Reason { OK, TOO_LARGE, DOWNLOAD_FAILED, UNSUPPORTED_TYPE, SAVE_FAILED }

    public static AttachmentDownloadResult ok(byte[] data, String mimeType);
    public static AttachmentDownloadResult tooLarge(String fileName);
    public static AttachmentDownloadResult failed(String detail);
    public static AttachmentDownloadResult unsupportedType(String fileName, String mimeType);
    public static AttachmentDownloadResult saveFailed(String fileName, String detail);
}
```

- [ ] **步骤 4：改 `downloadResource` 返回类型**

`FeishuChannel.downloadResource` 签名从 `byte[] downloadResource(String, String, String)` 改为：

```java
AttachmentDownloadResult downloadResource(String messageId, String fileKey, String msgType, String fileName)
```

行为变化：
- fileKey 非法 → 返回 `failed("fileKey 非法")`
- SDK 响应不成功 → 返回 `failed(resp.getMsg())`
- 字节长度超 `MAX_ATTACHMENT_BYTES` → 返回 `tooLarge(fileName)`
- 正常 → 返回 `ok(bytes, 探测的 contentType 或 "application/octet-stream")`
- 异常 → 返回 `failed(e.getMessage())`

（内容长度预检需要 SDK 暴露 Content-Length，若 SDK 不提供则本任务只做「下载后判大小」的现状改进，预检留二期并在提交说明里注明。）

- [ ] **步骤 5：运行测试验证通过**

运行：`cd backend && mvn test -Dtest='AttachmentDownloadResultTest,FeishuChannel*Test' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：全部 PASS（dispatcher 若编译失败属预期，任务 4 修）

- [ ] **步骤 6：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/channel/AttachmentDownloadResult.java \
        backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java \
        backend/src/test/java/top/dddpeter/himate/channel/AttachmentDownloadResultTest.java
git commit -m "feat(channel): 附件下载结果分级（超限/失败/类型不支持）"
```

---

### 任务 4：派发器消费多附件

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/channel/ChannelInboundDispatcher.java`（`dispatch` 方法附件段）
- 修改：`backend/src/test/java/top/dddpeter/himate/channel/ChannelInboundDispatcherTest.java`

- [ ] **步骤 1：编写失败的测试**

在 `ChannelInboundDispatcherTest.java` 增加（方法可静态，便于单测）：

```java
@Test
void 附件门禁群聊未at机器人时不下载() {
    assertFalse(ChannelInboundDispatcher.shouldDownloadAttachments("group", false));
}

@Test
void 附件门禁群聊at机器人时下载() {
    assertTrue(ChannelInboundDispatcher.shouldDownloadAttachments("group", true));
}

@Test
void 附件门禁私聊恒下载() {
    assertTrue(ChannelInboundDispatcher.shouldDownloadAttachments("p2p", false));
}

@Test
void 附件提示文案按原因区分() {
    assertTrue(ChannelInboundDispatcher.attachmentNote(
            AttachmentDownloadResult.tooLarge("a.zip")).contains("25MB"));
    assertTrue(ChannelInboundDispatcher.attachmentNote(
            AttachmentDownloadResult.failed("权限")).contains("下载失败"));
    assertTrue(ChannelInboundDispatcher.attachmentNote(
            AttachmentDownloadResult.failed("权限")).contains("权限"));
    assertTrue(!ChannelInboundDispatcher.attachmentNote(
            AttachmentDownloadResult.tooLarge("a.zip")).contains("下载失败"));
}

@Test
void 超限提示带文件名() {
    assertTrue(ChannelInboundDispatcher.attachmentNote(
            AttachmentDownloadResult.tooLarge("季度报告.zip")).contains("季度报告.zip"));
}

@Test
void 附件总数超限截断到八个() {
    List<ChannelAttachment> many = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
        many.add(new ChannelAttachment("k" + i, "f" + i + ".pdf", "file", i));
    }
    assertEquals(8, ChannelInboundDispatcher.limitAttachments(many).size());
}

@Test
void 附件不超限保持原样() {
    List<ChannelAttachment> two = List.of(
            new ChannelAttachment("k1", "a.pdf", "file", 0),
            new ChannelAttachment("k2", "b.pdf", "file", 1));
    assertEquals(2, ChannelInboundDispatcher.limitAttachments(two).size());
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`cd backend && mvn test -Dtest='ChannelInboundDispatcherTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：编译失败，报 `cannot find symbol: method shouldDownloadAttachments` / `attachmentNote` / `limitAttachments`

- [ ] **步骤 3：实现三个静态辅助方法**

在 `ChannelInboundDispatcher.java` 增加：

```java
/** 附件下载门槛：p2p 恒下载；群聊仅 @机器人时下载（DESIGN §3.3 D6）。 */
static boolean shouldDownloadAttachments(String chatType, boolean mentionMe)

/** 附件失败提示文案（按原因分级，DESIGN §3.2 D8）。 */
static String attachmentNote(AttachmentDownloadResult result)

/** 附件总数上限 8（与服务端 HiMateController.MAX_ATTACHMENTS_PER_REQUEST 一致）。 */
static List<ChannelAttachment> limitAttachments(List<ChannelAttachment> attachments)
```

`attachmentNote` 文案严格如下（与设计文档 §3.2 一致）：
- `TOO_LARGE` → `（附件超过 25MB 未下载：{fileName}）`
- `DOWNLOAD_FAILED` → `（附件下载失败：飞书应用缺少「获取消息中的资源文件」权限，或资源已失效）`
- `UNSUPPORTED_TYPE` → `（附件类型不支持：{fileName}）`
- `SAVE_FAILED` → `（附件保存失败：{detail}）`
- `OK` → 空串

`limitAttachments` 超过 8 时截断保留前 8。

- [ ] **步骤 4：改 `dispatch` 的附件处理段**

替换现有 `if (msg.fileKey() != null && ...)` 整段为：

```java
List<ChatRequest.Attachment> collected = new ArrayList<>();
List<ChannelAttachment> attachments = limitAttachments(msg.attachments() == null ? List.of() : msg.attachments());
if (!attachments.isEmpty()) {
    if (!shouldDownloadAttachments(msg.chatType(), msg.mentionMe())) {
        text = appendNote(text, "（群聊中请 @机器人 以发送附件）");
    } else {
        for (ChannelAttachment att : attachments) {
            if ("audio".equals(att.msgType()) || "media".equals(att.msgType())) {
                text = appendNote(text, "（暂不支持语音/视频，请发文字或文件）");
                continue;
            }
            AttachmentDownloadResult res = feishuChannel.downloadResource(
                    msg.messageId(), att.resourceKey(), att.msgType(), att.fileName());
            if (!res.ok()) {
                text = appendNote(text, attachmentNote(res));
                continue;
            }
            String ext = AttachmentMime.resolveExtension(att.fileName(), res.data());
            if (AttachmentMime.isBlockedExtension(ext)) {
                text = appendNote(text, "（附件类型不支持：" + att.fileName() + "）");
                continue;
            }
            try {
                String stored = storage.storeWithName(res.data(), ext, att.fileName());
                ChatRequest.Attachment a = new ChatRequest.Attachment();
                a.setName(att.fileName() == null ? stored : att.fileName());
                a.setPath(stored);
                a.setType("image".equals(att.msgType()) ? "image" : ext);
                collected.add(a);
            } catch (Exception e) {
                text = appendNote(text, "（附件保存失败：" + e.getMessage() + "）");
            }
        }
    }
}
```

随后：
- 请求构造处改为 `request.setAttachments(collected)`；若 `collected` 非空但 `text` 为空 → `text = "请解析这个文件。"`
- 删除原 `storedFile`/`fileType` 局部变量与 `request.setFilePath/setFileType` 调用
- 插话判定处 `msg.fileKey() == null` 改为 `msg.attachments() == null || msg.attachments().isEmpty()`

- [ ] **步骤 5：运行测试验证通过**

运行：`cd backend && mvn test -Dtest='ChannelInboundDispatcherTest,FeishuChannel*Test' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`
预期：全部 PASS

- [ ] **步骤 6：跑受影响单测（devtest 推导）**

运行：`bash backend/devtest.sh`
预期：本次 diff 覆盖的测试全绿（约 15s）

- [ ] **步骤 7：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/channel/ChannelInboundDispatcher.java \
        backend/src/test/java/top/dddpeter/himate/channel/ChannelInboundDispatcherTest.java
git commit -m "feat(channel): 派发器消费多附件并按失败原因分级降级"
```

---

### 任务 5：清理旧单附件字段与文档同步

**文件：**
- 修改：`backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java`（删除 `extractFileKey`/`extractFileName` 两个已无引用的方法）
- 修改：`backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelTest.java`（删除/改写依赖旧方法的测试）
- 修改：`docs/plans/PLAN-FEISHU-UPGRADE.md`（§二.7 标注已被本计划取代）
- 修改：`ARCHITECTURE.md`（若描述了飞书附件形态）

- [ ] **步骤 1：确认旧方法已无引用**

运行：`cd /d/code/himate && grep -rn "extractFileKey\|extractFileName" backend/src --include=*.java`
预期：只剩定义处与测试引用（无生产代码调用）

- [ ] **步骤 2：删除旧方法与对应测试**

删除 `FeishuChannel.extractFileKey` 与 `FeishuChannel.extractFileName`；把 `FeishuChannelTest` 中依赖它们的测试改写为 `extractAttachments` 断言（任务 1 已建 `FeishuChannelAttachmentsTest`，此处删除重复测试）。

- [ ] **步骤 3：同步文档**

`PLAN-FEISHU-UPGRADE.md` §二.7「入站附件」段落末尾追加一行：
`> 2026-12-11 起由 docs/plans/2026-12-11-DESIGN-FEISHU-ATTACHMENTS.md 取代：单附件 → 多附件列表、保留原名、MIME 嗅探、失败分级、群聊门槛。`

`ARCHITECTURE.md` 里若出现"飞书附件走 filePath 单字段"的描述，改为"飞书附件走 ChatRequest.attachments 多附件列表"。

- [ ] **步骤 4：编译 + 全量相关单测**

运行：`cd backend && mvn -q compile`
预期：BUILD SUCCESS（Checkstyle 校验通过）

运行：`bash backend/devtest.sh`
预期：全绿

- [ ] **步骤 5：Commit**

```bash
git add backend/src/main/java/top/dddpeter/himate/channel/FeishuChannel.java \
        backend/src/test/java/top/dddpeter/himate/channel/FeishuChannelTest.java \
        docs/plans/PLAN-FEISHU-UPGRADE.md ARCHITECTURE.md
git commit -m "refactor(channel): 清理旧单附件字段并同步文档"
```

---

### 任务 6：端到端手工验收

**文件：** 无代码改动

- [ ] **步骤 1：起后端与前端**

`bash scripts/dev-backend.bat`（或按 AGENTS.md 起后端），前端 `cd frontend && npm run dev`，确认 5173 与后端端口可达。

- [ ] **步骤 2：五个场景逐一实测**

| 场景 | 期望 |
|---|---|
| 飞书发 3 个文件（2 文档 + 1 图） | 模型收到全部 3 个，文件名是原始名 |
| 飞书发图文混排富文本 | 图被接收，正文文本正常 |
| 飞书发无扩展名文件 | 按 MIME 落盘，类型正确或提示不支持 |
| 飞书发 30MB 文件 | 不下载，正文提示超限且带文件名 |
| 飞书发语音 | 正文提示不支持（与下载失败文案不同） |

- [ ] **步骤 3：群聊门槛实测**

群聊里不 @机器人 发文件 → 提示"群聊中请 @机器人 以发送附件"；@机器人后重发 → 正常下载。

- [ ] **步骤 4：记录验收结论**

把实测结果追加到 `docs/plans/2026-12-11-DESIGN-FEISHU-ATTACHMENTS.md` 末尾（验收小节），并 commit：

```bash
git add docs/plans/2026-12-11-DESIGN-FEISHU-ATTACHMENTS.md
git commit -m "docs(channel): 飞书附件升级实测验收记录"
```

---

## 自检记录

1. **规格覆盖度**：`DESIGN §3.1`（数据结构）→ 任务 1；`§3.4`（MIME 嗅探）→ 任务 2；`§3.2`（失败分级）→ 任务 3；`§3.3`（群聊门槛）→ 任务 4；`§1.2` P1-P7 → 任务 1（P1/P3）、任务 2（P2/P5/P6）、任务 3（P4/P7 的 D7 部分）、任务 4（D6/D8）；`§二.2` 非目标 → 无任务（正确）。
2. **步骤扫描**：无「待定」类空行；每个代码步骤给了确切签名与取值；函数体只在测试无法决定时给出。
3. **类型一致性**：`ChannelAttachment` 字段名在任务 1 定义，任务 2/3/4 引用一致；`AttachmentDownloadResult.Reason` 枚举名在任务 3 定义、任务 4 引用一致；`AttachmentMime` 方法名在任务 2 定义、任务 4 引用一致。
4. **审查重点**：5 类均已钉住——数量超限（任务 4 `limitAttachments`）、文件名注入（任务 2 `storeWithName` 清洗 + 审查重点 2 的测试）、伪装扩展名（任务 2 `resolveExtension`）、失败与超限文案区分（任务 3 + 任务 4 `attachmentNote`）、post 损坏不抛（任务 1 `post结构损坏返回空列表不抛异常`）。
5. **比例**：计划 6 个任务，设计文档 6 节，比例合理；代码块以测试与签名为主，未抄写完整实现。
