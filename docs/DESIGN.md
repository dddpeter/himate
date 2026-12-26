# DESIGN.md — HiMate 视觉与交互规范

> 现代极简主义（Modern Minimalism）× 高端 SaaS（Linear / Stripe / Vercel）视觉标准。
> 本文件是**约束**（新增/改动 UI 时必须遵守），也是**审查基线**（体检按本文件的判据打勾）。
> 真源仍是 `frontend/src/index.scss` 的令牌 + 各组件 `.scss`；本文件描述意图与判据，不复制色值。

---

## 0. 三条不可让步的红线

1. **单强调色**：一个界面里只允许 **1 个品牌强调色**（当前主题的 `--color-primary`），且只用于核心 CTA、焦点态、关键状态指示。其余语义色（success/warning/error）只在状态位出现，绝不铺大面积背景。
2. **中性底**：应用底色必须近乎中性（色度 C ≤ 0.03），不许带蓝/橙/粉的"水洗"。主题色只染**强调位**，不染**底色**。
3. **零硬编码色**：组件 `.scss` 不写 `#hex` / `rgba(具体值)`，一律走 `var(--color-*)` 令牌。确需固定色板（如 Excel 纸张观感的 XLSX 表格）必须在文件头注明**为什么破例**。

---

## 1. 色彩与对比度

### 1.1 浅色模式

| 角色 | 目标值 | 令牌 |
|---|---|---|
| 应用主背景 | 近白极浅灰，L ≥ 0.975、C ≤ 0.005（≈ `#FAFAFA`） | `--color-bg` |
| 卡片 / 输入面 | 纯白 L ≥ 0.99、C ≤ 0.002 | `--color-surface` |
| 次级面 / 悬浮 | L ≈ 0.965 | `--color-surface-2` |
| 侧边栏 | 与主背景同族但可微分（L ± 0.01），**不得比主背景更艳** | `--color-sidebar` |
| 主文字 | 深炭灰 L ≈ 0.20–0.24（≈ `#0F172A`），**禁止纯黑 `#000`** | `--color-text` |
| 次级 / 辅助文字 | L 0.34 / 0.44 递减两档 | `--color-text-secondary` / `--color-muted` / `--color-faint` |
| 边框 | `rgba(15,23,42,0.06)`（常规）/ `0.10`（强） | `--color-border` / `--color-border-light` / `--color-border-strong` |

### 1.2 深色模式

| 角色 | 目标值 | 令牌 |
|---|---|---|
| 应用主背景 | 炭黑 L ≈ 0.145–0.165、C ≤ 0.015（≈ `#09090B`） | `--color-bg` |
| 卡片 / 输入面 | 微亮层级 L ≈ 0.205–0.225 | `--color-surface` |
| 主文字 | L ≈ 0.94–0.96，C ≤ 0.01 | `--color-text` |
| 边框 | `rgba(255,255,255,0.08)`，卡片顶部可叠 `border-white/10` 高光 | `--color-border` |

### 1.3 强调色

- 强调色饱和度上限 **C ≤ 0.16**（暗底可放到 0.18，但不允许再高；超过即"艳"）。
- 亮色主题的强调色 L 需 ≤ 0.40，保证白字前景 ≥ 4.5:1（`--color-on-primary`）。
- 强调色**不得**作为大面积背景（只做按钮底、描边、小色块）。

### 1.4 语义色与角色色

- `success / warning / error` 仅用于状态点、提示条、错误文案，禁铺底。
- `error` 类大面积底必须走 `--color-error-soft`（低透明度填充），禁纯红 `#FF0000`。
- **角色色**（user / ai / tool）建议统一降级为中性灰 + 图标形状区分，避免与强调色抢注意力。
- **三角配色**（`--color-triad-a/b/complement`）只保留在"文件类型 / 卡片补色"这类确有语义需求处，不做通用装饰。

### 1.5 阴影

