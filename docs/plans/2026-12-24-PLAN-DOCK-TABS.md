# PLAN：Git 面板与话题轨迹并入右侧 Dock

日期：2026-12-24　版本：v2（据 `docs/reviews/2026-12-24-REVIEW-DOCK-TABS.md` 修订）　状态：待实施

影响面：前端 `previewStore` / `FileDock` / `ChatWindow` / `GitPanelPage` / `TopicTimeline`。后端零改动。

## 1. 目标

把 Git 面板与话题轨迹从**整页视图 / 遮罩抽屉**改为**右侧 Dock 的视图**，与文件预览共用同一个可拖宽右栏，得到「左导航 + 中间对话 + 右侧工具面板」的 VS Code 式布局，但不新增第三列。

### 非目标
- 不做固定三栏（左 + 中 + 右永远并存）。1280px 下聊天区只剩约 600px。
- 不动后端接口。
- 不在 Dock 内做 Git 双栏（320–460px 宽里每栏不足 180px）。
- 不顺手重构现有文件 tab 条（键盘不可达是既有缺陷，单独处理）。

## 2. 现状约束（读码确认）

| 位置 | 事实 |
|---|---|
| `previewStore.ts` | `DockTab { id, path, filename }`；`openFilePreview` 按 path 去重；`restoreView` 校验 `typeof t.path === 'string'`；`dockWidth` 280–1200，默认 460 |
| `FileDock.tsx` | `DockChrome`（tab 条 + 模式切换 + 收起）→ body 按 tab 渲染 `DockFileView`（keep-alive）；ESC 收起；切会话 `clearTabs` |
| `GitPanelPage.tsx` | props `{ sessionId, onToggleSidebar, sidebarToggleLabel }`；60px 页头 + 2px 主色装订线；`@container` 780/520 两档；`position: fixed` 模态 |
| `TopicTimeline.tsx` | props `{ open, sessionId, onClose }`；`topic-backdrop` + `topic-drawer`；自带 ESC |
| `ChatWindow.tsx` | `view === 'git'` 整页；顶栏 Git 图标 `setView('git')`；`topicOpen` 控制抽屉；hash `#/git` |
| `uiStore.ts` | `MainView = 'chat' \| 'scenes' \| 'stats' \| 'git' \| 'settings'` |

## 3. 设计

### 3.1 核心结构：视图段 + （仅文件视图的）tab 条

**文件与工具面板不并列在同一条 tab 条里**——tab 条的语义是「同一事物的多个实例」，文件是内容实例、Git/话题是工具视图，混排会让人误以为点 Git 会关掉文件。

```ts
export type DockView = 'files' | 'git' | 'topic'

interface PreviewState {
  /** 当前 dock 视图；默认 'files' */
  dockView: DockView
  /** 文件 tab（仅 files 视图下可见） */
  tabs: DockTab[]
  activeTabId: string | null
  open: boolean
  dockWidth: number
  setDockView: (v: DockView) => void
  openFilePreview: (path: string, filename?: string) => void   // 同时把 dockView 切回 'files'
  openDockView: (v: 'git' | 'topic') => void                   // 顶栏入口：开面板 + 切视图
  // closeTab / setActiveTab / closeDock / setDockMode / setDockWidth / restoreView / saveViewSnapshot / clearTabs 不变
}
```

- `DockTab` **不加 `kind`**：文件 tab 只有一种，视图是另一维度。这样 `restoreView` 的既有校验一行不改，旧快照天然兼容。
- `openFilePreview` 追加一句「切回 files 视图」，其余语义不变（按 path 去重 → 激活）。
- `openDockView('git' | 'topic')`：`open: true` + 切视图，不碰 tabs。
- `dockView` 不持久化（刷新回 `files`，与「终端面板不持久化」同一取向）；`dockWidth` 照旧持久化。

### 3.2 DockChrome：三段式

