# PLAN：飞书通道稳定性修复（合并既有 Known Issue + picoclaw 对比发现）

> 2026-12-12 制定。来源两条线：
> 1. himate 自身已知问题（`2026-12-09-KNOWN-ISSUE-feishu-channel-bugs.md` + `2026-12-12-KNOWN-ISSUE-feishu-image-base64.md`）
> 2. 与 picoclaw（`D:/code/picoclaw`）飞书通道对比发现的架构级缺口
> 与既有文档关系：`PLAN-FEISHU-UPGRADE.md` §八 Client 复用、§六 状态机、§十 限流退避已落地；
> 流式卡片（`2026-12-08-PLAN-FEISHU-STREAMING-CARD.md`）已迭代到第三次。本文在此之上补稳定性欠账。

---

## 一、问题清单（按优先级排序）

### P0 — 数据/功能硬伤（用户可感知的错误行为）

| # | 问题 | 来源 | 状态 | 影响 |
|---|---|---|---|---|
| **P0-1** | 飞书发图后模型只看到 base64 文本，不做视觉识别 | 已知 BUG-2 复发 | **未修（假修 8455bd6）** | 图片场景完全不可用，用户发图 = 丢图 |
| **P0-2** | Token 被吊销后所有 API 调用持续失败直到自然刷新（~2h） | picoclaw 对比 | **未发现** | 密钥轮转/飞书侧偶发 token 失效 → 飞书通道整体瘫痪 2 小时 |

### P1 — 架构缺失（平时无感，命中即炸）

| # | 问题 | 来源 | 状态 | 影响 |
|---|---|---|---|---|
| **P1-1** | WS 连接 `stop()` 只置 null，无优雅关闭 | picoclaw 对比 | **未修** | SDK WS 线程悬挂后台；配置变更重启时旧连接残留 |
| **P1-2** | `EventDispatcher` 未注册 `CardActionTrigger` | picoclaw 对比 | **未修** | 卡片交互按钮（审批、停止）收不到回调——但**v1 不打算做卡片按钮**（见 streaming card plan），暂缓 |
| **P1-3** | 无 Lark 国际版域名切换 | picoclaw 对比 | **不需要** | himate 面向国内用户，硬编码 feishu.cn 足够 |

### P2 — 体验增强（观察后再动）

| # | 问题 | 来源 | 状态 | 影响 |
|---|---|---|---|---|
| **P2-1** | 卡片发送不检测 11310（table limit）降级文本 | picoclaw 对比 | 不紧急 | himate 卡片目前无表格，picoclaw 有所以需要 |
| **P2-2** | WS 重连失败无日志（依赖 SDK autoReconnect） | picoclaw 对比 | 可接受 | himate 有凭证预检兜底 |

---

## 二、逐项设计

### P0-1 飞书图片 base64 → 出站 content 结构修复

**根因复核**（来自 `2026-12-12-KNOWN-ISSUE-feishu-image-base64.md`）：

HiMate 侧对象构造链看着正确（download → byte[] → Base64 → `Image.base64Data` → `ImageContent.from(image)` → `UserMessage.from(contents[])`）。问题在**出站到上游模型这一段**——模型实际拿到的是序列化文本形态的 base64，不是被当图像 token 消费的 `image_url` content。

**修复步骤**：

1. **抓出站请求体确认根因**：开 `LlmCallLogListener` / `CALL_LOG`，确认发给上游的 JSON 里图片是不是 `{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,..."}}`，还是被拼进 `text` 字段。

2. **MIME 嗅探兜底修复**（可能已经在附件升级里修了，需验证）：
   - `AttachmentMime.resolveExtension` 已按 magic bytes 嗅探 → 落盘扩展名可靠
   - 但 `imageContentOf` 走的是 `mimeTypeOf(文件名)` → 旧 jar 可能还是按文件名判 MIME
   - **修复**：`imageContentOf` 改用 `AttachmentMime.sniff` 嗅探结果，不依赖文件名

