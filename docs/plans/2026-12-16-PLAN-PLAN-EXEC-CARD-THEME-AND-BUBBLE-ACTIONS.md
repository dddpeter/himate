# plan 执行确认卡主题化 + 气泡动作条遮挡修复

> 状态：已执行（v2 修订）· 日期：2026-12-16 · 作者：HiMate 会话
> 关联：`frontend/src/components/Chat/PlanExecPanel.tsx`、`frontend/src/components/Chat/PlanExecPanel.scss`、`frontend/src/components/Chat/MessageItem.scss`、`frontend/src/components/Chat/MessageList.scss`

---

## 1. 现状与问题

两个问题都在前端样式层，纯 CSS/JSX 改动，不涉及后端与状态逻辑。

### 1.1 plan 执行确认卡与主题不搭

plan 模式回合结束（最后一条助手消息含「计划结束」标记）且会话空闲时，`PlanExecPanel` 常驻输入框正上方询问「是否按计划执行」。

当前样式（`PlanExecPanel.scss`）：

| 元素 | 现状 | 问题 |
|---|---|---|
| 卡片底 | `--color-surface` 纯灰面 | 与 `--color-bg` 差一档，层次弱，像「一块浮起来的灰板」 |
| 卡片边 | `color-mix(primary 35%, border)` | 35% 主色混边框在暗色主题下几乎看不出主色倾向 |
| 阴影 | 硬编码 `rgba(0, 0, 0, 0.25)` | 未走 `--shadow` 令牌，亮色主题下是脏灰影 |
| 徽章 | 裸 emoji `📋`，无容器 | 与邻居 ConfirmPanel 的 chip 徽章体系不一致，emoji 在多平台字形差异大 |
| 模式标签 | `plan → craft` 纯文本 + `--color-faint` | 弱到几乎读不出，缺 pill 徽章的锚点感 |
| 主按钮 | `--color-primary-light` 浅色底 + 40% 主色边 | 主推进动作不够「可点」，与次按钮权重区分不明显 |

对照 `ConfirmPanel.scss`（同位确认浮卡）：有 `--color-warning` 软色卡面、pill 徽章、`--color-primary-light` 主按钮 + hover。执行卡是流程推进卡而非危险审批卡，应有自己的主色体系，不复用 warning。

### 1.2 气泡 hover 动作条被下一条消息遮住

`.message-bubble__actions`（复制 / 从此处编辑）以 `position: absolute; top: 100%` 锚在气泡下沿外侧，落在「消息行下方 25px」的空隙里（3px margin + 22px 高）。

遮盖根因：

- `.message-list` 的行间距只有 `gap: 2px`，气泡下方空隙（25px）实际落在**下一条消息的 meta 行**（头像 + 角色名 + 时间）所占的垂直区域内；
- `.message-item` 是 `display: block` 且**没有 `position` / `z-index`**，动作条所在的气泡有 `position: relative`（`.message-bubble`），但气泡自身的 `z-index` 为 `auto`——**下一条消息的 DOM 顺序在后、同样绘制在气泡之后**，于是 meta 行的头像与名称覆盖在动作条图标上方。

结果：hover 某条消息想点「复制」，图标被下一条消息的「HiMate + 名称」压住，只能靠鼠标精确点未被压住的部分。

---

## 2. 目标与非目标

**目标**

1. 执行确认卡在 10 套主题（暗/亮 × 克莱因蓝/暖橙/翠绿/樱粉/紫罗兰）下都呈现明确的主色倾向与层次，不再像灰板。
2. 气泡 hover 动作条始终完整可见、可点击，不被下一条消息的 meta 行遮住。

**非目标**

- 不改 plan 执行卡的出现/消失逻辑（`PLAN_END_MARKER` 判定、dismiss 语义、plan-exec 事件派发）——本次只改外观。
- 不动 ConfirmPanel / TaskRail / InterruptedTurnBanner 等邻居组件的样式。
- 不调整消息列表的整体行距（gap 2px 保持，见 §5 可选加项）。
- 不做浏览器截图级像素回归（项目无前端 E2E 截图链路）；验证到「构建通过 + 目视三个主题」为止。

