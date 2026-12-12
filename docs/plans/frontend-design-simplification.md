# HiMate 前端设计收敛改进

> 现状诊断 + 收敛方向 + 可分阶段落地的具体改动点。
> 作者：基于 `d:\code\himate\frontend\src` 源码静态分析。
> 日期：2026-12-12。

---

## 1. 现状快照

### 1.1 技术指标（量化）

| 指标 | 数量 | 分布 |
|------|------|------|
| 自定义 CSS 文件 | 25 个 | Chat 15 / Settings 3 / 其他 7 |
| CSS 字符总量 | 240,798 | Sidebar(36k) > Settings.css(35k) > MessageItem(23k) > InputArea(19k) |
| @keyframes 动画定义 | **35 个** | 其中「脉冲/呼吸」类 7 个（见 §2.1） |
| animation 属性引用 | 47 处 | 16 个文件覆盖 |
| 特效代码（辉光 box-shadow / gradient / text-shadow / backdrop-filter / oklch 相对颜色） | **44 处** | 13 个文件 |
| 设计 token（index.css :root） | ~80 个 | 10 套主题 × 每套 ~40 变量 = 400+ |

### 1.2 设计意图 vs 实际的 gap

index.css 里反复出现注释：`/* 平面化：辉光清零 */`、`/* 平面化：纯平色底，光斑/网格退役 */`。这说明**之前已经做过一轮平面化收敛**（辉光 token 设为 `none`、背景光斑停掉），但组件层没有跟上——辉光 box-shadow、linear-gradient、text-shadow 大量散落在各个组件 CSS 里，绕过了 token 系统。

> 当前界面给人的感受：「主题系统做了减法，但组件层各自在做加法。」

---

## 2. 问题清单（按严重程度分层）

### P0 · 结构性问题（收敛收益最大）

#### 2.1 脉冲/呼吸动效泛滥：7 种实质上相同的 keyframes

视觉上都是「透明度呼吸 + 微缩放」，但各写各的 keyframes，互不复用：

| keyframes | 所在文件 | 应用对象 | 时长 |
|-----------|----------|----------|------|
| `rail-dot-breathe` | Sidebar.css | rail 态底部状态点 | 2.2s |
| `pulse` | ChatWindow.css | 顶栏 busy 状态点 | 1.4s |
| `sessionLiveCore` | Sidebar.css | 侧栏会话"正在聊天"动效中心核 | 1.2s |
| `turn-process-pulse` | TurnProcess.css | 处理流状态点 + running 行状态徽章 | 1.2s |
| `rounds-pulse` | MessageItem.css | meta 行 agent 轮次图标 | 1.6s |
| `input-area-pulse` | InputArea.css | 观看端提示点 | 1.4s |
| `ctx-ring-breathe` | ContextRing.css | 上下文环 busy 态 | 1.6s |

**这 7 个 keyframes 的核心参数高度雷同**，只是时长从 1.2s 到 2.2s 不等。视觉上用户分辨不出 1.2s 和 1.6s 的差异，但开发上却维护了 7 份。

另外还有 2 个 spinner 动画（`sessionLiveSpin` 旋转、九宫格 9 个 pos keyframes）、消息入场动画 `msg-in`、轮次数值滚动 `rounds-roll`、下载按钮入场等——keyframe 总数 35 个，其中**真正独一无二的不到 10 个**。

#### 2.2 辉光 box-shadow 变成了全局可见的视觉底色

`box-shadow: 0 0 Npx color-mix(...)` 这种纯模糊无方向阴影（即辉光）在至少 11 处出现：

- Sidebar：rail 状态点光环、底部状态点光环、搜索框 focus 环
- ChatWindow：busy/idle 状态点的辉光 + 内圈
- InputArea：发送键 hover/active 的辉光、steer 模式提示辉光
- MessageItem：PPT 下载按钮 hover 辉光、媒体图片 zoomable hover 辉光
- scenes.css：券卡 hover 辉光、面板记录卡 hover 辉光
- Settings.css：toggle 焦点辉光

**辉光的视觉定位**：它应该是「聚焦态」才有的东西——用户正在与该元素交互时给一个强调反馈。但现在它出现在：状态指示（持续运行）、图标 hover（频繁操作）、卡片 hover（被动浏览）——辉光从"交互反馈"退化成了"视觉噪音"。

#### 2.3 局部主题逃逸：场景可以覆盖全局 token