3. **检查 LangChain4j 出站序列化**：`buildMultimodalMessage` → `UserMessage.from(contents[])` → 上游模型网关的序列化实现。如果某个 transformer 重建 `UserMessage` 时丢了 `ImageContent`（`MessageSanitizer.repairBlankUserMessage` L202 已确认跳过多模态），需要逐点排查。

4. **验收**：飞书发一张内容明确的图（如写了字的纸），模型能直接描述画面，全程不调任何识别工具。出站日志里图片是独立 `image_url` content，不是 text 里的 base64 串。

**涉及文件**：
- `backend/.../service/HiMateService.java`（`imageContentOf` / `buildMultimodalMessage`）
- `backend/.../service/HiMateAssistant.java`（`chatWithImage`）
- 可能涉及 `MessageSanitizer.java` / `AssistantRegistry.java`

---

### P0-2 Token 缓存失效机制

**背景**：飞书 tenant_access_token 在有效期内（~2h）被吊销时，SDK 内置缓存不知道，所有出站调用（发消息、卡片更新、reaction）持续失败，直到 SDK 自然刷新 token。picoclaw 自定义了 tokenCache + 每处 API 都检查 `99991663` 错误码。

**picoclaw 参考实现**：
```go
// token_cache.go — 自定义带 InvalidateAll 的缓存
type tokenCache struct { mu sync.RWMutex; store map[string]*tokenEntry }
func (c *tokenCache) InvalidateAll() { clear(c.store) }

// feishu_64.go — 每处 API 调用都检查
const errCodeTenantTokenInvalid = 99991663
func (c *FeishuChannel) invalidateTokenOnAuthError(code int) {
    if code == errCodeTenantTokenInvalid { c.tokenCache.InvalidateAll() }
}
```

**Java SDK 方案选择**：

Java SDK（`com.lark.oapi.Client`）内置 token 缓存，没有 `InvalidateAll` 方法。两种方案：

| 方案 | 做法 | 代价 |
|---|---|---|
| **A：重建 Client**（推荐） | 检测到 99991663 → 置 `apiClient = null` → 下一次 `api()` 调用自动重建新 Client（新 Client 走一次取 token 往返拿到新鲜 token） | 重建成本 ≈ 1 次取 token HTTP 往返（<100ms），可接受 |
| B：反射清缓存 | 用反射拿到 SDK 内部 `tokenCache` 字段并 clear | SDK 升级可能破反射；脆弱 |

**方案 A 详细设计**：

```java
// FeishuChannel.java — 新增常量与方法
private static final int TOKEN_INVALID_CODE = 99991663;

/**
 * 所有飞书 API 调用的统一错误处理入口：检查 token 失效码，命中则置空 apiClient
 * 让下一次 api() 重建 Client。picoclaw 实证：SDK 内置缓存不会自动清，必须手动。
 */
private boolean handleApiError(BaseResponse<?> resp, String context) {
    if (resp.success()) return false;
    if (resp.getCode() == TOKEN_INVALID_CODE) {
        log.warn("飞书 token 已失效，重建 Client: context={}", context);
        apiClient = null; // api() 方法下次会重建
        apiClientKey = null;
    } else if (resp.getCode() == RATE_LIMIT_CODE) {
        // 频控退避由调用方重试处理（已存在）
    } else {
        log.warn("飞书 API 失败: context={} code={} msg={}", context, resp.getCode(), resp.getMsg());
    }
    return true;
}
```

然后把 `handleApiError` 插进每个 API 调用点（`postText`、`addTypingReaction`、`removeTypingReaction`、`downloadResource`、`createCard`、`sendCardMessage`、`updateCard`、`elementContent`、`cardSettings`、`deleteMessage`）——每个方法现在都是 `resp.success() ? ... : log.warn + return`，改为 `resp.success() ? ... : handleApiError(resp, "xxx") + return`。

**涉及文件**：
- `FeishuChannel.java`（约 10 个 API 方法的错误处理块）
- 单测：新增一个验证 token 失效后 Client 重建的方法（mock Client 两次调用不同实例）

