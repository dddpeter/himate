# KNOWN-ISSUE：收尾竞态导致插话静默丢失（气泡停在「已插话」，会话像卡死）

- **记录**：2026-12-09（Peter 实测反馈）
- **状态**：❌ 未修
- **症状**：会话回复**快结束时**插话，气泡显示「已插话」，但此后没有任何下文——插话既没被模型看到、也没转正式消息补发，也没有任何失败提示，看起来像会话卡死。
- **设计预期（对照）**：最终作答轮注入的插话（没有下一轮）本应由流收尾器经 `interjection_undelivered` 事件下发，前端标「未送达」并自动补发为正式消息（InputArea.tsx:416 `undeliveredHandler`；仅当用户已抢先发起新回复时跳过自动补发）。即设计上「快结束的插话」≈ 自动转排队补发，不该无声消失。
- **初步怀疑根因（未验证）**：interject 准入只查 `streamHubs` hub 非空且非 userStopped（HiMateService.java:743-748）；而流收尾序列为 `drainUnconsumedInterjections`（:1375）→ 下发 undelivered 事件 → 后续 `clearInterjections`（:1341 一带）。若插话恰好落在 **drain 之后、clear 之前**的窗口：准入通过（hub 还在）→ 永不注入 → 被 clear 静默清空 → 无 undelivered 事件 → 气泡停在「已插话」，前端永远不补发。次级怀疑：`currentBusyRef` 残留 true 时 undeliveredHandler 跳过自动补发，气泡停在「未送达」但用户没注意到徽标。
- **修法候选**：
  1. 收尾序列加插话终查：clear 前再 drain 一次（drain 挪到 clear 前最后一刻），或 drain/clear 收进同一把锁，消灭「准入通过但被 clear 吞掉」的窗口；
  2. 兜底：前端对「已插话」气泡做超时检测（如流结束后 30s 仍无 consumed/undelivered 事件）→ 自动转「未送达」可手动重发；
  3. 与 PLAN-MULTI-CLIENT-SESSION 的插话收口（owner 校验 + 广播）一并重做时根治。
- **关联**：docs/plans/2026-12-09-PLAN-MULTI-CLIENT-SESSION.md（插话机制重做，修复可并入其 R1/R4）
- **修复时**：读 AssistantRegistry.injectInterjection / drainUnconsumedInterjections / clearInterjections 全链 + streamToken 收尾序列，先证实竞态窗口确实存在再动手；改动走 devtest.sh；回归「最终作答轮插话 → 未送达 → 自动补发」既有路径。