优惠券场景（scenes.css）定义了一套**完整的局部暖色主题**：

```css
.scene-card--coupon {
  --warm-amber: oklch(0.86 0.13 84);
  --warm-orange: oklch(0.77 0.17 52);
  --warm-coral: oklch(0.71 0.17 26);
  --grad-accent: color-mix(in oklab, var(--warm-orange) 55%, var(--warm-coral));
  /* 甚至有径向渐变背景 */
  background: radial-gradient(...) var(--color-surface);
}
```

这相当于「每个场景可以自己换一套配色语言」。如果再出现第二个场景需求（比如 GitHub issue 卡、日历场景），就会出现第二套局部 token、第二套渐变背景。全局 10 套主题 × N 个局部场景 = 视觉组合爆炸。

更严重的是，`--grad-accent` 被直接覆盖——而这个 token 是按钮、徽章、卡片 CTA 的共享变量。覆盖全局 token 意味着**场景内所有引用 --grad-accent 的元素都会被悄悄改色**。

#### 2.4 oklch 相对颜色表达式散落组件内，不支持时静默失效

`oklch(from var(--color-primary) l c calc(h + 180))` 这种"从主题色推导互补色"的表达式在三个地方重复：

- MessageItem.css L350-357：表格表头互补色
- InputArea.css L416-420：模型名互补色
- TurnProcess.css L96：当前事项预览色

这三个地方都加了 `@supports (color: oklch(from red l c h))` 兜底——**不支持的浏览器 fallback 到硬编码值或默认 token**。这意味着这些颜色在不同浏览器上表现不一致。

这个推导逻辑应该**提升为 token**（如 `--color-primary-complement`），由 index.css 在 10 套主题里各自计算好，组件只引用 token 名称。

#### 2.5 技能 chip 硬编码颜色，完全绕过主题系统

```css
/* InputArea.css L588 */
.input-area__skill-chip {
  background: linear-gradient(135deg, rgba(255, 170, 60, 0.12), rgba(255, 140, 60, 0.08));
}

/* MessageItem.css L744 */
.message-item__skill-tag {
  background: linear-gradient(135deg, rgba(255, 170, 60, 0.16), rgba(255, 140, 60, 0.10));
  color: #a8641a;
}
```

不管用户选什么主题（克莱因蓝、翠绿、樱粉……），技能标签永远是琥珀色渐变。**这个元素在视觉上与周围完全脱节**。

### P1 · 组件级问题

#### 2.6 Sidebar.css 同时承载侧栏 + 项目对话框 + 目录选择器

Sidebar.css 从 1500 行膨胀到了 ~1600 行，因为 ProjectDialog（L1156-1341）和 DirPickerDialog（L1434-1593）两个独立功能级组件的样式塞在了里面。这两个弹窗的 DOM 结构跟侧栏完全无关（它们是 fixed 定位的全屏遮罩弹窗）。

#### 2.7 MessageItem 膨胀为超级容器

一个 MessageItem.css 同时定义：
- 用户气泡 + AI 气泡（两种不同形态）
- markdown 排版（标题/链接/列表/引用/表格/分隔线/行内代码）
- 表格斑马纹 + 互补色表头
- 九宫格 spinner（9 个独立 pos keyframes）
- Bars spinner
- PPT 下载卡片
- 文档产物卡片（grid 布局的卡墙）
- 附件 chip（图片缩略图 + 文件名 + 删除按钮）
- 错误气泡（3 种分级：busy/upstream_fail/param_error）
- 已重试标记
- 插话标记（3 态：普通/consumed/undelivered）
- 排队标记
- 技能 tag
- 结构图渲染块（mermaid/svg）
- 代码块工具栏（语言标签 + 复制按钮）
- 自动续跑标记
- 媒体图片 zoomable
- usage 徽章 + 轮次徽章 + 流式脉冲

任何一种新富内容类型的样式都会追加到这个文件里。它已经从"消息项"变成了"承载所有富内容类型的万能容器"。

#### 2.8 InputArea 用 EOF 追加块互相覆盖