---

### P1-1 WS 连接优雅关闭

**现状**（`FeishuChannel.stop()`）：
```java
wsClient = null; // SDK WS Client 无显式 close：进程内引用即弃，连接由 SDK 生命周期管理
state = State.DISABLED;
```

**picoclaw 做法**：
```go
runCtx, cancel := context.WithCancel(ctx)
wsClient.Start(runCtx)  // WS 接收 context
// Stop()
cancel()  // 让 WS 线程收到 context.Done() 优雅退出
```

**Java SDK 方案调研**：
Java SDK `com.lark.oapi.ws.Client` 类需要确认是否有 `close()` / `shutdown()` / `stop()` 方法。如果没有，退而求其次：

1. **Java SDK 有 close 方法** → `client.close()` 直接用
2. **Java SDK 无 close 方法** → 用反射或暴力：
   - `((com.lark.oapi.ws.Client) wsClient).close()` — 先查源码
   - 退级：`wsClient = null` 后，SDK 内部的 WS 线程可能还在跑；需要启动一个守护线程在 `stop()` 后 sleep 几秒然后检查连接是否还活着，强制 shutdown hook 兜底
   - 最退级：接受现状（桌面场景用户少重启飞书通道），但**必须在注释里诚实注明**

**动手前先做**：`javap -public com.lark.oapi.ws.Client` 或查 SDK 源码/文档，确认 Client 是否有关闭方法。

**涉及文件**：
- `FeishuChannel.java`（`stop()` 方法 + 可能需要字段 `wsShutdownHook`）

---

### P1-2 CardActionTrigger 事件（暂缓）

`2026-12-08-PLAN-FEISHU-STREAMING-CARD.md` §二 已明确「v1 不做卡片按钮」——停止用文本命令。但如果将来要做审批卡交互，需要：

```java
EventDispatcher dispatcher = EventDispatcher.newBuilder("", "")
    .onP2MessageReceiveV1(...)
    .onP2CardActionTriggerV1(event -> {
        String action = event.getEvent().getAction().getValue();
        // 路由到批准/拒绝/停止等逻辑
    })
    .build();
```

暂缓，等有具体卡片交互需求时再纳入。

---

## 三、批次与验收

| 批次 | 内容 | 涉及文件 | 验收 |
|---|---|---|---|
| **1** | P0-2 Token 缓存失效（影响面最大，最容易做） | FeishuChannel.java + 单测 | 编译过；单测验证 client 重建路径；真机手动吊销 token 后发消息看是否自愈 |
| **2** | P1-1 WS 优雅关闭 | FeishuChannel.java | 先 javap 确认 SDK 能力；重启通道后 netstat 无悬挂连接 |
| **3** | P0-1 图片 base64 | HiMateService + 可能涉及多文件 | 出站日志确认 content 结构；真机发图模型能描述画面 |

批次 1 和 2 可以并行（互不影响），批次 3 需要先抓日志确认根因再动手。

**全局红线**：
- `mvn compile` + 全量单测过
- 改动前 `git status` 复查，不动他人在途改动
- 每批独立 commit，中文 conventional

---

## 四、风险与边界

- **Java SDK 2.5.3 的 close 方法缺失**：javap 验证后才能确定 P1-1 能否真做；若确实无 API，只能接受现状并诚实注释
- **图片 base64 根因不在 himate 侧**：如果出站 JSON 结构正确、问题在上游代理，那 himate 侧零改动，需要修代理
- **99991663 错误码**：飞书可能换码或新增码，handleApiError 里硬编码是脆弱的；如果观察到其他 auth 相关错误码（如 99991401/99991668），一并纳入
- **不做 Lark 国际版**：himate 面向国内用户，硬编码 feishu.cn 足够；若有海外用户诉求，加一个 `isLark` 配置项切域名（picoclaw 做法）
- **不做 CardActionTrigger**：v1 停止用文本命令；审批卡交互等有明确需求再上
