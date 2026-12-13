# PLAN-IMAGE-ANCHOR-FIX：生图意图「锚点守门」误杀首次明确生图请求

> 2026-12-15 排查定稿（事故实证：2026-12-13 会话 1797152750595-9blhng，柴犬法师图事件）。

## 事故回放

1. 用户上传柴犬法师图，会话内先做图片分析（`handleImageChat` 链路，不算生图）
2. 20:50 用户发「帮我生成同一个系列的另外一张这种图片」
3. 语义分类器**正确判出** `image`（日志：LLM 调用 2868 token，意图=image）
4. 但锚点守门 `imageIntentUnanchored(s)` 查 `imageSticky` 表：本会话从未成功生过图 → sticky=null
5. null → 判定「image 无依附」→ 降级 `SIMPLE_CHAT`（HiMateService.java:3003-3006）
6. 主 agent 无生图工具，只能口头答应「这就生成」，实际无事发生
7. 日志铁证：`[trace] intent=chat reason=image降级_无未过期生图上下文`

## 根因

守门规则设计初衷（2026-12-06 事故）：防「移动过去」这类**对 chat 提议的确认句**被分类器脑补成生图。守门依据 = 有无未过期生图粘滞上下文。

缺陷：**「无生图上下文」≠「无生图意图」**。首次明确生图请求（「帮我生成一张图」）天然无上下文，被一刀切拦死。守门本意是「防脑补」，实现却成了「防首图」。

分类器其实已能正确区分（本例中它带最近对话上下文判出了 image）——守门在防一个已被上游解决的旧问题。

## 修复方案

**分类器判 image 时，锚点守门按「消息语义强度」分流**（HiMateService.java:2998-3007）：

```
消息含明确生图动词（IMAGE_KEYS 命中，且无否定语境）→ 放行（有明确意图，不需要锚点）
无动词短句（「再来一张」「换个颜色」「移动过去」）→ 维持锚点守门（防脑补）
```

具体改法（`classifyByLlm` 的 image 分支）：

```java
case "image" -> {
    if (imageIntentUnanchored(s) && !explicitImageIntent(msg)) {
        // 原降级逻辑：无锚点且消息无明确生图动词 → 降 chat（防「移动过去」脑补）
        log.info(...);
        return Intent.SIMPLE_CHAT;
    }
    // 有动词或已有粘滞上下文 → 放行 MEDIA_GENERATION
    ...
}
```

`explicitImageIntent(msg)`（新 helper，包内可见供单测）：

- 复用现有 `IMAGE_KEYS` 词表 + `isNegatedMediaRequest(msg, IMAGE_KEYS)` 否定语境排除（「不要生成」不直通）；
- 长文本护栏：msg 超 `LONG_TEXT_MEDIA_GUARD_CHARS`（4000 字）不判明确意图（超长文本是分析素材，2026-12-11 事故口径）；
- 结构图/文件操作不在本 helper 处理——上游 `classifyIntent` 的否决规则已先行排除（isStructureDiagramRequest / isFileOperationRequest）。

## 不做什么

- 不动 `IntentClassifier` 提示词（分类器判定正确，问题在守门）
- 不动 `IMAGE_STICKY_MS` 粘滞窗口时长（5 分钟）
- 不动「延续调图」的锚点要求（无动词短句仍需上下文，防脑补语义保留）
- 不动 `stickToRecentImage` 短句粘滞与 `fallbackMediaKind` 规则兜底

## 验收（单测钉住）

`HiMateServiceTest`（或既有意图分类测试类）新增：

1. **首次明确生图**：「帮我生成一张柴犬法师的图」+ sticky=null → MEDIA_GENERATION（原实现降 chat，修复后放行）
2. **首图否定语境**：「不用生成图片了」+ sticky=null → SIMPLE_CHAT（否定不直通，维持守门）
3. **无动词短句**：「再来一张」+ sticky=null → SIMPLE_CHAT（锚点守门保留，防脑补）
4. **有锚点短句**：「换个颜色」+ sticky 未过期 → MEDIA_GENERATION（原行为不变）
5. 超长文本带生图词 + sticky=null → SIMPLE_CHAT（长文本护栏）

编译验证：`cd backend && mvn -q compile`；定向单测 `mvn test -Dtest='HiMateServiceTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`。

## 预计工作量

实现 + 单测约 30 分钟。只动 `HiMateService.java` 一个文件 + 测试类。