文件末尾有 5 个用注释分隔的追加块，每个都重新定义前面出现过的 class：
- `/* ==================== 工具栏行紧凑化 ==================== */` → 覆盖 `.input-area__toolbar` padding、`.input-area__tool-btn` 尺寸
- `/* ==================== 增高修复 + 字号收缩 + 发送键放大 ==================== */` → 覆盖 `.input-area__textarea` flex 属性
- `/* ==================== 增高动画 + 工具栏行垂直居中 ==================== */` → 覆盖 `.input-area__textarea` transition、`.input-area__toolbar` padding
- `/* ==================== 行内补全（幽灵文字） ==================== */` → 全新模块，但放在了文件末尾
- `/* ==================== 技能选择器 ==================== */` → 全新模块，但放在了文件末尾

EOF 追加模式说明**每次修改都选择了追加而不是重构**，文件的"真实定义"散落在从上到下的多个块里，只有读到末尾才知道最终值是什么。

#### 2.9 会话选中指示器同时用了动画 + text-shadow 辉光

Sidebar 里选中的会话标题有两层视觉强调：
1. 选中指示器块的 slide 动画（`0.32s cubic-bezier(0.22, 1, 0.36, 1)`）
2. 标题上的 `text-shadow: 0 0 12px ...` 辉光

两个强调叠加在同一个元素上，用户无法区分"哪个才是真正的选中态反馈"。

### P2 · 残留问题（优先级较低，但影响一致性）

#### 2.10 backdrop-filter 在 3 处同时存在

- ChatWindow.css 移动端侧栏遮罩：`blur(2px)`
- FilePreview.css / Lightbox.css：`blur(10px)`
- scenes.css 场景弹窗遮罩：`blur(2px)`

移动端和桌面端弹窗其实都用了同样的 `shadow-scrim` 深色遮罩，blur(2px) 的实际效果在深遮罩上几乎看不见。如果保留，应该提升成 token（如 `--blur-scrim`）而不是散写 3 处。

#### 2.11 index.css 里已"平面化清零"的 token 仍然被定义

`--grad-accent`（被设为 `var(--color-primary)`）、`--glow-primary`（`none`）、`--glow-primary-strong`（`none`）、`--bg-aurora`（`none`）——这些变量在 index.css 里被**显式清零**，说明作者希望组件层不要依赖它们。

但组件层并没有遵守：`--grad-accent` 在 InputArea、scenes、Settings 里仍被引用（有些场景还重新覆盖它）；`--glow-primary` 在 scene-tile hover 里被引用（虽然值是 none，但留下了"将来可能用"的暗示）。

#### 2.12 主题数量过多

10 套主题（暗 5 + 亮 5）意味着：
- ThemePicker 下拉菜单 20 个选项（加上 system 档）
- 每套主题约 40 个 token，总计 400+ 变量
- tokens 本身的维护成本：任何新 token 都要在 10 套里同步赋值

**建议收敛到 4 套**：克莱因蓝（默认）、翠绿、暖橙，加一套 system 档跟随系统深浅。樱粉和紫罗兰可以后续按使用频率决定是否保留。

---

## 3. 改进方案

### 3.1 脉冲动效统一（3-4 小时可完成）

**目标**：7 个重复的呼吸 keyframes → 2 个通用 keyframes。

```css
/* 统一透明度呼吸——替换 rail-dot-breathe / pulse / ctx-ring-breathe / 
 * rounds-pulse / turn-process-pulse / input-area-pulse / sessionLiveCore */
@keyframes breathe {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

/* 如果需要微缩放变化（turn-process-dot 用了 scale(0.8)），单独一个 */
@keyframes breathe-scale {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.35; transform: scale(0.8); }
}

/* spinner 旋转——替换 sessionLiveSpin / spin */
@keyframes spin {
  to { transform: rotate(360deg); }
}
```

**收敛后 35 个 keyframes → ~20 个**，去掉所有重复变体。九宫格 spinner 的 9 个 pos keyframes 属于 SVG geometry animation，保留但可以用 CSS custom prop 简化。

### 3.2 辉光收敛到 2 种语义 token（2-3 小时）

**规则**：辉光只允许在两种场景出现：
1. **焦点环**（focus-visible / keyboard navigation）——帮助键盘用户定位当前焦点
2. **发送按钮**（主 CTA）——识别度需要一个显著度

```css
/* index.css :root 新增 */
--ring-focus: 0 0 0 3px color-mix(in srgb, var(--color-primary) 18%, transparent);
--glow-cta: 0 2px 14px color-mix(in srgb, var(--color-primary) 28%, transparent);

/* 删除所有其他辉光 */
```