| 用途 | 浅色 | 深色 |
|---|---|---|
| 卡片 | `0 2px 10px -3px rgba(0,0,0,0.06)` 或纯 1px 边框 | `0 2px 12px rgba(0,0,0,0.30)` |
| 浮层 / 弹窗 | `0 12px 40px rgba(0,0,0,0.12)` | `0 14px 40px rgba(0,0,0,0.55)` |
| 遮罩 | `rgba(15,23,42,0.40)` | `rgba(0,0,0,0.45)` |

**禁**：≥0.3 alpha 的纯黑阴影用于卡片/浮层（暗底上产生脏边）；`--shadow-card` 在亮色主题必须覆写为浅值。

---

## 2. 排版与层级

### 2.1 字号阶梯（四档，不得私自加档）

| 令牌 | 基准 | 用途 |
|---|---|---|
| `--text-xs` | 12px | 标签、时间戳、辅助说明（**下限**，不得 < 12px） |
| `--text-sm` | 13px | 次级正文、表格 |
| `--text-base` | 14px | 正文 |
| `--text-lg` | 15px | 小标题 |

标题档（弹窗标题 / 空态 / 品牌名）另计，需 ≥18px 且 `font-weight: 600`。
全站字号随「设置 → 界面字号」`--ui-font-size` 等比缩放，**新增字号必须走 calc 公式**，不写死 px。

### 2.2 行高与字距

- 新增 `--leading-tight / normal / relaxed`（1.35 / 1.55 / 1.7）与 `--tracking-tight / normal / wide`（-0.02em / 0 / 0.04em）令牌。
- 正文 `line-height: 1.7`（`leading-relaxed`），中文长文尤其需要。
- 标题 `letter-spacing: -0.02em`（`tracking-tight`）+ `font-weight: 600`。
- 硬编码 `line-height` 数量降到 0（当前 index.scss 内尚有 2 处 `:968` `:1001`）。

### 2.3 宽度与留白

- 正文块 `max-width: 68ch`（约 `max-w-prose`），禁止整屏铺满的长行。
- 模块间垂直间距 ≥ 32px（`--space-6`）；大段落分隔 ≥ 48px。
- 卡片内边距 ≥ 16px，重要卡片 24px。
- 聊天消息气泡内边距 12px 16px 起步，不低于 12px。

### 2.4 数字

所有数据 / 指标 / 价格 / 计数 / 百分比 / 时长：`font-variant-numeric: tabular-nums`。

---

## 3. 质感与微细节

- **圆角**：外层容器 16px（`--radius-xl`）、卡片 12px（`--radius-lg`）、按钮/输入框 8px（`--radius`）、小标签 6px（`--radius-sm`）、胶囊 `999px`。**只允许这 5 档**，禁止随手写 `border-radius: 4px/7px/13px`。
- **玻璃拟态**：顶部栏、侧栏、悬浮面板可用 `backdrop-filter: blur(12px)` + 半透明面（浅色 `rgba(255,255,255,0.72)` / 深色 `rgba(24,24,27,0.72)`）；禁止大面积高透导致文字对比度塌陷。
- **边框优先于阴影**：能用 1px 边框分层的地方，不用阴影。
- **图标**：统一线性图标，线宽 1.5–2px（Lucide 风格），禁止混用面性/线性；禁止 emoji 当 UI 图标。
- **配图**：禁止低分辨率占位图；用 CSS 径向渐变光晕或抽象几何装饰。渐变装饰透明度 ≤ 12%，只在背景层。
- **无辉光**：品牌色不发光。`--glow-primary` 恒为 `none`。

---

## 4. 交互与动态反馈

- **所有可点击元素**（button / 卡片 / 链接 / 图标按钮 / 列表行）必须声明过渡：
  `transition: background-color .2s ease, color .2s ease, border-color .2s ease, transform .2s ease, box-shadow .2s ease;`
  （等价 Tailwind：`transition-all duration-200 ease-out`）
- **Hover 反馈**（至少一种）：
  - 按钮：背景提亮一档 / `scale(1.01)`
  - 卡片：边框微亮 / `translateY(-2px)`
  - 列表行：背景 `--color-hover`
