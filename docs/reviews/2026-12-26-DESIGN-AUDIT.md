# 2026-12-26 DESIGN 体检报告（HiMate 前端）

> 判据来源：`docs/DESIGN.md`（现代极简主义 × 高端 SaaS 规范）
> 范围：`frontend/src/index.scss`（1035 行 / 10 套主题）、`frontend/src/theme/`、31 个组件 `.scss`、`desktop/dist/index.html` 启动页令牌表
> 方法：静态源码审查（令牌数值换算 + grep 定位），**未做运行时像素采样**
> 状态：本报告为**改动前基线**；同批已修复项在各节末尾标注「已修复」。

## 总评

**中等偏下（≈55/100）**。工程基建优秀（OKLCH 单一真源、10 套主题对称、全局字号缩放、tabular-nums 覆盖到位），但**视觉方向与"高端 SaaS 克制感"相反**：暗色是"霓虹水洗蓝"、亮色是"灰蓝纸感"，底色被主题色相污染，强调色过艳，且三处存在**真 bug 级**问题（启动页令牌表重复键、亮色主题卡片阴影继承暗色值、组件级硬编码色）。

---

## P0 · 必改（真缺陷）

### 1. 启动页 THEMES 表重复键，后 5 条静默覆盖前 5 条
`desktop/dist/index.html:106-115` —— `light-klein / light-warm / light-green / light-pink / light-purple` 各定义 **两次**。JS 对象字面量后者覆盖前者，实际生效的是 111-115 行（C=0.007~0.008 版本）。两套值都是「已废弃的旧亮色底」，与 `index.scss` 都不一致 → **桌面启动页首帧颜色与主应用必然闪一下不同色**。
修法：删掉 106-110 行，只保留 111-115（或反过来择一），并与 `index.scss` 对齐。改任何主题色时这表要同步（AGENTS.md 已记此坑）。

### 2. 亮色主题卡片阴影继承暗色值
`index.scss:167-172` 定义 `--shadow-sm/md/lg` 为纯黑 alpha 0.30~0.55，只在 `:root`（暗色）生效。亮色主题块（如 `light-klein:413`）只覆写了 `--shadow-scrim` 与 `--shadow-card`，**没有覆写 `--shadow / --shadow-md / --shadow-lg`** → 亮底上浮层阴影 alpha 最高 0.55，是"浓重黑色阴影"，直接违反规范 §1.5。
修法：亮色主题块统一补 `--shadow: 0 2px 6px rgba(0,0,0,0.08)` / `--shadow-md: 0 6px 20px rgba(0,0,0,0.10)` / `--shadow-lg: 0 14px 40px rgba(0,0,0,0.12)`。

### 3. 组件里 99 处硬编码色，破坏主题一致性
`grep '#[0-9a-fA-F]{3,6}'` 在 21 个 `.scss` 命中 99 处。典型：
- `XlsxView.scss:23,54` `background:#f6f7f9/#fff`、`32,38,43 #888/#24292f/#3b6fe0` —— 该文件头已声明"固定浅色纸面"为例外，但**其余组件无此豁免**。
- `DocView.scss:27` `background:#fff`、`PptView.scss:63` `background:#fff`、`PdfView.scss:31` `background:#fff`、`InputArea.scss:383` `background:#fff` —— 暗色主题下会露白块。
- `Sidebar.scss:912 #3fb950` / `916 #d29922`、`MessageList.scss:77 #3fb950` / `189 #d1242f`、`TerminalPanel.scss:34 #e5484d` —— 语义色硬编码，主题改了也不变。
- `SettingsCronTab.scss:32,42,43,80,81` 用 `var(--color-primary, #4a7dff)` 这类**回退值**做颜色：令牌存在时无害，但一旦变量名写错就静默变蓝——正是项目记忆里「`--text-secondary` 从未定义→层次消失」那类坑的复发形态。

修法：全部迁到 `var(--color-*)`；确需固定色板的（XLSX 表格）保留并在文件头写明理由。