**清理清单**：
- [ ] Sidebar.css：删除 rail 状态点的 `box-shadow: 0 0 0 3px` 光环和搜索框 focus 环辉光
- [ ] ChatWindow.css：删除 busy/idle 状态点的辉光（保留纯色点或脉冲）
- [ ] MessageItem.css：删除 PPT 下载按钮 hover 辉光、媒体图片 zoomable 辉光
- [ ] scenes.css：删除券卡和记录卡 hover 辉光
- [ ] Settings.css：删除 toggle 焦点辉光

**注意**：状态指示（busy dot / rail dot）的 `box-shadow: 0 0 0 3px solid transparent` 环可以保留（它是 3px 的透明环，不是辉光），但模糊辉光（`0 0 Npx` 无方向）应该删除。

### 3.3 局部场景配色改成 semantic tokens（3-4 小时）

**不要覆盖全局 token**（如 `--grad-accent`）。改为给场景定义**语义化的局部 token**：

```css
/* 删除这种做法 */
.scene-card--coupon {
  --grad-accent: color-mix(...);  /* 覆盖全局 token → 危险 */
}

/* 改为 */
.scene-card--coupon {
  --scene-accent: color-mix(in oklab, var(--color-primary) 55%, var(--color-cta));
  --scene-bg-tint: color-mix(in oklab, var(--color-primary) 7%, var(--color-surface));
}
.scene-card--coupon .scene-ticket__amount {
  color: var(--scene-accent);
}
.scene-card--coupon .scene-card__cta {
  background: var(--scene-accent);
}
```

这样场景配色**只影响自身子树**，不会漏到全局。

### 3.4 oklch 相对颜色提升为 token（1-2 小时）

在 index.css 的 `:root` 里添加一套互补色 token：

```css
:root {
  /* ...现有 tokens... */
  --color-complement: oklch(0.63 0.16 82);  /* 已存在！h+180° 方向 */
  
  /* 新增：相对 primary 的互补色 */
  /* 各主题块里各自计算，组件直接引用 */
}
```

然后在每个 `[data-theme='...']` 块里补齐（当前已定义 --color-complement，检查是否与 --color-primary 计算方向一致）。组件里的三处 `oklch(from ... calc(h+180))` 全部改成 `var(--color-complement)`。

### 3.5 技能 chip 硬编码颜色替换（15 分钟）

```css
/* 之前 */
background: linear-gradient(135deg, rgba(255, 170, 60, 0.12), rgba(255, 140, 60, 0.08));

/* 之后——走主题系统 */
background: color-mix(in srgb, var(--color-cta) 14%, transparent);
color: var(--color-cta);
border: 1px solid color-mix(in srgb, var(--color-cta) 30%, transparent);
```

### 3.6 Sidebar.css 拆分 ProjectDialog / DirPicker（1-2 小时）

**移动**：
- `.project-dialog*` 相关类（L1156-1341）→ `components/ProjectDialog/ProjectDialog.css`
- `.dir-picker*` 相关类（L1434-1593）→ `components/DirectoryPickerDialog/DirectoryPickerDialog.css`

Sidebar.css 从 1600 行降到约 1000 行，职责回归"侧栏本身 + rail + flyout"。

### 3.7 MessageItem.css 拆分 spinner 动画（1 小时）

**移动**：
- `.nine-spinner rect` 的 9 个 `animation` 声明 + `@keyframes spinner-shrink / pos-*` → `components/Chat/Spinner.css`
- `.bars-spinner` 的 `animation` 声明 + `@keyframes bars-pulse` → 同上

九宫格 spinner 动画是 SVG geometry properties（x/y/width/height）的 CSS 动画，属于独立组件范畴，不该混在消息项里。

### 3.8 InputArea.css EOF 追加块重构（2-3 小时）

**策略**：每个 class 在文件里只定义一次，后面再需要覆盖就直接改原值，不要追加覆盖块。

当前的追加块顺序：
1. 基础定义（L1-371）
2. `/* 工具栏行紧凑化 */`（L372-426）← 覆盖 toolbar padding、工具按钮尺寸、发送键阴影、model-picker 字号
3. `/* 增高修复 + 字号收缩 + 发送键放大 */`（L481-503）← 覆盖 textarea flex 属性、发送键尺寸
4. `/* 增高动画 + 工具栏行垂直居中 */`（L504-526）← 覆盖 textarea transition、toolbar padding

重构后：把 2+3+4 里的最终值合并回 1 的基础定义块，删除追加块。

