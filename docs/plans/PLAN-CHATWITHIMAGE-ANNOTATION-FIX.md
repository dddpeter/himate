# PLAN：修 chatWithImage 注解压平根因（2026-12-13）

## 一、根因（langchain4j 1.18.0 源码级实锤）

`StreamingAssistant.chatWithImage` / `HiMateAssistant.chatWithImage` 的签名：

```java
TokenStream chatWithImage(@UserMessage dev.langchain4j.data.message.UserMessage message, @MemoryId Object sessionId);
```

`@UserMessage` 注解参数在 DefaultAiServices（1.18.0）的处理链：

1. `findUserMessageTemplateFromAnnotatedParameter`：参数带 `@UserMessage` 且**不是** `Content` / `List<Content>` → 调 `InternalReflectionVariableResolver.asString(args[i])` —— **UserMessage 对象被 `toString()` 当成消息模板**；
2. 模板经 `PromptTemplate.apply` → 产出**单 TextContent** 的 UserMessage；
3. toString 文本里含 base64 全文与 Java 字段词汇（`ImageContent { base64Data=..., detailLevel = LOW ... }`）。

**下游连锁**：压平后的纯文本 UserMessage 被 `chatMemory.add()` 持久化 → 记忆里根本没有 ImageContent part → `stripImageParts` / `evictImageParts` 永远扫不到 → base64 跨轮重放。

## 二、证据链（会话 1797152750595-9blhng，2026-12-13）

| 证据 | 数值 | 结论 |
|---|---|---|
| 发图轮 round1 input_tokens | 609263（基线 92K + 51.7万 ≈ 821K chars base64 文本计价） | 直注即压平 |
| 第二轮 input_tokens | 610300（压平文本钉在记忆里重放） | 回收逻辑扫不到（无 ImageContent part） |
| 模型独白词汇 | "ImageContent with base64Data"、"detailLevel = LOW" | Java toString 字段名，非线上协议字段（`detail`） |
| magpie 网关 8 组探针 | 同图同端点直连全部真视觉（1418 图像 token） | 网关/模型/参数全排除 |
| 部署 jar 711fee3 | 签名/strip 逻辑与 HEAD 一致，langchain4j 1.18.0 | 非旧版本问题 |

## 三、修复：签名改 `@UserMessage List<Content>`（官方正解路径）

1.18.0 源码已核实：`List<Content>` 参数满足 `isListOfContents` → `getUserMessageTemplate` 返回空模板 → `prepareUserMessage` 走 `UserMessage.from(contents)` 分支 → **多模态 contents 原样保留**（TextContent + ImageContent 完整重建）；`AiServiceValidation` 对参数类型无限制。

### 改动点（4 处 + 1 测试）

| 文件 | 改动 |
|---|---|
| `HiMateAssistant.java` L194-216 | javadoc 修正（压平根因改述）+ 签名 `@UserMessage UserMessage` → `@UserMessage List<Content>` |
| `StreamingAssistant.java` L26-45 | 同上（javadoc + 签名） |
| `HiMateService.java` L700（同步调用点） | `chatWithImage(um, sessionId)` → `chatWithImage(um.contents(), sessionId)` |
| `HiMateService.java` L1396-1401（流式调用点） | 同上 |
| 新增 `ChatWithImageContentContractTest` | AiServices 契约测试：假 ChatModel 捕获 ChatRequest，断言 List<Content> 参数的 ImageContent 原样进 messages、无 toString 压平字样 |

`buildMultimodalMessage` 本身不改（返回 UserMessage 是对的，调用点取 `.contents()`）。

### 非目标（沿用 PLAN-IMAGE-PIPELINE 既有分期）

- ImageScale 源头压缩（R1）、压平网关 4xx 分诊（R2）、注入预算门（R3）——本次只修注解压平根因
- 旧会话 9blhng 里已压平的历史消息不做迁移（删除会话重建即可）

## 四、验证

1. `cd backend && mvn -q compile`（Checkstyle 过）
2. `mvn test -Dtest='ChatWithImageContentContractTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`（新契约测试绿）
3. `bash backend/devtest.sh`（受影响面回归绿）
4. 实测验收（师兄操作）：桌面版重装/重启后对 trae-cn 档案发真图 → 模型直接描述柴犬法师、llm_call_stats input ≈ 92K+1.4K（非 +51.7万）

## 五、提交

`fix(chat): chatWithImage 改 @UserMessage List<Content>，根治 UserMessage toString 压平`

单笔提交（一处根因一处修）；版本号不单独 bump（随下次发版）。
