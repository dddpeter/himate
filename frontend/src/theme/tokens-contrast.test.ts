import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

/**
 * 主题令牌的对比度守门测试。
 *
 * 背景：2026-12-26 设计重构把底色/主色/文字层整体调过一轮（底色中性化、
 * 强调色降饱和、亮色底提到近白）。这类全局调参极易把某个主题的某个文字层
 * 推到 AA 以下，而肉眼在深浅底上都不容易发现。
 *
 * 口径：直接读 index.scss 里各 [data-theme] 块的令牌真值做 WCAG 2.1 对比度
 * 计算——不复用前端 color.ts 的转换实现（那是 hex 路径，与 oklch 令牌不同源，
 * 且一旦同一处算法有 bug，测试与实现会一起错，测不出东西）。
 *
 * 变量继承：CSS 自定义属性会继承，主题块没写的令牌取 :root 的值。测试按
 * 「:root 基础 + 主题覆盖」合并后再算，避免把继承误判成「缺失」。
 */

const SCSS = resolve(__dirname, '../index.scss')

function oklchToSrgb(L: number, C: number, H: number): [number, number, number] {
  const h = (H * Math.PI) / 180
  const a = C * Math.cos(h)
  const b = C * Math.sin(h)
  const l_ = L + 0.3963377774 * a + 0.2158037573 * b
  const m_ = L - 0.1055613458 * a - 0.0638541728 * b
  const s_ = L - 0.0894841775 * a - 1.291485548 * b
  const l = l_ ** 3
  const m = m_ ** 3
  const s = s_ ** 3
  const r = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s
  const g = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s
  const bl = -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s
  const f = (x: number) => (x <= 0.0031308 ? 12.92 * x : 1.055 * x ** (1 / 2.4) - 0.055)
  const clamp = (x: number) => Math.min(1, Math.max(0, f(x)))
  return [clamp(r), clamp(g), clamp(bl)]
}

function relativeLuminance([r, g, b]: [number, number, number]): number {
  const lin = (c: number) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4)
  return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
}

function contrast(a: [number, number, number], b: [number, number, number]): number {
  const l1 = relativeLuminance(a)
  const l2 = relativeLuminance(b)
  return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05)
}

const OK_RE = /^oklch\(\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)(?:\s*\/\s*([\d.]+))?\)$/
const HEX_RE = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i
const VAR_RE = /^var\(\s*--([a-z0-9-]+)\s*(?:,\s*(.+))?\)$/

type Tokens = Record<string, string>

function parseColor(css: string, scope: Tokens): [number, number, number] {
  const v = css.trim()
  const varM = VAR_RE.exec(v)
  if (varM) {
    const name = varM[1]
    const fallback = varM[2]
    const resolved = scope[name] ?? fallback
    if (!resolved) throw new Error(`无法解析的 var 引用: ${v}`)
    return parseColor(resolved, scope)
  }
  const okM = OK_RE.exec(v)
  if (okM) return oklchToSrgb(Number(okM[1]), Number(okM[2]), Number(okM[3]))
  const hexM = HEX_RE.exec(v)
  if (hexM) {
    const h = hexM[1].length === 3
      ? hexM[1].split('').map((c) => c + c).join('')
      : hexM[1]
    return [
      parseInt(h.slice(0, 2), 16) / 255,
      parseInt(h.slice(2, 4), 16) / 255,
      parseInt(h.slice(4, 6), 16) / 255,
    ]
  }
  throw new Error(`不支持的颜色写法: ${v}`)
}

function readTokens(scss: string, blockHeader: string): Tokens {
  const start = scss.indexOf(blockHeader)
  if (start < 0) throw new Error(`找不到主题块: ${blockHeader}`)
  const body = scss.slice(start, scss.indexOf('\n}', start))
  const out: Tokens = {}
  const re = /--([a-z0-9-]+):\s*([^;]+);/g
  let m: RegExpExecArray | null
  while ((m = re.exec(body)) !== null) out[m[1]] = m[2].trim()
  return out
}

const scss = readFileSync(SCSS, 'utf-8')

const THEME_IDS = [
  'dark-klein', 'dark-warm', 'dark-green', 'dark-pink', 'dark-purple',
  'light-klein', 'light-warm', 'light-green', 'light-pink', 'light-purple',
]

const ROOT_TOKENS = readTokens(scss, ':root {')
const blocks: Record<string, Tokens> = {}
for (const id of THEME_IDS) {
  const own = id === 'dark-klein'
    ? ROOT_TOKENS
    : readTokens(scss, `[data-theme='${id}'] {`)
  // CSS 变量继承：主题块未定义者取 :root 的值
  blocks[id] = { ...ROOT_TOKENS, ...own }
}

/** 取令牌解析成 oklch 三元组（用于彩度/明度口径检查） */
function oklchOf(css: string, scope: Tokens): { l: number; c: number; h: number } {
  const v = css.trim()
  const varM = VAR_RE.exec(v)
  if (varM) {
    const resolved = scope[varM[1]] ?? varM[2]
    if (!resolved) throw new Error(`无法解析的 var 引用: ${v}`)
    return oklchOf(resolved, scope)
  }
  const m = OK_RE.exec(v)
  if (!m) throw new Error(`不是 oklch 写法（该口径只认 oklch）: ${v}`)
  return { l: Number(m[1]), c: Number(m[2]), h: Number(m[3]) }
}

