/**
 * Accent 重染——用一个颜色重新播种一套主题的 accent 家族。
 *
 * 一套调色板的 accent 不是一个颜色，是一个家族：种子本身 + 由它混出的柔和
 * 面色。HiMate 每套主题有 16 个槽位参与：
 *   - 承载色本身：primary / primaryHover / primaryDark / icon / iconHover / roleUser
 *   - 三角与补色：triadA(+120°) / triadB(+240°) / complement(+180°) / cyan
 *   - 混合槽位：primaryLight / primaryLighter / cyanSoft / userBubble
 *   - 语义色：roleAi / roleTool（默认不动，见 harmonize）
 *
 * 所以重染不是「替换几个 hex」，而是：移动种子，然后用转换器当初用的同一套
 * 比例把整个家族重新推导出来。比例常量在 ACCENT_MIX / ACCENT_DERIVE 里，
 * 与 index.scss 里手写的值一一对应——retint.test.ts 用『原种子重染是 no-op』
 * 钉住这一点，任何一边漂移都会红。
 *
 * 一个颜色进，两套模式出。单个 hex 无法同时服务两种外观：克莱因蓝
 * `oklch(0.63 0.205 262)` 在暗底侧栏是 4.9:1，在亮底侧栏只有 2.1:1（不可读）。
 * 亮色因此拿到同色相、同彩度、只把亮度压到刚好过 AA 的版本，让品牌色仍然
 * 认得出是它自己，而不是被冲淡成另一种颜色。
 *
 * 中性色刻意不动。HiMate 的 bg/surface/text 是偏蓝的冷灰（色相 ~262°），
 * 读起来是应用的表面而不是品牌；跟着 accent 一起旋转会把每套主题变成单色水洗。
 */

import {
  contrastRatio,
  ensureContrastOklch,
  hexToOklch,
  hueDelta,
  mixOklab,
  normalizeHex,
  oklchToHex,
  readableOn,
  type Oklch,
} from './color'
import type { RetintResult, Theme, ThemePalette } from './types'

/** 侧栏的小号大写标签用 accent 上色，所以它必须过 AA。 */
const ACCENT_MIN_CONTRAST = 4.5

/**
 * 一个槽位的色相离 primary 多远之内，还算同一个 accent 家族。
 * 宽到能容纳刻意加深的 hover 档（暖橙 primary 45° vs hover 45°，绿档 162° vs
 * 195° 的动效色），窄到不会把另一个刻意不同的强调色卷进来。
 */
const ACCENT_HUE_TOLERANCE = 25

/** 低于这个彩度就是灰，色相读数只是噪声。 */
const ACCENT_MIN_CHROMA = 0.03

/** 承载 accent 本身的槽位（换种子时整族跟着走）。 */
const ACCENT_SEED_KEYS = ['primary', 'primaryHover', 'primaryDark', 'icon', 'iconHover', 'roleUser'] as const

/**
 * 由种子混出的槽位，比例按模式分。`userBubble` 是把卡片向 accent 混（不是反过来）。
 * 数值取自 index.scss 里手写的实际比例，改动前先核对 SCSS。
 */
const ACCENT_MIX = {
  primaryLight: { light: 0.12, dark: 0.16 },
  primaryLighter: { light: 0.06, dark: 0.09 },
  cyanSoft: { light: 0.12, dark: 0.16 },
  userBubble: { light: 0.12, dark: 0.14 },
} as const

/**
 * 三角/补色相对种子的色相偏移（度）。HiMate 每套主题都按固定角度从 accent
 * 旋出这三个槽位，注释里写的就是「主题蓝 262° + 120° ≈ 22°」。
 */
const ACCENT_DERIVE = {
  triadA: 120,
  triadB: 240,
  complement: 180,
} as const

/** 一个槽位是否属于 accent 家族，因而应当跟随重新播种。 */
function tracksAccent(slot: Oklch, primary: Oklch): boolean {
  if (slot.c < ACCENT_MIN_CHROMA) {
    return primary.c < ACCENT_MIN_CHROMA
  }
  return Math.abs(hueDelta(primary.h, slot.h)) <= ACCENT_HUE_TOLERANCE
}

