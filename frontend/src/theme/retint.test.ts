import { describe, expect, it } from 'vitest'

import {
  contrastRatio,
  ensureContrastOklch,
  hexToOklch,
  hueDelta,
  mixOklab,
  normalizeHex,
  oklchToHex,
} from './color'
import { THEMES, getTheme } from './palettes'
import { applyRetint, inkOnPrimary, retintTheme, themeHue } from './retint'

/** 从任意 CSS 颜色串取 hex（oklch / rgba / hex 都吃） */
function toHex(css: string): string | null {
  const direct = normalizeHex(css)
  if (direct) return direct
  const ok = /^oklch\(\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)/.exec(css.trim())
  if (ok) return oklchToHex({ l: Number(ok[1]), c: Number(ok[2]), h: Number(ok[3]) })
  const rgb = /^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/.exec(css.trim())
  if (rgb) {
    return `#${[rgb[1], rgb[2], rgb[3]].map((v) => Number(v).toString(16).padStart(2, '0')).join('')}`
  }
  return null
}

describe('color 基础', () => {
  it('normalizeHex 压平各种写法', () => {
    expect(normalizeHex('#abc')).toBe('#aabbcc')
    expect(normalizeHex('abc')).toBe('#aabbcc')
    expect(normalizeHex('#AABBCC')).toBe('#aabbcc')
    // alpha 按 backdrop 合成：50% 黑压白 ≈ 中灰（0x80/255=0.502 → 127）
    expect(normalizeHex('#00000080', '#ffffff')).toBe('#7f7f7f')
    expect(normalizeHex('rgb(1,2,3)')).toBeNull()
    expect(normalizeHex(undefined)).toBeNull()
  })

  it('hex ↔ OKLCH 往返稳定', () => {
    for (const hex of ['#4d7cff', '#fa6125', '#34d399', '#000000', '#ffffff']) {
      const lch = hexToOklch(hex)
      expect(lch).not.toBeNull()
      expect(oklchToHex(lch!)).toBe(hex)
    }
  })

  it('hueDelta 走最短弧', () => {
    expect(hueDelta(350, 10)).toBe(20)
    expect(hueDelta(10, 350)).toBe(-20)
    expect(hueDelta(0, 180)).toBe(-180)
  })

  it('mixOklab 保住色相（sRGB 混会偏紫）', () => {
    const seed = '#4d7cff'
    const seedHue = hexToOklch(seed)!.h
    const mixed = hexToOklch(mixOklab(seed, '#ffffff', 0.88))!
    // 向白混 88% 后色相漂移应在 1° 内；sRGB lerp 会漂到 7° 以上
    expect(Math.abs(hueDelta(seedHue, mixed.h))).toBeLessThan(1)
  })

  it('ensureContrastOklch 只动亮度，保住色相与彩度', () => {
    const seed = '#0053fd'
    const before = hexToOklch(seed)!
    const fixed = ensureContrastOklch(seed, '#0a0a12', 4.5)
    const after = hexToOklch(fixed)!

    expect(contrastRatio(fixed, '#0a0a12')!).toBeGreaterThanOrEqual(4.5)
    expect(Math.abs(hueDelta(before.h, after.h))).toBeLessThan(1)
    // 色相严格保持；彩度只掉一点（#0053fd 提亮后 0.259→0.225，约 13%）
    expect(after.c).toBeGreaterThan(before.c * 0.8)
  })

  it('ensureContrastOklch 已达标时原样返回', () => {
    expect(ensureContrastOklch('#ffffff', '#000000', 4.5)).toBe('#ffffff')
  })
})

