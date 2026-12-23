/**
 * OKLCH 色彩工具：把 sRGB hex 与感知均匀的 OKLCH 互转，并提供对比度校正与
 * 色相稳定的混合。
 *
 * 为什么不用 HSL：HSL 的 "lightness" 不是感知亮度。固定 HSL 的饱和度+亮度扫
 * 色相，60° 得到泥黄 `#6d6d19`、200° 得到褪色青——每个色相落地的视觉重量都
 * 不一样。OKLCH 保持感知亮度与彩度恒定，所以「一个色相旋钮」才是安全的。
 *
 * 全部以 6 位 `#rrggbb` 进出。`normalizeHex` 是外部输入（用户手输、粘贴）的
 * 唯一入口，把 `#rgb` / `#rgba` / `#rrggbbaa` / 无 `#` 统一压平——alpha 按
 * backdrop 合成，让下游数学只处理不透明色。
 */

/** 感知亮度 0..1，彩度（约 0..0.37），色相 0..360 */
export interface Oklch {
  l: number
  c: number
  h: number
}

// ─── sRGB 基础 ──────────────────────────────────────────────────────────────

const linearize01 = (c: number): number => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4)
const delinearize01 = (c: number): number => (c <= 0.0031308 ? c * 12.92 : 1.055 * c ** (1 / 2.4) - 0.055)