/** 把 `rgba(...)` / `oklch(... / a)` 里的 alpha 取出来（取不到按 1）。 */
function alphaOf(css: string): number {
  const slash = /\/\s*([\d.]+)\s*\)/.exec(css)
  if (slash) return Number(slash[1])
  const rgba = /rgba?\([^)]*,\s*([\d.]+)\s*\)/.exec(css)
  if (rgba) return Number(rgba[1])
  return 1
}

/** 把颜色写成该主题惯用的 CSS 形式：暗色主题用 oklch，亮色主题沿用原槽位的写法。 */
function formatLike(reference: string, hex: string, alpha: number): string {
  const lch = hexToOklch(hex)
  if (!lch) return hex

  const l = lch.l.toFixed(2)
  const c = lch.c.toFixed(3)
  const h = lch.h.toFixed(0)

  // 原槽位是 oklch 写法（HiMate 亮色主题的主流形式）
  if (reference.trim().startsWith('oklch')) {
    return alpha < 1 ? `oklch(${l} ${c} ${h} / ${alpha})` : `oklch(${l} ${c} ${h})`
  }

  // 原槽位是 rgba 写法：压成 rgba 保持风格一致
  const rgb = hexToRgb255(hex)
  if (!rgb) return hex
  return alpha < 1 ? `rgba(${rgb[0]}, ${rgb[1]}, ${rgb[2]}, ${alpha})` : hex
}