**具体合并示例**：
```css
/* 合并前：toolbar padding 出现了三次，最终值是 7px */
.input-area__toolbar { padding: var(--space-1) var(--space-2) 0; }          /* 第一次 */
.input-area__toolbar { padding-top: 2px; }                                    /* 追加覆盖 */
.input-area__toolbar { padding-top: 7px; }                                    /* 再追加 */

/* 合并后 */
.input-area__toolbar { padding: 7px var(--space-2) 0; }                       /* 直接写最终值 */
```

### 3.9 会话选中态：保留滑动指示器，删除标题 text-shadow

```css
/* 删除 L623-627 的 text-shadow */
.sidebar__session--active .sidebar__session-title {
  font-weight: 500;
  letter-spacing: 0.01em;
  /* 删除这一行 */
  /* text-shadow: 0 0 12px color-mix(in srgb, var(--color-primary) 18%, transparent); */
}
```

滑动指示器本身的 0.32s cubic-bezier 动画已经足够表达选中态，不需要再加一层文字辉光。

### 3.10 主题数量收敛（需产品决策）

当前 10 套 → 建议 4 套：
- dark-klein（默认）
- dark-warm
- dark-green（或者 dark-pink，看实际使用率）
- system（跟随系统深浅色）

保留 4 套后：`index.css` 里减少约 6 套主题块 × ~40 token = **240 行 CSS 代码删除**。

### 3.11 Settings 专项：同类控件重复定义，不抽象

Settings.css 单文件 1333 行 + SettingsDrawer.css 170 行 + ModelPicker.css 165 行，承载全部 11 个 Tab 的样式。**好消息是 Settings 里几乎没有辉光/gradient/动画（除了一个 drawer 滑入 + 一个 MCP dot 的 0 宽纯色环）**——它是全项目最干净的组件。但它有另一个问题：

#### 3.11.1 输入框在 5 个 Tab 里各写一套

同一种控件（label 标签 + input/textarea 输入框）出现了**五套独立样式**，border-radius 从 6px 到 10px 不等：

| 类名 | border-radius | 所在 Tab |
|------|---------------|----------|
| `.settings-form input` | 8px | 档案 / 记忆 / 渠道 |
| `.settings-field input` | 6px | Shell / 运行环境 / MCP |
| `.settings-mcp__kv-row input` | 6px | MCP KV 行 |
| `.settings-cron__edit input` / `.settings-cron__form input` | 6px | 定时任务 |
| `.settings-media__field input` | 8px | 媒体 |

`focus` 态更是各写各的——有的只改 border-color，有的什么都不做。更极端的是，MCP Tab 的 textarea 就有**三份**：`.settings-mcp__textarea`、`.settings-mcp__textarea--args`（继承前者只改 min-height）、还有导入面板里另一份独立定义。

**收敛方案**：定义一套语义化基础类，所有 Tab 复用：

```css
/* 基础输入框——所有 Tab 统一 */
.field-input {
  width: 100%;
  padding: 7px 10px;
  font-size: var(--text-sm);
  font-family: var(--font-mono, ui-monospace, monospace);
  color: var(--color-text);
  background: var(--color-bg);
  border: 1px solid var(--color-border-light);
  border-radius: 8px;
  outline: none;
  box-sizing: border-box;
}
.field-input:focus { border-color: var(--color-primary); }
.field-input::placeholder { color: var(--color-faint); }

/* 只有 min-height 不同的 textarea 变体 */
.field-textarea--sm { min-height: 72px; resize: vertical; }
.field-textarea--md { min-height: 120px; resize: vertical; }
```

Tab 内部再写的样式只应该是**布局类**（gap、margin、grid 列数），不应该再重复定义 border-radius / padding / font-size / background。

#### 3.11.2 border-radius 四档并存，应该统一

全 Settings 里 border-radius 出现了 **6 种值**：4px、5px、6px、8px、9px、10px、12px、14px（`settings-media__edit` 弹窗容器甚至用了 14px）。

对比一下 Apple Human Interface Guidelines 和主流现代 UI 框架的实践：通常是 2-3 种圆角语义值——**微小圆角**（chip/tag）、**中等圆角**（按钮/卡片）、**大圆角**（弹窗容器）。

建议收敛为 3 档：

```css
:root {
  --r-sm: 5px;     /* chip / 徽章 / 小按钮 */
  --r-md: 8px;     /* 输入框 / 常规按钮 / 卡片 */
  --r-lg: 10px;    /* 大卡片 / 弹窗容器 */
}
```