---

## P1 · 视觉方向偏差（与规范核心冲突）

### 4. 底色带主题色相，不是中性底（违反红线 2）
规范要求中性底 C ≤ 0.03。实测：

| 主题 | `--color-bg` | C | 判定 |
|---|---|---|---|
| dark-klein | `oklch(0.19 0.048 262)` | 0.048 | 蓝味明显 |
| dark-warm | `oklch(0.19 0.045 50)` | 0.045 | 偏橙 |
| dark-green | `oklch(0.19 0.045 162)` | 0.045 | 偏绿 |
| dark-pink | `oklch(0.19 0.045 350)` | 0.045 | 偏粉 |
| dark-purple | `oklch(0.19 0.048 300)` | 0.048 | 偏紫 |
| light-*（5 套） | `oklch(0.87 0.022~0.024 H)` | 0.022-0.024 | 浅蓝灰纸感 |

亮色尤其不达标：`L=0.87` 离"极浅灰 ≈ #FAFAFA（L≈0.98）"差两档，**卡片白底与主底只差 0.08**，层次靠阴影撑着。
修法（按规范 §1.1/§1.2 目标值）：亮色 `--color-bg: oklch(0.975 0.004 H)`、`--color-surface: oklch(0.995 0.002 H)`；暗色 `--color-bg: oklch(0.155 0.008 H)`、`--color-surface: oklch(0.215 0.006 H)`。色相只保留在 `--color-primary` 上。

### 5. 强调色过艳
暗色 `--color-primary` C = 0.17~0.205（`index.scss:93,214,285,579,650`），规范上限 0.16。`dark-klein` 的 `0.63 0.205 262` ≈ #4d7cff，在大面积深蓝底上是典型"廉价霓虹"。
另 `--color-cyan:#22d3ee`（`:98`）、`--color-role-ai/tool` 亮绿亮琥珀（`:116-117`）与强调色同屏，破坏"单强调色"。

### 6. 多色并置：三角配色 + 角色色 + 语义色 + cyan，同屏 ≥5 色相
`--color-triad-a/b/complement`（`:144-146` 等 10 处）、`--color-role-user/ai/tool`、`--color-success/warning/error/cta`、`--color-cyan` 同时存在并被气泡/图标消费。规范要求 1 个强调色 + 中性色 + 状态色。
修法：三角配色降级为"仅文件类型"语义，角色色改中性 + 图标形状区分。

### 7. 字体层级缺项
- 无 `--tracking-*` / `--leading-*` 令牌，全站 `line-height` 硬编码 121 处（`index.scss:968` 1.6、`:1001` 1.55 即两处）。
- **7 处 < 12px 字号**（违反规范下限）：`ProviderBadge.scss:35` 9px、`:46` 8px、`:23` 10px、`ModelPicker.scss:84` 10px、`InputArea.scss:868` 10px、`ShortcutsHelp.scss:80,113` 11px。
- 无标题档 token（≥18px / tracking-tight）。

### 8. 圆角 200 处硬编码，档位混乱
`border-radius: [0-9]+px` 命中 200 处，出现 2/3/4/5/6/7/8/9/10/12/14/16px 共 12 档。规范只允许 5 档（6/8/12/16/999）。
修法：换成 `var(--radius-*)`，逐档收敛。

---

## P2 · 一致性与体验细节

### 9. 阴影 token 体系分裂
14 处 `box-shadow` 直接写死 rgba，未走 `--shadow-*`：`Lightbox.scss:24`（alpha 0.60）、`FilePreview.scss:28`（0.45）、`Auth/auth.scss:21`（0.35）、`Sidebar.scss:1301`（0.28）、`index.scss:975`（0.22）、`MessageList.scss:98`（0.18）等。