function hexToRgb255(hex: string): [number, number, number] | null {
  const m = /^#?([0-9a-f]{6})$/i.exec(hex.trim())
  if (!m) return null
  const n = parseInt(m[1], 16)
  return [(n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff]
}

/** 从任意 CSS 颜色字符串里取出可计算的 hex（oklch/rgba 先归一）。 */
function toHex(css: string): string | null {
  const direct = normalizeHex(css)
  if (direct) return direct

  const ok = /^oklch\(\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)/.exec(css.trim())
  if (ok) {
    return oklchToHex({ l: Number(ok[1]), c: Number(ok[2]), h: Number(ok[3]) })
  }

  const rgb = /^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/.exec(css.trim())
  if (rgb) {
    return `#${[rgb[1], rgb[2], rgb[3]].map((v) => Number(v).toString(16).padStart(2, '0')).join('')}`
  }

  return null
}

/** 重新推导一套调色板的 accent 家族，围绕 `seed`。 */
function retintPalette(colors: ThemePalette, seed: string, isDark: boolean, surface: string): ThemePalette {
  const next: ThemePalette = { ...colors }
  const pick = (spec: { dark: number; light: number }) => (isDark ? spec.dark : spec.light)

  const primaryHex = toHex(colors.primary)
  const primary = primaryHex ? hexToOklch(primaryHex) : null
  const seedLch = hexToOklch(seed)
  if (!primary || !seedLch) return next

  // 承载色：取种子的色相，但保留槽位自己的亮度与彩度——刻意跑得比 primary
  // 更深/更亮的档位（hover、dark、icon）因此保住原有关系，而不是被压平成同一个色。
  for (const key of ACCENT_SEED_KEYS) {
    const slotHex = toHex(colors[key])
    const lch = slotHex ? hexToOklch(slotHex) : null
    if (!lch || !tracksAccent(lch, primary)) continue

    if (key === 'primary') {
      next.primary = formatLike(colors.primary, seed, alphaOf(colors.primary))
    } else {
      next[key] = formatLike(colors[key], oklchToHex({ ...lch, h: seedLch.h }), alphaOf(colors[key]))
    }
  }

  // 三角与补色：按固定角度从种子旋出，保留原槽位的亮度与彩度。
  for (const [key, delta] of Object.entries(ACCENT_DERIVE) as Array<[keyof typeof ACCENT_DERIVE, number]>) {
    const slotHex = toHex(colors[key])
    const lch = slotHex ? hexToOklch(slotHex) : null
    if (!lch) continue
    const h = ((seedLch.h + delta) % 360 + 360) % 360
    next[key] = formatLike(colors[key], oklchToHex({ ...lch, h }), alphaOf(colors[key]))
  }

  // 动效色（cyan）：跟 accent 走，但保留自己的色相偏移关系。
  const cyanHex = toHex(colors.cyan)
  const cyanLch = cyanHex ? hexToOklch(cyanHex) : null
  if (cyanLch && primary && tracksAccent(cyanLch, primary)) {
    const offset = hueDelta(primary.h, cyanLch.h)
    const h = ((seedLch.h + offset) % 360 + 360) % 360
    next.cyan = formatLike(colors.cyan, oklchToHex({ ...cyanLch, h }), alphaOf(colors.cyan))
  }

  // 混合槽位：OKLab 而非 sRGB——饱和蓝在 gamma 空间向白混会偏紫约 8°，
  // 这正是「干净的蓝 accent 混出淡紫选中行」的成因。见 mixOklab。
  const surfaceHex = toHex(surface) ?? (isDark ? '#000000' : '#ffffff')
  for (const key of ['primaryLight', 'primaryLighter', 'cyanSoft'] as const) {
    const ratio = pick(ACCENT_MIX[key])
    const base = key === 'cyanSoft' ? next.cyan : seed
    const baseHex = toHex(base) ?? seed
    next[key] = formatLike(colors[key], mixOklab(baseHex, surfaceHex, ratio), alphaOf(colors[key]))
  }

  // userBubble 是把卡片向 accent 混（不是反过来），所以方向与上面相反。
  next.userBubble = formatLike(
    colors.userBubble,
    mixOklab(surfaceHex, seed, pick(ACCENT_MIX.userBubble)),
    alphaOf(colors.userBubble),
  )

  return next
}

/** 主题的 accent 在当前表面上的可读种子。 */
function seedFor(theme: Theme, seed: string): string {
  const surface = toHex(theme.surface) ?? '#000000'
  return ensureContrastOklch(seed, surface, ACCENT_MIN_CONTRAST)
}

/**
 * 返回 `theme` 的 accent 家族以 `color`（任意 CSS hex）重新播种后的结果。
 *
 * 种子先按主题自己的表面做 AA 校正，所以一次选择在该主题下始终可读。传入
 * 主题现有的 accent 会原样返回。无法解析的颜色返回空结果而不是抛错——调用方
 * 常常把它直接接在文本输入框上。
 */
export function retintTheme(theme: Theme, color: string): RetintResult {
  const seed = normalizeHex(color)
  if (!seed) return {}

  const currentPrimary = toHex(theme.colors.primary)
  if (!currentPrimary) return {}

  // 用主题自己的 accent 重新播种必须原样返回。重算会往返穿过 OKLCH 落偏一
  // 两个色阶（`#4f9e5e` → `#509e5f`）——肉眼不可见，但「没变」就不再是真的没变。
  if (seed.toLowerCase() === currentPrimary.toLowerCase()) {
    return {}
  }

  const adapted = seedFor(theme, seed)
  const retinted = retintPalette(theme.colors, adapted, theme.dark, theme.surface)

  return diffPalette(theme.colors, retinted)
}

/** 只回传真正变了的槽位，便于按需写回 CSS 变量。 */
function diffPalette(before: ThemePalette, after: ThemePalette): RetintResult {
  const out: RetintResult = {}
  for (const key of Object.keys(after) as Array<keyof ThemePalette>) {
    if (before[key] !== after[key]) out[key] = after[key]
  }
  return out
}

/** 主题当前 accent 的色相（度）。 */
export function themeHue(theme: Theme): number {
  const hex = toHex(theme.colors.primary)
  const lch = hex ? hexToOklch(hex) : null
  return lch ? Math.round(lch.h) : 0
}

/** 供测试与调试：把重染结果写回成完整调色板。 */
export function applyRetint(theme: Theme, color: string): ThemePalette {
  return { ...theme.colors, ...retintTheme(theme, color) }
}

/** 供测试：断言某槽位在给定表面上的对比度。 */
export const contrastOn = (css: string, surface: string): number | null => {
  const hex = toHex(css)
  const bg = toHex(surface)
  return hex && bg ? contrastRatio(hex, bg) : null
}

/**
 * 主色实底上的前景墨色（填充按钮、发送键、选中胶囊里的图标）。
 *
 * 白字不是普适答案：暗色主题主色 L≈0.63~0.7，白字对比度只有 2.4~3.6，远低于
 * AA 要求的 4.5；亮色主题主色 L≤0.38，白字反而有 8.8~12.9。自定义强调色更无法
 * 预先静态取值，所以这里按「实际主色」当场比较白与主题表面两个候选，取更高的那个。
 */
export function inkOnPrimary(primary: string, surface: string): string {
  const bg = toHex(primary)
  if (!bg) return '#ffffff'
  return readableOn(bg, ['#ffffff', toHex(surface) ?? '#000000'])
}

export { mixOklab }