```
┌─────────────────────────────────────────────────┐
│ [文件] [Git] [话题]              ▤  ⤢  ✕        │  ← 视图段（原生 button，aria-pressed）
├─────────────────────────────────────────────────┤
│ a.txt ✕ │ b.ts ✕ │                             │  ← 仅 files 视图显示；git/topic 时整行不渲染
├─────────────────────────────────────────────────┤
│  内容区（keep-alive，三视图都常驻挂载）           │
└─────────────────────────────────────────────────┘
```

- 视图段：三个原生 `button`，`aria-pressed` 标当前，`:focus-visible` 用主色 2px 环。文案 `文件 / Git / 话题`（1–2 字级，宽度稳定，切换不跳）。
- 「话题」而非「主题轨迹」：后者是实现词（`session_topics`），用户说的是「这段对话聊了什么话题」。
- 右侧动作：模式切换（right/bottom）、收起。**不**新增展开到整页的图标放这里——那个入口在 Git 视图的标题行（见 3.4）。
- 视觉：视图段用 `--color-text` 5% 混透明的胶囊底托（与顶栏图标组同一套混色，10 主题自适应），当前项用 `--color-surface` + 主色文字。无边框、无投影。
- `prefers-reduced-motion` 下关闭视图切换的过渡。

### 3.3 FileDock 内容分发（keep-alive）

```tsx
<div className="file-dock__body" data-view={dockView}>
  <div style={{ display: dockView === 'files' ? undefined : 'none' }}>{/* 现有 tab 映射 */}</div>
  <div style={{ display: dockView === 'git' ? undefined : 'none' }}><GitPanelPage embedded sessionId={sessionId} /></div>
  <div style={{ display: dockView === 'topic' ? undefined : 'none' }}><TopicTimeline variant="dock" open={dockView === 'topic'} sessionId={sessionId} onClose={closeDock} /></div>
</div>
```

三视图都挂载，靠 `display` 切换 → 切视图不丢文件滚动、不丢 Git 已展开的文件行、不重拉话题数据（`open` 变化才拉，见 3.5）。

空/错态（按视图给下一步，不只是说「没有」）：
- Git + 不是仓库：说明原因 + 两条出路（换项目会话 / 直接告诉我要操作哪个仓库）。
- Git + 总闸关闭：指向「设置 → 本地工具」。
- 话题 + 无记录：沿用现有文案（已解释「为什么空」与「再聊几轮就会出现」）。
- 文件 + 空：`没有打开的文件。从对话里的文件卡点开，或用顶栏文件夹图标选目录。`

### 3.4 GitPanelPage：`embedded` 形态

新增 `embedded?: boolean`（默认 false，整页形态一行不改）。`embedded` 下：

1. **去页头、去装订线**：不渲染 60px 页头与 2px 主色线，改为一行 40px 的工具行——左 `Git` 标签（视图段已有，这里可省）、右 `刷新 / 推送 / 提交 / 展开到整页`。
2. **「展开到整页」**：`setView('git')`，即现有整页形态。放这里而不是删掉整页——diff 在 320px 宽的 dock 里几乎不可读，而 diff 是这页的核心用途。
3. **圆角层级收到两层**（关键）：
   - 保留圆角：dock 外壳、diff 代码块。
   - **去掉**：`.git-section` 的圆角 + 底色 + 边框 → 改为「标题行 + 1px 分隔线」，标题行 = 标题 + 计数 + 批量操作。
   - 文件行不再靠底色分层，靠缩进（对齐状态字母）表达从属。
   - 状态字母是唯一允许的彩色小块（编码真实信息：增/删/改）。
4. **概览压紧**：分支/上游/领先落后/变更统计保留，`repoPath` 在窄栏允许整行折下去（`max-width` 放开到 100%）。
5. **diff 高度** 420px → 260px。
6. 提交/推送模态沿用 `position: fixed`，行为正确，不改。

### 3.5 TopicTimeline：`variant="dock"`

新增 `variant?: 'drawer' | 'dock'`（默认 `drawer`，向后兼容）。`dock` 下：