- **Focus**：所有可聚焦元素必须有 `:focus-visible` 环（2px `--color-primary` + 2px offset），键盘可达。
- **Disabled**：`opacity: .5` + `cursor: not-allowed`，不可只靠颜色区分。
- **动效时长**：微交互 120–200ms，位移/展开 240–320ms，缓动统一 `cubic-bezier(.22,1,.36,1)`。
- **无障碍**：正文对比度 ≥ 4.5:1，大字/图标 ≥ 3:1；焦点态不可只靠颜色（加轮廓或位移）。

---

## 5. 主题体系规则（10 套）

- 每套主题 = **1 个中性底族**（暗 5 套 / 亮 5 套）+ **1 个强调色**。中性底**必须中性**（C ≤ 0.03），不随强调色旋转色相。
- 主题改名/改色时，`index.scss` 是渲染真源，`frontend/src/theme/palettes.ts` 是镜像；两者不一致以 SCSS 为准，靠 `theme/retint.test.ts` 兜底。
- 新增主题必须同时补：SCSS 块 + palettes 条目 + 启动页 `desktop/dist/index.html` 的 THEMES 表（三处缺一即主题色漂移）。

---

## 6. 落地检查清单（改 UI 时逐条过）

- [ ] 没有新增硬编码色；新颜色一律先进 `index.scss` 令牌
- [ ] 底色中性（C ≤ 0.03）；强调色只有一个且只用于 CTA/焦点/状态
- [ ] 文字不用纯黑；浅底不用纯白大底以外的纯色背景
- [ ] 字号只走 4 档 calc 公式，无 < 12px
- [ ] 数字加 `tabular-nums`
- [ ] 圆角只用 5 档令牌
- [ ] 可点击元素有 transition + hover 反馈 + focus-visible
- [ ] 卡片阴影柔和（浅底 alpha ≤ 0.10）
- [ ] 正文行宽受限，模块间距 ≥ 32px
- [ ] 深浅两套主题下都检查过（别只看亮色）

---

## 7. 体检记录（2026-12-26）

体检报告见 `docs/reviews/2026-12-26-DESIGN-AUDIT.md`。

本轮已落地的改动（2026-12-26）：
- 启动页 THEMES 表重复键删除（连带修复一处 JS 语法错——原表末尾缺逗号导致整段脚本从未执行）
- 底色中性化：暗色 `L=0.155 C≤0.009`、亮色 `L=0.975 C≤0.004`，卡面 `L=0.215/0.995`
- 边框中性化：暗色 `rgba(255,255,255,.08)`、亮色 `rgba(15,23,42,.09)`
- 强调色 C 统一降到 ≤0.16；角色色 ai/tool 降为中性；三角/补色 C 降到 0.13
- 亮色主题补 `--shadow-sm/--shadow-md/--shadow-lg` 覆写
- 新增 `--color-on-danger/--color-on-warning/--color-on-success/--color-on-accent`：
  主色实底按钮此前硬编码 `#fff`，暗色主题主色偏亮导致白字对比度不达 AA
- 硬编码色迁移：语义色、失效变量名回退（`--text-primary` 等项目从未定义的槽位）全部改走令牌
- 圆角 204 处收敛到 5 档令牌；`--radius` 10→8、`--radius-lg` 14→12
- 新增 `--text-xl/--text-2xl/--tracking-*/--leading-*` 令牌
- transition 时长统一到 160ms、缓动统一 `cubic-bezier(.22,1,.36,1)`
- 全局 `:focus-visible` 焦点环兜底
- `frontend/src/theme/palettes.ts` 改由 `scripts/sync-palettes.py` 从 `index.scss` 反向生成，杜绝双真源漂移

遗留（未做，需另开改动）：
- 文档类预览（Doc/Pdf/Ppt/Xlsx）的固定浅色纸面为有意例外，已在文件头注明
- ProviderBadge 首字徽标 9/10px 属图形标识而非正文标签，未并入 `--text-xs`
- 正文行宽 `max-width: 68ch` 仅 Git 面板已有，聊天/设置页正文未加
- `scripts/` 下的重构脚本为一次性迁移工具，可归档或保留
