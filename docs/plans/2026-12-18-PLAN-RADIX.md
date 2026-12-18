# HiMate 前端引入 Radix UI Primitives（无样式层）· 实施计划

> 2026-12-18 定稿。基于本机 `frontend/` 实测事实与 npm registry 实查版本。
> 结论先行：**只引 Dialog + Popover 两个包，明确不引 Select/DropdownMenu/Tooltip，不引完整组件库，不引 Tailwind/CSS-in-JS。**

## 1. 目标与边界

目标只有一个：补上 15 个自绘弹层的**无障碍行为缺口**（焦点圈定、Escape 关闭、方向键选择、portal 定位），同时不破坏现有 455 个 CSS 令牌 / 9 套主题 / 字号缩放体系。

明确不做（这些是当前已跑通、改了只有成本没有收益的部分）：

- 不引完整 UI 框架（Ant Design / MUI / Chakra / shadcn 全家桶）——与「SCSS-only、组件样式只引用令牌不硬编码颜色」的仓库红线正面冲突。
- 不改 287 个 `<button>`、80 个 `<input>`、18 个 `<select>`——刚刚才把这些原生控件统一到主题令牌（commit `f5f4441`），重写成框架控件等于把这次修复推倒重来。
- **不引 `@radix-ui/react-select`**——理由见 §3.1，这是本计划最关键的取舍。
- 不引 Tailwind、不引 linaria/vanilla-extract 等 CSS-in-JS。

## 2. 现状实测（本机，2026-12-18）

| 事实 | 数值 / 结论 | 来源 |
|---|---|---|
| 前端体量 | 58 个 `.tsx`、34 个 `.scss`、约 28615 行 | `find + wc` |
| 主题体系 | `index.scss` 455 个令牌声明、9 个 `data-theme` 块（4 dark / 5 light + `:root` 默认 dark） | `grep index.scss` |
| 字号体系 | `--text-xs/sm/base/lg` = `calc(--ui-font-size * 12/13/14/15 / 12)`，用户可在设置里调基准字号 | `index.scss:168-172` |
| 弹层数量 | 15 个（role=dialog/menu/listbox） | 逐文件 grep |
| 焦点圈定 | **0 个**实现 Tab 圈定（唯一 `'Tab'` 处理是 InputArea ghost 输入，非 trap） | grep `'Tab'` |
| Escape 关闭 | 9 个手写 `if (e.key === 'Escape')` | grep `Escape` |
| Portal | 仅 Lightbox 用了 `createPortal` | grep `createPortal` |
| z-index | 散布 5/10/25/30/40/41/50/55/60/61/70/200/220/1000/9999，无统一分层 | grep `z-index` |
| 前端测试基建 | 无 vitest/jest/`.test.tsx` | find |
| 现有产物 | `dist` 13M，单入口 JS 2.0M（mermaid 系另计） | du |
| 运行时 | React 18.3.1 / react-dom 18.3.1 / TypeScript 5.7 / Vite 5.4 / SCSS(sass 1.109) | package.json |

## 3. 依赖选型

### 3.1 为什么不引 Select（关键取舍）

刚完成的 `f5f4441` 把 18 个原生 `<select>` 统一到全局两条规则：`input/select/option { font-family: inherit }` + `select option { background: var(--color-surface); color: var(--color-text) }`。10 个主题块的 `color-scheme` 已全齐，原生弹层骨架（边框/滚动条/箭头）随主题正确渲染。

Radix Select 是**完全自绘的下拉**（div + role=listbox + Popper 定位），引入它意味着：

1. 这 18 个 select 要逐个改写 JSX（TSX 改动量最大、收益最低的部分）；
2. 刚修好的「原生弹层跟随 color-scheme」工作全部作废；
3. 带来 `@radix-ui/react-select` 的 20 个传递依赖与 478KB unpacked 体积（本计划里最大的包）。

而 select 的键盘可达性由浏览器原生保证，**本就不是缺口**。所以明确不引。

### 3.2 选定包清单（本机 `npm view` 实查）

| 包 | 版本 | unpacked | peer | 传递依赖要点 |
|---|---|---|---|---|
| `@radix-ui/react-dialog` | 1.3.6 | 157 KB | react ^16.8–19（含 18 ✓） | 15 个，含 `react-remove-scroll`、`react-focus-scope`、`react-dismissable-layer` |
| `@radix-ui/react-popover` | 1.4.1 | 157 KB | 同上 | 与 Dialog 共享绝大部分底层包，含 `react-popper` |

- 两者共享 `@radix-ui/react-{slot,portal,presence,primitive,focus-scope,dismissable-layer,compose-refs,*}` 等，实际重复安装成本远小于 157+157。
- **gzip 后增量未在 plan 阶段实测**，验收时以 `npm run build` 前后 `dist/assets/index-*.js` 体积差为准（预估 10–20KB gzip，此为推断非实测）。
- 不装 `@radix-ui/react-select`（478KB）、`react-dropdown-menu`（138KB）、`react-tooltip`（189KB）。

### 3.3 为什么是「无样式层」而不是组件库