/** `#rrggbb` → 0–255 三元组；非法输入返回 null */
export function parseHex(input: string): [number, number, number] | null {
  const m = /^#?([0-9a-f]{6})$/i.exec(input.trim())
  if (!m) return null
  const n = parseInt(m[1], 16)
  return [(n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff]
}

/** 0–255 三元组 → `#rrggbb`（四舍五入并钳制） */
export function toHex(rgb: readonly number[]): string {
  const clamp = (v: number) => Math.max(0, Math.min(255, Math.round(v)))
  return `#${rgb.slice(0, 3).map((v) => clamp(v).toString(16).padStart(2, '0')).join('')}`
}

/**
 * 把任意 CSS hex 压平成 6 位 `#rrggbb`，alpha 按 `backdrop` 合成。
 * 接受 `#rgb` / `#rgba` / `#rrggbb` / `#rrggbbaa`（`#` 可省）。
 * 非 hex 值（命名色、`rgb()` 等）返回 null，由调用方决定回退。
 */
export function normalizeHex(input: string | undefined | null, backdrop = '#000000'): string | null {
  if (typeof input !== 'string') return null

  let clean = input.trim().replace(/^#/, '')
  if (clean.length === 3 || clean.length === 4) {
    clean = clean.split('').map((ch) => ch + ch).join('')
  }
  if (!/^[0-9a-f]{6}([0-9a-f]{2})?$/i.test(clean)) return null

  const rgb = parseHex(clean.slice(0, 6))
  if (!rgb) return null
  if (clean.length === 6) return toHex(rgb)

  const alpha = parseInt(clean.slice(6, 8), 16) / 255
  const base = parseHex(backdrop) ?? [0, 0, 0]
  return toHex([
    base[0] + (rgb[0] - base[0]) * alpha,
    base[1] + (rgb[1] - base[1]) * alpha,
    base[2] + (rgb[2] - base[2]) * alpha,
  ])
}

/** WCAG 相对亮度 0..1 */
export function relativeLuminance(hex: string): number | null {
  const rgb = parseHex(hex)
  if (!rgb) return null
  const [r, g, b] = rgb.map((v) => linearize01(v / 255))
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

/** WCAG 对比度（1..21）；任一输入非法返回 null */
export function contrastRatio(a: string, b: string): number | null {
  const la = relativeLuminance(a)
  const lb = relativeLuminance(b)
  if (la === null || lb === null) return null
  const [hi, lo] = la > lb ? [la, lb] : [lb, la]
  return (hi + 0.05) / (lo + 0.05)
}

/** 在一组候选墨色里挑与 `bg` 对比度最高的那个 */
export function readableOn(bg: string, inks: readonly string[]): string {
  let best = inks[0]
  let bestRatio = -1
  for (const ink of inks) {
    const ratio = contrastRatio(ink, bg) ?? 0
    if (ratio > bestRatio) {
      bestRatio = ratio
      best = ink
    }
  }
  return best
}

// ─── OKLCH ──────────────────────────────────────────────────────────────────

/** 0–255 sRGB 三元组 → OKLab [L, a, b] */
function rgbToOklab([r255, g255, b255]: readonly number[]): [number, number, number] {
  const [r, g, b] = [r255, g255, b255].map((v) => linearize01(v / 255))
  const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
  const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
  const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)

  return [
    0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
    1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
    0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
  ]
}

/** 原始（可能超出 sRGB 色域）的线性 sRGB 三元组 */
function oklchToRgbRaw({ l: okL, c, h }: Oklch): [number, number, number] {
  const rad = (h * Math.PI) / 180
  const okA = c * Math.cos(rad)
  const okB = c * Math.sin(rad)

  const l = (okL + 0.3963377774 * okA + 0.2158037573 * okB) ** 3
  const m = (okL - 0.1055613458 * okA - 0.0638541728 * okB) ** 3
  const s = (okL - 0.0894841775 * okA - 1.291485548 * okB) ** 3

  return [
    4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
    -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
    -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s,
  ]
}

const inSrgbGamut = (rgb: readonly number[]): boolean => rgb.every((c) => c >= -0.001 && c <= 1.001)

export function hexToOklch(hex: string): Oklch | null {
  const rgb = parseHex(hex)
  if (!rgb) return null

  const [okL, okA, okB] = rgbToOklab(rgb)
  return {
    l: okL,
    c: Math.hypot(okA, okB),
    h: ((Math.atan2(okB, okA) * 180) / Math.PI + 360) % 360,
  }
}

/**
 * OKLCH → `#rrggbb`，超色域时二分降低彩度直到装得下。
 *
 * 直接裁剪通道会同时改变色相与亮度（饱和蓝裁出来是另一个蓝）。二分彩度则
 * 精确保住色相与感知亮度，只放弃显示器表现不出的那部分彩度。深蓝与黄需要
 * 这条路径，中等彩度的绿永远用不到。
 */
export function oklchToHex(color: Oklch): string {
  const raw = oklchToRgbRaw(color)
  if (inSrgbGamut(raw)) {
    return toHex(raw.map((c) => delinearize01(c) * 255))
  }

  let lo = 0
  let hi = color.c
  for (let i = 0; i < 24; i += 1) {
    const mid = (lo + hi) / 2
    if (inSrgbGamut(oklchToRgbRaw({ ...color, c: mid }))) lo = mid
    else hi = mid
  }

  return toHex(oklchToRgbRaw({ ...color, c: lo }).map((c) => delinearize01(c) * 255))
}

/** 给定亮度+色相下 sRGB 能表现的最大彩度（给取色器画色域边界用） */
export function maxChroma(l: number, h: number): number {
  let lo = 0
  let hi = 0.4
  for (let i = 0; i < 20; i += 1) {
    const mid = (lo + hi) / 2
    if (inSrgbGamut(oklchToRgbRaw({ l, c: mid, h }))) lo = mid
    else hi = mid
  }
  return lo
}

/**
 * 从 `from` 到 `to` 的最短有向角距（-180..180）。
 * 色相是圆：350° 与 10° 相距 20°，不是 340°。
 */
export function hueDelta(from: number, to: number): number {
  return ((to - from + 540) % 360) - 180
}

/** 只换色相，保持感知亮度与彩度 */
export function withHue(hex: string, hue: number): string {
  const lch = hexToOklch(hex)
  return lch ? oklchToHex({ ...lch, h: ((hue % 360) + 360) % 360 }) : hex
}

/**
 * 在 OKLab 里混合两色——`mix` 的色相稳定版。
 *
 * `mix` 在 gamma 编码的 sRGB 通道上做线性插值，途中会把色相掰弯：饱和蓝向
 * 白混 88% 会偏紫约 7.6°，这正是「干净的蓝 accent 混出淡紫色选中行」的成因。
 * OKLab 近似感知均匀，同样的混合只走彩度与亮度，柔和面色读起来是 accent 的
 * 浅色版，而不是另一个颜色。
 *
 * 凡是从品牌种子派生的颜色都用它；混合中性色（没有色相要保）仍可用 `mix`。
 */
export function mixOklab(a: string, b: string, amount: number): string {
  const ra = parseHex(a)
  const rb = parseHex(b)
  if (!ra || !rb) return a

  const la = rgbToOklab(ra)
  const lb = rgbToOklab(rb)
  const t = Math.min(1, Math.max(0, amount))

  const mixed: [number, number, number] = [
    la[0] + (lb[0] - la[0]) * t,
    la[1] + (lb[1] - la[1]) * t,
    la[2] + (lb[2] - la[2]) * t,
  ]

  return oklchToHex({
    l: mixed[0],
    c: Math.hypot(mixed[1], mixed[2]),
    h: ((Math.atan2(mixed[2], mixed[1]) * 180) / Math.PI + 360) % 360,
  })
}

/**
 * 只走「感知亮度」把 `hex` 抬到对 `bg` 至少 `min` 的对比度。
 *
 * sRGB 混合版（向白/黑 lerp）会把彩度一起拖下去：Nous 蓝 `#0053FD` 向白混
 * 30% 才在暗面上过 AA，代价是丢掉三分之一彩度、看起来发灰。走 OKLCH 亮度
 * 则色相与彩度原样保留，品牌色在任何表面要求的亮度上都还是它自己。
 * 已经达标则原样返回；走到亮度两端就停，不空转。
 */
export function ensureContrastOklch(hex: string, bg: string, min: number): string {
  const ratio = contrastRatio(hex, bg)
  if (ratio === null || ratio >= min) return hex

  const lch = hexToOklch(hex)
  if (!lch) return hex

  // 暗底提亮，亮底压暗
  const up = (relativeLuminance(bg) ?? 0) < 0.5
  let best = hex

  for (let step = 1; step <= 40; step += 1) {
    const l = lch.l + (up ? step : -step) * 0.02
    if (l <= 0 || l >= 1) break

    best = oklchToHex({ ...lch, l })
    if ((contrastRatio(best, bg) ?? 0) >= min) return best
  }

  return best
}

/**
 * 把语义色沿最短色相弧朝 accent 掰一部分。
 *
 * 蓝色 accent 旁边的成功绿读起来像撞色，但把它改成 accent 色就丢了语义——
 * 「完成」和「运行中」变成同一个颜色。只旋转一部分既保住语义又让调色板安定：
 * `strength` 为 0 不动，为 1 落到 accent 色相。
 *
 * 默认强度是「构造上零成本」的：accent 本身就是绿时（148° vs 162°，弧长 14°）
 * 0.25 的旋转只挪 3°，肉眼不可见；只有 accent 真的离得远时才真正起作用，
 * 而那正是原本撞色的情形。
 */
export function harmonize(hex: string, accent: string, strength: number): string {
  const base = hexToOklch(hex)
  const target = hexToOklch(accent)
  if (!base || !target) return hex

  const h = (base.h + hueDelta(base.h, target.h) * Math.min(1, Math.max(0, strength)) + 360) % 360
  return oklchToHex({ ...base, c: Math.min(Math.max(base.c, target.c * 0.85), maxChroma(base.l, h)), h })
}
