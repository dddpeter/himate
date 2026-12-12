# 2026-12-12 KNOWN-ISSUE — 「画架构/链路图」被意图路由判成文生图（Peter 实测报）

来源：飞书端实测，2026-12-12 00:38，本地安装版 HiMate。

## 现象

请求：「把 hiMate 当前单 Agent 的会话链路（HiMateAssistant → 工具轮次 → SSE 流）画个对比基线」

飞书卡片显示的实际执行链：

| 步骤 | trace | 说明 |
|---|---|---|
| 1 | `polishPrompt` 1.7s | 润色成「一张清晰的单Agent会话链路架构对比基线图，展示从客户端到后端的核心流程。画面中央为线性流程图，左…」 |
| 2 | `generateImage` | 调文生图，`style=realistic` |

用户要的是**结构图基线**（节点、连线、流向要准，文字要可读），走成了**文生图**（结构关系画不准、中文文字糊）。多花一次 LLM 润色 + 一次生图，结果还不可用。

## 系统里早有规则，但够不着这条链路

两处都已明确「结构图不走文生图」：

| 位置 | 原文 |
|---|---|
| `HiMateAssistant.CAPABILITIES` L32-33 | 「结构图（架构图/流程图/线框图）用 SVG 或 Mermaid 代码产出，不走图片生成」 |
| `IntentClassifier` 分类 few-shot L47 | `"画一张我们软件的架构图/线框图/流程图" → chat（结构图由聊天链路用 SVG/Mermaid 绘制，文生图画不准结构关系）` |

问题在于：**规则写在 chat 链路的 AiService 提示词里，而意图路由在模型介入之前就已经分流**。判成 image 后直接进 `handleMedia`，`HiMateAssistant` 的 chat 提示词根本没机会生效。分类器那句反例又只覆盖显式「架构图/线框图/流程图」字样，用户说的「对比基线」「会话链路」没命中；同组 L46 `"帮我画一张猫" → image` 让「画」字成了文生图强信号，字面压过语义。

## 代码链路

```
用户消息
  → IntentClassifier 判 image（announced）
  → HiMateService.handleMedia：pendingMediaKinds.remove(sessionId)
  → resolveMediaKind(msg, announced, ...)：announced != null 直接返回 IMAGE（L841-842），关键词兜底不参与
  → polishImagePrompt（L789）→ generateImageFile（L890）
```

`resolveMediaKind` 对 IMAGE 没有否决闸。对比 PPT 分支有 `isNegatedMediaRequest` 做零成本最后拦截（L905-908，注释标着「2026-12-11 事故回归」），结构图这边缺同款防线。

## 修复入口

1. **分类器 few-shot 补同义表述**：image 反例加「对比基线 / 链路图 / 时序图 / 拓扑图 / 模块图 / 画个图说明流程 / SVG / Mermaid」；同时把「画」字降权——「画一张猫」是文生图，「画一张架构图」不是。
2. **加结构化图否决闸**：`resolveMediaKind` 或 `handleMedia` 入口命中结构图表述时强制落到 chat；对齐 PPT 的 `isNegatedMediaRequest` 模式。
3. **规则单一事实源**：`HiMateAssistant.CAPABILITIES` 那条规则同步进 `IntentClassifier` 的分类提示词，别只写在够不着的 chat 链路里。

## 验收标准

- 发「把 X 画个对比基线」「画一下会话链路」「画个架构图」→ 走 chat 链路产出 SVG/Mermaid，trace 里**不出现** `polishPrompt` / `generateImage`。
- 发「画一张猫」→ 仍正常走文生图，不能一刀切误伤。

## 状态

- [ ] 未修。仅记录，未改代码。