Radix Primitives 只提供行为与 ARIA 语义，不注入任何样式；视觉仍由我们自己的 `.scss` + 令牌决定。这是唯一能同时满足「补 a11y」和「不动令牌体系」两条约束的方案。

## 4. 弹层盘点与分级

按组件性质分两类，再按「高频 × 改造收益」排优先级。

### Class A — 模态 Dialog（9 个，Radix Dialog）

| # | 文件:行 | 说明 | 级别 |
|---|---|---|---|
| 1 | `Settings/SettingsDrawer.tsx:42` | 设置抽屉，全局最高频入口 | **P0** |
| 2 | `Chat/ProjectDialog.tsx:109` | 新建/编辑项目 | P1 |
| 3 | `Chat/PromptTemplates.tsx:234` | 新建/编辑提示词模板 | P1 |
| 4 | `Chat/DirectoryPickerDialog.tsx:68` | 选择目录 | P1 |
| 5 | `Chat/AboutDialog.tsx:65` | 关于 | P1 |
| 6 | `Chat/InputArea.tsx:884` | 指定技能抽屉 | P2 |
| 7 | `Scenes/SceneCenterPage.tsx:145` | 场景中心弹层 | P2 |
| 8 | `Settings/SettingsMediaTab.tsx:375` | 编辑媒体实例（嵌套弹层） | P2 |
| 9 | `Chat/PromptTemplates.tsx:134` | 模板抽屉 | P2 |

### Class B — 浮层 Popover / Listbox（5 个，Radix Popover）

| # | 文件:行 | 说明 | 级别 |
|---|---|---|---|
| 1 | `ModelPicker/ModelPicker.tsx:106` | 模型选择器，每会话都用；现向上弹 | **P0** |
| 2 | `Theme/ThemePicker.tsx:86` | 主题选择器；现向下弹 | P1 |
| 3 | `Chat/InputArea.tsx:798` | 斜杠命令 listbox | P2 |
| 4 | `Chat/Sidebar.tsx:1207` | 侧栏菜单 | P2 |
| 5 | `Chat/Sidebar.tsx:1249` | 侧栏菜单（第二处） | P2 |

### Class C — 特例（1 个）

`Chat/Lightbox.tsx:20` 已用 `createPortal`，是唯一已有 portal 的弹层；改造收益仅为 focus trap，列 P2 单独评估，不纳入首批。

## 5. 引入策略

### 5.1 目录结构

```
frontend/src/components/ui/
├── primitives/
│   ├── RadixDialog.tsx     # 薄封装：统一 令牌化 overlay/content + 删除重复 Escape
│   ├── RadixPopover.tsx    # 薄封装：统一 side 定位 + content 令牌
│   └── primitives.scss     # data-state 驱动的全部样式（只引用 --color-*/--text-* 令牌）
└── README.md               # 三条用法约定（见 5.3）
```

只做**一层薄封装**，不做组件库抽象：不建 factory、不建 config、不建多实现接口。两个 wrapper 各一个文件，够用即止。

### 5.2 与 SCSS 令牌的接法（关键）

1. **零内联颜色、零 Tailwind**：wrapper 的 `.scss` 只用 `--color-surface` / `--color-text` / `--color-border` / `--shadow-scrim` / `--text-xs` 等既有令牌。AGENTS.md 的「组件样式只引用令牌不硬编码颜色」红线不变。
2. **data-state 驱动**：Radix 在 `data-state=open|closed`、`data-side=top|bottom` 上暴露状态，SCSS 用属性选择器写进入/退出动画，不写 JS state class。
3. **主题继承链**：`<html data-theme>` 在根节点（`main.tsx:10`），Portal 内容挂到 `document.body` 后仍是 html 后代 → CSS 变量与 `color-scheme` 正常继承，**不需要额外把主题写到 portal 容器**。这一点需在验收时实测确认（见 §7）。
4. **z-index 统一**：现有值散到 9999。新增图层令牌 `--z-modal: 1000`、`--z-popover: 1010`（放 `index.scss` 令牌区），wrapper 一律用令牌；存量弹层在各自改造批次里迁移，未改造期间保持原值不动。
5. **字号缩放**：content 内文字一律用 `--text-xs/sm/base`，自动跟随 `--ui-font-size`。

### 5.3 改造时的三个硬约定

1. **删手写 Escape**：Radix Dialog/Popover 自带 `onEscapeKeyDown` + dismissable layer。接入时删掉原组件手写的 `if (e.key === 'Escape') onClose()`，避免双重触发。
2. **受控开合**：一律用 `open` + `onOpenChange` 受控模式接入，保留原组件的业务状态（如未完成编辑内容不丢）。
3. **保留切 Tab 不丢编辑**：`SettingsDrawer` 现在靠 `hidden` 切换保持 Tab 挂载（`SettingsDrawer.tsx:57`）。接入 Radix 时不能改成条件渲染，否则退回「切 Tab 丢编辑」。

## 6. 分阶段实施

### 阶段 0：依赖与基建（约 1 小时，2 个 commit）