---

## 3. 改动一：执行确认卡主题化

### 3.1 `PlanExecPanel.scss`

**(a) 卡片：主色轻染底 + 左竖条**

```scss
.plan-exec-panel__card {
  position: relative;
  padding: var(--space-3) var(--space-4);
  border: 1px solid color-mix(in srgb, var(--color-primary) 28%, var(--color-border));
  border-radius: var(--radius-lg);
  background:
    linear-gradient(color-mix(in srgb, var(--color-primary) 7%, var(--color-surface)),
                    color-mix(in srgb, var(--color-primary) 7%, var(--color-surface)));
  box-shadow: var(--shadow);
  overflow: hidden;               /* 让左竖条贴合圆角 */
}
```

左竖条用伪元素（不占文档流，不影响现有 padding）：

```scss
.plan-exec-panel__card::before {
  content: '';
  position: absolute;
  left: 0; top: 0; bottom: 0;
  width: 3px;
  background: var(--color-primary);
}
```

**(b) 徽章：emoji 改主色浅底圆角 chip**

```scss
.plan-exec-panel__badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px; height: 22px;
  border-radius: var(--radius);
  background: var(--color-primary-light);
  font-size: var(--text-xs);
}
```

**(c) 模式标签：改 pill 徽章**（对齐 ConfirmPanel 徽章语言）

```scss
.plan-exec-panel__mode {
  margin-left: auto;
  padding: 1px var(--space-2);
  border-radius: var(--radius-full);
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  font-size: var(--text-xs);
  color: var(--color-text-secondary);
  font-variant-numeric: tabular-nums;
}
```

**(d) 主按钮：改实心主色**（`--exec` 变主推进动作，次按钮保持 ghost）

```scss
.plan-exec-panel__btn--exec {
  background: var(--color-primary);
  border-color: var(--color-primary);
  color: var(--color-bg);            /* 深底浅字/浅底深字随主题翻转 */
  font-weight: 600;
}
.plan-exec-panel__btn--exec:hover {
  background: var(--color-primary-hover);
  border-color: var(--color-primary-hover);
}
```

> `--color-bg` 在亮色主题是浅底、暗色主题是深底，用它作实心按钮前景色可自动保证对比度；若实测某主题对比不足，退回 `--color-text` 并单独调。

**(e) 阴影去硬编码**：`box-shadow: 0 2px 12px rgba(0,0,0,0.25)` → `var(--shadow)`。

### 3.2 `PlanExecPanel.tsx`

不改结构与文案，仅在需要时补 `aria-hidden` 已有（徽章 emoji 已 `aria-hidden`）。徽章文案仍为「计划已就绪」。

---

## 4. 改动二：动作条遮挡修复

### 4.1 方案选择

| 方案 | 做法 | 评价 |
|---|---|---|
| A. z-index 抬升（**采用**） | `.message-item` 加 `position: relative`，hover 时 `z-index: 2` | 零布局变化；悬停消息连同动作条整体盖在后续消息之上 |
| B. 加大气泡下 margin | 消息行统一加 26px 下边距 | 改变全站时间线密度，超出本次范围（用户原话「或者增加聊天气泡的下 margin」是备选） |
| C. 动作条改吸底/内嵌 | 移进气泡内部 | 改动大，破坏「不遮内容」的既有设计约定 |

采用 A。

### 4.2 `MessageItem.scss`

```scss
.message-item {
  position: relative;   /* 新增：作为动作条的 z-index 参照 */
}

/* 悬停的消息整行抬到后续消息之上：动作条不再被下一条 meta 行（头像+名称）遮住。
   不设固定 z-index 基值，只有悬停态抬升，避免与其它浮层（ConfirmPanel/TaskRail）抢层级。 */
.message-item:hover {
  z-index: 2;
}
```