### 10. focus-visible 覆盖只有 23 处，缺口大
键盘可达性不均：`Settings.scss` / `TodoCard` / `Sidebar` / `TerminalPanel` 等有，其余按钮类（`GitPanelPage`、`Auth`、`scenes.scss`、`AboutDialog`、`ModelPicker` 部分）缺 `:focus-visible` 环。

### 11. transition 覆盖不错但节奏不统一
`transition` 命中 124 处（好），但时长在 120ms / 150ms / 0.15s / 0.2s / 0.12s 之间混用，缓动既有 `ease` 也有 `cubic-bezier(.22,1,.36,1)`、还有 4 处 `transition: none`。规范建议微交互 120–200ms、位移 240–320ms、统一缓动。

### 12. 正文行宽受限只在一处
`max-width` 命中 47 处，多为容器/媒体查询；真正的正文行宽约束只有 `GitPanelPage.scss:583,590` 的 `60ch`。聊天正文与设置页正文无 `max-width: 68ch` 级限制。

### 13. 缺 `--text-xl` 等标题档 token；`--radius-xl` 定义了但大量组件未用

### 14. `palettes.ts` 与 `index.scss` 存在 surface 漂移
`palettes.ts:22,46,70,94,118` 的 `surface` 为 `oklch(0.155 ...)`，而 `index.scss` 的 `--color-bg` 为 `oklch(0.19 ...)`——两处本应描述同一个"对比度基准面"，值却不同。`retint.test.ts` 未覆盖 surface 一致性。

### 15. 做得好的地方（保持）
- OKLCH 单一真源 + 10 套主题槽位对称；`--color-text-muted` 别名补齐（`:84`）。
- `--ui-font-size` 全局等比缩放机制。
- `font-variant-numeric: tabular-nums` 覆盖 29 处数字展示（Stats/Todo/Git/TopicTimeline/Confirm/ContextRing/Ppt/Xlsx）。
- `--glow-primary: none`（无辉光，符合"品牌色不发光"）。
- 无低分辨率占位图（grep placeholder/picsum/unsplash = 0 命中）。
- 玻璃拟态克制使用（`ChatWindow.scss:21` blur(18px) saturate(140%)，仅聊天主区）。
- 底部渐变 `--bg-aurora` 透明度 10-14%，符合"≤12%"附近，未滥用。
- 启动页令牌表机制本身设计正确（只是有重复键 bug）。

---

## 建议执行顺序

| 序 | 动作 | 影响面 | 风险 |
|---|---|---|---|
| 1 | 删 `desktop/dist/index.html:106-110` 重复键 | 1 文件 | 极低，肉眼可见首帧色差 |
| 2 | 5 套亮色主题补 `--shadow/md/lg` 覆写 | index.scss ×5 | 低 |
| 3 | 99 处硬编码色 → `var(--color-*)` | 21 个 scss | 中，需逐主题目视回归 |
| 4 | 底色改中性（亮色 L 0.87→0.975，暗色 C→≤0.015）+ 启动页同步 | index.scss ×10 + index.html | **中高**，全站观感变化 |
| 5 | 强调色 C 降到 ≤0.16；三角/角色色降级 | index.scss + palettes.ts | 中 |
| 6 | 补 `--tracking-*` `--leading-*` `--text-xl`，清 7 处 <12px 字号 | index.scss + 4 个 scss | 低 |
| 7 | 圆角 200 处收敛到 5 档令牌 | 31 个 scss | 中，机械改动量大 |
| 8 | focus-visible 补齐 + transition 时长/缓动统一 | 多文件 | 低 |

第 4 步是"从霓虹水洗改成高端 SaaS"的核心动作，建议单开一次改动、逐主题截图确认，且与 `docs/DESIGN.md` 的目标值对齐。

---

## 未验证项（推断，非实测）

- 未做运行时像素采样：aurora 渐变叠加后的实际底色偏差未测。
- OKLCH → sRGB 为手工换算（±1~2/255 误差），对比度数值取近似。
- 第 4 步改色后，深浅主题下的实际对比度是否达 AA 需实机截图复核。