1. `npm install @radix-ui/react-dialog@1.3.6 @radix-ui/react-popover@1.4.1`（改 package.json + package-lock.json）。
2. 建 `src/components/ui/primitives/` 两个 wrapper + `primitives.scss` + `README.md`。
3. `npm run build` 绿；记录 build 前后 `dist/assets/index-*.js` 体积差。

### 阶段 1：P0 双试点验证（约 2–3 小时，2 个 commit）

1. `SettingsDrawer` 接 Radix Dialog（验证 focus trap / Escape / 切 Tab 不丢编辑）。
2. `ModelPicker` 接 Radix Popover（验证 Popper 定位 / 向上弹 / 方向键 / 主题继承）。
3. 手工验收（§7）；两个都过才进入阶段 2。**任一不过就停在这里复盘，不硬推其余 13 个。**

### 阶段 2：P1 批量（约 3–4 小时，按弹层拆 commit）

5 个高频弹层（ProjectDialog / PromptTemplates 编辑弹层 / DirectoryPicker / AboutDialog / ThemePicker）逐个接入。每个单独 commit，出问题好 revert。

### 阶段 3：P2 收尾（约 3–4 小时，可选）

剩余 6 个（Sidebar×2 / InputArea 斜杠命令 / InputArea 指定技能 / SceneCenterPage / SettingsMediaTab / Lightbox）。**先重新评估收益**——若 P0/P1 实测键盘体验提升不明显，P2 可整体不做。

## 7. 验收清单

必须全部满足才算阶段 1 通过：

1. `cd frontend && npm run build` 绿（tsc -b && vite build）——本仓库唯一前端门禁。
2. **键盘**：打开 SettingsDrawer 后 Tab 循环只在弹层内，不跑到背后的聊天区；Escape 关闭且只触发一次（无双重 handler）。
3. **键盘**：ModelPicker 打开后方向键可在选项间移动、Enter 选中、Escape 关闭；弹层保持向上弹（side=top），不被浏览器视口挤到下方。
4. **主题**：切换全部 9 套主题（4 dark / 5 light），弹层底色/文字/边框跟随令牌，无白底残留；确认 portal 到 body 后 `--color-*` 与 `color-scheme` 继承正常。
5. **字号**：设置里调 `--ui-font-size`，弹层文字同步缩放。
6. **回归**：设置抽屉切 Tab 不丢未保存编辑内容（§5.3 第 3 条）。
7. **体积**：记录 build 产物增量，超过 50KB gzip 则重新评估（说明封装方式有问题）。

前端无测试基建，第一版验收以 build + 手工键盘/主题验证为准。若要长期防回归，可另起一个「引入 vitest + 2 个弹层 a11y 测试」的计划，**不塞进本计划**。

## 8. 提交拆分（遵守 AGENTS.md）

| # | 提交 | 内容 |
|---|---|---|
| 1 | `chore(frontend): 引入 Radix Dialog/Popover 无样式层依赖` | package.json + lock |
| 2 | `feat(frontend): 新增 Radix 弹层令牌化薄封装` | primitives/ 目录 |
| 3 | `feat(settings): 设置抽屉接入 Radix Dialog` | SettingsDrawer |
| 4 | `feat(chat): 模型选择器接入 Radix Popover` | ModelPicker |
| 5+ | `feat(<scope>): <弹层名>接入 Radix` | P1/P2 每个单独 |

中文 conventional commits，标题 ≤40 字，body 只写根因/用户可见影响/为何不选别的修法，不写 diff 能读到的 how。commit 零门禁——验证放在编码中按需做，不在 commit 时补跑。

## 9. 风险与回退

| 风险 | 应对 |
|---|---|
| Radix Dialog 的 `react-remove-scroll` 与桌面壳滚动冲突 | 阶段 1 实测；异常则用 `<Dialog.Content>` 的 `onOpenAutoFocus` / `allowPinchZoom` 微调，最坏回退该弹层到原实现 |
| Portal 后主题令牌丢失 | `<html data-theme>` 在根节点、body 为其后代，理论上不会丢；§7.4 实测兜底 |
| 现有 z-index 冲突 | 新增令牌统一图层，存量逐批迁移；迁移前新旧并存不互相破坏 |
| 15 个弹层改造引入视觉回归 | 每批只改一个弹层、单独 commit；P0 不过就停 |
| 构建产物膨胀 | §7.7 设 50KB gzip 阈值 |

回退：任何阶段失败，`git revert` 对应 commit 即可；依赖层（commit 1+2）本身不改任何现有组件，单独 revert 不影响功能。

## 10. 与 AGENTS.md 约定一致性自检

- [x] 样式一律 `.scss`，组件 `import './Xxx.scss'`——wrapper 用 `primitives.scss`，无 CSS Modules
- [x] 组件样式只引用令牌不硬编码颜色——§5.2 第 1 条
- [x] 不引入 CSS-in-JS / Tailwind——§1、§3.3
- [x] 中文 conventional commits + 按主题快拆——§8
- [x] 前端门禁只有 `npm run build`——§7.1
- [x] 不动后端、不碰工作区里其他会话的改动（hooks 相关后端文件）——本计划纯前端