要点：

- 只在 hover 时抬升，移开即恢复原层叠，时间线视觉密度不变；
- 动作条图标（`.message-bubble__action`）当前是**无底无边**的透明按钮，抬升后虽可见但压在下一条 meta 文字上仍显杂乱——因此同时补一个不透明底：

```scss
.message-bubble__action {
  background: var(--color-surface);   /* 覆盖现有 transparent */
  border-radius: var(--radius-sm, 6px);
}
```

  并保留原 hover 态（`background: var(--color-primary-light)` 等既有规则优先级更高，无需改）。

- 若 §5 的可选加项（gap 2px→6px）采纳，则本节的 `z-index` 仍保留（双保险，hover 时动作条与 meta 行不再相撞）。

---

## 5. 可选加项（需点头，默认不做）

把 `.message-list` 的 `gap: 2px` 调到 `6px`：即使不 hover，消息间呼吸感也更好，meta 行与上一条气泡不再贴脸。代价是全站时间线变疏、需重看长会话观感。**默认不动**，你若觉得 hover 态仍挤，我单独改这一行。

---

## 6. 执行步骤

1. `MessageItem.scss`：`.message-item` 加 `position: relative`；新增 `.message-item:hover { z-index: 2 }`；`.message-bubble__action` 补不透明底 + 圆角。
2. `PlanExecPanel.scss`：卡片主色轻染底 + 左竖条伪元素、徽章 chip、模式 pill、主按钮实心主色、阴影走 `--shadow` 令牌。
3. 复核落盘：`readFile` 回读两个 scss，确认无选择器截断/拼接残渣（本项目已知 editFile 批量编辑会出拼接错乱，须单条 editFile 逐个改 + 逐个读回）。
4. 验证：`cd frontend && export PATH=/data/devsoft/nvm/versions/node/v24.19.0/bin:$PATH && npx tsc -b --noEmit`（秒级，增量缓存）→ `npm run build`（约 21-27s）。
5. 目视检查：暗色克莱因蓝、暗色暖橙、亮色三套主题各看一次执行卡与气泡 hover 动作条。

## 7. 验收标准

- [ ] plan 执行确认卡在暗/亮主题下有明确主色倾向，卡面不再像灰板；主按钮「执行计划」明显可点。
- [ ] hover 任一助手气泡，复制/编辑两个图标完整可见、可点击，不被下一条消息的「HiMate + 名称」遮住。
- [ ] `npx tsc -b --noEmit` 与 `npm run build` 均通过。
- [ ] 未改动任何后端文件与状态逻辑；diff 仅落在 `MessageItem.scss` + `PlanExecPanel.scss`（+ 可能的 `PlanExecPanel.tsx` 微调）。

## 8. 风险

- 实心主色按钮在个别主题下前景/背景对比可能不足 → 已备退路（改用 `--color-text`），目视阶段发现即调。
- `z-index: 2` 抬升会让悬停消息的 meta 文字压在下条气泡之上——这是 hover 态瞬时行为且气泡本身不透明，可接受；若实测碍眼，改用「仅抬升动作条所在容器」而非整行抬升。
- 改动只在样式层，无逻辑风险；未跑后端测试（本次不涉及后端）。

---

## 9. v2 修订（2026-12-16 实机反馈后推翻 v1 执行卡方案）

用户实机看过后判定 v1「不太行」，要求参考 ConfirmPanel（coworker ask-user 同款确认浮卡）的设计语言。复核 `ConfirmPanel.tsx/.scss` 后确认 v1 是自创语言（轻染底 + 左竖条 + 实心按钮），与 askuser 家族不搭，v2 推翻重做执行卡：