Settings 里 14px 的媒体编辑弹窗容器应该降到 12px 或 10px，它跟抽屉（border-left 硬角）、card（10px）不属于同一视觉层级。

#### 3.11.3 开关组件双份定义

`.settings-switch`（34×19 轨道）和 `.settings-switch--sm`（26×15 轨道）。两个版本的结构一模一样，只有尺寸不同。

更简洁的做法：**只保留一套开关组件**，用 `scale()` 或者 CSS custom prop 控制尺寸：

```css
.settings-switch { --sw-track-w: 34px; --sw-track-h: 19px; }
.settings-switch--sm { --sw-track-w: 26px; --sw-track-h: 15px; }

.settings-switch__track { width: var(--sw-track-w); height: var(--sw-track-h); }
```

#### 3.11.4 Cron 危险按钮硬编码了颜色

```css
/* SettingsDrawer.css L80 */
.settings-cron__danger:hover:not(:disabled) {
  color: #e5484d;      /* ← 硬编码！不跟随主题 */
  border-color: #e5484d;
}
```

其他 Tab 的危险按钮都用 `var(--color-error)` 走 token 系统，唯独 Cron Tab 写了死值。修复：

```css
.settings-cron__danger:hover:not(:disabled) {
  color: var(--color-error);
  border-color: var(--color-error);
}
```

#### 3.11.5 按钮样式三套并存

`.settings-btn`、`.settings-btn--primary`、`.settings-btn--danger-armed` + Cron Tab 里**自己定义了一套独立的按钮样式**（`.settings-cron__row-actions button` 和 `.settings-cron__form > button`）——padding、border、border-radius 都跟 `.settings-btn` 不一样，但视觉上就是同一种按钮。

同样，`.settings-mcp__kind-btn`（连接方式二选一的大按钮）和 `.settings-mcp__kv-remove`（KV 行删除按钮）也各写了一套按钮外观。

**收敛方案**：定义 `.btn` 基础类 + 3 个修饰类（`.btn--primary` / `.btn--danger` / `.btn--ghost`），所有 Tab 的按钮都套用这套，不再各写。

#### 3.11.6 ModelPicker 结构非常干净

ModelPicker.css（165 行）没有辉光、没有 gradient、没有硬编码颜色，只有一个 `model-picker-pop` 弹出动画——**它是本项目最"教科书级"的 CSS 文件**，不需要改。

唯一可以微调的是弹出菜单的 `border-radius: 12px`，跟 Settings 收敛后的 `--r-lg: 10px` 对齐即可。

#### 3.11.7 重复定义清单（可以逐项收敛）

| 重复元素 | 出现次数 | 收敛方案 |
|----------|----------|----------|
| label + input 表单组 | 5 个 Tab × 2-4 字段 | → `.field-group` + `.field-input` |
| 按钮（含危险态、主 CTA 态） | 4 套独立定义 | → `.btn` 基础类 |
| border-radius | 8 种不同值 | → 3 个语义化 token |
| 开关 | 2 套（full + sm） | → 用 custom prop 控尺寸 |
| 卡片容器 | 每个 Tab 都写一份 card 类 | → `.card` 基础类 + `.card--tinted`（Channel 表单的淡色底） |
| 列表行（左侧标题 + 右侧操作） | Settings.list / Settings.channel / Settings.skill / Settings.cron 各一套 | → `.row` 基础类 |

---

## 4. 收敛优先级与风险控制

### 阶段划分

| 阶段 | 内容 | 预估工时 | 风险 |
|------|------|----------|------|
| **Phase 1 · 安全重构** | 3.1 动画统一 / 3.3 场景配色改 semantic token / 3.4 oklch 提升为 token / 3.6 Sidebar 拆分 / 3.7 spinner 拆分 | 8-12h | 低——都是等价替换或移动文件，不改视觉表现 |
| **Phase 2 · 视觉减法** | 3.2 辉光收敛 / 3.5 技能 chip 主题化 / 3.9 删除 text-shadow | 4-6h | 中——需要人工 review 视觉效果，确保不会突然变得"太素" |
| **Phase 3 · Settings 收敛** | 3.11.1 输入框五合一 / 3.11.2 border-radius 3 档 / 3.11.3 开关 custom prop / 3.11.4 Cron 硬编码修复 / 3.11.5 按钮三合一 / 3.11.7 通用 `.card` / `.row` 基础类 | 6-8h | 低——不改变视觉表现，只是把重复代码合并为语义化基础类 |
| **Phase 4 · 代码清洁** | 3.8 InputArea EOF 块重构 / 3.10 主题收敛（需产品确认） | 4-6h | 低——纯代码整理 |