describe('主题令牌对比度（WCAG 2.1 AA）', () => {
  it('10 套主题块都在 index.scss 中存在', () => {
    for (const id of THEME_IDS) {
      expect(Object.keys(blocks[id]).length, `${id} 令牌为空`).toBeGreaterThan(20)
    }
  })

  it.each(THEME_IDS)('%s 正文色对底色与卡面均过 AA 4.5:1', (id) => {
    const t = blocks[id]
    const bg = parseColor(t['color-bg'], t)
    const surface = parseColor(t['color-surface'], t)
    const text = parseColor(t['color-text'], t)
    expect(contrast(text, bg), `${id} text/bg`).toBeGreaterThanOrEqual(4.5)
    expect(contrast(text, surface), `${id} text/surface`).toBeGreaterThanOrEqual(4.5)
  })

  it.each(THEME_IDS)('%s 次要文字与 muted 过 AA 4.5:1', (id) => {
    const t = blocks[id]
    const bg = parseColor(t['color-bg'], t)
    expect(contrast(parseColor(t['color-text-secondary'], t), bg), `${id} secondary`).toBeGreaterThanOrEqual(4.5)
    expect(contrast(parseColor(t['color-muted'], t), bg), `${id} muted`).toBeGreaterThanOrEqual(4.5)
  })

  it.each(THEME_IDS)('%s faint 辅助文字过 3:1', (id) => {
    const t = blocks[id]
    const bg = parseColor(t['color-bg'], t)
    expect(contrast(parseColor(t['color-faint'], t), bg), `${id} faint`).toBeGreaterThanOrEqual(3)
  })

  it.each(THEME_IDS)('%s 主色对底色与卡面均过 AA 4.5:1', (id) => {
    const t = blocks[id]
    const bg = parseColor(t['color-bg'], t)
    const surface = parseColor(t['color-surface'], t)
    const primary = parseColor(t['color-primary'], t)
    expect(contrast(primary, bg), `${id} primary/bg`).toBeGreaterThanOrEqual(4.5)
    expect(contrast(primary, surface), `${id} primary/surface`).toBeGreaterThanOrEqual(4.5)
  })

  it.each(THEME_IDS)('%s 主色实底上的前景墨过 AA 4.5:1', (id) => {
    const t = blocks[id]
    const primary = parseColor(t['color-primary'], t)
    const ink = parseColor(t['color-on-primary'], t)
    expect(contrast(ink, primary), `${id} on-primary`).toBeGreaterThanOrEqual(4.5)
  })

  it.each(THEME_IDS)('%s 错误色对底色过 AA 4.5:1', (id) => {
    const t = blocks[id]
    const bg = parseColor(t['color-bg'], t)
    expect(contrast(parseColor(t['color-error'], t), bg), `${id} error`).toBeGreaterThanOrEqual(4.5)
  })

  it.each(THEME_IDS)('%s 图标色对底色过 3:1（非文字对比度）', (id) => {
    const t = blocks[id]
    const bg = parseColor(t['color-bg'], t)
    expect(contrast(parseColor(t['color-icon'], t), bg), `${id} icon`).toBeGreaterThanOrEqual(3)
  })
})

describe('设计规范：色彩与排版口径', () => {
  it('底色为中性（彩度 <= 0.01），不随主题色相旋转', () => {
    for (const id of THEME_IDS) {
      const t = blocks[id]
      for (const token of ['color-bg', 'color-surface', 'color-surface-2', 'color-sidebar']) {
        expect(oklchOf(t[token], t).c, `${id} ${token} 彩度`).toBeLessThanOrEqual(0.01)
      }
    }
  })

  it('强调族彩度 <= 0.16（不刺眼）', () => {
    for (const id of THEME_IDS) {
      const t = blocks[id]
      for (const token of ['color-primary', 'color-primary-hover', 'color-primary-dark',
        'color-icon', 'color-icon-hover', 'color-role-user', 'color-cyan']) {
        expect(oklchOf(t[token], t).c, `${id} ${token} 彩度`).toBeLessThanOrEqual(0.16)
      }
    }
  })

  it('亮色主题底色足够浅（明度 >= 0.95）、暗色足够深（<= 0.2）', () => {
    for (const id of THEME_IDS) {
      const L = oklchOf(blocks[id]['color-bg'], blocks[id]).l
      if (id.startsWith('light')) {
        expect(L, `${id} 亮色底明度`).toBeGreaterThanOrEqual(0.95)
      } else {
        expect(L, `${id} 暗色底明度`).toBeLessThanOrEqual(0.2)
      }
    }
  })

  it('亮色主题显式覆写阴影（不继承暗色的纯黑 alpha）', () => {
    for (const id of THEME_IDS.filter((x) => x.startsWith('light'))) {
      const t = blocks[id]
      for (const token of ['shadow-sm', 'shadow', 'shadow-md', 'shadow-lg']) {
        expect(t[token], `${id} 缺 ${token}`).toBeDefined()
        expect(t[token], `${id} ${token} 仍是纯黑 alpha`).not.toMatch(/rgba\(0,\s*0,\s*0,\s*0\.[3-9]/)
      }
    }
  })

  it('实底按钮的前景墨令牌存在（不硬编码 #fff）', () => {
    for (const id of THEME_IDS) {
      const t = blocks[id]
      for (const token of ['color-on-danger', 'color-on-warning', 'color-on-success', 'color-on-accent']) {
        expect(t[token], `${id} 缺 ${token}`).toBeDefined()
      }
    }
  })

  it('排版令牌齐全（标题档 / 字距 / 行高）', () => {
    const t = blocks['dark-klein']
    for (const token of ['text-xl', 'text-2xl', 'tracking-tight', 'tracking-normal',
      'tracking-wide', 'leading-tight', 'leading-normal', 'leading-relaxed']) {
      expect(t[token], `缺 ${token}`).toBeDefined()
    }
  })
})