| 元素 | v1（已废弃） | v2（对齐 askuser） |
|---|---|---|
| 卡片 | 主色 7% 轻染底 + 3px 左竖条 + `--shadow` | 回纯 `--color-surface` 卡 + 35% 主色混边框 + 原阴影——与 `__card` 完全同构，仅语义色 warning→primary |
| 徽章 | 裸 emoji `📋` 装 22px 圆角 chip | 「SVG 盾形勾图标 + 计划已就绪」软主色 pill（镜像 `__badge`：`--color-primary-light` 底 + 40% 主色边 + 600 字重），emoji 跨平台字形不稳 |
| 标题 | 独立「计划已就绪」span | 删除，文字并入徽章（`__kind` 对位为 `__mode` muted 纯文本） |
| mode 标签 | surface-2 pill | 回 `--color-muted` 纯文本（对齐 `__kind`） |
| 执行按钮 | 实心 `--color-primary` + `--color-bg` 前景 | 软主色系（镜像 `__btn--allow`：soft 底 + 40% 主色边 + 主色文字，hover 22% 提浓）——确认浮卡家族不用实心，靠色彩区分权重 |

「气泡动作条遮挡修复」一节（§4）未受影响，v1 落地的 `position: relative` + hover `z-index: 2` + 动作图标实底 chip 保持不变。

v2 验证：`tsc -b --noEmit` + `npm run build`（31.30s）均通过；PlanExecPanel.tsx/.scss 逐行回读无残留。

---

## 10. 全量统一（2026-12-16 第三轮：确认面板家族对齐 coworker ask-user-surface）

用户要求把**所有确认面板**（askuser 多问题确认、计划执行、中断继续）统一成 `/works/workspace/coworker/hqins-coworker-pc` 的 ask-user 设计。通读参照物 `chat-ui/ask-user-surface.tsx`（414 行）提炼核心语言，逐面板落改：

**参照物设计语言（ask-user-surface.tsx）**：白底大圆角卡（24px）+ 16px 大标题 + 卡头右侧翻页导航（‹ 1/N › chevron 钮 + X 关闭/跳过钮）+ 选项整行 hover 列表 + 底部 footer 分列（左 muted 提示/跳过 pill，右品牌色主推进钮）+ 多问题逐题作答。

**HiMate 家族落改**（语义色随面板性质：warning=确认 / primary=推进）：

| 面板 | 改动 |
|---|---|
| ConfirmPanel（askuser 确认） | 多确认项由顶部胶囊 tabs 改 **‹ 1/N › chevron 翻页导航 + X（拒绝当前，险色 hover）**；三个按钮保留软色系；footer 分列（超时提示左 muted / 拒绝·允许·本轮全部放行右）；按钮改 pill 圆角 |
| PlanExecPanel（计划执行） | actions 改 **footer 分列**：「稍后」左位 muted pill（对位 coworker「跳过」）、「执行计划」右位软主色 pill |
| InterruptedTurnBanner（中断继续） | 横幅整卡化：surface 卡 + warning 混边框 + 「SVG 感叹盾徽章 + 回合被中断」warning pill + footer 分列（「重新发送」ghost / 「从断点继续」软主色）+ X 移卡头导航位（SVG） |

**令牌**：新增 `--radius-xl: 16px`（本站尺度上限档；参照物 24px 在 HiMate 的 12px 基准字号下过鼓，故卡面维持 `--radius-lg`，pill 按钮统一 `--radius-full`）。

**范围裁决**：LessonPendingList（教训候选）为消息流顶部默认折叠的非阻断轻提示，不属于确认面板家族，本次不动。TodoCard.scss/TodoCard.tsx、MessageList.tsx、chatStore.ts 的改动属并行会话，未纳入本轮。

**验证**：`tsc -b --noEmit` + `npm run build`（21.15s）均通过；全部改动文件逐行回读无残留（writeFile 落盘后曾发现 2 处草稿残渣——`align-items: icon;` 与反引号残渣——已当场修复，再次印证「write 后必回读」纪律）。