### 风险控制清单

- **每步编译 + 跑前端 build**：`cd frontend && npm run build`，Checkstyle 不检查这个目录
- **动效统一后必须人工目测一次**：`breathe` 的时长选 1.2s 还是 1.4s，需要在顶栏 busy 状态点、侧栏 rail dot、TurnProcess 状态点三处同时看
- **辉光清理后必须检查 focus-visible**：键盘导航到按钮上时，焦点环是否仍然明显
- **主题收敛前先统计使用率**：在 `themeStore` 里加一行埋点，统计一周内各主题的切换频次

---

## 6. Phase 1 已落地（2026-12-12）

commit `35ffe86`：12 files changed, +468/−487（净减 19 行，Sidebar.css 拆分去掉重复后反而更短）。

### ✅ 已完成

| 设计项 | 实际改动 | 备注 |
|---|---|---|
| **3.1 keyframes 统一** | index.css 新增 `breathe` / `breathe-soft` / `breathe-scale` / `spin` 四个通用 keyframes；6 个组件文件的 7 处局部 keyframes 删除 | `rail-dot-breathe` 有独特 box-shadow 扩散动画，**保留**（不是纯 opacity breathe 类）；`pulse` 参数差异（0.5 vs 0.35 opacity）用 `breathe-soft` 吸收 |
| **3.3 scenes.css 场景配色局部化** | `.scene-card--coupon` 内 `--grad-accent` 覆盖改为 `--scene-accent` 局部 token；券场景子树里 2 处引用同步替换 | 其他组件（Sidebar/InputArea/MessageList）引用的**全局** `--grad-accent` 保持不变——它们本来就不该受券场景暖色影响 |
| **3.4 oklch 互补色提升为 token** | InputArea / MessageItem 的 `oklch(from ... calc(h+180))` 替换为 `var(--color-complement)`；删除 2 处 `@supports` 兜底 | TurnProcess 保留（带额外 `calc(l + 0.08)` 亮度调整，不属于简单互补） |
| **3.6 Sidebar.css 拆分** | Sidebar.css 1587 行 → 1154 行；新增 `ProjectDialog.css` / `DirectoryPickerDialog.css`；两个对话框组件各自 `import './XxxDialog.css'` | **关键发现**：两个对话框组件之前**都没有 import 任何 CSS**，全靠 Sidebar.tsx 的 `import './Sidebar.css'` 统一加载 |

### ⏳ 未完成（Phase 1 剩余，留待下次）

- **3.7 MessageItem spinner 拆分**：涉及 NineSpinner/BarsSpinner 组件 import + 9 个 pos keyframes + spinner-shrink/bars-pulse，工作量约 1 小时
- **3.4 TurnProcess 互补色**：带亮度调整 `calc(l + 0.08)`，需评估 `--color-complement` 的亮度是否对齐
- **Phase 2/3/4**（辉光清理、技能 chip 主题化、Settings 收敛、InputArea EOF 块重构、主题收敛）：视觉改动需人工目测，不在本次安全重构范畴

### 设计文档过时修正

| 原文档描述 | 实际情况 |
|---|---|
| DirPickerDialog | 实际组件名是 `DirectoryPickerDialog.tsx`（长名），CSS class 仍为 `.dir-picker__*` |
| 「rail-dot-breathe 可统一为 breathe」 | 实际不行——它同时改 opacity **和** box-shadow 宽度（3px→5px 扩散），不属于纯 opacity breathe 类，必须保留 |

---

## 5. 一句话总结

> 当前设计系统的问题是「**减法只做到了 token 层，组件层还在原地踏步**」。
>
> 主题注释说"辉光清零"，但组件里还有 11 处辉光 box-shadow；
> token 系统定义了三角对立配色，但场景可以覆盖全局 token 引入新色系；
> keyframes 有 35 个，其中 7 个是同一种呼吸效果的不同变体。
>
> 收敛的核心动作就三件事：**统一动效、删除辉光、阻止 token 逃逸**。这三件事做完，CSS 从 ~1 万行收敛到 7 千行，界面从"主题系统做减法 + 组件层做加法"变成"全链路往同一方向收敛"。