describe('主题数据', () => {
  it('10 套主题齐全且 id 唯一', () => {
    expect(THEMES).toHaveLength(10)
    expect(new Set(THEMES.map((t) => t.id)).size).toBe(10)
  })

  it('每套主题的 accent 在自己的表面上过 AA', () => {
    for (const theme of THEMES) {
      const primary = toHex(theme.colors.primary)!
      const surface = toHex(theme.surface)!
      const ratio = contrastRatio(primary, surface)!
      expect(ratio, `${theme.id} primary 对比度 ${ratio.toFixed(2)}`).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('themeHue 返回 accent 色相', () => {
    const theme = getTheme('dark-klein')!
    expect(themeHue(theme)).toBe(262)
  })
})

describe('retintTheme', () => {
  it('用主题自己的 accent 重染是 no-op', () => {
    for (const theme of THEMES) {
      const own = toHex(theme.colors.primary)!
      expect(retintTheme(theme, own), `${theme.id} 应无变化`).toEqual({})
    }
  })

  it('无法解析的颜色返回空结果而非抛错', () => {
    const theme = getTheme('dark-klein')!
    expect(retintTheme(theme, 'rgb(1,2,3)')).toEqual({})
    expect(retintTheme(theme, '')).toEqual({})
    expect(retintTheme(theme, 'not-a-color')).toEqual({})
  })

  it('换种子后整个 accent 家族跟着走', () => {
    const theme = getTheme('dark-klein')!
    const result = retintTheme(theme, '#e0218a') // Barbie pink
    const patched = applyRetint(theme, '#e0218a')

    // 承载色都变了
    for (const key of ['primary', 'primaryHover', 'primaryDark', 'icon', 'iconHover', 'roleUser'] as const) {
      expect(result[key], `${key} 应被重染`).toBeDefined()
    }

    // 新 primary 的色相应接近种子色相（355° 附近），而不是原来的 262°
    const newHue = hexToOklch(toHex(patched.primary)!)!.h
    expect(Math.abs(hueDelta(355, newHue))).toBeLessThan(12)
  })

  it('重染后 primary 仍在新主题的表面上过 AA', () => {
    const theme = getTheme('light-klein')!
    const surface = toHex(theme.surface)!
    for (const seed of ['#e0218a', '#2ea043', '#ff6a00', '#8a2be2']) {
      const patched = applyRetint(theme, seed)
      const ratio = contrastRatio(toHex(patched.primary)!, surface)!
      expect(ratio, `seed ${seed} 对比度 ${ratio.toFixed(2)}`).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('三角与补色按固定角度跟随种子', () => {
    const theme = getTheme('dark-klein')!
    const patched = applyRetint(theme, '#e0218a')
    const seedHue = hexToOklch(toHex(patched.primary)!)!.h

    const triadA = hexToOklch(toHex(patched.triadA)!)!.h
    const triadB = hexToOklch(toHex(patched.triadB)!)!.h
    const complement = hexToOklch(toHex(patched.complement)!)!.h

    expect(Math.abs(hueDelta(seedHue, triadA) - 120)).toBeLessThan(2)
    // hueDelta 返回 -180..180，+240° 等价于 -120°
    expect(Math.abs(Math.abs(hueDelta(seedHue, triadB)) - 120)).toBeLessThan(2)
    // 补色正好落在 ±180 边界，hueDelta 可能返回 +180 或 -180
    expect(Math.abs(Math.abs(hueDelta(seedHue, complement)) - 180)).toBeLessThan(2)
  })

  it('中性色不在重染范围内', () => {
    const theme = getTheme('dark-klein')!
    const result = retintTheme(theme, '#e0218a')
    // 调色板里根本没有 bg/surface/text 槽位
    expect(Object.keys(result)).not.toContain('bg')
    expect(Object.keys(result)).not.toContain('surface')
    expect(Object.keys(result)).not.toContain('text')
  })

  it('语义色 roleAi / roleTool 默认不动', () => {
    const theme = getTheme('dark-klein')!
    const result = retintTheme(theme, '#e0218a')
    expect(result.roleAi).toBeUndefined()
    expect(result.roleTool).toBeUndefined()
  })

  it('保留原槽位的写法风格（oklch 主题回 oklch）', () => {
    const theme = getTheme('dark-warm')!
    const patched = applyRetint(theme, '#e0218a')
    expect(patched.primary.startsWith('oklch(')).toBe(true)
    expect(patched.primaryLight.startsWith('oklch(')).toBe(true)
    expect(patched.primaryLight).toContain('/')
  })

  it('半透明槽位统一用 oklch 斜杠 alpha 写法', () => {
    // 2026-12-26 设计重构：所有半透明 accent 槽位统一为 oklch(L C H / a)，
    // 不再混用 rgba 写法（rgba 与 oklch 混排会让重染后的色相漂移）。
    const theme = getTheme('dark-klein')!
    const patched = applyRetint(theme, '#e0218a')
    expect(patched.primaryLight.startsWith('oklch(')).toBe(true)
    expect(patched.primaryLight).toContain('/ 0.16')
    expect(patched.cyanSoft.startsWith('oklch(')).toBe(true)
  })
})

describe('inkOnPrimary（主色实底上的前景墨色）', () => {
  it('每套主题自带 accent 上，墨色都过 AA', () => {
    for (const theme of THEMES) {
      const primary = toHex(theme.colors.primary)!
      const surface = toHex(theme.surface)!
      const ink = inkOnPrimary(primary, surface)
      const ratio = contrastRatio(ink, primary)!
      expect(ratio, `${theme.id} 墨色 ${ink} 对比度 ${ratio.toFixed(2)}`).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('暗色主题主色偏亮 → 选深墨而不是白字', () => {
    // 白字在暗色 accent 上只有 2.4~3.6，这正是「选中项看不清」的成因
    for (const theme of THEMES.filter((t) => t.dark)) {
      const primary = toHex(theme.colors.primary)!
      expect(inkOnPrimary(primary, toHex(theme.surface)!), `${theme.id} 不该用白字`).not.toBe('#ffffff')
    }
  })

  it('亮色主题主色深 → 保持白字', () => {
    for (const theme of THEMES.filter((t) => !t.dark)) {
      const primary = toHex(theme.colors.primary)!
      expect(inkOnPrimary(primary, toHex(theme.surface)!), `${theme.id} 应用白字`).toBe('#ffffff')
    }
  })

  it('浅色自定义强调色在暗色主题下仍能拿到深墨', () => {
    const theme = getTheme('dark-klein')!
    const surface = toHex(theme.surface)!
    for (const seed of ['#ffe066', '#7bd88f', '#e0218a', '#ffffff']) {
      const primary = toHex(applyRetint(theme, seed).primary)!
      const ink = inkOnPrimary(primary, surface)
      const ratio = contrastRatio(ink, primary)!
      expect(ratio, `seed ${seed} 对比度 ${ratio.toFixed(2)}`).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('无法解析的主色回退白字，不抛错', () => {
    expect(inkOnPrimary('rgb(1,2,3)', '#000000')).toBe('#ffffff')
  })
})