1. 不渲染 `topic-backdrop` 与抽屉标题栏（视图段已有「话题」）。
2. **不注册 ESC**（ESC 归 Dock 的 `closeDock`，两处监听会互相打断）。
3. 根节点填满容器、自身纵向滚动。
4. 统计 chip / 主题卡 / `压缩 N 次` 折叠入口原样保留（本来就是竖排设计）。
5. 数据拉取保持「`open` 为 true 时拉一次」——视图切走时 `open=false` 不重拉，切回不闪空。

### 3.6 入口改造（ChatWindow）

1. 顶栏 Git 图标：`setView('git')` → `openDockView('git')`；显隐仍由 `/git/repo` 探测决定。
2. 顶栏「对话主题变化」图标：`setTopicOpen(true)` → `openDockView('topic')`；删 `topicOpen` state 与其挂载点。
3. 整页 `view === 'git'` 分支**保留**（作为「展开到整页」的落点），但顶栏不再有默认指向它的入口。
4. hash `#/git` → 开 dock 的 Git 视图并把 view 切回 chat；旧链接仍可用。
5. `MainView` 保持含 `'git'`（还被「展开到整页」使用），不连锁改 Sidebar/Stats 的类型。

## 4. 实施步骤（每步独立可验证）

**Step 1 — store**
`previewStore.ts`：加 `dockView` / `setDockView` / `openDockView`，`openFilePreview` 追加切回 files。`restoreView` 不改。
验证：`npx tsc -b --noEmit`。

**Step 2 — FileDock 视图段 + 分发**
`FileDock.tsx/.scss`：视图段（原生 button + aria-pressed + focus 环）、tab 条仅 files 视图渲染、内容三视图 keep-alive 挂载。
验证：`sass` + `tsc`；三视图来回切，文件滚动位置与 Git 展开行是否保住。

**Step 3 — 面板嵌入形态**
`GitPanelPage.tsx/.scss`（`embedded` + 圆角降级 + 展开到整页）、`TopicTimeline.tsx/.scss`（`variant="dock"`）。
验证：`sass` + `tsc` + `npm run build`；dock 宽度 320 / 460 / 720 三档看折行与溢出。

**Step 4 — 入口改指 dock**
`ChatWindow.tsx`：两处顶栏图标 → `openDockView`；删 `topicOpen`；`#/git` 路由改写。
验证：点图标 → 右栏出现对应视图；重复点不重复开；`#/git` 仍能打开。

**Step 5 — 收尾**
`npm run build`；回归：非仓库会话无 Git 图标、切会话 dock 清空、ESC 收起、刷新按快照还原文件 tab。
同步 `README.md` / `ARCHITECTURE.md` 里 Git 面板入口与视图的段落。

## 5. 风险与回退

| 风险 | 处置 |
|---|---|
| 320px 下 Git 信息密度过高 | 圆角降级 + 单列 + diff 260px；以 320px 为验收下限 |
| 旧快照无新字段 | `restoreView` 一行未改，天然兼容 |
| 两处 ESC 打架 | dock 形态不注册 ESC |
| 需要大视图看 diff | 「展开到整页」按钮；整页样式本次一行不改 |
| 三视图全挂载致首次开销 | Git 面板数据本就按需拉；话题数据在 `open` 首次为 true 时拉 |

## 6. 验收标准

1. 顶栏点 Git / 话题图标 → 右栏 dock 出现对应视图，**不**整页跳转。
2. 三个视图切换不丢状态：文件滚动位置、Git 已展开的文件行、话题已展开的主题段。
3. 顶栏重复点同一图标不重复开，只切激活。
4. `#/git` 旧链接仍能打开 dock 的 Git 视图；整页形态仍可经「展开到整页」进入。
5. 320 / 460 / 720px 三档：无横向滚动；文件路径主文件名可见（允许二级省略）。
6. 键盘：Tab 可达视图段，Enter/Space 可切，焦点环可见。
7. 空/错态按视图给出原因与下一步，不只说「没有」。
8. `sass` / `tsc -b --noEmit` / `npm run build` 全绿。
